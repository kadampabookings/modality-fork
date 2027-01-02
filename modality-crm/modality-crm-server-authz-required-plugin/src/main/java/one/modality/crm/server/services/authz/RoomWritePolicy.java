package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.ClientSubmitGuard;
import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;
import one.modality.crm.server.authn.gateway.shared.RouteGrantMembership;
import one.modality.crm.server.authn.gateway.shared.SuperAdminMembership;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A room ({@code Resource}) and its set-ups ({@code ResourceConfiguration}) are written by staff who hold, where the
 * room is, one of the screens that write them.
 *
 * <p><b>Where a room is.</b> The organization of its site. A site that names an event of that same organization (KBS2's
 * copies) is also reached by a right held for that event only; a site naming another organization's event is not, as in
 * RoomSetupNotes.
 *
 * <p><b>A set-up made for an event</b> may also be written by staff of that event, when the event has to do with the
 * site: it belongs to the site's organization, or the site is its venue. A festival uses its host's rooms this way
 * (2027-01-02, staging: of the 341 such set-ups, 55 are on another organization's site, each time the event's venue).
 *
 * <p><b>Judged on the stored row AND on what is written.</b> The stored row says where it is now; a written
 * {@code resource}, {@code event} or {@code site} says where it goes, and both must be allowed. What the client says
 * about a stored row is never believed.
 *
 * <p><b>The screens, from the code</b> (kbs3-react, every insert, update and delete of the two entities, 2027-01-02):
 * set-ups from rooms set-up, registration and meal sittings; a room's cleaning fields from household, its rounds and
 * reception; the rest of a room from rooms set-up; a new room from rooms set-up, or meal sittings for a new sitting.
 *
 * <p><b>Observing</b>: with {@link #ENFORCING} false it only logs "WOULD REFUSE a room write", and nothing fails
 * because of it, a failed look-up included. Callers without a verified back-office token are left to
 * {@link FrontOfficeTablesWritePolicy}, which refuses them.
 *
 * @author Claude Code
 */
final class RoomWritePolicy implements ClientSubmitGuard.WritePolicy {

    /** False since 2027-01-02: observing, until a census shows that no screen's own writes would be refused. */
    static final boolean ENFORCING = false;

    static final String ROOM = "Resource", SETUP = "ResourceConfiguration";

    /** Told to the caller. */
    static final String REFUSED = "You don't have the right to change this room";

    /**
     * An update whose row cannot be read, in a save that also creates such a row. Three saves send this on purpose: they
     * insert a set-up, then give it its type (use-room-mutations, use-resource-config-override). The guard hands over a
     * null target for it, the same as for an update bounded by something else than an id, so the two cannot be told apart
     * here. Logged under its own words, so that a census does not count it as a refusal. <b>To be settled before
     * {@link #ENFORCING} is set</b>, or those saves are refused: WriteRequest must say that the target is a row of the
     * same save, and which.
     */
    static final String NOT_JUDGED = "its row cannot be read, and may be one the same save creates";

    /** The fields household, its rounds and reception write (cleaning-fields.ts). */
    static final Set<String> CLEANING_FIELDS =
        Set.of("cleaningState", "lastCleaningDate", "lastInspectionDate", "setupBeds", "setupDate");

    static final List<String>
        SETUP_ROUTES = List.of("/rooms-setup", "/registration", "/meal-sittings"),
        CLEANING_ROUTES = List.of("/household/rounds", "/household", "/reception"),
        NEW_ROOM_ROUTES = List.of("/rooms-setup", "/meal-sittings"),
        ROOM_ROUTES = List.of("/rooms-setup");

    /** A site, its organization, and the event it names when that event is the same organization's (null otherwise). */
    record Place(Object siteId, Object organizationId, Object eventId) {}

    /** The room and the event (may be null) of a stored set-up. */
    record Setup(Object roomId, Object eventId) {}

    record EventPlace(Object organizationId, Object venueId) {}

    /** The reads the decision needs, each a future of null when there is no such row. An interface for the check. */
    interface Lookup {
        Future<Place> roomPlace(Object roomId);

        Future<Place> sitePlace(Object siteId);

        Future<Setup> setup(Object setupId);

        Future<EventPlace> event(Object eventId);
    }

    /** Whether the caller holds one of these screens in this organization, or for this event of it (may be null). */
    interface Rights {
        Future<Boolean> holdsAny(List<String> routes, Object organizationId, Object eventId);
    }

    private static final String PLACE_COLUMNS =
        "select s.id, coalesce(s.organization_id, se.organization_id)," +
        " case when se.organization_id = coalesce(s.organization_id, se.organization_id) then se.id end";

    static final String
        ROOM_SQL = PLACE_COLUMNS + " from resource r join site s on s.id = r.site_id left join event se on se.id = s.event_id where r.id = $1::int",
        SITE_SQL = PLACE_COLUMNS + " from site s left join event se on se.id = s.event_id where s.id = $1::int",
        SETUP_SQL = "select resource_id, event_id from resource_configuration where id = $1::int",
        EVENT_SQL = "select organization_id, venue_id from event where id = $1::int";

    /** Reads by primary key, made as the server. */
    static final Lookup DATABASE_LOOKUP = new Lookup() {
        @Override
        public Future<Place> roomPlace(Object roomId) {
            return query(ROOM_SQL, roomId).map(RoomWritePolicy::toPlace);
        }

        @Override
        public Future<Place> sitePlace(Object siteId) {
            return query(SITE_SQL, siteId).map(RoomWritePolicy::toPlace);
        }

        @Override
        public Future<Setup> setup(Object setupId) {
            return query(SETUP_SQL, setupId)
                .map(rows -> rows.getRowCount() == 0 ? null : new Setup(rows.getValue(0, 0), rows.getValue(0, 1)));
        }

        @Override
        public Future<EventPlace> event(Object eventId) {
            return query(EVENT_SQL, eventId)
                .map(rows -> rows.getRowCount() == 0 ? null : new EventPlace(rows.getValue(0, 0), rows.getValue(0, 1)));
        }
    };

    private static Place toPlace(QueryResult rows) {
        return rows.getRowCount() == 0 ? null : new Place(rows.getValue(0, 0), rows.getValue(0, 1), rows.getValue(0, 2));
    }

    private static Future<QueryResult> query(String statement, Object id) {
        // The seam hands ids over as strings, which the driver refuses for an integer column; see primaryKeyOf.
        return ProtectedEntityWritesJob.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
            .setStatement(statement)
            .setParameters(ProtectedEntityWritesJob.primaryKeyOf(id))
            .build()));
    }

    // ── The caller's rights ─────────────────────────────────────────────────────────────────────────

    /**
     * One save can hold hundreds of rows of one site (a day's rooms marked ready), each asking the same question: the
     * answer is kept for a few seconds. Short enough that a right taken away stops at once for all practical purposes.
     */
    private static final long ANSWER_MILLIS = 5_000;
    private static final int MAX_ANSWERS = 1_000;

    private record Question(String personId, List<String> routes, String organizationId, String eventId) {}

    private record Answer(Future<Boolean> mayWrite, long askedAt) {}

    private static final Map<Question, Answer> ANSWERS = new LinkedHashMap<>();

    /** The same answer as RouteAccessGuard.whenCallerMayReach for each route, for a person it has already accepted. */
    static Rights rightsOf(Object personId) {
        return (routes, organizationId, eventId) -> {
            Question question = new Question(String.valueOf(personId), routes, String.valueOf(organizationId), String.valueOf(eventId));
            return remembered(question, System.currentTimeMillis(), () -> ProtectedEntityWritesJob.asServer(() -> {
                EntityStore store = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
                return holdsRoute(personId, routes, 0, organizationId, eventId, store)
                    .compose(holds -> holds ? Future.succeededFuture(true)
                        : SuperAdminMembership.isSuperAdminOf(personId, organizationId, store));
            }));
        };
    }

    private static Future<Boolean> holdsRoute(Object personId, List<String> routes, int from, Object organizationId,
                                              Object eventId, EntityStore store) {
        if (from == routes.size())
            return Future.succeededFuture(false);
        return RouteGrantMembership.mayReachRoute(personId, routes.get(from), organizationId, eventId, store)
            .compose(holds -> Boolean.TRUE.equals(holds) ? Future.succeededFuture(true)
                : holdsRoute(personId, routes, from + 1, organizationId, eventId, store));
    }

    private static Future<Boolean> remembered(Question question, long now, Supplier<Future<Boolean>> ask) {
        synchronized (ANSWERS) {
            Answer known = ANSWERS.get(question);
            // A failed answer is not kept: the next row asks again.
            if (known != null && now - known.askedAt() < ANSWER_MILLIS && !known.mayWrite().failed())
                return known.mayWrite();
            ANSWERS.values().removeIf(answer -> now - answer.askedAt() >= ANSWER_MILLIS);
            if (ANSWERS.size() >= MAX_ANSWERS)
                ANSWERS.clear();
            Future<Boolean> mayWrite = ask.get();
            ANSWERS.put(question, new Answer(mayWrite, now));
            return mayWrite;
        }
    }

    // ── The rule ────────────────────────────────────────────────────────────────────────────────────

    @Override
    public Future<String> refusalReason(WriteRequest write) {
        if (write == null || !isRoomEntity(write.entityName())) // null is refused already, by BackofficeOnlyWritePolicy
            return Future.succeededFuture(null);
        // Read on the caller's thread: the state is gone after the first async hop.
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        if (!Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(state)))
            return Future.succeededFuture(null);
        Object userId = StateAccessor.getUserId(state);
        Object personId = RouteAccessGuard.backOfficeCallerPersonId(state);
        Future<String> judged;
        try {
            judged = personId == null ? refuse("the caller is not a member of staff signed in to the back office")
                : judge(write, rightsOf(personId), DATABASE_LOOKUP);
        } catch (RuntimeException failure) {
            judged = Future.failedFuture(failure);
        }
        return judged
            .recover(failure -> refuse("COULD NOT BE CHECKED: " + failure.getMessage()))
            .map(reason -> {
                if (reason == null)
                    return null;
                // The census line: who, which fields, and where. Field names and ids only, no values.
                Console.log("🛡 " + (ENFORCING ? "REFUSED" : reason.equals(NOT_JUDGED) ? "NOT JUDGED" : "WOULD REFUSE") + " a room write: " + write.verb() + " "
                            + write.entityName() + " " + fieldNames(write) + " by " + CallerLabel.of(userId) + " — " + reason);
                return ENFORCING ? REFUSED : null;
            });
    }

    private static boolean isRoomEntity(String entityName) {
        return ROOM.equals(entityName) || SETUP.equals(entityName);
    }

    private static String fieldNames(WriteRequest write) {
        return write.writtenFields() == null ? "[?]" : List.of(write.writtenFields()).toString();
    }

    /** Why this write may not run, or null when it may. Apart from the thread, the switch and the database. */
    static Future<String> judge(WriteRequest write, Rights rights, Lookup lookup) {
        if (write.verb() == WriteVerb.UPDATE && write.targetId() == null && createsSameEntity(write))
            return refuse(NOT_JUDGED);
        return ROOM.equals(write.entityName()) ? judgeRoom(write, rights, lookup) : judgeSetup(write, rights, lookup);
    }

    private static Future<String> judgeRoom(WriteRequest write, Rights rights, Lookup lookup) {
        List<String> routes = routesFor(write);
        Future<String> whereItIs;
        if (write.verb() == WriteVerb.INSERT)
            whereItIs = ok(); // no stored row: judged on its site, below
        else if (!isId(write.targetId()))
            whereItIs = refuse("names no room it can be judged on");
        else
            whereItIs = lookup.roomPlace(write.targetId()).compose(place -> judgePlace(place, routes, rights));
        if (write.verb() != WriteVerb.INSERT && !writes(write, "site"))
            return whereItIs;
        Object site = written(write, "site");
        return both(whereItIs, () -> !isId(site) ? refuse("names no site it can be judged on")
            : lookup.sitePlace(site).compose(place -> judgePlace(place, routes, rights)));
    }

    /** An update of cleaning fields only is housekeeping; anything else about a room is its set-up. */
    private static List<String> routesFor(WriteRequest write) {
        if (write.verb() == WriteVerb.INSERT)
            return NEW_ROOM_ROUTES;
        String[] fields = write.writtenFields();
        return write.verb() == WriteVerb.UPDATE && fields != null && fields.length > 0
               && CLEANING_FIELDS.containsAll(List.of(fields)) ? CLEANING_ROUTES : ROOM_ROUTES;
    }

    private static Future<String> judgePlace(Place place, List<String> routes, Rights rights) {
        if (place == null)
            return refuse("names a room or site that does not exist");
        return rights.holdsAny(routes, place.organizationId(), place.eventId())
            .map(holds -> Boolean.TRUE.equals(holds) ? null : noRight(routes, place.organizationId(), place.eventId()));
    }

    private static Future<String> judgeSetup(WriteRequest write, Rights rights, Lookup lookup) {
        boolean insert = write.verb() == WriteVerb.INSERT;
        if (insert)
            return judgeSetupAt(write, written(write, "resource"), written(write, "event"), rights, lookup);
        boolean moves = writes(write, "resource") || writes(write, "event");
        if (!isId(write.targetId()))
            return refuse("names no set-up it can be judged on");
        return lookup.setup(write.targetId()).compose(stored -> {
            if (stored == null)
                return refuse("names a set-up that does not exist");
            Future<String> whereItIs = judgeSetupAt(write, stored.roomId(), stored.eventId(), rights, lookup);
            return !moves ? whereItIs : both(whereItIs, () -> judgeSetupAt(write,
                writes(write, "resource") ? written(write, "resource") : stored.roomId(),
                writes(write, "event") ? written(write, "event") : stored.eventId(), rights, lookup));
        });
    }

    /** A set-up of this room, for this event or for none. */
    private static Future<String> judgeSetupAt(WriteRequest write, Object roomId, Object eventId, Rights rights, Lookup lookup) {
        if (eventId != null && !isId(eventId))
            return refuse("names an event that cannot be read");
        if (roomId instanceof GeneratedKeyReference reference) {
            // A room made by the same save is judged by its own statement, whichever of its rows this is. Only the event is left.
            if (!ROOM.equals(write.batchInsertAt(reference.getStatementBatchIndex())))
                return refuse("names a room that its own save does not create");
            return eventId == null ? ok() : lookup.event(eventId).compose(event -> event == null
                ? refuse("names an event that does not exist") : judgeEvent(event, eventId, rights));
        }
        if (!isId(roomId))
            return refuse("names no room it can be judged on");
        return lookup.roomPlace(roomId).compose(place -> judgePlace(place, SETUP_ROUTES, rights).compose(reason -> {
            if (reason == null || place == null || eventId == null)
                return Future.succeededFuture(reason);
            return lookup.event(eventId).compose(event -> {
                if (event == null)
                    return refuse("names an event that does not exist");
                if (!same(event.organizationId(), place.organizationId()) && !same(event.venueId(), place.siteId()))
                    return refuse(reason + ", and event " + eventId + " does not take place there");
                return judgeEvent(event, eventId, rights);
            });
        }));
    }

    private static Future<String> judgeEvent(EventPlace event, Object eventId, Rights rights) {
        // A written event is text, as the guard hands values over; the grant query takes a number.
        return rights.holdsAny(SETUP_ROUTES, event.organizationId(), ProtectedEntityWritesJob.primaryKeyOf(eventId))
            .map(holds -> Boolean.TRUE.equals(holds) ? null : noRight(SETUP_ROUTES, event.organizationId(), eventId));
    }

    private static String noRight(List<String> routes, Object organizationId, Object eventId) {
        return "no right to " + String.join(" or ", routes) + " in organization " + organizationId
               + (eventId == null ? "" : ", event " + eventId);
    }

    /** The first reason, or the second question's when there is none. */
    private static Future<String> both(Future<String> first, Supplier<Future<String>> second) {
        return first.compose(reason -> reason != null ? Future.succeededFuture(reason) : second.get());
    }

    /** Whether the same save inserts a row of the same entity, which this write may be about: see {@link #NOT_JUDGED}. */
    private static boolean createsSameEntity(WriteRequest write) {
        WriteRequest[] batch = write.batchWrites();
        for (int i = 0; batch != null && i < batch.length; i++)
            if (write.entityName().equals(write.batchInsertAt(i)))
                return true;
        return false;
    }

    private static boolean writes(WriteRequest write, String field) {
        return write.writtenValues() != null && write.writtenValues().containsKey(field);
    }

    private static Object written(WriteRequest write, String field) {
        return write.writtenValues() == null ? null : write.writtenValues().get(field);
    }

    private static boolean same(Object a, Object b) {
        return a != null && b != null && String.valueOf(a).equals(String.valueOf(b));
    }

    /**
     * A stored id: a number, or its text. Not null, unresolved or a reference into the batch, and no other text: a reason
     * is logged with the event's id in it, so whatever passed here would be written to the log as the caller sent it.
     */
    private static boolean isId(Object value) {
        return ProtectedEntityWritesJob.primaryKeyOf(value) instanceof Number;
    }

    private static Future<String> ok() {
        return Future.succeededFuture(null);
    }

    private static Future<String> refuse(String reason) {
        return Future.succeededFuture(reason);
    }
}
