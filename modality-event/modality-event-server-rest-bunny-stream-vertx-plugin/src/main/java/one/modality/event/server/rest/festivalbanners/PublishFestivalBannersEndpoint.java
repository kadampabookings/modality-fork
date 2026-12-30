package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import one.modality.crm.server.authn.gateway.shared.PlatformSuperAdminAccess;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

/**
 * Copies the named festivals' banners from the designers' feed to our storage and publishes them to the home page
 * ({@link FestivalBannerService#publish}). Platform super administrators on a back-office session that presented a
 * second factor, re-checked on every call. A read-only session (a device login, a support view) is refused here: this
 * writes to the storage and never meets the SQL submit layer that otherwise holds it to reading. The caller chooses festivals and dates; never an address to read or a name to write.
 */
public final class PublishFestivalBannersEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code FESTIVAL_BANNER_ADDRESSES}. */
    public static final String ADDRESS = "modality/service/festivalbanners/publish";

    public PublishFestivalBannersEndpoint() {
        super(ADDRESS, PublishFestivalBannersEndpoint::publish);
    }

    private static Future<String> publish(Object argument) {
        // First and synchronously: the caller's state does not outlive the asynchronous lookups of the next check
        if (RestrictedPrincipalRegistry.isCurrentUserRestricted()) {
            Console.log(FestivalBannerService.LOG_PREFIX + "publish refused: read-only session");
            return RouteAccessGuard.refused();
        }
        return PlatformSuperAdminAccess.whenPlatformSuperAdminWithFactor(FestivalBannerService.LOG_PREFIX, "publish",
            caller -> FestivalBannerService.publish(argument).onSuccess(published ->
                Console.log(FestivalBannerService.LOG_PREFIX + "published by person " + caller.personId() + ": " + published)));
    }
}
