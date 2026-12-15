package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * The event's Bunny library and what it holds: name, storage, traffic, video count.
 *
 * <p>Argument: the event id, alone. Reply: the JSON the route has always returned, {@code ok},
 * {@code missingFields} or {@code error}.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/library-info} established
 * no caller at all. The caller must be able to reach {@code /medias} for the event's organisation, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoLibraryInfoEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_LIBRARY_INFO}. */
    public static final String ADDRESS = "modality/service/media/loadVideoLibraryInfo";

    public LoadVideoLibraryInfoEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long eventId = BunnyVideoBus.longArg(arguments, 0);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forEvent(state, eventId,
                    () -> BunnyStreamRestService.libraryInfo(eventId))));
        });
    }
}
