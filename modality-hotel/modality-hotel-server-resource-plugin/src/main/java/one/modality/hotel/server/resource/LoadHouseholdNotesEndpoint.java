package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Reads the household team's notes on a centre's rooms.
 *
 * <p>The caller must be able to reach {@code /household} or {@code /household/rounds} IN THAT CENTRE, on a session this
 * server established.
 *
 * <p>Argument: {@code [organizationId]}. Reply: {@code {notes: [{id, roomId, note, createdAt}]}}, oldest first. See
 * {@link HouseholdNotes} for why this is not a DQL read.
 *
 * @author Claude Code
 */
public final class LoadHouseholdNotesEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — the React client's is LOAD_HOUSEHOLD_NOTES_ADDRESS in household-notes-service.ts. */
    public static final String LOAD_HOUSEHOLD_NOTES_ADDRESS = "modality/service/household/loadNotes";

    public LoadHouseholdNotesEndpoint() {
        super(LOAD_HOUSEHOLD_NOTES_ADDRESS, HouseholdNotes::load);
    }
}
