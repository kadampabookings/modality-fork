package one.modality.ecommerce.payment.spi.impl.server;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.spi.ConsoleProvider;
import dev.webfx.platform.service.SingleServiceProvider;
import dev.webfx.stack.session.state.SystemUserId;
import dev.webfx.stack.session.token.SignedToken;

import one.modality.ecommerce.payment.InitiatePaymentArgument;
import one.modality.ecommerce.payment.PaymentAllocation;
import one.modality.ecommerce.payment.PaymentFormType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Completing or cancelling a payment by naming its id (2026-12-13): the caller must show the token initiatePayment
 * returned for that payment, and a client never cancels a payment that succeeded.
 *
 * <p>Both rules refuse since 2026-12-29 (PAYMENT_TOKEN_ENFORCING, PAYMENT_START_SCOPE_ENFORCING): what is asserted is
 * the refusal and what it logs. The arms that need a database (a cart's bookings, a member's own) are read from the source.
 * No test framework — runs from main() and exits non-zero on failure.
 */
public class PaymentChangeGuardCheck {

    static int pass = 0, fail = 0;
    static final List<String> LOG = new ArrayList<>();

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    static String lastLog() {
        return LOG.isEmpty() ? null : LOG.get(LOG.size() - 1);
    }

    static Future<Object> judge(String action, Object payment, String token) {
        LOG.clear();
        return ServerPaymentServiceProvider.refuseIfNotThePayer(action, payment, token);
    }

    /** Whether the call was refused with the error the browser knows, rather than served (null) or failed otherwise. */
    static boolean isRefused(Future<?> outcome) {
        return outcome != null && outcome.failed() && String.valueOf(outcome.cause()).contains("[NotAuthorizedError]");
    }

    /** A payment start by a caller with no session. */
    static Future<?> startWithNoSession(PaymentAllocation... allocations) {
        LOG.clear();
        return new ServerPaymentServiceProvider().initiatePayment(new InitiatePaymentArgument(
            1000, allocations, null, PaymentFormType.EMBEDDED, true, true, null, null, null));
    }

    public static void main(String[] args) throws Exception {
        SingleServiceProvider.registerServiceProvider(ConsoleProvider.class, new ConsoleProvider() {
            @Override public void log(String message) { LOG.add(message); }
        });
        SignedToken.setKeys(List.of("a-test-signing-key-of-at-least-32-bytes".getBytes()));
        String token = ResumePaymentToken.mint(101001);

        System.out.println("the payer:");
        check("with its own token, served and not logged", judge("cancel", 101001, token) == null && LOG.isEmpty());
        check("the id arriving as a Long off the wire still matches", judge("complete", 101001L, token) == null && LOG.isEmpty());

        System.out.println("anyone else (refused, and logged):");
        check("no token: refused", isRefused(judge("cancel", 101001, null)));
        check("  logged REFUSED with the reason", lastLog() != null && lastLog().contains("🛡 REFUSED a payment cancel")
                                                      && lastLog().contains("NO_TOKEN"));
        check("  and whether there was a session", String.valueOf(lastLog()).endsWith("— no session"));
        check("another payment's token: refused, logged OTHER_PAYMENT", isRefused(judge("cancel", 101002, token))
                                                              && lastLog() != null && lastLog().contains("OTHER_PAYMENT"));
        check("  and the log never carries the token", !String.valueOf(lastLog()).contains(token));
        check("a made-up token: refused, logged FORGED", isRefused(judge("complete", 101001, "x.y"))
                                                && lastLog() != null && lastLog().contains("FORGED"));

        System.out.println("starting a payment with no session and no cart:");
        check("on someone's booking: refused", isRefused(startWithNoSession(new PaymentAllocation(5001, 1000))));
        check("  logged with the booking and the missing session", lastLog() != null
              && lastLog().contains("🛡 REFUSED a payment start: bookings [5001]") && lastLog().endsWith("— no session"));
        check("naming no booking: refused", isRefused(startWithNoSession()));

        System.out.println("the server's own callers:");
        Future<Object> asSystem = SystemUserId.SYSTEM.callAndReturn(() -> judge("cancel", 101001, null));
        check("a gateway or job on the thread is not judged", asSystem == null && LOG.isEmpty());

        System.out.println("from the source (the arms this run cannot reach):");
        String source = readSource();
        if (source == null)
            System.out.println("  (source not found: run from the aggregate root or modality-fork)");
        else {
            check("the token rule enforces", source.contains("static final boolean PAYMENT_TOKEN_ENFORCING = true;"));
            check("enforcing refuses with a NotAuthorizedError",
                  source.contains("? Future.failedFuture(\"[NotAuthorizedError] This payment cannot be changed from here\")"));
            check("completePayment asks it", source.contains("refuseIfNotThePayer(\"complete\", argument.paymentPrimaryKey(), argument.paymentToken())"));
            check("cancelPayment asks it", source.contains("refuseIfNotThePayer(\"cancel\", argument.paymentPrimaryKey(), argument.paymentToken())"));
            check("cancelPayment is the client cancellation that refuses a successful payment",
                  source.contains("argument.paymentPrimaryKey(), explicit, argument.formType(), argument.paymentMethod()),\n                true);"));
            check("the gateways' status updates are not", source.contains("return updatePaymentStatusImpl(argument, false).mapEmpty();"));
            check("the payment start rule enforces", source.contains("static final boolean PAYMENT_START_SCOPE_ENFORCING = true;"));
            check("a payment start passes the cart the client presents",
                  source.contains("checkCallerMayPayBookings(argument.paymentAllocations(), argument.cartUuid())"));
            check("a cart holding every booking settles it before any refusal is logged",
                  source.indexOf("result.getRowCount() == documentIds.size()\n                ? Future.succeededFuture()\n                : scopeRefusal")
                  > 0);
            check("the scope check only answers a reason; it never logs",
                  !between(source, "private static Future<String> scopeRefusalFor", "static String cartBookingsDql").contains("paymentStartRefused("));
            check("the refusal reads the payment's success before writing",
                  source.contains("if (clientCancellation && Booleans.isTrue(x.isSuccessful())) {"));
        }

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }

    static String between(String text, String from, String to) {
        int a = text.indexOf(from), b = a < 0 ? -1 : text.indexOf(to, a);
        return a < 0 || b < 0 ? "MISSING paymentStartRefused(" : text.substring(a, b);
    }

    static String readSource() {
        String path = "modality-ecommerce/modality-ecommerce-payment-server/src/main/java/"
                      + "one/modality/ecommerce/payment/spi/impl/server/ServerPaymentServiceProvider.java";
        for (String root : new String[] { "", "modality-fork/", "../../" }) {
            try {
                return Files.readString(Path.of(root + path));
            } catch (java.io.IOException ignored) {
            }
        }
        return null;
    }
}
