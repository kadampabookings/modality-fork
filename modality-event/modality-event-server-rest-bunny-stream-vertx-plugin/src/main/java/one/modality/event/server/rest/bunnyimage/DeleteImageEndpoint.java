package one.modality.event.server.rest.bunnyimage;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Removes the image of ONE row, for a caller who may ({@link ImageAuthority}).
 *
 * <p>Argument {@code [purpose, targetId, key?, eventId?]}. The key is read only for a pass picture, whose name
 * is random, and only accepted in the form the server writes for that organisation ({@link ImagePurpose}); for
 * every other purpose the server works the key out from the row. Reply, as JSON text: {@code {"deleted": true}},
 * or {@code false} when there was no image to remove.
 *
 * <p>On the bus, and not an HTTP route as it was until 2026-12-15: a removal carries no file, and the bus is
 * where the caller is known.
 *
 * @author Claude Code
 */
public final class DeleteImageEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code CLOUD_IMAGE_ADDRESSES.DELETE}. */
    public static final String ADDRESS = "modality/service/image/delete";

    public DeleteImageEndpoint() {
        super(ADDRESS, argument -> {
            ImageAuthority.Caller caller = ImageAuthority.Caller.current();
            if (caller.isNobody())
                return ImageBus.refused();
            return ImageBus.delete(argument, caller, ImageServerSql.INSTANCE, ImageAuthority.ROUTE_ACCESS_GUARD,
                ImageBus.CLOUD_IMAGES);
        });
    }
}
