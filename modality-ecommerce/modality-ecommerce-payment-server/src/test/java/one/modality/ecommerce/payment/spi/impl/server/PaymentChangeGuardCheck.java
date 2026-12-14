package one.modality.ecommerce.payment.spi.impl.server;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.spi.ConsoleProvider;
import dev.webfx.platform.service.SingleServiceProvider;
import dev.webfx.stack.session.state.SystemUserId;
import dev.webfx.stack.session.token.SignedToken;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Completing or cancelling a payment by naming its id (2026-12-13): the caller must show the token initiatePayment
 * returned for that payment, and a client never cancels a payment that succeeded.
 *
 * <p>The token rule is watched first (PAYMENT_TOKEN_ENFORCING false), so what is asserted is what it logs and that
 * it serves; the switch's refusing arm is asserted from the source, since the constant cannot be flipped from here.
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

    public static void main(String[] args) throws Exception {
        SingleServiceProvider.registerServiceProvider(ConsoleProvider.class, new ConsoleProvider() {
            @Override public void log(String message) { LOG.add(message); }
        });
        SignedToken.setKeys(List.of("a-test-signing-key-of-at-least-32-bytes".getBytes()));
        String token = ResumePaymentToken.mint(101001);

        System.out.println("the payer:");
        check("with its own token, served and not logged", judge("cancel", 101001, token) == null && LOG.isEmpty());
        check("the id arriving as a Long off the wire still matches", judge("complete", 101001L, token) == null && LOG.isEmpty());

        System.out.println("anyone else (watching, so served — and logged):");
        check("no token: served while watching", judge("cancel", 101001, null) == null);
        check("  logged WOULD REFUSE with the reason", lastLog() != null && lastLog().contains("WOULD REFUSE a payment cancel")
                                                      && lastLog().contains("NO_TOKEN"));
        check("  and whether there was a session", String.valueOf(lastLog()).endsWith("— no session"));
        check("another payment's token: logged OTHER_PAYMENT", judge("cancel", 101002, token) == null
                                                              && lastLog() != null && lastLog().contains("OTHER_PAYMENT"));
        check("  and the log never carries the token", !String.valueOf(lastLog()).contains(token));
        check("a made-up token: logged FORGED", judge("complete", 101001, "x.y") == null
                                                && lastLog() != null && lastLog().contains("FORGED"));

        System.out.println("the server's own callers:");
        Future<Object> asSystem = SystemUserId.SYSTEM.callAndReturn(() -> judge("cancel", 101001, null));
        check("a gateway or job on the thread is not judged", asSystem == null && LOG.isEmpty());

        System.out.println("from the source (the arms this run cannot reach):");
        String source = readSource();
        if (source == null)
            System.out.println("  (source not found: run from the aggregate root or modality-fork)");
        else {
            check("watching, for now", source.contains("static final boolean PAYMENT_TOKEN_ENFORCING = false;"));
            check("enforcing refuses with a NotAuthorizedError",
                  source.contains("? Future.failedFuture(\"[NotAuthorizedError] This payment cannot be changed from here\")"));
            check("completePayment asks it", source.contains("refuseIfNotThePayer(\"complete\", argument.paymentPrimaryKey(), argument.paymentToken())"));
            check("cancelPayment asks it", source.contains("refuseIfNotThePayer(\"cancel\", argument.paymentPrimaryKey(), argument.paymentToken())"));
            check("cancelPayment is the client cancellation that refuses a successful payment",
                  source.contains("argument.paymentPrimaryKey(), explicit, argument.formType(), argument.paymentMethod()),\n                true);"));
            check("the gateways' status updates are not", source.contains("return updatePaymentStatusImpl(argument, false).mapEmpty();"));
            check("a payment start is watched, for now", source.contains("static final boolean PAYMENT_START_SCOPE_ENFORCING = false;"));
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
