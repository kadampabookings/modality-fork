package one.modality.crm.server.person;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

/**
 * Subscribes the caller's device to push notifications: creates or refreshes its {@code push_subscription} row, found
 * by the endpoint the browser holds, and adds what it wants to hear about (see {@link PushDeviceRules}).
 *
 * <p>Argument: {@code [key, value, key, value, ...]} with {@code endpoint}, {@code p256dhKey}, {@code authKey} and
 * {@code context}, and optionally {@code lang}, {@code timezone}, {@code displayMode}, {@code appTimestamp},
 * {@code userAgent}, {@code vapidPublicKey}, {@code email}, {@code document}, {@code event}, {@code organization}.
 * Reply: true.
 *
 * <p><b>Who may ask.</b> A verified member ({@link MemberSessionGuard}), as for the id lookup the front office made
 * before this existed, so nobody is newly refused. The person subscribed is the session's.
 *
 * @author Claude Code
 */
public final class SubscribePushDeviceEndpoint extends AsyncFunctionBusCallEndpoint<Object, Boolean> {

    /** The bus address - mirrored in the shared push-notifications module (push-device-service.ts). */
    public static final String SUBSCRIBE_PUSH_DEVICE_ADDRESS = "modality/service/push/subscribeDevice";

    public SubscribePushDeviceEndpoint() {
        super(SUBSCRIBE_PUSH_DEVICE_ADDRESS, argument -> {
            PushDeviceRules.Subscription subscription = PushDeviceRules.subscriptionOf(argument);
            // Read on the caller's thread: the state is restored after the synchronous part of the call.
            Object callerUserId = StateAccessor.getUserId(ThreadLocalStateHolder.getThreadLocalState());
            return MemberSessionGuard.whenCallerIsVerifiedMember((personId, accountId) ->
                subscription == null ? MemberSessionGuard.refused()
                    : PushDeviceRules.isAllowed(subscription, personId, accountId)
                        .compose(allowed -> allowed
                            ? PushDeviceRules.subscribe(subscription, personId, callerUserId).map(ignored -> true)
                                .recover(error -> failed("subscribe", accountId, error))
                            : MemberSessionGuard.refused()));
        });
    }

    /** Names the account and the kind of failure only: a constraint message could carry the endpoint or the address. */
    static Future<Boolean> failed(String operation, Object accountId, Throwable error) {
        Console.log("Push device " + operation + " failed for account " + accountId + ": " + error.getClass().getSimpleName());
        return Future.failedFuture("The notification settings could not be saved");
    }
}
