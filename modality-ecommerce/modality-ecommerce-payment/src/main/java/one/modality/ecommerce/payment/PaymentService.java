package one.modality.ecommerce.payment;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.platform.service.SingleServiceProvider;
import one.modality.ecommerce.payment.spi.PaymentServiceProvider;

import java.util.Map;
import java.util.ServiceLoader;

/**
 * @author Bruno Salmon
 */
public final class PaymentService {

    /**
     * The opening words of the failure {@link #updatePaymentStatus} answers when the payment row it was
     * asked to change is not there, and the mark a gateway webhook handler matches to tell that apart
     * from a transient fault.
     *
     * <p><b>Why a message and not an exception type.</b> The handlers already classify by message
     * ({@code ex.getMessage().contains("No referenceId was found")}), and one idiom that everybody reads
     * beats two. A constant rather than three typed literals: the producer and both consumers are in
     * different modules, and a literal that drifts fails SILENTLY — the webhook answers 500 again and the
     * classification quietly stops working, which is the failure this was introduced to prevent.
     *
     * <p><b>Why it must stay a permanent verdict.</b> A 500 asks the gateway to retry, and this condition
     * does not heal: the row will still be missing on the fifth delivery and the fiftieth. See the
     * {@code No referenceId} precedent in {@code SquareRestApiJob}, where an expected outcome logged at
     * ERROR reached 363 lines a day and 92% of the error channel, burying 180 genuine authorization
     * failures behind it.
     */
    public static final String PAYMENT_ROW_NOT_UPDATED = "Payment row not updated";

    private static PaymentServiceProvider getProvider() {
        return SingleServiceProvider.getProvider(PaymentServiceProvider.class, () -> ServiceLoader.load(PaymentServiceProvider.class));
    }

    public static Future<GetPaymentMethodsResult> getPaymentMethods(GetPaymentMethodsArgument argument) {
        return getProvider().getPaymentMethods(argument);
    }

    public static Future<InitiatePaymentResult> initiatePayment(InitiatePaymentArgument argument) {
        return getProvider().initiatePayment(argument);
    }

    public static Future<CompletePaymentResult> completePayment(CompletePaymentArgument argument) {
        return getProvider().completePayment(argument);
    }

    public static Future<CancelPaymentResult> cancelPayment(CancelPaymentArgument argument) {
        return getProvider().cancelPayment(argument);
    }

    public static Future<ResumePaymentResult> resumePayment(ResumePaymentArgument argument) {
        return getProvider().resumePayment(argument);
    }

    public static Future<QueryResult> loadCartBookings(LoadCartBookingsArgument argument) {
        return getProvider().loadCartBookings(argument);
    }

    /** How many bookings a cart holds and how many are cancelled; takes the same cart-uuid argument. */
    public static Future<QueryResult> loadCartSummary(LoadCartBookingsArgument argument) {
        return getProvider().loadCartSummary(argument);
    }

    // Internal server-side method only (no serialization support)

    public static Future<Map<String, String>> loadPaymentGatewayParameters(Object paymentId, boolean live) {
        return getProvider().loadPaymentGatewayParameters(paymentId, live);
    }

    public static Future<Void> updatePaymentStatus(UpdatePaymentStatusArgument argument) {
        return getProvider().updatePaymentStatus(argument);
    }

}
