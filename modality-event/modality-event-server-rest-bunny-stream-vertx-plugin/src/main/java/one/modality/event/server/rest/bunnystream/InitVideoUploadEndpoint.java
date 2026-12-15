package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.platform.async.Future;

/**
 * Creates the Bunny video a browser is about to upload to, and signs its TUS request.
 *
 * <p>Arguments: {@code [scheduledItemId, title]}. Reply: the video's guid, the library and pull zone,
 * and the signature.
 *
 * <p>A write, and the one that matters most of the ten: the signature it returns lets the holder put
 * bytes into that library until it expires. The upload itself goes straight to Bunny, so this is the
 * only point at which we can say who may start one.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code POST /rest/videos/init} established
 * no caller at all. The caller must be able to reach {@code /medias} for the organisation of the event the scheduled item belongs to, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class InitVideoUploadEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.INIT_UPLOAD}. */
    public static final String ADDRESS = "modality/service/media/initVideoUpload";

    public InitVideoUploadEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long scheduledItemId = BunnyVideoBus.longArg(arguments, 0);
            String title = BunnyVideoBus.stringArg(arguments, 1);
            if (title == null)
                return Future.failedFuture(BunnyVideoCodes.BAD_ARGUMENT);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forScheduledItem(state, scheduledItemId,
                    () -> BunnyStreamRestService.initUpload(scheduledItemId, title))));
        });
    }
}
