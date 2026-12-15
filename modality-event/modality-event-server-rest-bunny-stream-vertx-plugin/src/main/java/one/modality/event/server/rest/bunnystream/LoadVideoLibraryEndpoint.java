package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * The Bunny library a scheduled item's video goes to: its name, or what is missing.
 *
 * <p>Argument: the scheduled item id, alone. Reply: the JSON the route has always returned, which
 * says {@code ok}, {@code missingFields} or {@code error} and lets the tab render all three.
 *
 * <p><b>This is where the operation is authorised</b>, and nothing did until 14 December 2026: {@code GET /rest/videos/library} established
 * no caller at all. The caller must be able to reach {@code /medias} for the organisation of the event the scheduled item belongs to, which is the
 * guard the audio endpoints apply ({@link BunnyVideoBus}).
 *
 * @author Claude Code
 */
public final class LoadVideoLibraryEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_LIBRARY}. */
    public static final String ADDRESS = "modality/service/media/loadVideoLibrary";

    public LoadVideoLibraryEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Object[] arguments = BunnyVideoBus.array(argument);
            Long scheduledItemId = BunnyVideoBus.longArg(arguments, 0);

            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forScheduledItem(state, scheduledItemId,
                    () -> BunnyStreamRestService.library(scheduledItemId))));
        });
    }
}
