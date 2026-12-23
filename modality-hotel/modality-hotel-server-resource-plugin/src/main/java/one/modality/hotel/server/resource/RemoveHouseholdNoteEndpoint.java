package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Deletes one note, for good.
 *
 * <p>The caller must be able to reach {@code /household} or {@code /household/rounds} IN THAT CENTRE, on a session this
 * server established. A note of another centre is left alone.
 *
 * <p>Argument: {@code [organizationId, noteId]}. Replies whether a note was deleted: false when somebody else has just
 * done it.
 *
 * @author Claude Code
 */
public final class RemoveHouseholdNoteEndpoint extends AsyncFunctionBusCallEndpoint<Object, Boolean> {

    /** The bus address — the React client's is REMOVE_HOUSEHOLD_NOTE_ADDRESS in household-notes-service.ts. */
    public static final String REMOVE_HOUSEHOLD_NOTE_ADDRESS = "modality/service/household/removeNote";

    public RemoveHouseholdNoteEndpoint() {
        super(REMOVE_HOUSEHOLD_NOTE_ADDRESS, HouseholdNotes::remove);
    }
}
