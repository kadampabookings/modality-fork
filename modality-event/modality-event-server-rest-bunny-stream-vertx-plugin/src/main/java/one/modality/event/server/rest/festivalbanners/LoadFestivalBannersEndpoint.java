package one.modality.event.server.rest.festivalbanners;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * The published festival banners, for the front-office home page: {@code {"banners":[…]}} as JSON text, the argument
 * ignored. PUBLIC by design, like the page: it carries festival dates and image keys that page shows to everybody,
 * nothing about any person, and is answered from memory ({@link FestivalBannerService#load}).
 */
public final class LoadFestivalBannersEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code FESTIVAL_BANNER_ADDRESSES}. */
    public static final String ADDRESS = "modality/service/festivalbanners/load";

    public LoadFestivalBannersEndpoint() {
        super(ADDRESS, argument -> FestivalBannerService.load());
    }
}
