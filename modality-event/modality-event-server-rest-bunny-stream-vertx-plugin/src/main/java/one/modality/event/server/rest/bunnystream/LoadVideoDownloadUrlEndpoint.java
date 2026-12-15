package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.platform.async.Future;

/**
 * The highest-quality MP4 address for a video, which the browser then fetches itself.
 *
 * <p>Arguments: {@code [eventId, guid]}. Reply: the address and a file name, or
 * {@code {@code not-ready}} while Bunny is still encoding.
 *
 * <p>The address it hands back is a pull-zone URL, which is public to anyone holding it: this call
 * is where it is decided who may be handed one.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/library-video-download} established
 * no caller at all. The caller must be able to reach {@code /medias} for the event's organisation, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoDownloadUrlEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_DOWNLOAD_URL}. */
    public static final String ADDRESS = "modality/service/media/loadVideoDownloadUrl";

    public LoadVideoDownloadUrlEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long eventId = BunnyVideoBus.longArg(arguments, 0);
            String guid = BunnyVideoBus.guidArg(arguments, 1);
            if (guid == null)
                return Future.failedFuture(BunnyVideoCodes.BAD_ARGUMENT);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forEvent(state, eventId,
                    () -> BunnyStreamRestService.videoDownloadUrl(eventId, guid))));
        });
    }
}
