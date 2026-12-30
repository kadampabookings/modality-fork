package one.modality.event.server.rest.festivalbanners;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import one.modality.crm.server.authn.gateway.shared.PlatformSuperAdminAccess;

/**
 * What the designers' feed offers beside what is published, for the back office's import page; the argument is ignored.
 * Changes nothing. Platform super administrators on a back-office session only, re-checked on every call: the home page
 * belongs to no organisation, and each call makes this server read another site.
 */
public final class PreviewFestivalBannersEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code FESTIVAL_BANNER_ADDRESSES}. */
    public static final String ADDRESS = "modality/service/festivalbanners/preview";

    public PreviewFestivalBannersEndpoint() {
        super(ADDRESS, argument -> PlatformSuperAdminAccess.whenPlatformSuperAdmin(FestivalBannerService.LOG_PREFIX, "preview",
            caller -> FestivalBannerService.preview()));
    }
}
