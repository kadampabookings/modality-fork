package one.modality.hotel.server.resource;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.SubmitArgumentBuilder;
import dev.webfx.stack.db.submit.SubmitService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * How guests get into a centre's rooms: the door code, and whether a key is needed (V0199). The shared half of
 * {@link LoadRoomAccessEndpoint} and {@link SaveRoomAccessEndpoint}.
 *
 * <p><b>A door code opens a room somebody sleeps in.</b> Every other room field is read through DQL by any
 * back-office user of any centre, so these two columns are kept out of the domain model and travel here instead,
 * behind a grant held at the centre that owns the rooms.
 *
 * <p><b>No code is ever logged or put in a refusal.</b> The server prints the statement of every write but not its
 * bind values, so the statements are constants and the codes are always bound. Everything the database would refuse
 * is refused before it is asked, because PostgreSQL quotes the failing row, code included, in a constraint error.
 *
 * @author Claude Code
 */
final class RoomAccess {

    private RoomAccess() {
    }

    /** The screen that shows the codes. */
    static final String RECEPTION_ROUTE = "/reception";
    /** The screen that edits them. */
    static final String ROOMS_SETUP_ROUTE = "/rooms-setup";

    /** The length of {@code resource.door_code}. */
    static final int MAX_CODE_LENGTH = 20;
    /** The most rooms one save may carry: the largest centre has 176. */
    static final int MAX_ROOMS = 1000;

    /** The values sent per room: id, code, key. */
    private static final int VALUES_PER_ROOM = 3;

    /**
     * The centre's own rooms, as {@code r}, in both statements. The site must be the centre's global site AND belong to
     * the centre: {@code global_site_id} alone is a column a client may write, so it could be pointed at another
     * centre's site. A room or a site that changes centre loses its code (V0200), so moving one reads nothing either.
     */
    static final String OWN_ROOMS =
        " organization o join site s on s.id = o.global_site_id and s.organization_id = o.id join resource r on r.site_id = s.id";

    /** A centre's own rooms with something to say. {@code $1} = organization. */
    static final String LOAD_SQL =
        "select r.id, r.door_code, r.needs_key from" + OWN_ROOMS +
        " where o.id = $1::int and (r.door_code is not null or r.needs_key) order by r.id";

    /**
     * Writes every room sent, or none: one room that is not this centre's leaves the whole statement without effect,
     * and the row count says so. In the statement rather than in a question asked before it, so nothing can move in
     * between. {@code $1} = organization, {@code $2} = room ids, {@code $3} = codes, {@code $4} = keys, by position.
     * No code travels as empty text, never null: WebFX types an array by its first non-null value, so codes that were
     * all null would be sent as integers and refused, which is every save that only sets keys or removes codes.
     */
    static final String SAVE_SQL =
        "with input as (select * from unnest($2::int[], $3::text[], $4::boolean[]) as i(id, door_code, needs_key))," +
        " own as (select r.id from" + OWN_ROOMS +
        "   where o.id = $1::int and r.id = any($2::int[]))" +
        " update resource r set door_code = nullif(i.door_code, ''), needs_key = i.needs_key from input i" +
        " where r.id = i.id and (select count(*) from own) = (select count(*) from input)";

    /** What a save asks for, validated; an empty code means none. */
    record Save(int organizationId, Integer[] roomIds, String[] codes, Boolean[] keys) {
    }

    /** The centre a load asks for, {@code [organizationId]} exactly, or null when the argument is not one. */
    static Integer organizationOf(Object argument) {
        return argument instanceof Object[] arguments && arguments.length == 1 ? positiveIntOf(arguments[0]) : null;
    }

