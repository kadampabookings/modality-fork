package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.platform.async.Future;

/**
 * One video's metadata, for re-polling a single card instead of the whole page.
 *
 * <p>Arguments: {@code [eventId, guid]}.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/library-video} established
 * no caller at all. The caller must be able to reach {@code /medias} for the event's organisation, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoLibraryVideoEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_LIBRARY_VIDEO}. */
    public static final String ADDRESS = "modality/service/media/loadVideoLibraryVideo";

    public LoadVideoLibraryVideoEndpoint() {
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
                    () -> BunnyStreamRestService.libraryVideo(eventId, guid))));
        });
    }
}
