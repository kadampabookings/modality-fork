package one.modality.ecommerce.payment;

/**
 * @param amount             The total amount to pay in cents.
 * @param paymentAllocations The payment allocations (which amount on which document).
 * @param paymentMethod      The specific payment method the user selected. Null means the gateway uses its default behaviour (shows all available methods). Only meaningful for embedded gateways that support multiple methods.
 * @param preferredFormType  Indicates the preferred payment form type (embedded or redirected).
 * @param favorSeamless      Indicates that the client would prefer a seamless integration of the web payment form rather than an HTML code in an iFrame. If the Gateway supports seamless integration, it will send a GatewayInitiatePaymentResult with seamless = true, and htmlContent will actually contain the script to execute in seamless mode.
 * @param isOriginOnHttps    Indicates that the client already runs on https. If not, gateway may prefer to run the payment form in a secure iFrame, even if the client asked for a seamless integration (favorSeamless = true).
 * @param cartUuid           The cart of the bookings being paid, when the caller holds it: proof that a caller with no
 *                           session (a guest checking out) or one whose read scope does not reach these bookings (a
 *                           cart link opened while signed in) is paying its own cart. Null when it has none.
 * @author Bruno Salmon
 */
public record InitiatePaymentArgument(
    int amount,
    PaymentAllocation[] paymentAllocations,
    PaymentMethod paymentMethod,
    PaymentFormType preferredFormType,
    // The following fields are used only for embedded payments
    boolean favorSeamless,
    boolean isOriginOnHttps,
    // The following fields are used only for redirected payments
    String returnUrl,
    String cancelUrl,
    String cartUuid
) { }
