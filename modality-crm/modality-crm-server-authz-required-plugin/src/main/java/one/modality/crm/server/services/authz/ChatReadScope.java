package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ClientScopeToken;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.dql.sqlcompiler.ClientReadScope;
import dev.webfx.stack.orm.expression.Expression;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who may read a stored conversation — the first data scope this system has.
 *
 * <p>Every chat row was readable by any caller who could reach the generic query endpoint. The front office
 * asks for a thread with {@code where conversation=$1}, and that id is the client's to choose; the back-office
 * inbox, with no event selected, carries only {@code type=support} and so reads every centre's conversations
 * beside the viewer's name, email and city. Neither is scoped by anything the server decides. The read
 * policies cannot help: a policy refuses a root outright, and refusing chat closes the feature.
 *
 * <h3>Why the rules are subqueries</h3>
 *
 * <p>Only {@code Conversation} carries the member, in {@code viewer_person_id} — populated on all 248
 * production rows. A chat message does not: its own {@code person_id} is the AUTHOR, null on 37.6% of rows
 * (every system message, most notes), so a rule testing it would blank every status event for everybody. The
 * member is a hop away for {@code ChatMessage} and two for {@code ChatMessageReaction}, and a condition that
 * navigates is refused at both injection points. Moving the hop inside a subquery leaves the scoped row
 * contributing one local column — see {@code ChatReadScopeCheck} in webfx-stack-fork, which pins the sql.
 *
 * <h3>The centre boundary is the EVENT, not the organisation</h3>
 *
 * <p>{@code conversation.organization_id} is NULL on every production row — the front office sets it only
 * when its offline-email config resolves one, which it never has. A predicate on it would match nothing
 * today and some rows later, silently. {@code event_id} is populated on every row, so the boundary is
 * expressed on the event — reached by BOTH kinds of grant, see {@link #GRANTED_EVENTS}, because most
 * operators hold an organisation-wide grant and no event one.
 *
 * <h3>Observing, and what it costs</h3>
 *
 * <p>A scope has no observing mode of the usual kind: a condition either narrows the rows or does not, and a
 * narrowed read looks to everyone like a data bug rather than a control working. So {@link #OBSERVING} does
 * the only honest version — the token is issued, this provider is consulted, and it reports the rule it
 * WOULD have applied and then returns nothing. The compiled sql is identical to the unscoped one, so no
 * result changes; what is learned is which chat shapes real callers send and under which scope, which is the
 * blast radius of flipping {@link #ENFORCING}.
 *
 * <p><b>It is a report per SHAPE, not per query</b>, because compilation is cached by (statement, token) and
 * this is consulted on a cache miss. Frequency is the read inventory's job; this says what exists.
 *
 * <p><b>What observing costs, measured rather than feared.</b> Issuing a token puts it on the QueryArgument,
 * which is part of its equality, so two scopes no longer share one push subscription. That sounds expensive
 * and is not: callers of the SAME kind still share, so the only loss is between a member and an operator
 * running an identical statement with identical parameters — in this system, the reactions query in
 * {@code shared/}. Per-CALLER fragmentation, the expensive kind, does not arise: no condition is injected
 * while observing, so the compiled statement names no caller term and {@code ServerCallerParameters}
 * attaches nothing.
 *
 * @author Claude Code
 */
final class ChatReadScope implements ClientReadScope.Provider, ClientScopeToken.Resolver {

    /**
     * The roots whose conditions are APPLIED. Everything else is reported and returns nothing.
     *
     * <p>A set rather than a boolean because the five roots are not one decision. They carry different rules
     * over different data, and the plan has said from the start to flip per root — a single switch would make
     * the first flip the riskiest one available, which is how a control gets reverted wholesale over one
     * root's bug. Adding a name here is the reviewed change; the surrounding machinery does not move.
     *
     * <p><b>ENFORCING THE FIRST THREE — staging 2026-11-23, production 2026-11-24.</b> This is the change
     * the 11 November rehearsal reverted, made again once both of that rehearsal's findings were fixed: an
     * unrestricted caller gets a third token whose rules are all null (so it no longer binds two empty
     * arrays and reads nothing), and a stale or missing scope is refused retriably instead of binding null
     * and returning an empty result.
     *
     * <p>It was kept off the prod branch until the rehearsal passed <b>with an operator of each kind</b> —
     * event-granted, organisation-granted and unrestricted — against predicted row counts, because testing
     * with one account is precisely how 11 November passed and then emptied the inbox. That sitting was
     * repeated on 2026-11-24 and passed on all five identities, so the gate is discharged; what it was for
     * is recorded in {@code docs/security/chat-read-rehearsal-runbook.md} rather than re-imposed here. The
     * next root to be added faces the same question again, and the runbook is the procedure for it.
     *
     * <p><b>The first flip is {@code Conversation}, {@code ChatMessage} and {@code ChatMessageReaction}</b>
     * — decided 2026-11-18/19, after a security pass over the token seam asked what the obvious first entry
     * would actually close.
     *
     * <p>{@code Conversation} alone was that obvious entry: it is the only rule that is a local column test,
     * so what it returns is the easiest to reason about. But it does not close the exposure named at the top
     * of this file. The front office reads a thread as {@code ChatMessage where conversation=$1}, and
     * {@link #readScopeCondition} returns a condition only for a root that is enforced — so scoping
     * {@code Conversation} by itself hides the listing and leaves the message bodies readable by any
     * signed-in member who changes that one id. The two roots are one exposure and go in one change.
     *
     * <p>That makes the first flip cost more than a local column test: {@code ChatMessage}'s rule is a
     * subquery evaluated for every message row, and the back-office arm nests a second one inside it. Time
     * it against real volume before the flip, not after — a rule that is free on 248 conversations is not
     * free on every message in them.
     *
     * <p><b>Timed 2026-11-24, and — against that advice — after the flip rather than before.</b> On staging,
     * whose chat tables are a production copy the anonymiser does not empty: 249 conversations, 2,266
     * messages, 12 reactions. With NO client filter at all and the widest grant a caller could hold (1,081
     * events, every organisation), {@code Conversation} runs in 9.7 ms, {@code ChatMessage} in 33.7 ms and
     * {@code ChatMessageReaction} in 4.6 ms. Those are upper bounds twice over: the arrays were built by
     * subquery rather than bound as parameters, so part of each number is work the real query does not do,
     * and no client sends an unfiltered read. The shape the front office does send — a thread by
     * conversation id — is 0.08 ms. The cost is in PLANNING, 4–11 ms, paid once per (statement, token) and
     * then cached. What makes this small is the data, not the rule: at a hundred times the messages the
     * {@code ChatMessage} arm is the one to re-time.
     *
     * <p>These do not contradict the 0.07 ms recorded for {@code ChatMessageReaction} below — that is the
     * EXTRA cost the injected conditions add to the shape a client actually sends; these are whole tables
     * with no client filter, which is the ceiling rather than the bill.
     *
     * <p><b>{@code ChatMessageReaction} goes with them</b> (2026-11-19). It is the third root a client reaches
     * with a conversation id of its own choosing — {@code use-message-reactions.ts} reads
     * {@code ChatMessageReaction where message.conversation=$1} — so leaving it out of the flip leaves the
     * same enumeration open one table further along, answering who reacted to what in any conversation. Its
     * rule is the same boundary two subqueries deep, already pinned by {@code ChatReadScopeCheck}, and
     * measured on staging at 0.46 ms of extra planning and 0.07 ms of execution: both injected conditions
     * collapse to primary-key lookups rather than materialising. The three roots that take a client-chosen
     * conversation id are therefore one flip.
     *
     * <p><b>{@code ConversationParticipant} and {@code ChatPresence} joined them on 2026-12-10</b>, after
     * the first measurement by an ordinary member (no super-admin, no back office, no role) found both
     * readable in full: 479 of 479 participant rows (183 persons) and 1,336 of 1,336 presence rows (1,227
     * persons), in conversations the member takes no part in. Who has taken part in a support chat, and
     * when someone was last seen in it, is personal even without a message body. They had been left out
     * "because nobody had asked the question of them yet", and the rules they carried had never been
     * checked against their readers: the member presence rule ({@code agent}) hid the member's own
     * heartbeat row, which {@code use-presence-heartbeat.ts} looks up before updating it, and the
     * back-office participant rule ({@code person=CALLER_PERSON}) hid the member's read cursor, which the
     * back office reads in {@code use-viewer-read-cursor.ts}. Both rules were corrected in the same change
     * (see {@link #conditionDql}). Every client reader was listed against them first; none is server-side.
     */
    private static final Set<String> ENFORCED_ROOTS =
        Set.of("Conversation", "ChatMessage", "ChatMessageReaction", "ConversationParticipant", "ChatPresence");

    /**
     * Whether this root's condition is applied rather than merely reported.
     *
     * <p>Asks {@link PersonReadScope} too, because this class is the ONLY registered provider — the SPI
     * holds one and {@code registerProvider} replaces it, so a second registration would turn chat's
     * enforcement off. Entities this class does not own are delegated rather than re-registered.
     */
    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName)
               || PersonReadScope.isEnforced(entityName)
               || DocumentReadScope.isEnforced(entityName)
               || HistoryReadScope.isEnforced(entityName)
               || BookingLineReadScope.isEnforced(entityName)
               || MemberRecordsReadScope.isEnforced(entityName)
               || CartReadScope.isEnforced(entityName);
    }

    /**
     * Whether this root's condition is applied for THIS caller kind. The back-office half of the booking-line
     * classes, Cart and MultipleBooking is switched apart from the class — see {@link BackofficeReadScope} for
     * why — so a back office asks that scope's set, and every other caller the class's own.
     */
    static boolean isEnforced(String entityName, Object scopeToken) {
        if (BACKOFFICE.equals(scopeToken) && BackofficeReadScope.owns(entityName))
            return BackofficeReadScope.isEnforced(entityName);
        return isEnforced(entityName);
    }

    /** Any root enforced, here or in a delegate: what the token and the refusal seam derive from. */
    private static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty()
               || PersonReadScope.enforcesAnything()
               || DocumentReadScope.enforcesAnything()
               || HistoryReadScope.enforcesAnything()
               || BookingLineReadScope.enforcesAnything()
               || MemberRecordsReadScope.enforcesAnything()
               || CartReadScope.enforcesAnything()
               || BackofficeReadScope.enforcesAnything();
    }

    /** True while any root is still only reported — kept for the checks and the boot line. */
    static final boolean ENFORCING = false;

    /**
     * True since 2026-11-09: issue the token, report the rule each chat read WOULD get, change nothing.
     *
     * <p>Separate from {@link #ENFORCING} so that the reporting outlives the flip — once enforcing, the same
     * line says which rule is being applied, which is what a census counts. With both false nothing is
     * issued and nothing is consulted, which is the state to return to if observing itself proves costly.
     */
    static final boolean OBSERVING = true;

    /**
     * The two caller kinds. Named for the CALLER, not for chat.
     *
     * <p>They were {@code chat.member} and {@code chat.backoffice} for one day. A scope token selects a set
     * of per-entity rules and is already issued for every client read, chat or not — so the moment anything
     * outside chat is scoped under the same caller kind, a feature-named token reads as a lie. Renamed while
     * the only cost is a census whose counts restart, which a deploy does anyway.
     */
    static final String MEMBER = "member";
    /** A verified back office, reading the centres it is granted. */
    static final String BACKOFFICE = "backoffice";
    /**
     * A caller whose scope is UNRESTRICTED — a super admin. Its rules are all null: no predicate at all.
     *
     * <p><b>This exists because the 11 Nov rehearsal emptied the inbox.</b> {@code CallerReadScope.Scope}
     * carries an {@code unrestricted} flag, and its javadoc says such a caller "should have no predicate
     * injected at all" — but {@code grantedScopeOf} returns the arrays and never consults it, and
     * UNRESTRICTED's arrays are EMPTY by construction. So a back-office rule reading
     * {@code event in CALLER_GRANTED_EVENTS} matched nothing and the caller with the most access read the
     * least.
     *
     * <p><b>A token rather than a conditional rule, and that is forced.</b> Compiled sql is cached per
     * (statement, token), so a condition that varied by caller within one token would serve one caller's
     * compile to another. Making it a third token keeps the cache honest and costs one more entry per
     * statement shape — the fixed-set rule is what bounds that.
     */
    static final String UNRESTRICTED = "unrestricted";
    /**
     * A guest: admitted by a booking cart's link, holding no account and no person.
     *
     * <p><b>A token of its own because a guest is not a member with a null account</b>, which is what they
     * were until 2026-11-29. {@link #MEMBER}'s rules bind {@code CALLER_ACCOUNT}; a guest's is null, so
     * every member rule matched nothing and a guest read zero bookings — including the cart read that
     * {@code NoPrincipalReadPolicy} deliberately keeps open for a caller with NO session at all. A guest
     * was therefore worse off than an anonymous visitor. Measured: census 7r, and a staging session
     * answering {@code count(1) from Document} with 0.
     *
     * <p><b>Adding this token alone would WIDEN a guest to everything</b>, because an entity with no rule
     * under a token gets no predicate — the UNRESTRICTED behaviour. It is only safe beside the guest arm
     * in {@code DocumentReadScope}, and the two must not be separated.
     */
    static final String GUEST = "guest";
    /**
     * A caller with no usable principal: never signed in, or signed out with a page still open.
     *
     * <p><b>A token of its own for the reason {@link #GUEST} needed one, one identity over.</b> Until
     * 2026-11-30 such a caller fell through to {@link #MEMBER}, whose rules bind {@code CALLER_ACCOUNT} —
     * null for them, so every rule matched nothing. While nothing was enforced that accident was
     * indistinguishable from a decision. The moment {@code Document} was enforced it became a refusal.
     *
     * <p><b>Measured anonymously on staging, 2026-11-30</b>, two statements over the same rows one hop
     * apart: {@code count(1) from MoneyTransfer where document.id != null} answered <b>487,561</b> — the
     * pruned foreign key, which registers no join and is never scoped — and
     * {@code … where document.ref != null} answered <b>0</b>. The database says 487,561. What it cost:
     * {@code /pay-cart/:cartUuid} reads {@code from Document where cart.uuid=$1} with nobody signed in by
     * design, so it rendered an empty cart on a live payment page.
     *
     * <p><b>This caller is not "a member who happens to match nothing", and saying so is the whole of
     * the change.</b> Every rule under {@link #MEMBER} names {@code CALLER_ACCOUNT} or
     * {@code CALLER_PERSON} and so matches nothing for them by arithmetic rather than by intent. The
     * answer this token gives is the SAME empty answer; what it adds is that the answer no longer
     * depends on a caller term happening to bind null. An arm added to a member rule and not keyed on
     * the caller would otherwise widen an unauthenticated reader by inheritance, silently.
     *
     * <p><b>What it deliberately does NOT do: repair {@code /pay-cart}.</b> Making it do so was tried,
     * by answering null for {@code Document} here so that only {@code NoPrincipalReadPolicy}'s
     * bounded-only arm governed this caller, and the security review of 2026-11-30 refused it. That arm
     * is keyed on the statement's ROOT while a scope condition is injected at the JOIN as well, so
     * delegating to it left {@code select document.person_passport from MoneyTransfer} unscoped for a
     * caller holding no session. {@code DocumentReadScope.conditionDql} keeps the argument, the
     * measurement and the general rule it cost: a control may only be delegated to an arm that can see
     * the thing being delegated.
     *
     * <p>{@code /pay-cart}'s authorisation is the cart uuid IN ITS STATEMENT, which no caller-keyed
     * scope can test. It belongs to an identity — the {@link #GUEST} arm is exactly this rule keyed on
     * the cart a link names, and {@code /cart/:uuid} already signs in that way — or to a server
     * endpoint, as resume-payment's primary path already does. That decision is open; this token does
     * not prejudge it, and the page stays broken until it is taken.
     */
    static final String ANONYMOUS = "anonymous";

    /**
     * A rule matching no row, for a caller who may read none of an entity.
     *
     * <p><b>Explicit, rather than a member rule left to bind null.</b> Every {@link #MEMBER} rule names
     * {@code CALLER_ACCOUNT} or {@code CALLER_PERSON}, which bind null for a caller with no principal, so
     * they already match nothing — and relying on that is exactly the defect {@link #ANONYMOUS} records.
     * A rule that says what it means cannot later be read as the other thing.
     *
     * <p>{@code id=null} rather than a boolean literal, which the grammar does not carry. It is never true
     * for any row under either compilation — as {@code x = NULL}, which is NULL, or as {@code x is null},
     * which is false for a primary key — and every entity has an {@code id}, so one constant serves all of
     * them and it registers no join. Measured rather than reasoned, on staging 2026-11-30:
     * {@code select count(1) from Cart where id=null} answers 0 where the same anonymous caller answers 1
     * for a named id.
     */
    static final String NOTHING = "id=null";

    /** The member's own conversations, the hop moved inside a subquery so nothing navigates. */
    private static final String MY_CONVERSATIONS =
        "(select id from Conversation where viewerPerson=CALLER_PERSON)";
    /**
     * The events this caller may see, by EITHER kind of grant.
     *
     * <p><b>Granted events alone would have emptied most inboxes.</b> A grant row names an event, an event
     * type, or neither — and {@code CallerReadScope.assemble} is explicit that "an event row does NOT widen
     * to its organisation": an organisation-wide grant lands in {@code organizationIds} and never in
     * {@code eventIds}. On staging that is 33 of 43 grant rows, and <b>18 of 25 back-office users hold no
     * event or event-type grant at all</b>, so {@code CALLER_GRANTED_EVENTS} binds an empty array for them
     * and every chat read would have returned nothing. Measured before flipping, not after.
     *
     * <p>The organisation arm is a SUBQUERY rather than {@code event.organization}, which is a path, and a
     * path in a scope condition is refused at both injection points.
     *
     * <h4>ONE subquery, not two arms joined by {@code or} — and that is a performance rule, 2026-11-29</h4>
     *
     * <p>This was written as {@code event in CALLER_GRANTED_EVENTS or event in (select …)}. Both forms
     * return the same rows — {@code document.event_id} and {@code conversation.event_id} are foreign keys to
     * {@code event.id}, so neither can match an event that does not exist — but a top-level {@code or} on the
     * SCOPED TABLE costs a full scan of it.
     *
     * <p>Postgres cannot use {@code document_event_id_idx} underneath a disjunction, so it plans a filter
     * with a hashed SubPlan and reads every row. Moving the disjunction inside the subquery puts it on
     * {@code event} instead — a few thousand rows, both columns indexed — and leaves the big table a plain
     * {@code in (subquery)}, which it can plan as a semi-join over the foreign key.
     *
     * <p><b>WHICH CALLERS THIS HELPS, re-measured 2026-11-29 after the deploy — and the first version of
     * this javadoc was wrong about the second row.</b> It said an organisation grant was "no gain, and no
     * loss", on a pair of numbers taken while the staging instance was throttling. On a healthy instance
     * the organisation case is not a wash at all: it changes which PLAN Postgres picks, and the direction
     * depends on what is in cache. Against 294,713 documents and 59,858 persons, each pair back to back in
     * one session:
     *
     * <ul>
     *   <li><b>An event grant</b> (one event, 467 documents) — {@code Document} <b>1,609 → 34</b> buffers,
     *       343 ms → 1 ms. {@code Person} <b>15,346 → 2,040</b> buffers; measured through the SERVER after
     *       deploy, with bound parameters, at <b>17.7 ms</b>. An unambiguous win, and the case that
     *       motivated the change.</li>
     *   <li><b>An organisation grant</b> — {@code Document} (org 151, 783 events) <b>1,893 → 1,735</b>
     *       buffers, 400 ms → 226 ms, a small win. {@code Person} (org 1, 77 events) is the awkward one:
     *       <b>15,378 → 41,754</b> buffers, because the planner stops scanning {@code document} once and
     *       starts a nested loop of 77 index lookups returning 162,360 rows. Warm that is FASTER —
     *       1,136 ms → <b>250 ms</b>, since the extra buffers are all hits and the old form burned CPU
     *       filtering 294,713 rows. Cold it is slower: one run with 9,099 physical reads took
     *       <b>5,543 ms</b> against ~1,180 ms for the old form, random index I/O against a sequential
     *       scan.</li>
     * </ul>
     *
     * <p><b>Re-measured live on staging 2026-11-30, and the figures above reproduce to the buffer.</b>
     * Org 1, warm, old form run FIRST this time: old <b>15,377</b> buffers / 1,266 ms with the sequential
     * scan, new <b>41,754</b> / <b>361 ms</b> with the nested loop. One detail decides how much the cold
     * row matters: all 41,754 are {@code shared hit}, <b>zero reads</b>. The extra buffers cost nothing
     * while the pages are resident, so the exposure is a cold cache, not the steady state.
     *
     * <p>A second organisation shape was added, because org 1 is not the only one: <b>org 151, 783
     * events</b> — the grant a real staging operator holds, and the shape production mostly has
     * ({@code event_id} and {@code event_type_id} both NULL). There the planner picks a hash join rather
     * than a nested loop, the buffers are equal (14,776+646 against 14,809+614), and warm, interleaved,
     * under {@code force_generic_plan}, the two forms are indistinguishable: new 181 / 212 / 212 / 218 ms
     * against old 194 / 200 / 207 / 230 ms. Counts: {@code Document} 78,599 and {@code Person} 13,999,
     * both equal to the database.
     *
     * <p><b>A warning for whoever measures this next, because it cost an hour and a false alarm.</b> Run
     * the two forms ALTERNATELY. Both plans read the same {@code document} pages, so whichever form goes
     * first pays the I/O and the second one reads it back from cache. Measured new-then-old, the new form
     * looks 7.5× slower — <b>7,488 ms against 988 ms</b>. Measured old-then-new on the same data minutes
     * later, the gap reverses exactly — <b>878 ms against 158 ms</b>. Neither pair says anything about the
     * forms; only the interleaved run does. The same trap wears a second hat through the SERVER: the
     * {@code persons-in-my-centres} probe answered in 14.2 s and then 22.7 s when run minutes after a
     * deploy cut over, and in <b>1.25 s</b> once the instance had settled. A number taken during a
     * restart measures the restart.
     *
     * <p><b>So not "never worse" — but the cold row is weaker than it looks, and I had the cache sizes
     * wrong when I wrote it.</b> The new plan depends on {@code document} pages being resident, so the
     * sizes decide it (measured 2026-11-29):
     *
     * <ul>
     *   <li><b>staging</b> — {@code shared_buffers} 180 MB, {@code document} <b>151 MB</b>, {@code person}
     *       17 MB. The two tables essentially FIT. So the one cold run above was most likely self-inflicted:
     *       it came after an hour of repeated full scans of the same table, which is how its pages got
     *       evicted in the first place.</li>
     *   <li><b>production</b> — {@code shared_buffers} <b>1.84 GB</b>, {@code document} <b>1,471 MB</b>,
     *       {@code person} 17 MB. It fits, with roughly 370 MB of headroom — but see below, because most of
     *       what it is holding is not data.</li>
     * </ul>
     *
     * <p><b>Production's {@code document} is ~10× staging's for the SAME ROWS, and it is bloat.</b> 290,886
     * live rows in a <b>1,140 MB</b> heap plus 330 MB of indexes, against staging's 294,713 rows in 107 MB
     * + 44 MB; TOAST is negligible on both (352 kB / 64 kB), so it is not free text the anonymiser strips.
     * About 4,100 bytes per row against 380. Staging is lean because a dump restore rebuilds the table and
     * its indexes compactly, so it shows what production's would be compacted.
     *
     * <p>Which cuts in this change's favour rather than against it: a sequential scan — what the OLD rule
     * forces — reads ten times the pages on production, while the nested loop scales with MATCHING rows and
     * not with table size. So the organisation case should look relatively BETTER there than the staging
     * numbers above. An inference from the sizes, not a measurement, since production is not queried from
     * here.
     *
     * <p>It also means the 370 MB of headroom above is illusory: compacted, the table and its indexes would
     * be ~150 MB and leave the cache almost entirely free for everything else. Reported 2026-11-29 as a
     * finding in its own right, separate from this rule.
     *
     * <p>The residual risk is therefore narrow: {@code Person} under an organisation-wide grant, if
     * {@code document} is ever evicted under real cache pressure. It is also MOOT on production today,
     * where {@code PersonReadScope} and {@code DocumentReadScope} both have an empty {@code ENFORCED_ROOTS}
     * and this rule only serves the three chat roots, whose tables live in cache permanently. It becomes a
     * live question the day Person/Document enforcement ships to production, and the fix then would be to
     * let the rule's SHAPE follow the grant — which needs the scope token to carry it, since the
     * compiled-SQL cache is keyed on (statement, token) and every back office shares {@code "backoffice"}.
     *
     * <p>Note also who is in which row: 18 of 25 staging back-office users hold no event or event-type
     * grant at all, so the organisation row is the majority of operators and the event row is the minority.
     *
     * <p><b>And the win needs a custom plan.</b> Forced onto a generic plan, where the arrays are opaque
     * parameters, both shapes hash-join the whole table and come out level (~80 ms each, measured). So do
     * not expect the narrow-grant figures from a statement executed often enough for Postgres to settle on
     * a generic plan.
     *
     * <p><b>Why an empty arm was not free.</b> One of the two arrays is empty for almost every caller — an
     * event grant binds {@code CALLER_GRANTED_ORGANIZATIONS} empty, an organisation grant binds
     * {@code CALLER_GRANTED_EVENTS} empty — and {@code col = ANY('{}')} is not folded away at plan time, so
     * the dead arm still defeated the index.
     *
     * <p><b>Equivalence checked on real data, not only argued.</b> Both forms return identical counts for
     * all three grant shapes on staging: an event grant (467 = 467), an organisation grant
     * (78,599 = 78,599), and the two combined (9,737 = 9,737); {@code Person} for organisation 1 agrees at
     * 25,367. The argument behind it is that {@code event_id} is a foreign key to {@code event.id}, so
     * neither form can match an event that does not exist.
     *
     * <p><b>What this does NOT change.</b> The parentheses the injection points add are still load-bearing:
     * they protect the CALLER's filter, which is the side an attacker writes, and that is pinned by
     * {@code ClientReadScopeCheck} independently of whatever shape this rule has.
     */
    static final String GRANTED_EVENTS =
        "event in (select id from Event where id in CALLER_GRANTED_EVENTS"
        + " or organization in CALLER_GRANTED_ORGANIZATIONS)";

    /** The conversations of the events this caller is granted, by either kind of grant. */
    private static final String GRANTED_CONVERSATIONS =
        "(select id from Conversation where " + GRANTED_EVENTS + ")";

    /**
     * Package-private, like {@link #logLine}, and for the same reason: the check calls
     * {@link #readScopeCondition} directly to pin that a super admin reading a root is REPORTED. That
     * behaviour cannot be asserted from the rule text — it lives in the early return above the report.
     */
    static final ChatReadScope INSTANCE = new ChatReadScope();

    /** Parsed once per (entity, scope): the condition is evaluated for every row of every read. */
    private final Map<String, Expression<?>> parsed = new ConcurrentHashMap<>();

    static void register() {
        ClientReadScope.registerProvider(INSTANCE);
        ClientScopeToken.registerResolver(INSTANCE);
        // The read-tier seam (dormant: TierReadScope.ENFORCING is false). Wired here beside the scope provider
        // because it rides on the same token this resolver mints, and because registration must happen once at
        // boot before the first client read. See TierReadScope for why it is a backstop, not a replacement.
        TierReadScope.register();
    }

    /**
     * Which scope this caller reads under, or null to compile unscoped.
     *
     * <p><b>{@code isEffectivelyBackoffice}, never {@code isBackoffice}.</b> The second is the client's own
     * claim — "fine for choosing a login's rules or labelling a monitor; never for granting anything", as it
     * says of itself — and granting the wider scope on it would let any caller read every centre by asking.
     * The first is the audience of a token this server verified.
     *
     * <p>Server-origin reads get no scope. They do not pass the endpoint that calls this, so this is belt
     * and braces rather than the boundary — the boundary is where it is asked. Note what that null now costs
     * once a root is enforced: {@link #isScopeRequired()} turns it into a refusal rather than an unscoped
     * compile, so if the thread state ever said "not a client" at a client endpoint, that read would be
     * refused instead of quietly reading everything. Refusing is the direction to fail in, but it is a
     * refusal, so it is the thing to watch on the first flip.
     */
    @Override
    public Object tokenForCaller() {
        if (!(OBSERVING || enforcesAnything()) || !ThreadLocalStateHolder.isClientOrigin())
            return null;
        // Checked BEFORE the member fall-through: a guest reaches that branch too (they are not
        // back-office), and treating them as a member with a null account is the defect this fixes.
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId instanceof ModalityGuestPrincipal)
            return GUEST; // the guest rule binds caller.cartUuid, which rides on the principal itself
        // Checked BEFORE the member fall-through for the reason the guest is, and found the same way: a
        // caller with NO usable principal reaches it too, and the member rules bind CALLER_ACCOUNT, which
        // is null for them. "No usable principal" is the same two populations NoPrincipalReadPolicy names
        // — never signed in, and the LOGOUT_USER_ID sentinel, which is the larger one — so the same test
        // answers it, and the two arms now agree about who this caller is instead of disagreeing.
        //
        // Note what this takes with it. A back-office client reading before it has signed in, and a
        // session that has idled out with a page open, are nobody by this test and no longer reach
        // scopeOfBackofficeCaller, so NO_PERSON_SEEN stops counting them. That is the right answer rather
        // than a lost measurement: they hold no principal, and a token naming them a back office was the
        // thing that made the count need explaining.
        if (LogoutUserId.isLogoutUserIdOrNull(userId))
            return ANONYMOUS;
        if (!ThreadLocalStateHolder.isEffectivelyBackoffice())
            return MEMBER; // the member rules bind caller.person, which is resolved per call, not cached
        // A back-office caller's rules bind CALLER_GRANTED_*, which come from a cache that can be
        // UNRESTRICTED (empty arrays) or stale (null). Both make every rule match nothing, so which one this
        // caller is decides the token — and is reported, because the rate is the thing nobody knows.
        return scopeOfBackofficeCaller();
    }

    /**
     * True once any root is enforced: from then on a client read that cannot be scoped is refused rather
     * than run unscoped. See {@code ClientScopeToken.forCaller} for why those two states differ.
     *
     * <p><b>Derived from {@link #ENFORCED_ROOTS}, deliberately, rather than being a flag beside it.</b>
     * Adding a root is meant to be the whole reviewed change; a second switch to remember on the same day is
     * the one that gets forgotten, and forgetting it means the first enforced root silently reads every
     * centre's rows — the exact failure this closes.
     */
    @Override
    public boolean isScopeRequired() {
        return enforcesAnything();
    }

    /**
     * The token for a verified back office, from the scope actually computed for them.
     *
     * <p><b>Reports what it found, which is the point.</b> With nothing enforced, no statement names
     * {@code CALLER_GRANTED_*}, so the resolver is never called and {@code CallerReadScope.peek} never runs
     * — its miss counter can only read zero and the staleness rate is unmeasurable from production. This
     * peeks on the same thread the binder would, so the rate is known BEFORE anything depends on it.
     *
     * <p>A miss is not made into a refusal here. While observing it changes nothing, and once enforcing a
     * stale scope binds null and matches nothing anyway — the decision about what SHOULD happen then is
     * {@code CallerReadScope}'s, shared with more than chat, and is meant to be taken on this evidence
     * rather than before it.
     */
    private Object scopeOfBackofficeCaller() {
        Object personId;
        try {
            personId = ModalityUserPrincipal.getUserPersonId(ThreadLocalStateHolder.getUserId());
        } catch (Throwable e) {
            personId = null;
        }
        if (personId == null) {
            // NOT a cache miss, and counting it as one was the probe's own bug. A back-office client reads
            // before it has signed in -- the local run of 2026-11-13 shows one at 11:26:34, seventeen seconds
            // before the login, logged by the inventory as "by String" rather than by a principal. The cache
            // is not consulted for such a caller at all (peek returns on a null id without counting), so this
            // inflated the staleness figure with reads that no re-warm could ever have helped.
            report(NO_PERSON_SEEN, "a back office read with no signed-in person — not a cache miss", false);
            return BACKOFFICE;
        }
        CallerReadScope.Scope scope;
        try {
            scope = CallerReadScope.peek(personId);
        } catch (Throwable e) {
            scope = null; // a probe must not be able to fail a read
        }
        if (scope != null && scope.unrestricted()) {
            // Expected and harmless now that unrestricted is its own token, so this one is throttled: the
            // question it answers is "does it happen", which powers of ten answer as well as every line would.
            report(UNRESTRICTED_SEEN, "a super admin reads unscoped", false);
            return UNRESTRICTED;
        }
        if (scope == null)
            // Stale or never computed: the 120s TTL, or a caller whose grants were never asked for. What
            // follows depends on the ROOT, which is why this line no longer claims one outcome for both.
            // An ENFORCED root binds CALLER_GRANTED_* from the inspector's own names, so
            // ModalityCallerParameterResolver answers UNAVAILABLE and the read is refused retriably
            // (census 7k) instead of emptied. An unenforced root injects no condition and is unaffected,
            // which is what this line usually is: production's first one after the flip, 2026-11-24
            // 17:01:02, was a back-office read of something that is not chat.
            //
            // It read "its rules would match NOTHING if enforced" until then — true of the code before
            // the 17 November refusal and of a branch where nothing was enforced, and now of neither. A
            // probe that describes a fixed failure keeps pointing at it.
            report(STALE_SEEN, "no scope cached for a back office — an enforced root's read is refused, an unenforced one unaffected", true);
        else if (scope.isEmpty())
            report(EMPTY_SEEN, "a back office with no grants at all", true);
        return BACKOFFICE;
    }

    private static final java.util.concurrent.atomic.AtomicLong UNRESTRICTED_SEEN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong STALE_SEEN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMPTY_SEEN = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong NO_PERSON_SEEN = new java.util.concurrent.atomic.AtomicLong();

    /**
     * One line per occurrence for the kinds that decide something, throttled to powers of ten for the kind
     * that does not. The running total is IN the line either way, so one entry answers "how many so far".
     *
     * <p><b>This started as "the first, then every 100th", and the first four lines off staging showed why
     * that was wrong.</b> Each kind had logged exactly {@code (seen 1)}, which is all that cadence can say
     * until the hundredth — so the probe's answer to "how often is a back office stale?" was "somewhere
     * between once and ninety-nine times per server run", a band wide enough to contain both "a cold-start
     * race worth a comment" and "a hundred silently empty screens a day". The instrument could not
     * distinguish the case that needs no fix from the case that blocks enforcement, which was its whole job.
     *
     * <p>{@code ClientReadInventory} had already written the rule down, for a watch throttled the same way:
     * a throttle that manufactures the all-clear it is being consulted for is worse than no instrument at
     * all. So the two kinds that decide something log every time, capped only against a flood, and the cap
     * keeps powers of ten so the count stays legible past it.
     */
    private static void report(java.util.concurrent.atomic.AtomicLong counter, String what, boolean everyOccurrence) {
        long n = counter.incrementAndGet();
        if (shouldLog(n, everyOccurrence))
            Console.log("🛡 SCOPE PROBE: " + what + " (seen " + n + ")");
    }

    /**
     * The cadence decision, apart from the counting and the logging so that a check can hold it to the band
     * it is supposed to resolve. This is the part that was wrong, so this is the part that is pinned.
     */
    static boolean shouldLog(long n, boolean everyOccurrence) {
        return everyOccurrence && n <= MAX_PROBE_LINES || ClientWriteInventory.isPowerOfTen(n);
    }

    /**
     * Past this many lines a per-occurrence kind falls back to powers of ten. A real staleness rate — even a
     * systemic one, where every back-office query misses — is logged in full for hours before the cap, which
     * is long enough to measure it; past that the rate is established and the lines only cost money.
     */
    private static final long MAX_PROBE_LINES = 5_000;

    @Override
    public Expression<?> readScopeCondition(Object domainClass, Object scopeToken) {
        String name = String.valueOf(domainClass);
        String dql = conditionDql(name, scopeToken);
        if (dql == null) {
            // THE BLIND SPOT, found 2026-11-20. A super admin reads every root under UNRESTRICTED, for
            // which conditionDql returns no predicate — so this returned here, before the line below, and
            // the census's 7e showed zero back-office reads of chat for two censuses running. That zero was
            // read as "the back office never reads chat"; what it actually meant was "the back-office
            // readers we have are super admins, and the probe cannot see them". 7h said so in the same
            // census — "a super admin reads unscoped (seen 100)" — but per QUERY, not per root, so the two
            // could not be told apart. Reported now so they can.
            //
            // Only for a root this provider would otherwise scope: conditionDql returns null for every
            // other entity in the system too, and counting those would be a flood. Unthrottled like the
            // line below, and affordable for the same reason — the compiler is cached per (statement,
            // token), so this fires once per statement SHAPE, which is why 7e's numbers are single digits.
            // Widened 2026-11-25 from "only UNRESTRICTED" to "any token with no rule here". Person's
            // back-office arm is Phase 2, so a back office reads Person unnarrowed; without this the only
            // evidence of that would be an absence, and an absence is exactly what was misread on 20 Nov.
            if (conditionDql(name, MEMBER) != null)
                Console.log(unscopedLogLine(name, scopeToken));
            return null; // an entity this does not scope compiles exactly as it did before
        }
        Console.log(logLine(name, scopeToken));
        // PARSED EVEN WHILE OBSERVING, and this is the point of observing at all. Returning null before the
        // parse — which is what this did for its first two days — means the rule TEXT is never exercised
        // until the day a root is enforced, so the first production parse of a rule would happen under live
        // traffic, and a rule naming a field the real domain model spells differently would surface as
        // failing reads at the flip. Parsing here makes every observing deploy a check of the rule, which is
        // what the census could not be: the census proves which callers read what, not that the rule compiles.
        Expression<?> condition;
        try {
            condition = parsed.computeIfAbsent(name + '\u0000' + scopeToken, key ->
                DataSourceModelService.getDefaultDataSourceModel().getDomainModel().parseExpression(dql, domainClass));
        } catch (RuntimeException e) {
            // Enforced and unparseable: fail the read. Returning null here would silently UNSCOPE it, which
            // is the one direction a broken scope must never take.
            if (isEnforced(name, scopeToken))
                throw e;
            // Observing and unparseable: harmless, and said loudly. One line per statement shape, since an
            // unscoped compile is cached and this is not consulted again for that shape.
            Console.log("🛡 SCOPE RULE WILL NOT COMPILE for " + name + " under " + scopeToken
                        + " — it would fail reads if enforced: " + e);
            return null;
        }
        return isEnforced(name, scopeToken) ? condition : null;
    }

    /**
     * The reported line, built here so the census can be asserted against it.
     *
     * <p>One wording for both modes so a single filter counts either, with the mode as a prefix saying
     * which. Names the ENTITY and the SCOPE and nothing else — a chat statement's literals are a
     * conversation id and, through it, who was talking to support.
     *
     * <p>Package-private because {@code scripts/check-prod-logs-read-aspect.sh} parses this shape, and a
     * message that drifts from its filter is a census that quietly reports zero. That has happened here
     * before, more than once; the check asserts this against the same regex the script uses.
     */
    static String logLine(String entityName, Object scopeToken) {
        return logLine(isEnforced(entityName, scopeToken) ? "SCOPING" : "WOULD SCOPE", entityName, scopeToken);
    }

    /**
     * The same shape under a third mode: a root this caller reads with NO predicate at all.
     *
     * <p>A third mode rather than a sentence of its own, because 7e parses the mode out of this shape and
     * groups by it — and because a line merely CONTAINING "SCOPING READ" would be parsed as the enforcing
     * mode and read as a root having been flipped. The script's filter and parse, and the regex pinned in
     * {@code ChatReadScopeCheck}, name all three modes together for that reason.
     */
    static String unscopedLogLine(String entityName, Object scopeToken) {
        return logLine("UNSCOPED", entityName, scopeToken);
    }

    private static String logLine(String mode, String entityName, Object scopeToken) {
        return "\uD83D\uDEE1 " + mode + " READ of " + entityName + " under " + scopeToken;
    }

    /**
     * The rule for one entity under one scope, or null when this entity is unscoped.
     *
     * <p>Package-private and taking strings so the check can assert the rules themselves, without a domain
     * model to parse them against and without {@link #ENFORCING} having to be true to see them.
     */
    static String conditionDql(String entityName, Object scopeToken) {
        if (UNRESTRICTED.equals(scopeToken))
            return null; // a caller who may read anything gets no predicate at all
        if (ANONYMOUS.equals(scopeToken)) {
            // EVERY root this provider owns answers NOTHING, with no exception. Document was the
            // exception for the length of one security review, answering null on the argument that
            // NoPrincipalReadPolicy's bounded-only arm was already its control — see DocumentReadScope,
            // which keeps the argument and why it fails. The short of it: that arm is keyed on the
            // statement's ROOT and a scope condition is injected at the JOIN too, so delegating to it
            // left `select document.person_passport from MoneyTransfer` unscoped for a caller with no
            // session. An exception here is the shape to distrust.
            //
            // Owned is decided by asking the member
            // rules rather than by a second list of root names, so a root added to the switch below is
            // covered here without anybody remembering to — which is the failure the guest arm's own
            // regression loop was written for, and this branch would otherwise repeat one level down.
            //
            // AND THE null MATTERS AS MUCH AS THE NOTHING. A root this provider does not own must keep
            // getting no predicate: without that test an anonymous visitor would read no Event, no Site
            // and no Organization, and the public booking site is nothing but anonymous visitors.
            return conditionDql(entityName, MEMBER) == null ? null : NOTHING;
        }
        boolean backoffice = BACKOFFICE.equals(scopeToken);
        // A GUEST is MEMBER-LIKE for every root below and differs only where a cart means something —
        // Document and Person, which delegate and read the token themselves. Written this way on purpose:
        // an unknown token returns null, null means NO PREDICATE, and no predicate is the UNRESTRICTED
        // answer. So a new token that merely fell through here would hand a guest every conversation,
        // message and person on the server. A guest was a member until 2026-11-29, so member-like is also
        // provably no wider than what shipped.
        boolean guest = GUEST.equals(scopeToken);
        if (!backoffice && !guest && !MEMBER.equals(scopeToken))
            return null; // not a scope this provider knows
        if (backoffice && BackofficeReadScope.owns(entityName))
            // The back-office half of the booking-line classes, Cart and MultipleBooking: its own rules and its
            // own switch (isEnforced(String, Object)). MultipleBooking has no member rule and is not otherwise
            // owned, so for every other caller it still falls through to the default's null, as before.
            return BackofficeReadScope.conditionDql(entityName);
        String conversations = backoffice ? GRANTED_CONVERSATIONS : MY_CONVERSATIONS;
        switch (entityName) {
            case "Conversation":
                return backoffice ? GRANTED_EVENTS : "viewerPerson=CALLER_PERSON";
            case "ChatMessage":
                return "conversation in " + conversations;
            case "ChatMessageReaction":
                // Two hops, so two nested subqueries. Reactions are deliberately readable across people —
                // seeing who reacted is the point — so the boundary is the conversation, not the reactor.
                return "message in (select id from ChatMessage where conversation in " + conversations + ")";
            case "ConversationParticipant":
                // A member reads only their OWN row (use-support-conversation: conversation=$1 and person=$2).
                // The back office reads the MEMBER's row too -- the read cursor that says how far the member
                // has read (use-viewer-read-cursor) -- so its boundary is the conversation, like ChatMessage.
                // A participant list is who took part in a support chat: personal, even without the messages.
                return backoffice ? "conversation in " + conversations : "person=CALLER_PERSON";
            case "ChatPresence":
                // The front office reads agents' presence to show who is online (use-team-presence: agent),
                // and its own heartbeat row, which use-presence-heartbeat looks up before updating it
                // (person=$1 and !agent) -- without the second arm every heartbeat would insert a new row.
                // Never another viewer's last-seen: a per-person last-seen readable by any member is a tracker.
                return backoffice ? GRANTED_EVENTS : "agent or person=CALLER_PERSON";
            case "Document":
                // Delegated like Person, and for the same reason: one registered provider, several owners
                // of rules. Named explicitly rather than chained into the default so that two delegates
                // can never both answer for one entity without somebody editing this line.
                return DocumentReadScope.conditionDql(entityName, scopeToken);
            case "History":
                // The booking audit trail, whose `changes` column is the event-sourced booking stream.
                // OBSERVED, not enforced -- HistoryReadScope.ENFORCED_ROOTS is empty, so this condition is
                // computed and logged as WOULD SCOPE and nothing is injected. Listed here all the same, so
                // the census can see the root and the rule it would get.
                return HistoryReadScope.conditionDql(entityName, scopeToken);
            case "DocumentLine":
            case "Attendance":
            case "MediaConsumption":
                // What hangs off a booking: the member's and the guest's own rows (and the lines of the
                // room-mates whose room they own). The back office is not narrowed here yet.
                return BookingLineReadScope.conditionDql(entityName, scopeToken);
            case "Invitation":
            case "SupportReport":
            case "PushSubscriptionRecipient":
                // Small tables a member reads about themselves: a party to the row is on the caller's
                // account. PushSubscription is not here -- it has no owner, and is token-bound on its endpoint.
                return MemberRecordsReadScope.conditionDql(entityName, scopeToken);
            case "Cart":
                // A cart's uuid is a bearer credential (/pay-cart, the guest sign-in): a member reads the
                // carts of their account's bookings, a guest the one cart of their link.
                return CartReadScope.conditionDql(entityName, scopeToken);
            default:
                // Not a chat root: the entities this provider does not own, delegated rather than
                // registered separately. See isEnforced above for why a second provider is not an option.
                return PersonReadScope.conditionDql(entityName, scopeToken);
        }
    }

    private ChatReadScope() {}
}
