package one.modality.crm.server.authsession;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.uuid.Uuid;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.SubmitArgumentBuilder;
import dev.webfx.stack.db.submit.SubmitService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import dev.webfx.stack.session.token.SecurityAlarm;
import dev.webfx.stack.session.token.SessionFamilyStore;
import dev.webfx.stack.session.token.SessionLifetime;
import dev.webfx.stack.session.token.SessionAudience;
import dev.webfx.stack.session.token.SessionMethod;
import dev.webfx.stack.session.token.SessionTier;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Keeps each login session's generation counter in the {@code auth_session} table (V0083).
 *
 * <p>Implements the framework's {@link SessionFamilyStore} — the stack knows how to sign a token and how
 * to compare generations, and deliberately does not know where a row could live. This is the half that
 * knows: one row per live session, no tokens stored, and nothing in it that authenticates anybody.
 *
 * <h3>Raw SQL rather than the entity model</h3>
 *
 * <p>{@code auth_session} is a KBS3-only table and the domain model is generated from the KBS2
 * configuration database, so there is no entity class to query through and adding one would mean editing
 * a system elsewhere for a table that system must never touch. These statements are server-internal and
 * parameterised — nothing in them comes from a client — so they are exactly the kind of caller the
 * eventual closing of the raw-SQL door is meant to keep working.
 *
 * <h3>Every statement runs as the SERVER, not as the caller</h3>
 *
 * <p>Renewal happens while handling somebody's message, so the thread carries their state. Left alone,
 * three things would go wrong and one of them silently: a support-view session is restricted to reads, so
 * its own renewal would be refused by the write gate; the statements would be marked as having come from
 * a client, which is precisely the property a future rule will refuse raw SQL on; and the audit actor
 * would name a member for a row they did not ask to be written. Running under an empty state removes all
 * three. Note it must be an EMPTY state and not null — {@code ThreadLocalStateHolder.open(null)} leaves
 * the current state in place rather than clearing it.
 *
 * @author Claude Code
 */
public final class ModalityAuthSessionStore implements SessionFamilyStore {

    /**
     * Inserts the row for a session that has just been established.
     *
     * <p>{@code to_timestamp($5::bigint / 1000.0)} rather than binding a timestamp: epoch milliseconds
     * are what the token carries and what Java computed, and converting in SQL avoids depending on how
     * any particular driver maps a Java time type onto {@code timestamptz}.
     */
    // Package-private so ModalityAuthSessionStoreCheck can count its columns against its values.
    static final String OPEN_SQL =
        "insert into auth_session (id, person_id, account_id, tier, generation, issued, last_renewed, absolute_expiry, audience, methods)" +
        " values ($1, $2::int, $3::int, $4, 0, now(), now(), to_timestamp($5::bigint / 1000.0), $6, $7)";

    /**
     * Advances the family by one, and reports what the row looked like either way, in one round trip.
     *
     * <p>The UPDATE's condition is evaluated against the LIVE row, which is what makes it atomic: two
     * instances renewing the same family cannot both succeed, because the second one re-checks
     * {@code generation = $2} against the row the first one just wrote. A read-then-write, or a condition
     * evaluated against the statement's snapshot, would let both through and leave one client holding a
     * generation the other had retired — a suspected theft that is really a second browser tab.
     *
     * <p>The SELECT reads the pre-statement snapshot on purpose: when the UPDATE did not fire, that is
     * the state that explains why. It can be stale if another renewal committed in between, which is why
     * {@code presented == snapshot} with no update is reported as undecided rather than guessed at.
     */
    private static final String RENEW_SQL =
        "with renewed as (" +
        "  update auth_session" +
        "     set generation = generation + 1, last_renewed = now()" +
        "   where id = $1 and generation = $2::int and revoked is null and absolute_expiry > now()" +
        "  returning generation, absolute_expiry" +
        ")" +
        " select r.generation                                                     as renewed_generation," +
        "        (extract(epoch from r.absolute_expiry) * 1000)::bigint           as renewed_absolute," +
        "        s.generation                                                     as snapshot_generation," +
        "        (s.revoked is not null)                                          as revoked," +
        "        (s.absolute_expiry <= now())                                     as expired," +
        "        (extract(epoch from (now() - s.last_renewed)) * 1000)::bigint    as millis_since_renewal," +
        "        (extract(epoch from s.absolute_expiry) * 1000)::bigint           as snapshot_absolute" +
        "   from auth_session s left join renewed r on true" +
        "  where s.id = $1";

