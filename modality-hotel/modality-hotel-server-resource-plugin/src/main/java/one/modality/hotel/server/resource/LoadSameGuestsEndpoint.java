package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Tells which guests leaving a room are the ones arriving in it the same day, on another booking.
 *
 * <p>The caller must be able to reach {@code /household} or {@code /household/rounds} IN THAT CENTRE, on a session this
 * server established.
 *
 * <p>Argument: {@code [organizationId, fromDate, toDate]}, the arrival days, at most {@link SameGuests#MAX_WINDOW_DAYS} of
 * them. Reply: {@code {pairs: [{leavingLineId, arrivingLineId}]}}: booking-line ids, and nothing about who. See
 * {@link SameGuests}.
 *
 * @author Claude Code
 */
public final class LoadSameGuestsEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — the React client's is LOAD_SAME_GUESTS_ADDRESS in same-guests-service.ts. */
    public static final String LOAD_SAME_GUESTS_ADDRESS = "modality/service/household/loadSameGuests";

    public LoadSameGuestsEndpoint() {
        super(LOAD_SAME_GUESTS_ADDRESS, SameGuests::load);
    }
}