    /**
     * The save an argument asks for, or null when it is not one: {@code [organizationId, roomId, code, needsKey,
     * roomId, code, needsKey, …]}, each room once, at most {@link #MAX_ROOMS}. A code is trimmed, blank meaning none;
     * one that is too long, or holds a control character, refuses the save rather than being cut.
     */
    static Save saveOf(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length < 1 + VALUES_PER_ROOM
            || (arguments.length - 1) % VALUES_PER_ROOM != 0 || (arguments.length - 1) / VALUES_PER_ROOM > MAX_ROOMS)
            return null;
        Integer organizationId = positiveIntOf(arguments[0]);
        if (organizationId == null)
            return null;
        int count = (arguments.length - 1) / VALUES_PER_ROOM;
        Integer[] roomIds = new Integer[count];
        String[] codes = new String[count];
        Boolean[] keys = new Boolean[count];
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int at = 1 + i * VALUES_PER_ROOM;
            Integer roomId = positiveIntOf(arguments[at]);
            Object code = arguments[at + 1];
            if (roomId == null || !seen.add(roomId) || !(arguments[at + 2] instanceof Boolean needsKey)
                || code != null && !(code instanceof String))
                return null;
            String trimmed = code == null ? "" : ((String) code).strip();
            if (trimmed.length() > MAX_CODE_LENGTH || trimmed.chars().anyMatch(Character::isISOControl))
                return null;
            roomIds[i] = roomId;
            codes[i] = trimmed;
            keys[i] = needsKey;
        }
        return new Save(organizationId, roomIds, codes, keys);
    }

    /** A positive integer that fits an id column, from whatever width of number the wire delivered. */
    static Integer positiveIntOf(Object value) {
        if (!(value instanceof Number number) || value instanceof Double || value instanceof Float)
            return null;
        long id = number.longValue();
        return id > 0 && id <= Integer.MAX_VALUE ? (int) id : null;
    }

    /**
     * The centre's rooms that have a code or need a key, for whoever may open Reception or Rooms set-up there.
     * Must be called on the caller's thread, as {@link RouteAccessGuard} asks.
     */
    static Future<Object> load(Object argument) {
        Integer organizationId = organizationOf(argument);
        if (organizationId == null)
            return RouteAccessGuard.refused();
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        // The question alone is asked first, so a failing read is reported as one rather than asked again by the
        // second route.
        return mayReach(state, RECEPTION_ROUTE, organizationId)
            .compose(may -> may ? Future.succeededFuture(true) : mayReach(state, ROOMS_SETUP_ROUTE, organizationId))
            .compose(may -> !may ? RouteAccessGuard.refused()
                : asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                    .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                    .setStatement(LOAD_SQL)
                    .setParameters(organizationId)
                    .build()))
                .map(RoomAccess::toReply));
    }

    /** Whether the caller of {@code state} may open a screen at a centre; any failure is a no. */
    static Future<Boolean> mayReach(Object state, String route, Object organizationId) {
        return mayReach(state, route, organizationId, null);
    }

    /** The same for a target owned by an event of that centre, which a grant for that event also reaches. */
    static Future<Boolean> mayReach(Object state, String route, Object organizationId, Object eventId) {
        return ThreadLocalStateHolder.runWithState(state, () ->
                RouteAccessGuard.whenCallerMayReach(route, organizationId, eventId, () -> Future.succeededFuture(true)))
            .recover(refusal -> Future.succeededFuture(false));
    }

    /**
     * Records the codes and keys sent, for whoever may open Rooms set-up at the centre. Must be called on the
     * caller's thread.
     */
    static Future<Boolean> save(Object argument) {
        Save save = saveOf(argument);
        if (save == null)
            return RouteAccessGuard.refused();
        // Read now: the caller's state is gone once the first async step returns
        Object personId = RouteAccessGuard.backOfficeCallerPersonId(ThreadLocalStateHolder.getThreadLocalState());
        return RouteAccessGuard.whenCallerMayReach(ROOMS_SETUP_ROUTE, save.organizationId(), null, () ->
            asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(SAVE_SQL) // a constant: the codes are bound, and bind values are not logged
                .setParameters(save.organizationId(), save.roomIds(), save.codes(), save.keys())
                .build()))
            // Nothing written: one of the rooms is not this centre's
            .compose(result -> {
                if (result.getRowCount() != save.roomIds().length)
                    return RouteAccessGuard.refused();
                // The only record of who changed a door: ids, never the code
                Console.log("🔑 Door codes and keys of rooms " + Arrays.toString(save.roomIds()) + " saved by person " +
                    personId + " for organization " + save.organizationId());
                return Future.succeededFuture(true);
            }));
    }

    /** The rows as {@code {rooms: [{id, code, needsKey}]}}. */
    static Object toReply(QueryResult result) {
        AstArray rooms = AST.createArray();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++) {
                AstObject room = AST.createObject();
                room.setScalar("id", result.getValue(row, 0));
                room.setScalar("code", result.getValue(row, 1));
                room.setScalar("needsKey", result.getValue(row, 2));
                rooms.push(room);
            }
        AstObject reply = AST.createObject();
        reply.setArray("rooms", rooms);
        return reply;
    }

    /** Runs a statement as the server: raw SQL is refused from a client. */
    static <T> T asServer(Supplier<T> call) {
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), call);
    }
}
