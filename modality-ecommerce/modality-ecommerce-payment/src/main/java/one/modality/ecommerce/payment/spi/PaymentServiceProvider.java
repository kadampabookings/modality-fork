package one.modality.ecommerce.payment.spi;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryResult;
import one.modality.ecommerce.payment.*;

import java.util.Map;

public interface PaymentServiceProvider {

    Future<GetPaymentMethodsResult> getPaymentMethods(GetPaymentMethodsArgument argument);

    Future<InitiatePaymentResult> initiatePayment(InitiatePaymentArgument argument);

    Future<CompletePaymentResult> completePayment(CompletePaymentArgument argument);

    Future<CancelPaymentResult> cancelPayment(CancelPaymentArgument argument);

    Future<ResumePaymentResult> resumePayment(ResumePaymentArgument argument);

    Future<QueryResult> loadCartBookings(LoadCartBookingsArgument argument);

    Future<QueryResult> loadCartSummary(LoadCartBookingsArgument argument);

    // Internal server-side method only (no serialisation support)

    Future<Map<String, String>> loadPaymentGatewayParameters(Object paymentId, boolean live);

    Future<Void> updatePaymentStatus(UpdatePaymentStatusArgument argument);

}
