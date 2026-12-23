package one.modality.hotel.server.resource;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.function.Supplier;

/**
 * Who may use the household endpoints of a centre: whoever may open the Household pages there, or only the rounds
 * (V0202, the housekeeping team's shared tablet).
 *
 * @author Claude Code
 */
final class HouseholdAccess {

    private HouseholdAccess() {
    }

    /** All the Household pages. */
    static final String HOUSEHOLD_ROUTE = "/household";
    /** The rounds alone. */
    static final String ROUNDS_ROUTE = "/household/rounds";

    /**
     * Runs {@code work} when the caller holds either route AT THIS CENTRE, and refuses otherwise. Must be called on the
     * caller's thread, as {@link RouteAccessGuard} asks. The questions are asked before the work, so a failing
     * statement is reported as one rather than taken for a refusal.
     */
    static <T> Future<T> whenMayUse(int organizationId, Supplier<Future<T>> work) {
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        return RoomAccess.mayReach(state, HOUSEHOLD_ROUTE, organizationId)
            .compose(may -> may ? Future.succeededFuture(true) : RoomAccess.mayReach(state, ROUNDS_ROUTE, organizationId))
            .compose(may -> may ? work.get() : RouteAccessGuard.refused());
    }
}