    // Column order of RENEW_SQL. A raw-SQL QueryResult carries values but no column names, so these are
    // read by position — keep them in step with the SELECT above.
    private static final int RENEWED_GENERATION = 0, RENEWED_ABSOLUTE = 1, SNAPSHOT_GENERATION = 2,
        REVOKED = 3, EXPIRED = 4, MILLIS_SINCE_RENEWAL = 5, SNAPSHOT_ABSOLUTE = 6;
    // MILLIS_SINCE_RENEWAL DECIDES NOTHING, and must not. It used to decide whether a holder behind its
    // family was a thief, and a clock cannot decide that: the renewal cadence IS the access window, so two
    // holders are always about one window apart and the false kills reappeared just past whatever the grace
    // was set to — measured twice on production, at two different values.
    // It is now READ, in one place: the log line at the reuse verdict in classify(), which is the "log line
    // one day" this was kept in the projection for. Reporting it is not deciding on it — if it ever appears
    // in a condition again, that is the removed grace coming back under another name.

    /**
     * The revocations another instance may have performed, oldest first, in two forms.
     *
     * <p>The WINDOW form reads everything since a moment; the CURSOR form resumes strictly after the row a
     * full page ended on. Both are needed and {@code RevocationPoll} explains why: a window cannot walk
     * through thousands of families revoked by one statement, since they share a timestamp to the
     * microsecond, and a cursor cannot pick up a transaction that committed late behind one.
     *
     * <p>{@code revoked::text} rides along as the cursor's position. Milliseconds would not do: they are a
     * rounding of a microsecond timestamp and can land HALF A MILLISECOND PAST the row they came from,
     * which would skip the rows the cursor exists to resume from. The text form round-trips exactly.
     *
     * <p><b>It goes back in as {@code $1::text::timestamptz}, never {@code $1::timestamptz}.</b> Postgres
     * types a parameter from its cast, and the Vert.x client then refuses to encode anything but the Java
     * type it maps that SQL type to — a String bound to a {@code timestamptz} parameter fails with
     * "can not be coerced to the expected class OffsetDateTime" before the query is sent. Casting through
     * text makes the parameter text, so the stamp is sent as the string it is and parsed by the server
     * that produced it.
     *
     * <p>Ordered by {@code (revoked, id)} — the id breaks the tie that a mass revocation creates, and
     * makes the ordering total, which is what lets the cursor be a position rather than a guess.
     *
     * <p><b>The ORDER BY is qualified, and the stamp column is aliased, and both matter.</b> An
     * unqualified {@code order by revoked} binds to an OUTPUT column of that name before it binds to the
     * table's — so with {@code revoked::text} unaliased in the select list, the rows came back sorted by
     * TEXT: a sequential scan and a sort instead of the index, and an order that is not the one the
     * cursor's {@code (revoked, id)} comparison uses. Postgres trims trailing zeros from a timestamp's
     * text, so the two orders genuinely differ, and a cursor stepping through one while the rows arrive
     * in the other can step over rows. Verified against a real server: qualified, it is an index scan.
     */
    private static final String REVOKED_SINCE_WINDOW_SQL =
        "select id, (extract(epoch from revoked) * 1000)::bigint as revoked_millis, revoked::text as revoked_stamp" +
        "  from auth_session" +
        " where revoked is not null and revoked > to_timestamp($1::bigint / 1000.0)" +
        " order by auth_session.revoked, auth_session.id" +
        " limit " + REVOCATION_PAGE_SIZE;

