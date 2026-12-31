package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Tells how many of the guests leaving a room are the ones arriving in it the same day, on another booking.
 *
 * <p>The caller must be able to reach {@code /household}, {@code /household/rounds}, {@code /registration} or
 * {@code /reception} IN THAT CENTRE, on a session this server established: each of them shows the rooms' cleaning status,
 * which would say "to clean" for a guest who stays on.
 *
 * <p>Argument: {@code [organizationId, fromDate, toDate]}, the arrival days, at most {@link SameGuests#MAX_WINDOW_DAYS} of
 * them. Reply: {@code {staying: [{roomId, day, people}]}}: how many people stay on in a room that day, and nothing about
 * who. See {@link SameGuests}.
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
