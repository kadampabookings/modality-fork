package one.modality.hotel.server.resource;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.function.Supplier;

/**
 * Who may use the household endpoints of a centre: whoever may open the Household pages there, or only the rounds
 * (V0202, the housekeeping team's shared tablet). Registration and Reception show the rooms' cleaning status of today,
 * so they may also ask what that status is worked out from, and nothing else of Household's: not its notes.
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
        return whenMayReachAny(organizationId, work, HOUSEHOLD_ROUTE, ROUNDS_ROUTE);
    }

    /**
     * The same for what a room's cleaning status is worked out from, which the rooms page and Reception show too. Only
     * for a reply that says nothing about who the guests are.
     */
    static <T> Future<T> whenMaySeeCleaningStatus(int organizationId, Supplier<Future<T>> work) {
        return whenMayReachAny(organizationId, work, HOUSEHOLD_ROUTE, ROUNDS_ROUTE, SiteOccupancy.REGISTRATION_ROUTE,
            RoomAccess.RECEPTION_ROUTE);
    }

    /** Asks for the routes in turn, up to the first the caller holds at this centre. */
    private static <T> Future<T> whenMayReachAny(int organizationId, Supplier<Future<T>> work, String... routes) {
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        Future<Boolean> asked = Future.succeededFuture(false);
        for (String route : routes)
            asked = asked.compose(may -> may ? Future.succeededFuture(true) : RoomAccess.mayReach(state, route, organizationId));
        return asked.compose(may -> may ? work.get() : RouteAccessGuard.refused());
    }
}
