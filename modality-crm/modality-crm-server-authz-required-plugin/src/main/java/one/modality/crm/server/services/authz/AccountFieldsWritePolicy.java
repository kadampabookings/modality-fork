package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.submit.ClientSubmitGuard;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.util.Set;

/**
 * A client writes only two fields of a sign-in account: {@code backoffice} and {@code lang}. Every other field is
 * refused, including any added to the domain model later.
 *
 * <p><b>Why an allow-list (decided with Bruno, 2026-12-12).</b> {@link ClientWriteSecrets} closes frontend_account
 * column by column: 14 of the 17 fields the model names. That was complete the day it was written, but a deny list
 * admits by default: a field a future model regeneration adds (frontend_account already holds device_login,
 * creation_date and last_connection_date, which DQL cannot name today) would be writable by any back-office client
 * until somebody remembered to close it. For the record that decides who signs in, closed by default is the right
 * way round. The column denies stay: they are what stands if this rule is ever loosened.
 *
 * <p><b>The two fields, from the code (2026-12-11).</b> {@code backoffice} is the customers page's toggle (kbs3-react
 * use-backoffice-toggle.ts and the legacy CustomersView), and also needs ManageBackofficeAccess
 * ({@link ProtectedEntityWritesJob}'s field rule). {@code lang} is written only by the legacy JavaFX front office.
 * Accounts are created by the server, and deleting one is {@link RecordKeepingWritePolicy}'s refusal. So:
 * <ul>
 *   <li>an update, or an insert, naming any field but those two is refused, whoever sends it;</li>
 *   <li>a delete is not judged here.</li>
 * </ul>
 * Who may write the table at all stays {@link FrontOfficeTablesWritePolicy}'s question (the back office only).
 *
 * <p><b>Enforced from the start:</b> nothing writes any other field today, so a refusal is an attempt, or a writer
 * this check missed. Cost: no database read.
 *
 * @author Claude Code
 */
final class AccountFieldsWritePolicy implements ClientSubmitGuard.WritePolicy {

    /**
     * True from the first deploy (2026-12-12). Refusals log "REFUSED an account field write" (CloudWatch filter
     * kbs3-wg-account-fields, on metric ClientWriteRefusedCritical).
     */
    static final boolean ENFORCING = true;

    static final String ENTITY = "FrontendAccount";

    /** Told to the caller. */
    static final String REFUSED = "Only an account's back-office access and language can be changed from a client";

    /** The only fields a client writes on an account. Adding one is a decision: say which screen writes it. */
    static final Set<String> WRITABLE_FIELDS = Set.of("backoffice", "lang");

    @Override
    public Future<String> refusalReason(WriteRequest write) {
        String reason = judge(write);
        if (reason == null)
            return Future.succeededFuture(null);
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        Object userId = StateAccessor.getUserId(state);
        boolean backoffice = Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(state));
        // The census line: the caller, the verb and the field names, never the values.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " an account field write: "
                    + write.verb() + " " + write.entityName() + " by " + CallerLabel.of(userId)
                    + (backoffice ? " (back office)" : "") + " — " + reason);
        return Future.succeededFuture(ENFORCING ? REFUSED : null);
    }

    /** Why this write may not run, or null when this rule has nothing against it. Apart from the thread, for the check. */
    static String judge(WriteRequest write) {
        if (write == null || !ENTITY.equals(write.entityName()) || write.verb() == WriteVerb.DELETE)
            return null; // an unreadable write is refused by the rules that read every write; a delete by RecordKeepingWritePolicy
        if (write.writtenFields() == null)
            return "writes fields that could not be read";
        for (String field : write.writtenFields())
            if (!WRITABLE_FIELDS.contains(field))
                return "writes " + field + ", which no client writes";
        return null;
    }
}
