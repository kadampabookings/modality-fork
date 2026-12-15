package one.modality.event.server.rest.bunnyimage;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Hands out the ticket for ONE image upload, to a caller who may write that image.
 *
 * <p>Argument {@code [purpose, targetId, eventId?]}: what the image is for ({@link ImagePurpose}), the row it
 * belongs to, and for a pass picture the event being worked on. Reply, as JSON text: {@code {"ticket", "key"}} —
 * the ticket to send in {@code X-KBS-Upload-Ticket} to {@code POST /rest/cloud-image/upload}, and the storage key the
 * server chose, which the client needs to show the image and, for a pass or chat picture, to store.
 *
 * <p>This is where uploading an image is authorised ({@link ImageAuthority}). The client names a row, never a
 * storage key.
 *
 * @author Claude Code
 */
public final class PrepareImageUploadEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code CLOUD_IMAGE_ADDRESSES.PREPARE_UPLOAD}. */
    public static final String ADDRESS = "modality/service/image/prepareUpload";

    public PrepareImageUploadEndpoint() {
        super(ADDRESS, argument -> {
            ImageAuthority.Caller caller = ImageAuthority.Caller.current();
            if (caller.isNobody())
                return ImageBus.refused();
            return ImageBus.prepareUpload(argument, caller, ImageServerSql.INSTANCE, ImageAuthority.ROUTE_ACCESS_GUARD);
        });
    }
}
