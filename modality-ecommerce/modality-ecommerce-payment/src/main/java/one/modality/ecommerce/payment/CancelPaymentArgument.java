package one.modality.ecommerce.payment;

/**
 * @param paymentPrimaryKey          primary key of the {@link one.modality.base.shared.entities.MoneyTransfer} to cancel
 * @param isExplicitUserCancellation true = user pressed a Cancel button, false = user didn't finalize the payment process (ex: closed the window, dismissed wallet sheet)
 * @param formType                   optional form type for the history-comment suffix; null = unknown
 * @param paymentMethod              optional payment method for the history-comment suffix (e.g. PAYPAL → " (PayPal)"); null = unknown
 * @param paymentToken               the token {@link InitiatePaymentResult#resumeToken()} returned for this payment: it
 *                                   proves the caller is the one who started it, since the id alone is a guessable
 *                                   sequential number. Null from a client that predates it (see the server's
 *                                   PAYMENT_TOKEN_ENFORCING)
 *
 * @author Bruno Salmon
 */
public record CancelPaymentArgument(
    Object paymentPrimaryKey,
    boolean isExplicitUserCancellation,
    PaymentFormType formType,
    PaymentMethod paymentMethod,
    String paymentToken
) { }
