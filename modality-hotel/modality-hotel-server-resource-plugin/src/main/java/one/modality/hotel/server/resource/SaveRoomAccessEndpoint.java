package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Records the door code of rooms, and whether a guest needs a key.
 *
 * <p>The caller must be able to reach {@code /rooms-setup} IN THAT CENTRE. Every room sent must be one of that
 * centre's own, or nothing at all is written: the centre named is the one the grant was checked at, so a room of
 * another centre is the confused deputy this refuses.
 *
 * <p>Argument: {@code [organizationId, roomId, code, needsKey, roomId, code, needsKey, …]}, a null or blank code
 * meaning none. Replies true.
 *
 * @author Claude Code
 */
public final class SaveRoomAccessEndpoint extends AsyncFunctionBusCallEndpoint<Object, Boolean> {

    /** The bus address — the React client's is SAVE_ROOM_ACCESS_ADDRESS in room-access-service.ts. */
    public static final String SAVE_ROOM_ACCESS_ADDRESS = "modality/service/resource/saveRoomAccess";

    public SaveRoomAccessEndpoint() {
        super(SAVE_ROOM_ACCESS_ADDRESS, RoomAccess::save);
    }
}
