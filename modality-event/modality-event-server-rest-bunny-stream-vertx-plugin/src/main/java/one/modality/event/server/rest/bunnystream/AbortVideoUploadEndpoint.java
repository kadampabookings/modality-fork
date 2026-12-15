package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.platform.async.Future;

/**
 * Deletes the video a cancelled upload created.
 *
 * <p>Arguments: {@code [scheduledItemId, guid]}. Reply: {@code {\"ok\":true}}, where the route
 * answers 204.
 *
 * <p>A delete in the library, and the guid is the caller's: the guard is what keeps it to a library
 * this caller may touch.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code DELETE /rest/videos/abort} established
 * no caller at all. The caller must be able to reach {@code /medias} for the organisation of the event the scheduled item belongs to, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class AbortVideoUploadEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.ABORT_UPLOAD}. */
    public static final String ADDRESS = "modality/service/media/abortVideoUpload";

    public AbortVideoUploadEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long scheduledItemId = BunnyVideoBus.longArg(arguments, 0);
            String guid = BunnyVideoBus.guidArg(arguments, 1);
            if (guid == null)
                return Future.failedFuture(BunnyVideoCodes.BAD_ARGUMENT);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forScheduledItem(state, scheduledItemId,
                    () -> BunnyStreamRestService.abortUpload(scheduledItemId, guid))));
        });
    }
}
