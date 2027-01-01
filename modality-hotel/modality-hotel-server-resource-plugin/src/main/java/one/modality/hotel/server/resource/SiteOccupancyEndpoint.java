package one.modality.hotel.server.resource;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Who sleeps where at a site, whichever organisation's event they came for: one row per unbroken stay, with the booking
 * reference and no name. It lets a host centre see which of its rooms a festival occupies, and the festival team which
 * rooms the host's own guests occupy.
 *
 * <p>Argument: {@code [siteId, firstNight, lastNight]} for a centre's own site, both nights included, or {@code [eventId]}
 * for an NKT festival, whose venue and nights the server reads, early arrivals and late departures included. Reply:
 * {@code {firstNight, lastNight, stays: [{roomId, configurationId, eventId, ref, firstNight, lastNight, people}]}}, the outer
 * two being the nights read.
 *
 * <p>The caller must be able to reach {@code /registration} or {@code /household} in the organisation that owns the site,
 * or for the event; {@code /reception} or {@code /rooms-setup} is enough for a centre's own site. The
 * rules, and why the read crosses the read scope, are in {@link SiteOccupancy}.
 *
 * @author Claude Code
 */
public final class SiteOccupancyEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address. */
    public static final String SITE_OCCUPANCY_ADDRESS = "modality/service/resource/siteOccupancy";

    public SiteOccupancyEndpoint() {
        super(SITE_OCCUPANCY_ADDRESS, SiteOccupancy::load);
    }
}
