package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.platform.async.Future;

/**
 * How far Bunny has got with a video — and, once a resolution has landed, publishes the session.
 *
 * <p>Arguments: {@code [scheduledItemId, guid]}. Reply: the status, the encoding progress, the
 * duration and the resolutions.
 *
 * <p>Reads like a poll and writes like a submit: it sets the Media row live, which is why it is
 * authorised and not merely rate-limited.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/status} established
 * no caller at all. The caller must be able to reach {@code /medias} for the organisation of the event the scheduled item belongs to, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoUploadStatusEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_UPLOAD_STATUS}. */
    public static final String ADDRESS = "modality/service/media/loadVideoUploadStatus";

    public LoadVideoUploadStatusEndpoint() {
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
                    () -> BunnyStreamRestService.uploadStatus(scheduledItemId, guid))));
        });
    }
}
