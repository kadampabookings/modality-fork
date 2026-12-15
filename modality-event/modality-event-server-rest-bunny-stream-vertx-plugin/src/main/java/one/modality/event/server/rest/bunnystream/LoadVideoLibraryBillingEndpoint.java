package one.modality.event.server.rest.bunnystream;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Prorated storage and cumulative bandwidth for one event's Bunny video library.
 *
 * <p>Argument: the event id, alone. Reply: the same JSON
 * {@code GET /rest/videos/library-billing?eventId=} has always returned — period from and to, storage in
 * GB-months, bandwidth in bytes — so the back office reads it unchanged.
 *
 * <p><b>This is where reading it is authorised</b>, and nothing did until 14 December 2026: the HTTP route established
 * no caller at all, and an event id was its whole input. The caller must be able to reach {@code /medias}
 * for the event's organisation, which is the same guard the audio endpoints apply
 * ({@link BunnyVideoBus}). The figures are commercial — what the organisation's Bunny account is costing
 * it — and belong to whoever runs that organisation's media, not to anyone who can reach the host.
 *
 * @author Claude Code
 */
public final class LoadVideoLibraryBillingEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the back office's {@code VIDEO_LIBRARY_ADDRESSES.LOAD_BILLING}. */
    public static final String ADDRESS = "modality/service/media/loadVideoLibraryBilling";

    public LoadVideoLibraryBillingEndpoint() {
        super(ADDRESS, argument -> {
            Object state = BunnyVideoBus.callerState();
            if (state == null)
                return BunnyVideoBus.refused();
            Long eventId = BunnyVideoBus.longArg(BunnyVideoBus.array(argument), 0);
            return BunnyVideoBus.withPublicErrors(BunnyVideoBus.logged(ADDRESS,
                BunnyVideoBus.forEvent(state, eventId,
                    () -> BunnyStreamRestService.libraryBilling(eventId))));
        });
    }
}
