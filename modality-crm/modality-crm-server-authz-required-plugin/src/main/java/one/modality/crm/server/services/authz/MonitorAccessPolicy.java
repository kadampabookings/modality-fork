package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.querypush.MonitorAccess;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import one.modality.crm.server.authn.gateway.shared.PlatformSuperAdminAccess;

import java.util.function.Supplier;

/**
 * Who may reach the /monitor addresses: a platform super administrator with a second factor — and, for the
 * two addresses that only read the HTTP route table, a platform super administrator on any back-office
 * session ({@link #whenReadOnly}).
 *
 * <h3>Why that audience</h3>
 *
 * <p>Because of what is behind those addresses. A captured query plan prints its bound parameters in
 * clear — an e-mail address, a person id — together with the read-scope arrays that say which
 * organisations a caller may see; the in-flight list carries statement text; and {@code cancelSqlQuery}
 * reaches submits as well as reads, so it can stop a write in progress. Until 2026-12-01 the gate asked
 * only whether a caller had SOME logged-in user id, which every session a server mints satisfies, a guest
 * holding a booking link included.
 *
 * <p><b>Platform, not organisation.</b> A plan shows row counts and scope values from every organisation,
 * so an administrator scoped to one must not read it.
 *
 * <h3>Why in Modality rather than in one application</h3>
 *
 * <p>The hole was in {@code webfx-stack}, which every Modality deployment has; the answer is a question
 * about Modality's own data, which every Modality deployment can answer. It shipped first in a KBS3
 * plugin, which closed it for one server and left every other one open. {@link MonitorAccess} fails
 * closed, so a deployment that never registers a guard refuses these addresses rather than serving
 * them — a visible failure instead of a silent exposure.
 *
 * @author Claude Code
 */
final class MonitorAccessPolicy implements MonitorAccess.Guard {

    /** What this policy's log lines are grepped under. */
    private static final String LOG_PREFIX = "[Monitor] ";

    private MonitorAccessPolicy() {
    }

    /** Installs the guard. Called once at boot, before any client can reach a bus address. */
    static void install() {
        MonitorAccess.setGuard(new MonitorAccessPolicy());
        Console.log(LOG_PREFIX + "reserved to a platform super administrator with a second factor");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The read-only check comes FIRST and synchronously, because this is the last moment it can be
     * asked: everything after {@link PlatformSuperAdminAccess} runs past an asynchronous lookup, and the
     * caller's thread-local state does not survive it. A support member borrowing another user's view —
     * or any other restricted principal — must not cancel a running query, arm an {@code EXPLAIN ANALYZE}
     * or reset the counters, because those are state changes that never pass the SQL submit layer where
     * read-only is otherwise enforced.
     *
     * <p>The refusal is always {@link MonitorAccess#REFUSAL}, so a caller cannot tell a read-only session
     * from a missing second factor from not being an administrator at all. The log says which.
     */
    @Override
    public <T> Future<T> when(String operation, Supplier<Future<T>> work) {
        if (RestrictedPrincipalRegistry.isCurrentUserRestricted()) {
            Console.log(LOG_PREFIX + operation + " refused: read-only session");
            return Future.failedFuture(MonitorAccess.REFUSAL);
        }
        return PlatformSuperAdminAccess.whenPlatformSuperAdminWithFactor(LOG_PREFIX, operation,
                                                                         caller -> work.get());
    }

    /**
     * {@inheritDoc}
     *
     * <p>A platform super administrator on a back-office session, and NEITHER of the two other things
     * {@link #when} asks. Both are left out for a reason, and the second is not a matter of taste.
     *
     * <p><b>No read-only refusal</b>, because the reason for it above does not reach here: these addresses
     * change nothing, so there is no state change slipping past the submit layer. And their purpose is the
     * command-line tool, whose device-login session is a restricted principal by construction — refusing
     * restricted callers would refuse the one caller this door exists for.
     *
     * <p><b>No second factor, and it must stay that way.</b> A device-login session never carries one: its
     * methods are the device approval alone, never the approver's. Asked for a factor it would not be
     * refused outright — it would fall to the BOOTSTRAP standing, which admits a session with no factor for
     * as long as NO super administrator holds an approved one. That is true on staging and false on
     * production. So a door that kept the factor check would pass every staging run and refuse every call
     * in production, and nothing on staging would say so. {@code whenPlatformSuperAdmin} does not consult the
     * standing at all, and {@code MonitorDoorCheck} holds this method to that.
     *
     * <p>A support view is still refused ({@link PlatformSuperAdminAccess} asks it first), and every other
     * refusal is still {@link RouteAccessGuard}'s one sentence.
     */
    @Override
    public <T> Future<T> whenReadOnly(String operation, Supplier<Future<T>> work) {
        return PlatformSuperAdminAccess.whenPlatformSuperAdmin(LOG_PREFIX, operation, caller -> work.get());
    }
}
