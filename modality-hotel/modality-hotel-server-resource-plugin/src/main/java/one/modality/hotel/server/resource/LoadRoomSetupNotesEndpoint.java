package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * The notes written on the set-ups of a site's rooms ({@code resource_configuration.comment}), for the centre that owns
 * the rooms, and for an event's team those of the set-ups made for its event. Not to be confused with the household
 * team's own notes ({@link LoadHouseholdNotesEndpoint}).
 *
 * <p>Argument: {@code [siteId]}, or {@code [siteId, eventId]} with the event the caller works on. Reply:
 * {@code {isComplete, notes: [{configurationId, note}]}}, a set-up without a note being left out. {@code isComplete} is false
 * when only the event's were given: a set-up that is not in the list may then have a note all the same.
 *
 * <p>The rules are in {@link RoomSetupNotes}.
 *
 * @author Claude Code
 */
public final class LoadRoomSetupNotesEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address. */
    public static final String LOAD_ROOM_SETUP_NOTES_ADDRESS = "modality/service/resource/loadRoomSetupNotes";

    public LoadRoomSetupNotesEndpoint() {
        super(LOAD_ROOM_SETUP_NOTES_ADDRESS, RoomSetupNotes::load);
    }
}
