package one.modality.ecommerce.payment.server.gateway;

import java.time.Instant;
import java.util.Map;

/**
 * What a gateway gets to find out what happened to a payment recorded with
 * {@link GatewayCompletePaymentResult#UNKNOWN_OUTCOME_STATUS}.
 *
 * @param isLive            the environment the charge was sent to
 * @param accountParameters the gateway account parameters (server-side configuration, never from the client)
 * @param amount            the payment amount, in cents
 * @param gatewayResponse   what the gateway stored with the unknown outcome ({@link GatewayCompletePaymentResult#unknownOutcome})
 * @param recordedAt        when the payment was recorded (the money transfer date), or null if unknown
 *
 * @author Claude Code
 */
public record GatewayResolvePaymentArgument(
    boolean isLive,
    Map<String, String> accountParameters,
    long amount,
    String gatewayResponse,
    Instant recordedAt
) {

    public String getAccountParameter(String key) {
        return accountParameters.get(key);
    }
}
