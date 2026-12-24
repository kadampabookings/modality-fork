package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Adds one note to a room.
 *
 * <p>The caller must be able to reach {@code /household} or {@code /household/rounds} IN THAT CENTRE, on a session this
 * server established. The room must be one of that centre's own: the centre named is the one the grant was
 * checked at, so a room of another centre is the confused deputy this refuses. So is a room that already holds
 * {@link HouseholdNotes#MAX_NOTES_PER_ROOM} notes.
 *
 * <p>Argument: {@code [organizationId, roomId, note]}, the note at most {@link HouseholdNotes#MAX_NOTE_LENGTH}
 * characters. Replies true.
 *
 * @author Claude Code
 */
public final class AddHouseholdNoteEndpoint extends AsyncFunctionBusCallEndpoint<Object, Boolean> {

    /** The bus address — the React client's is ADD_HOUSEHOLD_NOTE_ADDRESS in household-notes-service.ts. */
    public static final String ADD_HOUSEHOLD_NOTE_ADDRESS = "modality/service/household/addNote";

    public AddHouseholdNoteEndpoint() {
        super(ADD_HOUSEHOLD_NOTE_ADDRESS, HouseholdNotes::add);
    }
}
