package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.submit.ClientSubmitGuard;
import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.Set;

/**
 * Error reports are added, never changed: a client inserts an {@code Error} row naming itself or nobody, and only the
 * back office changes or deletes one.
 *
 * <p><b>The hole (2026-12-07, the last table on the front office's list without a row rule).</b> Error is on the front
 * office's list ({@link FrontOfficeTablesWritePolicy}) because every caller reports errors, signed out included, and
 * no rule said what they may write. So any client could rewrite or delete anybody's error row by id (sequential) —
 * the diagnostics the back office reads to find what broke for whom — or file an error under somebody else's person.
 * Each row names a person, their browser and the page they were on.
 *
 * <p><b>The line, from the code.</b> Two writers, the same statement: kbs3-react's use-error-reporter.ts
 * ({@code insert Error set message=$1, userPerson=$2, userAgent=$3, route=$4}) and the legacy Java ErrorReporter
 * (modality-base-client-error), both naming the current user's person or null. Neither updates or deletes. The
 * production write census saw only that insert, from anonymous, guest and signed-in callers. Staging cannot be
 * measured: its refresh empties the table. So:
 * <ul>
 *   <li><b>Any client</b>, signed in or not, inserts a row with only those four fields, whose {@code userPerson} is
 *       null or the principal's own person. Nothing else: no update, no delete.</li>
 *   <li><b>The back office</b> (a verified back-office token, acting as a person) is not limited here.</li>
 * </ul>
 *
 * <p><b>The principal's person, not {@link GrantTableWritePolicy#callerPersonId}.</b> That one gives the support view
 * no person, which makes it read-only everywhere else. Here the client names the person of the member being viewed,
 * as the server's principal does, so a support view keeps reporting the errors it meets: an error report changes
 * nothing, and is attributed to the session that met the error.
 *
 * <p><b>A cost accepted:</b> a tab whose session lapsed without it noticing still names its person, while the server
 * knows nobody; that report is refused. Errors cluster in broken states, so this may be seen — the census reads
 * those lines as "the caller has no person".
 *
 * <p><b>What this does not close.</b> Anyone can still insert error rows with any message, under their own person or
 * none: the table is a write-only diagnostic sink by design, with the client's own rate limit only.
 *
 * <p><b>Enforced from the start</b>, as {@link SupportReportWritePolicy}: one statement, copied into the check. Cost:
 * no database read.
 *
 * @author Claude Code
 */
final class ErrorWritePolicy implements ClientSubmitGuard.WritePolicy {

    /**
     * True from the first deploy (2026-12-07). Refusals log "REFUSED an error report write" (CloudWatch filter
     * kbs3-wg-error-report, on metric ClientWriteRefusedCritical, excluding "the caller has no person").
     */
    static final boolean ENFORCING = true;

    static final String ENTITY = "Error";

    /** Told to the caller. */
    static final String REFUSED = "An error report is only added, by the person it names";

    /** The fields both reporters set (use-error-reporter.ts, ErrorReporter.java). */
    static final Set<String> INSERT_FIELDS = Set.of("message", "userPerson", "userAgent", "route");

    @Override
    public Future<String> refusalReason(WriteRequest write) {
        if (write != null && !ENTITY.equals(write.entityName()))
            return Future.succeededFuture(null);
        // Read on the caller's thread: the guard asks every row rule synchronously, and the state is gone after the
        // first async hop.
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        Object userId = StateAccessor.getUserId(state);
        boolean backoffice = Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(state));
        String reason = judge(write, ModalityUserPrincipal.getUserPersonId(userId), backoffice);
        if (reason == null)
            return Future.succeededFuture(null);
        // The census line. The caller's identity and the verb, never the message, the browser or the route.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " an error report write: "
                    + (write == null ? "?" : write.verb() + " " + write.entityName()) + " by " + CallerLabel.of(userId)
                    + (backoffice ? " (back office)" : "") + " — " + reason);
        return Future.succeededFuture(ENFORCING ? REFUSED : null);
    }

    /**
     * The decision: why this write may not run, or null when it may. Apart from the thread and the switch, so the
     * check can judge any caller. {@code principalPersonId} is the principal's own person, the support view's included.
     */
    static String judge(WriteRequest write, Object principalPersonId, boolean backoffice) {
        if (write == null)
            return "the write could not be read";
        if (!ENTITY.equals(write.entityName()))
            return null;
        if (backoffice && principalPersonId != null)
            return null;
        switch (write.verb()) {
            case INSERT: {
                if (!onlyFields(write))
                    return "reports with fields the front office does not set";
                Object person = write.writtenValues() == null ? null : write.writtenValues().get("userPerson");
                if (person == null)
                    return null; // nobody named: what a signed-out reporter sends
                if (person == ProtectedEntityWriteRegistry.UNRESOLVED_VALUE || person instanceof GeneratedKeyReference)
                    return "names a person it cannot be judged on";
                if (principalPersonId == null)
                    return "the caller has no person to report as";
                return samePerson(person, principalPersonId) ? null : "reports as somebody else";
            }
            case UPDATE:
                return "changes an error report";
            default:
                return "deletes an error report";
        }
    }

    /** Ids arrive as numbers or as their text, depending on the path; compared by value. */
    private static boolean samePerson(Object a, Object b) {
        return String.valueOf(ProtectedEntityWritesJob.primaryKeyOf(a)).equals(String.valueOf(ProtectedEntityWritesJob.primaryKeyOf(b)));
    }

    private static boolean onlyFields(WriteRequest write) {
        if (write.writtenFields() == null)
            return false;
        for (String written : write.writtenFields())
            if (!INSERT_FIELDS.contains(written))
                return false;
        return true;
    }
}
