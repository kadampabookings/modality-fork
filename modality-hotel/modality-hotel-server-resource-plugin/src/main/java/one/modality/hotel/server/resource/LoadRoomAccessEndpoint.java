package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Reads the door codes of a centre's rooms, and which of them need a key, for the desk that prepares the welcome
 * letters and for the screen that edits them.
 *
 * <p>The caller must be able to reach {@code /reception} or {@code /rooms-setup} IN THAT CENTRE, on a session this
 * server established. An event-scoped grant does not suffice: the reply covers every room of the centre.
 *
 * <p>Argument: {@code [organizationId]}. Reply: {@code {rooms: [{id, code, needsKey}]}}, the rooms with neither left
 * out. See {@link RoomAccess} for why this is not a DQL read.
 *
 * @author Claude Code
 */
public final class LoadRoomAccessEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — the React client's is LOAD_ROOM_ACCESS_ADDRESS in room-access-service.ts. */
    public static final String LOAD_ROOM_ACCESS_ADDRESS = "modality/service/resource/loadRoomAccess";

    public LoadRoomAccessEndpoint() {
        super(LOAD_ROOM_ACCESS_ADDRESS, RoomAccess::load);
    }
}
