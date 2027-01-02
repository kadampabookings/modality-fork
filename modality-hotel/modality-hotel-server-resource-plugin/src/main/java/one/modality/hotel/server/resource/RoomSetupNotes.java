package one.modality.hotel.server.resource;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

/**
 * The rule behind {@link LoadRoomSetupNotesEndpoint}: whose notes on a room's set-up a member of staff reads.
 *
 * <p>The note is free text a centre writes for its own staff, and it can name who lives in the room or say why the room is
 * out of use. Decided by Bruno on 2027-01-01 (docs/design/room-notes-server-rule.md in the aggregate):
 * <ul>
 *   <li><b>all the site's notes</b>, for who reaches a rooms screen ({@link #ROUTES}) in the organisation that owns the site,
 *       or for one of that organisation's own events;</li>
 *   <li><b>the notes of the set-ups made for an event</b>, for who reaches one for an event of another organisation: a
 *       festival's team at the centre hosting it.</li>
 * </ul>
 *
 * <p>The housekeeping rounds alone are not enough: their tablet is shared by the whole team.
 *
 * <p><b>The event a SITE names is never a reason.</b> A centre's own site can name a festival it hosts (staging's site 2548,
 * centre 108's, names event 1898), and its notes are still the centre's. The rooms a festival has as its own, KBS2's copies,
 * are on a site of its own organisation, so the first rule covers them.
 *
 * <p>Site and event come from the client: they are the target of the check, and their organisations are read here (V0206 and
 * V0207 keep both from changing). Every refusal says the same, so nobody learns which sites exist. No note is logged.
 *
 * <p><b>What it does not stop:</b> a set-up's room and event are columns any staff may still write, whichever the centre, so
 * a set-up moved to one's own room is then read as one's own. An event's type is writable too, so a grant for one type of
 * event can be stretched to another event of the same organisation, here as in every guard. Both take a rule on writes.
 *
 * @author Claude Code
 */
final class RoomSetupNotes {

    private RoomSetupNotes() {
    }

    /** The screens that show a room's set-up; any one is enough. */
    private static final String[] ROUTES = {
        SiteOccupancy.REGISTRATION_ROUTE, HouseholdAccess.HOUSEHOLD_ROUTE, RoomAccess.ROOMS_SETUP_ROUTE, RoomAccess.RECEPTION_ROUTE
    };

    /** The owners of the site and of the event, the latter null without one. {@code $1} = site, {@code $2} = event, 0 for none. */
    static final String OWNERS_SQL =
        "select s.organization_id, e.organization_id from site s left join event e on e.id = $2::int where s.id = $1::int";

    /** {@code $1} = site, {@code $2} = the event whose set-ups are read, 0 for all the site's. The note is given as it was written: a save may copy it. */
    static final String NOTES_SQL =
        "select rc.id, rc.comment from resource_configuration rc join resource r on r.id = rc.resource_id" +
        " where r.site_id = $1::int and ($2::int = 0 or rc.event_id = $2::int) and btrim(rc.comment) <> '' order by rc.id";

    private static final int NO_EVENT = 0;

    /** How much of the site's notes a caller may read. */
    enum Reach { NOTHING, EVENT_SETUPS, WHOLE_SITE }

    /** The notes the caller may read. Must be called on the caller's thread. */
    static Future<Object> load(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length != 1 && arguments.length != 2)
            return RouteAccessGuard.refused();
        Integer siteId = RoomAccess.positiveIntOf(arguments[0]);
        Integer eventId = arguments.length == 2 ? RoomAccess.positiveIntOf(arguments[1]) : Integer.valueOf(NO_EVENT);
        if (siteId == null || eventId == null)
            return RouteAccessGuard.refused();
        // Read now: the caller's state is gone once the first async step returns. A caller the guard would refuse
        // whatever the target is refused before the database is asked anything.
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        if (RouteAccessGuard.backOfficeCallerPersonId(state) == null)
            return RouteAccessGuard.refused();
        return query(OWNERS_SQL, siteId, eventId)
            .compose(owners -> owners.getRowCount() == 0 ? Future.succeededFuture(Reach.NOTHING)
                : reachOf(state, RoomAccess.positiveIntOf(owners.getValue(0, 0)), eventId, RoomAccess.positiveIntOf(owners.getValue(0, 1))))
            .compose(reach -> reach == Reach.NOTHING ? RouteAccessGuard.refused()
                : query(NOTES_SQL, siteId, reach == Reach.WHOLE_SITE ? NO_EVENT : eventId)
                    .map(notes -> toReply(notes, reach == Reach.WHOLE_SITE)));
    }

    /** The owner's whole organisation first: it is the usual caller, and needs no event. */
    private static Future<Reach> reachOf(Object state, Integer siteOwnerId, int eventId, Integer eventOwnerId) {
        return mayReachAny(state, siteOwnerId, null, 0).compose(mayReadSite -> {
            if (mayReadSite)
                return Future.succeededFuture(Reach.WHOLE_SITE);
            if (eventOwnerId == null)   // no event was named, or there is no such event
                return Future.succeededFuture(Reach.NOTHING);
            Reach forTheEvent = eventOwnerId.equals(siteOwnerId) ? Reach.WHOLE_SITE : Reach.EVENT_SETUPS;
            return mayReachAny(state, eventOwnerId, eventId, 0).map(may -> may ? forTheEvent : Reach.NOTHING);
        });
    }

    /** Whether the caller reaches one of {@link #ROUTES}, from the given one on. */
    private static Future<Boolean> mayReachAny(Object state, Integer organizationId, Integer eventId, int from) {
        if (from == ROUTES.length)
            return Future.succeededFuture(false);
        return RoomAccess.mayReach(state, ROUTES[from], organizationId, eventId)
            .compose(may -> may ? Future.succeededFuture(true) : mayReachAny(state, organizationId, eventId, from + 1));
    }

    /** Runs a read as the server: the column is to be refused to every client statement. A failure is not repeated to the caller. */
    private static Future<QueryResult> query(String statement, Object... parameters) {
        return RoomAccess.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
            .setStatement(statement)
            .setParameters(parameters)
            .build())).recover(failure -> Future.failedFuture("The notes could not be read"));
    }

    /** The rows as {@code {isComplete, notes: [{configurationId, note}]}}. */
    private static Object toReply(QueryResult result, boolean isComplete) {
        AstArray notes = AST.createArray();
        for (int row = 0; row < result.getRowCount(); row++) {
            AstObject note = AST.createObject();
            note.setScalar("configurationId", result.getValue(row, 0));
            note.setScalar("note", result.getValue(row, 1));
            notes.push(note);
        }
        AstObject reply = AST.createObject();
        reply.setScalar("isComplete", isComplete);
        reply.setArray("notes", notes);
        return reply;
    }
}
