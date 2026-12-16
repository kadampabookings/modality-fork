package one.modality.crm.server.person;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

/**
 * Removes the caller's device from push notifications, with everything it was subscribed to, given the endpoint its
 * browser holds (see {@link PushDeviceRules} for why the endpoint is the proof).
 *
 * <p>Argument: {@code [endpoint]}. Reply: true, whether or not a row had it: an endpoint nobody registered needs no
 * removal, and the answer says nothing about which exist.
 *
 * @author Claude Code
 */
public final class RemovePushDeviceEndpoint extends AsyncFunctionBusCallEndpoint<Object, Boolean> {

    /** The bus address - mirrored in the shared push-notifications module (push-device-service.ts). */
    public static final String REMOVE_PUSH_DEVICE_ADDRESS = "modality/service/push/removeDevice";

    public RemovePushDeviceEndpoint() {
        super(REMOVE_PUSH_DEVICE_ADDRESS, argument -> {
            String endpoint = PushSubscriptionIdEndpoint.endpoint(argument);
            Object callerUserId = StateAccessor.getUserId(ThreadLocalStateHolder.getThreadLocalState());
            return MemberSessionGuard.whenCallerIsVerifiedMember((personId, accountId) ->
                endpoint == null ? MemberSessionGuard.refused()
                    : PushDeviceRules.remove(endpoint, callerUserId).map(ignored -> true)
                        .recover(error -> SubscribePushDeviceEndpoint.failed("removal", accountId, error)));
        });
    }
}