    private static final String REVOKED_AFTER_CURSOR_SQL =
        "select id, (extract(epoch from revoked) * 1000)::bigint as revoked_millis, revoked::text as revoked_stamp" +
        "  from auth_session" +
        " where revoked is not null and (revoked, id) > ($1::text::timestamptz, $2)" +
        " order by auth_session.revoked, auth_session.id" +
        " limit " + REVOCATION_PAGE_SIZE;

    // Column order of the two statements above — a raw-SQL QueryResult carries values but no names.
    private static final int REVOKED_FAMILY_ID = 0, REVOKED_MILLIS = 1, REVOKED_STAMP = 2;

    /**
     * The live families of one person, except the caller's own — read before ending them so the caller
     * can be told which ids to refuse on sight.
     *
     * <p>{@code auth_session_person_live} is {@code (person_id) where revoked is null}, which is this
     * predicate exactly.
     */
    private static final String OTHER_LIVE_FAMILIES_SQL =
        "select id from auth_session where person_id = $1::int and revoked is null and id <> $2";

    private static final String REVOKE_OTHERS_SQL =
        "update auth_session set revoked = now(), revoked_reason = $3" +
        " where person_id = $1::int and revoked is null and id <> $2";

    /**
     * What alarm mode is in force: the furthest expiry still ahead of now, or nothing.
     *
     * <p>Read by every instance on its own poll, which is how they agree — see SecurityAlarm for why this
     * is a row rather than a message, and an expiry rather than a flag.
     */
    private static final String ALARM_EXPIRY_SQL =
        "select extract(epoch from max(expires_at)) * 1000 from security_alarm where expires_at > now()";

    /**
     * Raises it, or extends it. One row per raise, kept: the history answers "who raised it, and when",
     * which is what somebody asks afterwards about a posture that costs the whole system something.
     */
    private static final String RAISE_ALARM_SQL =
        "insert into security_alarm (expires_at, raised_by_person_id)" +
        " values (to_timestamp($1::double precision / 1000), $2::int)";

    private static final String REVOKE_SQL =
        "update auth_session set revoked = now(), revoked_reason = $2 where id = $1 and revoked is null";

    /**
     * Retention is deletion, not history. A day's grace keeps a row around long enough to explain a
     * session that has just ended, and no longer: this table records when each member was online, which
     * is personal data with no purpose once the session it describes is over.
     *
     * <p>This interval is also what a restarted instance can re-learn: it backfills the prompt-refusal
     * set from these rows, so {@code RevokedFamilies.RETENTION_MILLIS} is held to the same day. Lengthen
     * one without the other and two instances disagree about which tokens to refuse on sight.
     *
     * <p>Revoked rows are swept on the same clock rather than being kept until their original bound —
     * which for a member would be a year. Nothing needs them: a family that has been deleted and one that
     * has been revoked both answer "this session is over", so removing them early costs no enforcement
     * and holds a year less personal data. It also collects the rare orphan — a family opened for a login
     * whose token then failed to mint, revoked immediately by {@code SessionTokenService}.
     */
    /**
     * Counted separately, because the submit path cannot tell us how many rows went.
     *
     * <p>Until 2026-12-09 {@code SubmitResult.getRowCount()} was not rows-affected:
     * {@code VertxSqlUtil.toWebFxSubmitResult} derived it by walking the RowSet CHAIN, which for a single
     * statement has one element whatever the statement did. Reporting that as a deletion count made the
     * sweep claim it had removed a row every
     * hour while removing nothing — the precise failure a retention log exists to rule out, since it says
     * "personal data is being deleted" whether or not any is.
     *
     * <p>Counting first costs one extra round trip an hour on rows nothing reads. The alternative — a
     * data-modifying CTE read back through the QUERY path — would report honestly but would put a DELETE
     * through the door that has no write gate on it, which is not a habit worth forming in a codebase
     * trying to close that door.
     *
     * <p><b>Fixed in 2026-12-09</b>: {@code toWebFxSubmitResult} now sums Vert.x's own
     * {@code rowCount()} across the chain, so a submit does answer with rows-affected. <b>The separate
     * count is kept anyway.</b> It buys one round trip an hour on rows nothing reads, and spending that
     * saving here would change what a retention log reports — the one number whose job is to prove that
     * deletion happens, and which has already once said it did when it did not. Drop it only alongside a
     * test that watches the number move.
     */
    private static final String COUNT_EXPIRED_SQL =
        "select count(*) from auth_session where absolute_expiry < now() - interval '1 day'" +
        "    or (revoked is not null and revoked < now() - interval '1 day')";

