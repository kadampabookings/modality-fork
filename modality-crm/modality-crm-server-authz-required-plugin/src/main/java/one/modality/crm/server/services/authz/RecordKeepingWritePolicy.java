package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.submit.ClientSubmitGuard;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.util.Map;
import java.util.Set;

/**
 * Two records no client rewrites, the back office included: a booking's history is added to, never changed or
 * removed, and a sign-in account is never deleted.
 *
 * <p><b>The hole (found 2026-12-10 by the CLI's write sweep, as an ordinary back-office caller on staging).</b> Both
 * tables are back office only ({@link FrontOfficeTablesWritePolicy}), but within the back office nothing limited the
 * verb: {@code UPDATE History} and {@code DELETE History} ran, and so did {@code DELETE FrontendAccount}. A booking's
 * history is what staff and support read to learn who changed what, and when — any member of staff could rewrite or
 * erase it, their own actions included. Deleting an account row removes somebody's sign-in, which the column denies on
 * the account (ClientWriteSecrets) were never meant to allow by the back door.
 *
 * <p><b>The line, from the code (2026-12-10).</b> No client updates or deletes a history row, and none deletes an
 * account: kbs3-react writes history only through the document service, which records it server-side; the legacy
 * Java back office INSERTS history rows (registration tabs, payments, communications) and nothing else;
 * HistoryRecorder's update is server-side. Server code never passes through this guard, so the person merge,
 * anonymisation and erasure keep doing what they do. So:
 * <ul>
 *   <li>{@code History}: insert stays open (to whom the other rules allow it); update and delete are refused.</li>
 *   <li>{@code FrontendAccount}: delete is refused; inserts and updates are the other rules' business.</li>
 * </ul>
 *
 * <p><b>Enforced from the start</b>, as {@link ErrorWritePolicy}: no client code sends these statements, so a refusal
 * is an attempt, or a writer this check missed. Cost: no database read.
 *
 * @author Claude Code
 */
final class RecordKeepingWritePolicy implements ClientSubmitGuard.WritePolicy {

    /**
     * True from the first deploy (2026-12-10). Refusals log "REFUSED a record-keeping write" (CloudWatch filter
     * kbs3-wg-record-keeping, on metric ClientWriteRefusedCritical).
     */
    static final boolean ENFORCING = true;

    /** Told to the caller. */
    static final String REFUSED = "A booking's history is only added to, and accounts are not deleted from a client";

    /** The verbs refused, per entity. */
    static final Map<String, Set<WriteVerb>> REFUSED_VERBS = Map.of(
        "History", Set.of(WriteVerb.UPDATE, WriteVerb.DELETE),
        "FrontendAccount", Set.of(WriteVerb.DELETE));

    @Override
    public Future<String> refusalReason(WriteRequest write) {
        String reason = judge(write);
        if (reason == null)
            return Future.succeededFuture(null);
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        Object userId = StateAccessor.getUserId(state);
        boolean backoffice = Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(state));
        // The census line: the caller and the verb, never the row or its contents.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " a record-keeping write: "
                    + (write == null ? "?" : write.verb() + " " + write.entityName()) + " by " + CallerLabel.of(userId)
                    + (backoffice ? " (back office)" : "") + " — " + reason);
        return Future.succeededFuture(ENFORCING ? REFUSED : null);
    }

    /** Why this write may not run, or null when this rule has nothing against it. Apart from the thread, for the check. */
    static String judge(WriteRequest write) {
        if (write == null)
            return null; // not this rule's to judge: SupportReportWritePolicy and ErrorWritePolicy already refuse it
        Set<WriteVerb> refused = REFUSED_VERBS.get(write.entityName());
        if (refused == null || !refused.contains(write.verb()))
            return null;
        return "History".equals(write.entityName())
            ? (write.verb() == WriteVerb.UPDATE ? "changes a history entry" : "deletes a history entry")
            : "deletes an account";
    }
}
