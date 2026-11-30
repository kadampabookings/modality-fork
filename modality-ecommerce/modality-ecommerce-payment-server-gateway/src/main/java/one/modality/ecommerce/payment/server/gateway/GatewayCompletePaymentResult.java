package one.modality.ecommerce.payment.server.gateway;

import one.modality.ecommerce.payment.PaymentFailureReason;
import one.modality.ecommerce.payment.PaymentStatus;

/**
 * @author Bruno Salmon
 */
public record GatewayCompletePaymentResult(
    String gatewayResponse,
    String gatewayTransactionRef,
    String gatewayStatus,
    PaymentStatus paymentStatus,
    PaymentFailureReason failureReason
) {

    /**
     * The {@code gatewayStatus} prefix of a payment whose outcome is not known: the charge request may have reached
     * the gateway, but no usable answer came back (a timeout, a dropped connection, an unreadable reply, or the
     * gateway reporting a duplicate of an earlier request). The card may or may not have been charged, so the payment
     * is recorded PENDING, never FAILED - a FAILED payment can be paid again, which would charge twice. It stays
     * PENDING until {@link PaymentGateway#resolveUnknownOutcome} finds out what happened.
     *
     * <p>Stored in {@code money_transfer.status} as {@code unknown-outcome:live} or {@code unknown-outcome:test}, so
     * the payment can later be looked up in the same gateway environment it was sent to.
     */
    public static final String UNKNOWN_OUTCOME_STATUS = "unknown-outcome";

    /**
     * @param live            the gateway environment the charge was sent to
     * @param gatewayResponse what the gateway needs later to look the transaction up (stored in
     *                        {@code money_transfer.gateway_response} and handed back to
     *                        {@link PaymentGateway#resolveUnknownOutcome}). It must hold no personal data and no
     *                        credential.
     */
    public static GatewayCompletePaymentResult unknownOutcome(boolean live, String gatewayResponse) {
        return new GatewayCompletePaymentResult(gatewayResponse, null, unknownOutcomeStatus(live), PaymentStatus.PENDING, null);
    }

    public static String unknownOutcomeStatus(boolean live) {
        return UNKNOWN_OUTCOME_STATUS + (live ? ":live" : ":test");
    }

    public static boolean isUnknownOutcomeStatus(String gatewayStatus) {
        return gatewayStatus != null && gatewayStatus.startsWith(UNKNOWN_OUTCOME_STATUS + ":");
    }

    /** Only meaningful when {@link #isUnknownOutcomeStatus} is true. */
    public static boolean isLiveUnknownOutcomeStatus(String gatewayStatus) {
        return (UNKNOWN_OUTCOME_STATUS + ":live").equals(gatewayStatus);
    }
}
