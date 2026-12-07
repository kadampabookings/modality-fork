package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.submit.ClientSubmitGuard;
import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.Entities;
import dev.webfx.stack.orm.entity.Entity;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.util.Set;

/**
 * A member reports livestream problems as themselves: a {@code SupportReport} row is written by its own person, or by
 * the back office.
 *
 * <p><b>The hole (found 2026-12-07, by a security review in the read-aspect work).</b> SupportReport is on the front
 * office's list ({@link FrontOfficeTablesWritePolicy}), which says only who may write the table at all, and no rule
 * said whose rows. So any signed-in member could send {@code update SupportReport set person=<their own> where
 * id=<any>} — ids are sequential — and take over somebody else's report: the reporter overwritten, and the row (event,
 * issue, when) readable by its new owner once the read rule on it enforces. Or undo, or mark as self-resolved, anybody
 * else's report, which is what the operators' issue board and the wizard's crowd count read. Each row is a fact about
 * an identified person: what they were watching, and when it went wrong for them.
 *
 * <p><b>The line, from the code and the data.</b> The front office's only writer is the livestream support wizard
 * (kbs3-react use-livestream-support.ts): it inserts a report, or a self-resolved one, naming {@code user.personId} —
 * the signed-in person, never a member of their account — and it undoes its own report by setting {@code undoneAt}.
 * It never deletes. On staging (2026-12-07) all 95 rows name a person, every one a person with an account and none a
 * linked member, so "the caller's own person" is the line the data already keeps. So:
 * <ul>
 *   <li><b>A member</b> (any caller without a verified back-office token) inserts a row only naming their own person,
 *       with only the fields the wizard sets; and afterwards sets only {@code undoneAt}, only on a row that is theirs.
 *       Nothing else: not the person, not any other field, no delete.</li>
 *   <li><b>The back office</b> (a verified back-office token, acting as a person) is not limited here.</li>
 *   <li><b>No person to act as</b> — anonymous, signed out, the support view — writes nothing, as the wizard already
 *       does not offer reporting to anonymous viewers.</li>
 * </ul>
 *
 * <p>The verified audience, never the client's claim: see {@link BackofficeOnlyWritePolicy}.
 *
 * <p><b>Ownership is read from the database for an update, never from the payload.</b> An insert's person is compared
 * with the caller's own; an update is judged on the stored row's person, looked up by the row's id. A target or person
 * the parser could not read is refused, since that is the statement that would reach someone else's row.
 *
 * <p><b>What this does not close.</b> A member can still report against any event, session or issue — their own
 * reports, about whatever they say they were watching. The person merge rewrites {@code person} too, but it is
 * server code and never passes through this guard.
 *
 * <p><b>Enforced from the start, unlike its siblings (decided 2026-12-07).</b> The others were observed for a week
 * because a front-office write they did not foresee would break for every member at once. Here the writer is one hook
 * with three statements, all copied into the check, and the data already keeps the line; a week of observing would
 * have left the takeover open in production for that week. What could break is narrow: a report or an undo from a
 * session that has lapsed, which the wizard already treats as a failed flush the viewer can retry.
 *
 * <p>Cost: an insert reads nothing; an update reads one row by primary key.
 *
 * @author Claude Code
 */
final class SupportReportWritePolicy implements ClientSubmitGuard.WritePolicy {

    /**
     * True from the first deploy (2026-12-07; see the class comment). Refusals log "REFUSED a support report write"
     * (CloudWatch filter kbs3-wg-support-report, on metric ClientWriteRefusedCritical).
     */
    static final boolean ENFORCING = true;

    static final String ENTITY = "SupportReport";

    /** Told to the caller. */
    static final String REFUSED = "A support report is written only by the person who made it";

    /** The fields the wizard sets on a new row (insertReport, insertSelfResolved in use-livestream-support.ts). */
    static final Set<String> MEMBER_INSERT_FIELDS = Set.of("person", "event", "scheduledItem", "issue", "selfResolved");
    /** And afterwards: undoing the report (markUndone). */
    static final Set<String> MEMBER_UPDATE_FIELDS = Set.of("undoneAt");

