package one.modality.hotel.server.resource;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.SubmitArgumentBuilder;
import dev.webfx.stack.db.submit.SubmitResult;
import dev.webfx.stack.db.submit.SubmitService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

/**
 * The household team's notes on a centre's rooms (V0201). The shared half of {@link LoadHouseholdNotesEndpoint},
 * {@link AddHouseholdNoteEndpoint} and {@link RemoveHouseholdNoteEndpoint}.
 *
 * <p><b>A note is free text, so it is treated as personal data.</b> The table is in no domain model; these statements
 * are the only way to it, behind a grant held at the centre that owns the room.
 *
 * <p><b>No note is ever logged or put in a refusal.</b> The server prints the statement of every write but not its bind
 * values, so the statements are constants and the text is always bound. What the database would refuse is refused before
 * it is asked, because PostgreSQL quotes the failing row, note included, in a constraint error.
 *
 * @author Claude Code
 */
final class HouseholdNotes {

    private HouseholdNotes() {
    }

    /** The length of {@code household_note.note}. */
    static final int MAX_NOTE_LENGTH = 200;
    /** The most notes a room holds: enough for a day's work, and a bound on what one login can store. */
    static final int MAX_NOTES_PER_ROOM = 10;

    /**
     * A centre's notes, on the rooms that are still its own. {@code $1} = organization. The time travels as text, so no
     * codec decides its shape.
     */
    static final String LOAD_SQL =
        "select n.id, n.resource_id, n.note, to_char(n.created_at at time zone 'utc', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')" +
        " from household_note n where n.organization_id = $1::int and n.resource_id in (select r.id from" + RoomAccess.OWN_ROOMS +
        " where o.id = $1::int) order by n.created_at, n.id";

    /**
     * Writes one note, or nothing when the room is not this centre's or is full; the row count says which. {@code $1} =
     * organization, {@code $2} = room, {@code $3} = the text.
     */
    static final String ADD_SQL =
        "insert into household_note (organization_id, resource_id, note) select o.id, r.id, $3::text from" + RoomAccess.OWN_ROOMS +
        " where o.id = $1::int and r.id = $2::int and (select count(*) from household_note n" +
        " where n.organization_id = o.id and n.resource_id = r.id) < " + MAX_NOTES_PER_ROOM;

    /** Deletes one note of this centre, for good. {@code $1} = organization, {@code $2} = note. */
    static final String REMOVE_SQL =
        "delete from household_note where organization_id = $1::int and id = $2::int";

    /** What an addition asks for, validated. */
    record Addition(int organizationId, int roomId, String note) {
    }

    /** What a removal asks for, validated. */
    record Removal(int organizationId, int noteId) {
    }

    /**
     * The addition an argument asks for, {@code [organizationId, roomId, note]} exactly, or null when it is not one. The
     * text is trimmed; one that is blank, too long, or holds a control character is refused rather than changed.
     */
    static Addition additionOf(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length != 3 || !(arguments[2] instanceof String text))
            return null;
        Integer organizationId = RoomAccess.positiveIntOf(arguments[0]);
        Integer roomId = RoomAccess.positiveIntOf(arguments[1]);
        String note = text.strip();
        if (organizationId == null || roomId == null || note.isEmpty() || note.length() > MAX_NOTE_LENGTH
            || note.chars().anyMatch(Character::isISOControl))
            return null;
        return new Addition(organizationId, roomId, note);
    }

    /** The removal an argument asks for, {@code [organizationId, noteId]} exactly, or null when it is not one. */
    static Removal removalOf(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length != 2)
            return null;
        Integer organizationId = RoomAccess.positiveIntOf(arguments[0]);
        Integer noteId = RoomAccess.positiveIntOf(arguments[1]);
        return organizationId == null || noteId == null ? null : new Removal(organizationId, noteId);
    }

    /** The centre's notes, oldest first. Must be called on the caller's thread, like the two below. */
    static Future<Object> load(Object argument) {
        Integer organizationId = RoomAccess.organizationOf(argument);
        if (organizationId == null)
            return RouteAccessGuard.refused();
        return HouseholdAccess.whenMayUse(organizationId, () ->
            RoomAccess.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(LOAD_SQL)
                .setParameters(organizationId)
                .build()))
            .map(HouseholdNotes::toReply));
    }

    /** Adds a note to one of the centre's own rooms; a room that is not its own, or is full, refuses. */
    static Future<Boolean> add(Object argument) {
        Addition addition = additionOf(argument);
        if (addition == null)
            return RouteAccessGuard.refused();
        return HouseholdAccess.whenMayUse(addition.organizationId(), () ->
            submit(ADD_SQL, addition.organizationId(), addition.roomId(), addition.note())
            .compose(result -> result.getRowCount() == 1 ? Future.succeededFuture(true) : RouteAccessGuard.refused()));
    }

    /**
     * Deletes a note of the centre. False when there is none by that id there: somebody else has just removed it, or it
     * is another centre's, and the reply does not say which.
     */
    static Future<Boolean> remove(Object argument) {
        Removal removal = removalOf(argument);
        if (removal == null)
            return RouteAccessGuard.refused();
        return HouseholdAccess.whenMayUse(removal.organizationId(), () ->
            submit(REMOVE_SQL, removal.organizationId(), removal.noteId()).map(result -> result.getRowCount() == 1));
    }

    /** A write as the server: raw SQL is refused from a client. The statement is a constant, the values are bound. */
    private static Future<SubmitResult> submit(String statement, Object... parameters) {
        return RoomAccess.asServer(() -> SubmitService.executeSubmit(new SubmitArgumentBuilder()
            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
            .setStatement(statement)
            .setParameters(parameters)
            .build()));
    }

    /** The rows as {@code {notes: [{id, roomId, note, createdAt}]}}. */
    static Object toReply(QueryResult result) {
        AstArray notes = AST.createArray();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++) {
                AstObject note = AST.createObject();
                note.setScalar("id", result.getValue(row, 0));
                note.setScalar("roomId", result.getValue(row, 1));
                note.setScalar("note", result.getValue(row, 2));
                note.setScalar("createdAt", result.getValue(row, 3));
                notes.push(note);
            }
        AstObject reply = AST.createObject();
        reply.setArray("notes", notes);
        return reply;
    }
}
