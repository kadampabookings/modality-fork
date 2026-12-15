package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * One page of the videos in the event's library.
 *
 * <p>Arguments: {@code [eventId, page?, perPage?]}. The page size is clamped server-side, as it is on
 * the route, so a caller cannot ask for the whole library in one call.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/library-videos} established
 * no caller at all. The caller must be able to reach {@code /medias} for the event's organisation, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoLibraryVideosEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_LIBRARY_VIDEOS}. */
    public static final String ADDRESS = "modality/service/media/loadVideoLibraryVideos";

    public LoadVideoLibraryVideosEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long eventId = BunnyVideoBus.longArg(arguments, 0);
            int page = BunnyVideoBus.intArg(arguments, 1, 1);
            int perPage = BunnyVideoBus.intArg(arguments, 2, BunnyStreamRestService.DEFAULT_VIDEOS_PER_PAGE);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forEvent(state, eventId,
                    () -> BunnyStreamRestService.libraryVideos(eventId, page, perPage))));
        });
    }
}