    /** The read ownership needs. An interface so the check can answer it without a database. */
    interface ReportLookup {
        /** The person of this stored report, or null when there is no such row. */
        Future<Object> reportPerson(Object reportId);
    }

    /** ChatWritePolicy's owner lookup, which production has run since 2026-11-18. */
    static final ReportLookup DATABASE_LOOKUP = reportId -> EntityStore.create(DataSourceModelService.getDefaultDataSourceModel())
        // The seam hands ids over as strings, which the driver refuses for an integer column; see primaryKeyOf.
        .<Entity>executeQuery("select person from SupportReport where id=$1", ProtectedEntityWritesJob.primaryKeyOf(reportId))
        .map(rows -> rows.isEmpty() ? null : Entities.getPrimaryKey(rows.get(0).getForeignEntityId("person")));

    @Override
    public Future<String> refusalReason(WriteRequest write) {
        if (write != null && !ENTITY.equals(write.entityName()))
            return Future.succeededFuture(null);
        // Read on the caller's thread: the guard asks every row rule synchronously, and the state is gone after the
        // first async hop.
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        Object userId = StateAccessor.getUserId(state);
        boolean backoffice = Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(state));
        return judge(write, GrantTableWritePolicy.callerPersonId(userId), backoffice, DATABASE_LOOKUP)
            .recover(failure -> Future.succeededFuture("could not check it: " + failure.getMessage()))
            .map(reason -> {
                if (reason == null)
                    return null;
                // The census line. The caller's identity and the verb, no row ids and no report contents.
                Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " a support report write: "
                            + (write == null ? "?" : write.verb() + " " + write.entityName()) + " by " + CallerLabel.of(userId)
                            + (backoffice ? " (back office)" : "") + " — " + reason);
                return ENFORCING ? REFUSED : null;
            });
    }

    /**
     * The decision: a future of why this write may not run, or of null when it may. Apart from the thread, the
     * switch and the database, so the check can judge any caller against any stored rows.
     */
    static Future<String> judge(WriteRequest write, Object callerPersonId, boolean backoffice, ReportLookup lookup) {
        if (write == null)
            return refuse("the write could not be read");
        if (!ENTITY.equals(write.entityName()))
            return ok();
        if (backoffice && callerPersonId != null)
            return ok();
        if (callerPersonId == null)
            return refuse("the caller has no person to report as");
        switch (write.verb()) {
            case INSERT: {
                if (!onlyFields(write, MEMBER_INSERT_FIELDS))
                    return refuse("reports with fields the front office does not set");
                Object person = write.writtenValues() == null ? null : write.writtenValues().get("person");
                if (!isId(person))
                    return refuse("names no person it can be judged on");
                return samePerson(person, callerPersonId) ? ok() : refuse("reports as somebody else");
            }
            case UPDATE: {
                if (!onlyFields(write, MEMBER_UPDATE_FIELDS))
                    return refuse("changes a field of a support report other than undoing it");
                if (!isId(write.targetId()))
                    return refuse("names no row it can be judged on");
                return lookup.reportPerson(write.targetId())
                    .map(owner -> owner != null && samePerson(owner, callerPersonId) ? null
                        : "changes somebody else's support report");
            }
            default:
                return refuse("deletes a support report");
        }
    }

    /** Ids arrive as numbers or as their text, depending on the path; compared by value. */
    private static boolean samePerson(Object a, Object b) {
        return String.valueOf(ProtectedEntityWritesJob.primaryKeyOf(a)).equals(String.valueOf(ProtectedEntityWritesJob.primaryKeyOf(b)));
    }

    private static boolean onlyFields(WriteRequest write, Set<String> allowed) {
        if (write.writtenFields() == null)
            return false;
        for (String written : write.writtenFields())
            if (!allowed.contains(written))
                return false;
        return true;
    }

    /** A plain stored id: not null, not unresolved, not a reference into the batch. */
    private static boolean isId(Object value) {
        return value != null && value != ProtectedEntityWriteRegistry.UNRESOLVED_VALUE
               && !(value instanceof GeneratedKeyReference);
    }

    private static Future<String> ok() {
        return Future.succeededFuture(null);
    }

    private static Future<String> refuse(String reason) {
        return Future.succeededFuture(reason);
    }
}