    static final String PURGE_SQL =
        "delete from auth_session where absolute_expiry < now() - interval '1 day'" +
        "    or (revoked is not null and revoked < now() - interval '1 day')";

    @Override
    public Future<String> open(Object principal, SessionTier tier, long absoluteExpiryMillis) {
        return open(principal, tier, null, SessionMethod.NONE, absoluteExpiryMillis);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The two claims are written here and never updated, because that is what they are: settled when
     * a credential was checked, carried through every renewal unchanged. A row disagreeing with its own
     * token would be a bug, not drift, so there is no reconciliation to do and none to go wrong.
     *
     * <p>Null and empty are stored as NULL rather than as {@code ''} or {@code 'none'}: the column means
     * "not recorded", which is true of every row opened before V0126 and of a legacy token upgraded into
     * a family. A reader counting methods must treat NULL as unknown, exactly as a reader of {@code $amr}
     * must — writing an empty string here would turn "we do not know" into "we know it was nothing".
     */
    @Override
    public Future<String> open(Object principal, SessionTier tier, SessionAudience audience,
                               Set<SessionMethod> methods, long absoluteExpiryMillis) {
        String familyId = Uuid.randomUuid();
        Integer personId = personIdOf(principal);
        Integer accountId = accountIdOf(principal);
        return asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(OPEN_SQL)
                .setParameters(familyId, personId, accountId, tier.code(), absoluteExpiryMillis,
                    audience == null ? null : audience.code(), SessionMethod.joinCodes(methods))
                .build()))
            .map(ignored -> familyId);
    }

    @Override
    public Future<FamilyRenewal> renew(String familyId, int presentedGeneration, long nowMillis) {
        return asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(RENEW_SQL)
                .setParameters(familyId, presentedGeneration)
                .build()))
            .map(result -> classify(result, familyId, presentedGeneration));
    }

    /**
     * Whether a holder behind its family is a second holder, or merely the only one we have heard from.
     *
     * <p>Separated from reading the row so the rule can be checked without a database or a platform —
     * it is the part worth pinning, and {@code ModalityAuthSessionStoreCheck} does.
     *
     * @param presentedGeneration what this holder is carrying, strictly behind the family's own
     * @param snapshotGeneration  the family's generation as the same statement read it
     */
    static boolean isReuse(int presentedGeneration, int snapshotGeneration) {
        return presentedGeneration < snapshotGeneration - 1;
    }

    private FamilyRenewal classify(QueryResult result, String familyId, int presentedGeneration) {
        // No row: a family this server has never heard of, or one the retention sweep has removed because
        // it was long past its bound. Either way there is no live session behind this token.
        if (result == null || result.getRowCount() == 0)
            return FamilyRenewal.ended();
        Object renewedGeneration = result.getValue(0, RENEWED_GENERATION);
        if (renewedGeneration != null)
            return new FamilyRenewal(Verdict.RENEWED, result.getInt(0, RENEWED_GENERATION, 0),
                longAt(result, RENEWED_ABSOLUTE));
        if (result.getBoolean(0, REVOKED, false) || result.getBoolean(0, EXPIRED, false))
            return FamilyRenewal.ended();
        int snapshotGeneration = result.getInt(0, SNAPSHOT_GENERATION, 0);
        if (presentedGeneration > snapshotGeneration) {
            // Unreachable without the signing key: a generation ahead of the family's own would have had
            // to be minted by this server, and this server never minted it. Refuse rather than reason
            // about it — a token from the future is not a session anyone should be kept in.
            Console.log("🛡 Identity token names a generation ahead of its family — refusing it");
            return FamilyRenewal.ended();
        }
        if (presentedGeneration == snapshotGeneration)
            // The update should have fired, so something committed between this statement's snapshot and
            // its write: another renewal of the same family, from another instance or another tab.
            return FamilyRenewal.undecided();
        // Behind the family — and BEHIND BY HOW MUCH is the whole question. It used to be answered with a
        // clock, and a clock cannot answer it: a family's generation advances on the renewal cadence, so
        // two holders renewing independently are always about one access window apart. Whatever the grace
        // was set to, the false kills reappeared just past it. Measured twice on production at two
        // different values — floored at 30m28s against one grace, then at 32m against the next.
        //
        // The question has an exact answer that needs no clock. A generation only ever advances because
        // somebody PRESENTED the one before it, so the highest generation anybody has ever presented is
        // exactly snapshotGeneration - 1.
        //
        //   Behind by one  — nobody has presented anything later than this. There is one holder, late
        //                    because its successor never reached it or because it has not spoken since.
        //                    Hand it the current generation; both ends converge, as two tabs always did.
        //   Behind by more — somebody HAS presented a later generation while this holder was away. That
        //                    is two holders, which is the thing reuse detection exists to find.
        //
        // Honest about what this gives up: a thief who keeps up, renewing every cycle, stays one behind
        // and is never caught. That was ALREADY true — the grace it replaces was one access window, which
        // is the renewal cadence, so a diligent thief was always inside it. What changes is the member
        // with two tabs who no longer dies for it: 42 families a day, 40 people, 39 of them behind by one.
        if (!isReuse(presentedGeneration, snapshotGeneration))
            return new FamilyRenewal(Verdict.CURRENT, snapshotGeneration, longAt(result, SNAPSHOT_ABSOLUTE));
        // Says what a kill was, in the two numbers that tell its causes apart. ~3.4 front-office families a
        // day end here and nothing records WHY, so the question "is this a sleeping second holder or
        // something else" has been open since October with no data behind it.
        //
        //   behindBy             how many generations the family advanced while this holder was away. One
        //                        is forgiven above, so this is always >= 2. Since a generation only
        //                        advances on the renewal cadence, it is also roughly how many access
        //                        windows the holder slept through.
        //   sinceLastRenewalMs   how long ago the family last advanced, from MILLIS_SINCE_RENEWAL, which is
        //                        already in the projection for exactly this.
        //
        // The pair is what separates the hypotheses: behindBy high with sinceLastRenewalMs low is a family
        // another holder is still actively using while this one slept — the multi-tab or slept-phone case.
        // Both high is a stale family whose holders woke in an odd order. Neither reading is available from
        // auth_session afterwards, because the row keeps no per-holder timing.
        //
        // NO IDENTIFIERS, deliberately: not the family id, not the person, not the account. This lands in
        // CloudWatch, which neither the anonymiser nor the erasure routines can reach, so what goes in is
        // permanent. The counts answer the question; a pseudonymous id that links back to a member would
        // not add to the answer and could not be taken back out.
        //
        // The "[reuse]" marker is for a log filter to find: this file logs through Console.log at INFO with
        // only an emoji to go on, unlike the gateways which each carry a LOG_PREFIX, and a filter pattern
        // on an emoji is a poor thing to rely on.
        Console.log("🛡 [reuse] Family revoked for reuse: behindBy=" + (snapshotGeneration - presentedGeneration)
                    + " sinceLastRenewalMs=" + longAt(result, MILLIS_SINCE_RENEWAL));
        return FamilyRenewal.reuseDetected();
    }

    @Override
    public Future<Void> revoke(String familyId, String reason) {
        return asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(REVOKE_SQL)
                .setParameters(familyId, reason)
                .build()))
            .mapEmpty();
    }

    @Override
    public Future<RevocationPage> revokedSince(long sinceMillis, RevocationCursor after) {
        boolean catchingUp = after != null;
        QueryArgumentBuilder builder = new QueryArgumentBuilder()
            .setDataSourceId(dataSourceId())
            .setStatement(catchingUp ? REVOKED_AFTER_CURSOR_SQL : REVOKED_SINCE_WINDOW_SQL)
            // Droppable by construction, and the admission control should treat it that way: this poll
            // runs on every instance every twenty seconds, including through a deploy's reconnection
            // storm, and its own failure path is "refuse these families at renewal instead, for another
            // twenty seconds". Shedding it costs promptness; taking a connection from a member's booking
            // at capacity costs them the booking.
            .setShedWhenBusy(true);
        QueryArgument query = (catchingUp ? builder.setParameters(after.stamp(), after.familyId())
                                          : builder.setParameters(sinceMillis)).build();
        return asServer(() -> QueryService.executeQuery(query))
            .map(ModalityAuthSessionStore::toPage);
    }

    @Override
    public Future<Long> alarmExpiryMillis() {
        return asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(ALARM_EXPIRY_SQL)
                // NOT shed under load, unlike the revocation poll — which is a page and this is one indexed
                // row. Shedding it would be the cheap choice and the wrong one: an instance that keeps missing
                // this read keeps serving ordinary access windows while its neighbours serve the alarm's, and
                // two instances that disagree make a client with tabs on both renew on every message. That
                // costs far more than the read, and it lasts as long as the disagreement does.
                .build()))
            // Null (no row ahead of now) and a missing result both read as "not raised"
            .map(result -> result == null || result.getRowCount() == 0 ? 0L : longAt(result, 0));
    }

    @Override
    public Future<Long> raiseAlarm(long expiryMillis, Object raisedByPersonId) {
        Integer personId = toInteger(raisedByPersonId);
        return asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(RAISE_ALARM_SQL)
                .setParameters(expiryMillis, personId)
                .build()))
            // Read back rather than answered from what was asked for: another super administrator may have
            // raised it for longer a second ago, and the answer must be what is actually in force. It is
            // also what this instance notes at once, so the alarm starts here without waiting for the poll.
            .compose(ignored -> alarmExpiryMillis())
            .onSuccess(expiry -> {
                SecurityAlarm.noteExpiry(expiry == null ? 0 : expiry);
                Console.log("🛡 Alarm mode raised until " + Instant.ofEpochMilli(expiry == null ? 0 : expiry)
                            + " (person " + personId + ") — access windows shorten to "
                            + SecurityAlarm.ACCESS_WINDOW_MILLIS / 1000 + "s until then");
            });
    }

    private static RevocationPage toPage(QueryResult result) {
        int rows = result == null ? 0 : result.getRowCount();
        if (rows == 0)
            return RevocationPage.EMPTY;
        List<Revocation> revocations = new ArrayList<>(rows);
        RevocationCursor next = null;
        for (int row = 0; row < rows; row++) {
            String familyId = result.getValue(row, REVOKED_FAMILY_ID);
            if (familyId == null) // a row with no id is not a family anything can be told about
                continue;
            revocations.add(new Revocation(familyId, longAt(result, row, REVOKED_MILLIS)));
            next = new RevocationCursor(result.getValue(row, REVOKED_STAMP), familyId);
        }
        return new RevocationPage(revocations, next);
    }

    @Override
    public Future<List<String>> revokeOtherFamilies(Object principal, String exceptFamilyId, String reason) {
        Integer personId = personIdOf(principal);
        // A guest has a principal and no Person row. Without this the statement would run with a null
        // person_id, which matches nothing today — but a predicate that means "nobody" is one edit away
        // from meaning "everybody", and this is the statement where that would be worst.
        if (personId == null)
            return Future.succeededFuture(List.of());
        // An id that is never a real family, so the SQL keeps one shape: `id <> $2` with a null $2 is
        // null for every row, and would end nothing at all.
        String except = exceptFamilyId == null ? "" : exceptFamilyId;
        return asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(OTHER_LIVE_FAMILIES_SQL)
                .setParameters(personId, except)
                .build()))
            .compose(result -> {
                List<String> familyIds = new ArrayList<>();
                int rows = result == null ? 0 : result.getRowCount();
                for (int row = 0; row < rows; row++) {
                    String familyId = result.getValue(row, 0);
                    if (familyId != null)
                        familyIds.add(familyId);
                }
                if (familyIds.isEmpty()) // nothing to end, and nothing to say
                    return Future.succeededFuture(familyIds);
                return asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                        .setDataSourceId(dataSourceId())
                        .setStatement(REVOKE_OTHERS_SQL)
                        .setParameters(personId, except, reason)
                        .build()))
                    .map(ignored -> familyIds);
            });
    }

    /**
     * Removes rows whose session ended long enough ago to be of no further use, and reports how many.
     *
     * <p>Counts before deleting rather than trusting the submit's row count — see {@link #COUNT_EXPIRED_SQL}.
     * The count can be stale by whatever expired in between, which does not matter: the number is for a
     * human watching retention work, and the next sweep collects the remainder an hour later.
     */
    Future<Long> purgeExpired() {
        return asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(dataSourceId())
                .setStatement(COUNT_EXPIRED_SQL)
                .build()))
            .compose(result -> {
                long expired = result == null || result.getRowCount() == 0 ? 0 : longAt(result, 0);
                if (expired == 0) // nothing to say, and nothing to do
                    return Future.succeededFuture(0L);
                return asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                        .setDataSourceId(dataSourceId())
                        .setStatement(PURGE_SQL)
                        .build()))
                    .map(ignored -> expired);
            });
    }

    /**
     * Runs a database call with the caller's state removed, so it is the server asking and not them.
     *
     * <p>Read on THIS thread, before the call is handed to the async queue, because that is where the
     * query and submit providers read the caller's state — {@code ThreadLocalStateHolder} is restored as
     * soon as the synchronous part returns, so wrapping anything later would wrap nothing.
     */
    private static <T> T asServer(java.util.function.Supplier<T> call) {
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), call);
    }

    private static Object dataSourceId() {
        return DataSourceModelService.getDefaultDataSourceId();
    }

    /**
     * The person behind a principal, or null when there is none.
     *
     * <p>Null is a real case rather than a defect: a guest booker has a principal and no Person row, and
     * their session is worth rotating for exactly the same reasons anyone else's is. Recorded when it can
     * be, so that "sign out everywhere" and offboarding have something to select on, and left null when
     * it cannot.
     */
    private static Integer personIdOf(Object principal) {
        return principal instanceof ModalityUserPrincipal user ? toInteger(user.getUserPersonId()) : null;
    }

    private static Integer accountIdOf(Object principal) {
        return principal instanceof ModalityUserPrincipal user ? toInteger(user.getUserAccountId()) : null;
    }

    private static Integer toInteger(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    /** A bigint column comes back as whatever the driver chose; read it as a number, not by cast. */
    private static long longAt(QueryResult result, int columnIndex) {
        return longAt(result, 0, columnIndex);
    }

    private static long longAt(QueryResult result, int rowIndex, int columnIndex) {
        Object value = result.getValue(rowIndex, columnIndex);
        return value instanceof Number number ? number.longValue() : 0;
    }
}
