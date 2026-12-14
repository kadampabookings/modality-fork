package one.modality.ecommerce.payment;

/**
 * @param paymentPrimaryKey PK of the generated payment in the database (MoneyTransfer in Modality)
 * @param paymentToken      the token {@link InitiatePaymentResult#resumeToken()} returned for this payment, proving the
 *                          caller started it; null from a client that predates it (see the server's
 *                          PAYMENT_TOKEN_ENFORCING)
 *
 * @author Bruno Salmon
 */
public record CompletePaymentArgument(
    Object paymentPrimaryKey,
    boolean isLive,
    String gatewayName,
    String gatewayCompletePaymentPayload,
    String paymentToken
) { }
