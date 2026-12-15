package one.modality.event.server.rest.bunnyimage;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.List;

/**
 * Whether THIS caller may write or remove the image of THIS row. Asked on the bus, before a ticket is issued or
 * anything is removed; the HTTP upload route asks nothing and trusts only a ticket.
 *
 * <p>The rule per purpose is the rule of the screen that edits the row, asked of the row's own organisation:
 * <ul>
 *   <li>an event's cover — {@code /recurring-events} or {@code /program}, for the event's organisation and event;
 *       its audio/video copy the same, or {@code /medias};</li>
 *   <li>an event's player poster — {@code /medias};</li>
 *   <li>a series' cover — {@code /recurring-events}, for the series' organisation;</li>
 *   <li>a building's image — {@code /rooms-setup}, for the organisation of the building's site;</li>
 *   <li>a pass picture — {@code /registration}, for the organisation named, and for the event named when one is
 *       (a grant may be held for one event only), which must be that organisation's;</li>
 *   <li>a picture sent in a support conversation — the conversation's own member, or a member of staff who may
 *       reach {@code /support-chats}. Which centre's conversations staff may work is not decided here, as
 *       {@code ChatWritePolicy} does not decide it either: the inbox has no centre fence yet;</li>
 *   <li>a profile picture, removal only — the account the person belongs to.</li>
 * </ul>
 * A support view and a device login are read-only sessions and are refused throughout, as is a caller with
 * no established session.
 */
final class ImageAuthority {

    private ImageAuthority() {
    }

    /** Who is asking, read ONCE on the caller's thread: {@code ThreadLocalStateHolder} is restored after it. */
    record Caller(Object state, Object backOfficePersonId, Object memberPersonId, Object memberAccountId) {

        static Caller current() {
            Object state = ThreadLocalStateHolder.getThreadLocalState();
            Object userId = StateAccessor.getUserId(state);
            if (!writesAsItself(userId) || StateAccessor.getSessionFamilyId(state) == null)
                return new Caller(state, null, null, null);
            ModalityUserPrincipal principal = (ModalityUserPrincipal) userId;
            return new Caller(state, RouteAccessGuard.backOfficeCallerPersonId(state),
                principal.getUserPersonId(), principal.getUserAccountId());
        }

        /**
         * Whether this session may change anything at all here. A support view and a device login are both
         * read-only sessions, and what keeps them so is the database submit gate — which nothing in this
         * package passes through: the write is to the storage zone, and the only SQL is the server's own
         * reads. So the fence is restated here, for the back-office arm too (RouteAccessGuard's caller check
         * refuses a support view but not a device login).
         */
        static boolean writesAsItself(Object userId) {
            return userId instanceof ModalityUserPrincipal principal && !principal.isSupportView()
                && !principal.isDeviceLogin();
        }

        /** Nobody this class could ever allow: refused before anything is read from the database for them. */
        boolean isNobody() {
            return backOfficePersonId == null && (memberPersonId == null || memberAccountId == null);
        }
    }

    /** Who owns a row. Each answers null when there is no such row, or it has no owner. */
    interface Rows {
        Future<Object> eventOrganization(long eventId);
        Future<Object> seriesOrganization(long seriesId);
        Future<Object> buildingOrganization(long buildingId);
        Future<Object> conversationMember(long conversationId);
        Future<Object> personAccount(long personId);
    }

    /** {@code RouteAccessGuard}, behind a seam so the rules above can be checked without a database. */
    interface Doors {
        Future<Boolean> mayReach(Caller caller, String route, Object organizationId, Object eventId);
        Future<Boolean> mayReachAnywhere(Caller caller, String route);
    }

    static final Doors ROUTE_ACCESS_GUARD = new Doors() {
        @Override
        public Future<Boolean> mayReach(Caller caller, String route, Object organizationId, Object eventId) {
            return ThreadLocalStateHolder.runWithState(caller.state(), () ->
                    RouteAccessGuard.whenCallerMayReach(route, organizationId, eventId, () -> Future.succeededFuture(true)))
                .recover(refusedOrFailed -> Future.succeededFuture(false));
        }

        @Override
        public Future<Boolean> mayReachAnywhere(Caller caller, String route) {
            return ThreadLocalStateHolder.runWithState(caller.state(), () ->
                    RouteAccessGuard.whenCallerMayReachAnywhere(route, () -> Future.succeededFuture(true)))
                .recover(refusedOrFailed -> Future.succeededFuture(false));
        }
    };

    private static final Future<Boolean> NO = Future.succeededFuture(false);

    /**
     * @param targetId the event, series, building, organisation (pass), conversation or person the image belongs to
     * @param eventId  for a pass picture, the event the caller is working on, or null
     * @param upload   true to write the image, false to remove it
     */
    static Future<Boolean> allows(ImagePurpose purpose, long targetId, Long eventId, boolean upload, Caller caller,
                                  Rows rows, Doors doors) {
        if (purpose == null || caller == null || caller.isNobody() || targetId <= 0
            || (upload ? !purpose.uploadable : !purpose.removable()))
            return NO;
        return switch (purpose) {
            case EVENT_IMAGE -> rows.eventOrganization(targetId).compose(organization ->
                anyRoute(caller, doors, organization, targetId, List.of("/recurring-events", "/program")));
            case EVENT_AV_COVER -> rows.eventOrganization(targetId).compose(organization ->
                anyRoute(caller, doors, organization, targetId, List.of("/recurring-events", "/program", "/medias")));
            case EVENT_POSTER -> rows.eventOrganization(targetId).compose(organization ->
                anyRoute(caller, doors, organization, targetId, List.of("/medias")));
            case SERIES_IMAGE -> rows.seriesOrganization(targetId).compose(organization ->
                anyRoute(caller, doors, organization, null, List.of("/recurring-events")));
            case BUILDING_IMAGE -> rows.buildingOrganization(targetId).compose(organization ->
                anyRoute(caller, doors, organization, null, List.of("/rooms-setup")));
            case PASS_IMAGE -> eventId == null
                ? anyRoute(caller, doors, targetId, null, List.of("/registration"))
                : rows.eventOrganization(eventId).compose(organization -> sameId(organization, targetId)
                    ? anyRoute(caller, doors, targetId, eventId, List.of("/registration")) : NO);
            case CHAT_IMAGE -> caller.backOfficePersonId() != null
                ? doors.mayReachAnywhere(caller, "/support-chats")
                : rows.conversationMember(targetId).map(member -> sameId(member, caller.memberPersonId()));
            case PERSON_PICTURE -> caller.memberAccountId() == null ? NO
                : rows.personAccount(targetId).map(account -> sameId(account, caller.memberAccountId()));
        };
    }

    /** Whether the caller may reach ONE of these screens for this organisation (and event). */
    private static Future<Boolean> anyRoute(Caller caller, Doors doors, Object organizationId, Object eventId, List<String> routes) {
        if (organizationId == null || caller.backOfficePersonId() == null || routes.isEmpty())
            return NO;
        return doors.mayReach(caller, routes.get(0), organizationId, eventId).compose(may -> Boolean.TRUE.equals(may)
            ? Future.succeededFuture(true)
            : anyRoute(caller, doors, organizationId, eventId, routes.subList(1, routes.size())));
    }

    /** Ids arrive as Integer, Long or their digits depending on where they were read; null equals nothing. */
    static boolean sameId(Object a, Object b) {
        Long left = Numbers.toLong(a), right = Numbers.toLong(b);
        return left != null && left.equals(right);
    }
}
