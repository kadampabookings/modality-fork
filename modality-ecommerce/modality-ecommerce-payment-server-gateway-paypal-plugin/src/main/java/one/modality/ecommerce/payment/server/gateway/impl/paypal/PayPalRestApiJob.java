package one.modality.ecommerce.payment.server.gateway.impl.paypal;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.boot.spi.ApplicationJob;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.http.HttpResponseStatus;
import dev.webfx.platform.util.vertx.VertxInstance;
import dev.webfx.platform.util.Booleans;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.orm.entity.UpdateStore;
import dev.webfx.stack.session.state.SystemUserId;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import one.modality.base.shared.entities.GatewayParameter;
import one.modality.base.shared.entities.MoneyTransfer;
import one.modality.ecommerce.payment.PaymentFormType;
import one.modality.ecommerce.payment.PaymentService;
import one.modality.ecommerce.payment.PaymentStatus;
import one.modality.ecommerce.payment.UpdatePaymentStatusArgument;
import one.modality.ecommerce.payment.server.gateway.GatewayCompletePaymentResult;
import one.modality.ecommerce.payment.server.gateway.impl.util.RestApiOneTimeHtmlResponsesCache;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookRequestOrigin;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookVerificationOutcome;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookPayloadLog;

import java.util.HashMap;
import java.util.Map;

/**
 * Registers Vert.x routes for PayPal webhook notifications and handles incoming events.
 *
 * <p>Handled event types:
 * <ul>
 *   <li>{@code PAYMENT.CAPTURE.COMPLETED} / {@code PAYMENT.CAPTURE.DENIED} — looks up the
 *       {@link MoneyTransfer} by {@code transactionRef} (capture ID) and updates its status.</li>
 *   <li>{@code CHECKOUT.ORDER.COMPLETED} — looks up the payment by our internal payment ID
 *       (stored as {@code reference_id} on the PayPal purchase unit) and updates its status,
 *       also recording the capture ID as {@code transactionRef} if not yet set.</li>
 * </ul>
 *
 * <p>Webhook URLs to register in the PayPal Developer Dashboard:
 * <ul>
 *   <li>Live:    {@code https://<host>/payment/paypal/live/webhook}</li>
 *   <li>Sandbox: {@code https://<host>/payment/paypal/sandbox/webhook}</li>
 * </ul>
 *
 * @author Bruno Salmon
 */
public final class PayPalRestApiJob implements ApplicationJob {

    static final String PAYPAL_LOAD_FORM_ENDPOINT        = "/payment/paypal/loadPaymentForm/:htmlCacheKey";
    static final String PAYPAL_LIVE_RETURN_ENDPOINT      = "/payment/paypal/live/return/:moneyTransferId";
    static final String PAYPAL_SANDBOX_RETURN_ENDPOINT   = "/payment/paypal/sandbox/return/:moneyTransferId";
    static final String PAYPAL_LIVE_CANCEL_ENDPOINT      = "/payment/paypal/live/cancel/:moneyTransferId";
    static final String PAYPAL_SANDBOX_CANCEL_ENDPOINT   = "/payment/paypal/sandbox/cancel/:moneyTransferId";
    static final String PAYPAL_LIVE_WEBHOOK_ENDPOINT     = "/payment/paypal/live/webhook";
    static final String PAYPAL_SANDBOX_WEBHOOK_ENDPOINT  = "/payment/paypal/sandbox/webhook";

    private static final SystemUserId PAYPAL_HISTORY_USER_ID = new SystemUserId(PayPalPaymentGateway.GATEWAY_NAME);

    @Override
    public void onInit() {
        Router router = VertxInstance.getHttpRouter();

        /*====================================== EMBED PAYMENT FORM REST API =========================================*/

        router.route(PAYPAL_LOAD_FORM_ENDPOINT)
            .handler(ctx -> {
                String cacheKey = ctx.pathParam("htmlCacheKey");
                String html = RestApiOneTimeHtmlResponsesCache.getOneTimeHtmlResponse(cacheKey);
                if (html != null)
                    ctx.response()
                        .putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=UTF-8")
                        // The form embeds the gateway's client secret for this payment and the payer's billing
                        // details, so it must not sit in the browser cache after the payment
                        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
                        .end(html);
                else
                    ctx.response()
                        .setStatusCode(HttpResponseStatus.BAD_REQUEST_400)
                        .end("No value for that cache key"); // not echoing the key back
            });

        /*======================================= RETURN URL REST API ================================================*/
        // PayPal redirects the browser here after the user approves the payment (redirect flow).
        // We capture the order server-side, update the DB, then redirect to the React resume page.

        router.route(PAYPAL_LIVE_RETURN_ENDPOINT)
            .handler(ctx -> handleReturnUrl(ctx, true));

        router.route(PAYPAL_SANDBOX_RETURN_ENDPOINT)
            .handler(ctx -> handleReturnUrl(ctx, false));

        router.route(PAYPAL_LIVE_CANCEL_ENDPOINT)
            .handler(ctx -> handleCancelUrl(ctx, true));

        router.route(PAYPAL_SANDBOX_CANCEL_ENDPOINT)
            .handler(ctx -> handleCancelUrl(ctx, false));

        /*======================================== WEBHOOK REST API ================================================*/

        router.route(PAYPAL_LIVE_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create())
            .handler(ctx -> handleWebhook(ctx, true));

        router.route(PAYPAL_SANDBOX_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create())
            .handler(ctx -> handleWebhook(ctx, false));

        // Loads the webhook ids into memory and keeps them fresh. A timer, never the request path:
        // this endpoint is unauthenticated, so anything a request can trigger, anyone can trigger
        // (see WebhookSecretSnapshot, and PayPalWebhookVerifier on why the postback was rejected).
        PayPalWebhookVerifier.startPeriodicRefresh();
    }

    /**
     * Handles the PayPal redirect return: PayPal redirects the buyer's browser here (with
     * {@code ?token=ORDER_ID}) after they approve the payment on the PayPal site.
     *
     * <ol>
     *   <li>Capture the approved order via the PayPal Orders API.</li>
     *   <li>Update the {@link MoneyTransfer} status in the database.</li>
     *   <li>HTTP 302 redirect to the original React resume-payment URL (stored in
     *       {@link PayPalPaymentGateway#REACT_RETURN_URL_CACHE} at initiation time).</li>
     * </ol>
     */
    private static void handleReturnUrl(RoutingContext ctx, boolean live) {
        String moneyTransferId = ctx.pathParam("moneyTransferId");
        String paypalOrderId   = ctx.request().getParam("token");
        String logPrefix       = "[PayPal] " + (live ? "Live" : "Sandbox") + " return handler - ";
        Console.log(logPrefix + "moneyTransferId=" + moneyTransferId + ", paypalOrderId=" + paypalOrderId);

        // Retrieve the React resume-payment URL that was cached when the payment was initiated.
        String reactReturnUrl = PayPalPaymentGateway.REACT_RETURN_URL_CACHE.remove(moneyTransferId);
        if (reactReturnUrl == null) {
            // Rare edge case (e.g. server restart between initiation and return). Derive a best-effort
            // URL from the request origin and hope the app uses browser-history routing (no hash).
            String origin = extractOriginFromAbsoluteUri(ctx.request().absoluteURI());
            reactReturnUrl = origin != null ? origin + "/resume-payment/" + moneyTransferId : "/";
            Console.warn(logPrefix + "No cached React return URL for moneyTransferId=" + moneyTransferId
                + " — falling back to derived URL: " + reactReturnUrl);
        }

        if (paypalOrderId == null) {
            Console.warn(logPrefix + "No 'token' query param — redirecting to React URL without capture");
            redirectTo(ctx, reactReturnUrl);
            return;
        }

        Object paymentPk   = Numbers.toShortestNumber(moneyTransferId);
        String apiBaseUrl  = live ? PayPalPaymentGateway.PAYPAL_LIVE_API_BASE_URL
                                  : PayPalPaymentGateway.PAYPAL_SANDBOX_API_BASE_URL;
        final String finalReactReturnUrl = reactReturnUrl;

        loadPaymentGatewayParameters(paymentPk, live)
            .compose(parameters -> {
                String clientId     = parameters.get("client_id");
                String clientSecret = parameters.get("client_secret");
                if (clientId == null || clientSecret == null)
                    return Future.failedFuture("Missing PayPal credentials in gateway parameters for payment " + paymentPk);
                return PayPalPaymentGateway.getAccessToken(apiBaseUrl, clientId, clientSecret)
                    .compose(accessToken -> PayPalPaymentGateway.captureOrder(apiBaseUrl, accessToken, paypalOrderId));
            })
            .compose((GatewayCompletePaymentResult captureResult) -> {
                boolean pending    = captureResult.paymentStatus().isPending();
                boolean successful = captureResult.paymentStatus().isSuccessful();
                Console.log(logPrefix + "Capture result: status=" + captureResult.paymentStatus()
                    + ", transactionRef=" + captureResult.gatewayTransactionRef());
                // The order says which payment it was created for. Until this check nobody read it
                // back, so the payment credited was whichever one the URL named.
                String mismatch = orderPaymentMismatch(captureResult.gatewayResponse(), moneyTransferId, logPrefix);
                if (mismatch != null) {
                    Console.log("\uD83D\uDEE1 REFUSED a payment capture: " + mismatch);
                    return Future.failedFuture("[PaymentOrderMismatchError] " + mismatch);
                }
                return PAYPAL_HISTORY_USER_ID.callAndReturn(() ->
                    PaymentService.updatePaymentStatus(
                        UpdatePaymentStatusArgument.createCapturedStatusArgument(
                            paymentPk,
                            captureResult.gatewayResponse(),
                            captureResult.gatewayTransactionRef(),
                            captureResult.gatewayStatus(),
                            pending,
                            successful,
                            PaymentFormType.REDIRECTED, null))
                );
            })
            .onComplete(ar -> {
                if (ar.failed())
                    Console.error(logPrefix + "Error during return handler processing", ar.cause());
                // Always redirect to React regardless of capture outcome — React will show the
                // appropriate status by querying the database.
                redirectTo(ctx, finalReactReturnUrl);
            });
    }

    /**
     * Handles the PayPal cancel redirect: PayPal redirects the buyer's browser here when they
     * click "Cancel and return to store" on the PayPal hosted checkout page.
     *
     * <ol>
     *   <li>Mark the {@link MoneyTransfer} as explicitly cancelled in the database.</li>
     *   <li>HTTP 302 redirect to the original React cancel URL (stored in
     *       {@link PayPalPaymentGateway#REACT_CANCEL_URL_CACHE} at initiation time).</li>
     * </ol>
     */
    private static void handleCancelUrl(RoutingContext ctx, boolean live) {
        String moneyTransferId = ctx.pathParam("moneyTransferId");
        String logPrefix       = "[PayPal] " + (live ? "Live" : "Sandbox") + " cancel handler - ";
        Console.log(logPrefix + "moneyTransferId=" + moneyTransferId);

        String reactCancelUrl = PayPalPaymentGateway.REACT_CANCEL_URL_CACHE.remove(moneyTransferId);
        if (reactCancelUrl == null) {
            String origin = extractOriginFromAbsoluteUri(ctx.request().absoluteURI());
            reactCancelUrl = origin != null ? origin + "/orders" : "/";
            Console.warn(logPrefix + "No cached React cancel URL for moneyTransferId=" + moneyTransferId
                + " — falling back to derived URL: " + reactCancelUrl);
        }

        Object paymentPk             = Numbers.toShortestNumber(moneyTransferId);
        final String finalReactCancelUrl = reactCancelUrl;

        refuseCancelOfSuccessfulPayment(paymentPk, logPrefix)
            .compose(ignored -> PAYPAL_HISTORY_USER_ID.callAndReturn(() ->
                PaymentService.updatePaymentStatus(
                    UpdatePaymentStatusArgument.createCancelStatusArgument(paymentPk, true)))
            ).onComplete(ar -> {
                if (ar.failed())
                    Console.error(logPrefix + "Error cancelling payment " + paymentPk, ar.cause());
                redirectTo(ctx, finalReactCancelUrl);
            });
    }

    private static void redirectTo(RoutingContext ctx, String url) {
        ctx.response().setStatusCode(302).putHeader(HttpHeaders.LOCATION, url).end();
    }

    private static String extractOriginFromAbsoluteUri(String absoluteUri) {
        if (absoluteUri == null) return null;
        int schemeEnd = absoluteUri.indexOf("://");
        if (schemeEnd < 0) return null;
        int pathStart = absoluteUri.indexOf('/', schemeEnd + 3);
        return pathStart < 0 ? absoluteUri : absoluteUri.substring(0, pathStart);
    }

    /**
     * Loads PayPal gateway credentials ({@code client_id}, {@code client_secret}) for the given
     * payment. Mirrors {@code ServerPaymentServiceProvider.loadPaymentGatewayParameters()}.
     */
    private static Future<Map<String, String>> loadPaymentGatewayParameters(Object paymentId, boolean live) {
        return EntityStore.create()
            .<GatewayParameter>executeQuery(
                "select name,value from GatewayParameter where (account=(select toMoneyAccount from MoneyTransfer where id=$1) or account==null and lower(company.name)=lower((select lower(toMoneyAccount.gatewayCompany.name) from MoneyTransfer where id=$1))) and ($2 ? live : test) order by account nulls first",
                paymentId, live)
            .map(gpList -> {
                Map<String, String> parameters = new HashMap<>();
                gpList.forEach(gp -> parameters.put(gp.getName(), gp.getValue()));
                return parameters;
            });
    }

    /**
     * Verifies the delivery, records the outcome, then processes it regardless.
     *
     * <p>WARN-ONLY. Enforcement is a later stage, decided per money account after the payment has
     * been resolved — see docs/security/payment-webhook-authentication.md. Nothing here may start
     * refusing by accident.
     *
     * <p>The raw body is read before anything parses it, because the CRC32 inside PayPal's signed
     * string is taken over the bytes exactly as they arrived.
     */
    private static void handleWebhook(RoutingContext ctx, boolean live) {
        String rawBody = ctx.body().asString();
        PayPalWebhookVerifier.SignatureHeaders headers = new PayPalWebhookVerifier.SignatureHeaders(
            ctx.request().getHeader(PayPalWebhookVerifier.TRANSMISSION_ID_HEADER),
            ctx.request().getHeader(PayPalWebhookVerifier.TRANSMISSION_TIME_HEADER),
            ctx.request().getHeader(PayPalWebhookVerifier.TRANSMISSION_SIG_HEADER),
            ctx.request().getHeader(PayPalWebhookVerifier.CERT_URL_HEADER),
            ctx.request().getHeader(PayPalWebhookVerifier.AUTH_ALGO_HEADER));
        Future<WebhookVerificationOutcome> verification;
        try {
            verification = PayPalWebhookVerifier.verify(headers, rawBody, live);
        } catch (RuntimeException e) {
            // Warn-only must never be the reason an event goes unprocessed, so the invariant is
            // enforced here rather than reasoned about. Everything in the verifier returns a Future,
            // but the certificate fetch can still throw synchronously on a URL that java.net.URI
            // accepts and the HTTP client does not -- and that URL is chosen by the caller.
            Console.warn("[PayPal] webhook verify - threw before it could answer: " + e);
            verification = Future.succeededFuture(WebhookVerificationOutcome.ERROR);
        }
        verification
            .otherwise(e -> WebhookVerificationOutcome.ERROR) // a verifier that fails never blocks the event
            .onComplete(ar -> {
                logVerification(ar.succeeded() ? ar.result() : WebhookVerificationOutcome.ERROR, ctx, live);
                processWebhook(ctx, live);
            });
    }

    /**
     * One line per delivery, with what is known at verification time. The pair (result, source) is
     * what separates a wrong webhook id — which fails every delivery of a mode, all of them from
     * PayPal's own addresses — from a forgery, which is a handful against a background of VERIFIED.
     */
    private static void logVerification(WebhookVerificationOutcome outcome, RoutingContext ctx, boolean live) {
        String line = "[PayPal] " + (live ? "Live" : "Sandbox") + " webhook verify - result=" + outcome
            + " transmission=" + ctx.request().getHeader(PayPalWebhookVerifier.TRANSMISSION_ID_HEADER)
            + " source=" + WebhookRequestOrigin.of(
                ctx.request().headers().getAll("X-Forwarded-For"),
                ctx.request().remoteAddress() == null ? null : ctx.request().remoteAddress().hostAddress())
            + " config=" + PayPalWebhookVerifier.configurationDescription(live);
        if (outcome.isVerified())
            Console.log(line);
        else
            Console.warn(line);
    }

    private static void processWebhook(RoutingContext ctx, boolean live) {
        JsonObject vertxPayload;
        try {
            vertxPayload = ctx.body().asJsonObject();
        } catch (RuntimeException e) {
            // This parse used to sit directly in the route handler, where a DecodeException at least
            // reached the router. Verification moved it inside a Future callback, and a throw THERE is
            // caught by nobody: the response is never written and the caller waits out its timeout.
            // Introduced by this change, found by the security review, and the reason the guard exists
            // on both gateways now rather than only on Square.
            Console.warn("[PayPal] " + (live ? "Live" : "Sandbox") + " webhook - body is not JSON; answering 400");
            ctx.response().setStatusCode(HttpResponseStatus.BAD_REQUEST_400).end();
            return;
        }
        String textPayload = vertxPayload != null ? vertxPayload.encode() : ctx.body().asString();
        ReadOnlyAstObject payload = AST.createObject(vertxPayload);
        String logPrefix = "[PayPal] " + (live ? "Live" : "Sandbox") + " webhook - ";
        // The body is a card payment record: payer name, email, billing address, card last four.
        // CloudWatch is reached by no erasure routine, so only its shape is logged. See WebhookPayloadLog.
        Console.log(logPrefix + "Called with payload: " + WebhookPayloadLog.describe(textPayload));

        String eventType = AST.lookupString(payload, "event_type");
        Console.log(logPrefix + "event_type = " + eventType);

        Future<Void> result;
        switch (eventType != null ? eventType : "") {
            case "PAYMENT.CAPTURE.COMPLETED":
            case "PAYMENT.CAPTURE.DENIED":
                result = handleCaptureEvent(payload, textPayload, logPrefix);
                break;
            case "CHECKOUT.ORDER.COMPLETED":
                result = handleOrderCompletedEvent(payload, textPayload, logPrefix);
                break;
            default:
                Console.log(logPrefix + "Ignoring unmanaged event type: " + eventType);
                ctx.response().setStatusCode(HttpResponseStatus.OK_200).end();
                return;
        }

        result
            .onSuccess(v -> ctx.response().setStatusCode(HttpResponseStatus.OK_200).end())
            .onFailure(ex -> {
                String message = ex.getMessage() == null ? "" : ex.getMessage();
                if (message.contains(PaymentService.PAYMENT_ROW_NOT_UPDATED)) {
                    // PERMANENT, so 200 rather than 500. A 500 asks PayPal to redeliver, and this condition
                    // does not heal: the row will still be missing on the fifth delivery and the fiftieth.
                    // Logged at log level with the message's own detail -- the payment's primary key and
                    // which statement of the batch answered zero -- and no stack trace, because an expected
                    // outcome has nothing to diagnose. This handler had no such exemption at all; Square's
                    // has one, and its comment records what the missing one cost there.
                    Console.log(logPrefix + "⚠️ " + message);
                    ctx.response().setStatusCode(HttpResponseStatus.OK_200).end();
                } else {
                    Console.error(logPrefix + "An error occurred while processing the PayPal webhook", ex);
                    ctx.response().setStatusCode(HttpResponseStatus.INTERNAL_SERVER_ERROR_500).end();
                }
            });
    }

    /**
     * Handles {@code PAYMENT.CAPTURE.COMPLETED} and {@code PAYMENT.CAPTURE.DENIED}.
     *
     * <p>Looks up the payment by {@code transactionRef} (= capture ID stored by
     * {@link PayPalPaymentGateway#completePayment} when the front-office captured the order).
     * If the payment is not found by capture ID (e.g., the webhook arrived before the user
     * returned to the site), a warning is logged and the event is silently acknowledged — the
     * subsequent {@code CHECKOUT.ORDER.COMPLETED} event will handle it via reference_id.
     */
    private static Future<Void> handleCaptureEvent(ReadOnlyAstObject payload, String textPayload, String logPrefix) {
        String captureId     = AST.lookupString(payload, "resource.id");
        String captureStatus = AST.lookupString(payload, "resource.status");

        if (captureId == null) {
            Console.warn(logPrefix + "No resource.id found in capture event payload");
            return Future.succeededFuture();
        }

        return EntityStore.create()
            .<MoneyTransfer>executeQuery(
                "select pending,successful,status,gatewayResponse from MoneyTransfer where transactionRef = $1", captureId)
            .onFailure(e -> Console.error(logPrefix + "Failed to query MoneyTransfer by transactionRef=" + captureId, e))
            .compose(payments -> {
                if (payments.size() == 1)
                    return updatePaymentStatus(payments.get(0), captureId, captureStatus, textPayload, logPrefix);
                // Not found: completePayment may not have been called yet (race condition).
                // CHECKOUT.ORDER.COMPLETED will arrive shortly and handle it via reference_id.
                Console.warn(logPrefix + payments.size() + " payment(s) found for transactionRef=" + captureId);
                return Future.succeededFuture();
            });
    }

    /**
     * Handles {@code CHECKOUT.ORDER.COMPLETED}.
     *
     * <p>Extracts the {@code reference_id} set on the PayPal purchase unit during
     * {@link PayPalPaymentGateway#initiatePayment} (this equals our internal payment primary key)
     * and looks up the {@link MoneyTransfer} record directly by that ID.
     */
    private static Future<Void> handleOrderCompletedEvent(ReadOnlyAstObject payload, String textPayload, String logPrefix) {
        String orderStatus = AST.lookupString(payload, "resource.status");
        // Extract reference_id and capture ID from purchase_units[0] via string search,
        // because the AST API uses dot notation for objects only (not array indexing).
        String referenceId = extractReferenceIdFromOrderEvent(textPayload);
        String captureId   = extractCaptureIdFromOrderEvent(textPayload);

        if (referenceId == null) {
            Console.warn(logPrefix + "No purchase_units[0].reference_id found in CHECKOUT.ORDER.COMPLETED payload");
            return Future.succeededFuture();
        }

        Object paymentPk = Numbers.toShortestNumber(referenceId);
        String transactionRef = captureId != null ? captureId : AST.lookupString(payload, "resource.id");

        return EntityStore.create()
            .<MoneyTransfer>executeQuery(
                "select pending,successful,status,gatewayResponse from MoneyTransfer where id = $1", paymentPk)
            .onFailure(e -> Console.error(logPrefix + "Failed to query MoneyTransfer by id=" + paymentPk, e))
            .compose(payments -> {
                if (payments.size() == 1)
                    return updatePaymentStatus(payments.get(0), transactionRef, orderStatus, textPayload, logPrefix);
                Console.warn(logPrefix + payments.size() + " payment(s) found for id=" + paymentPk);
                return Future.succeededFuture();
            });
    }

    private static Future<Void> updatePaymentStatus(MoneyTransfer payment, String transactionRef,
                                                    String gatewayStatus, String textPayload,
                                                    String logPrefix) {
        PaymentStatus paymentStatus = PayPalPaymentGateway.mapPayPalCaptureStatusToPaymentStatus(gatewayStatus);
        boolean pending    = paymentStatus.isPending();
        boolean successful = paymentStatus.isSuccessful();
        Object paymentPk   = payment.getPrimaryKey();

        // Skip status update if nothing changed; only refresh the stored gateway response.
        if (payment.isPending() == pending && payment.isSuccessful() == successful
                && gatewayStatus != null && gatewayStatus.equals(payment.getStatus())) {
            UpdateStore updateStore = UpdateStore.createAbove(payment.getStore());
            MoneyTransfer updatable = updateStore.updateEntity(payment);
            updatable.setGatewayResponse(textPayload);
            return updateStore.submitChanges()
                .onSuccess(v -> Console.log(logPrefix + "✅  Updated gatewayResponse (no status change) for payment " + paymentPk))
                .onFailure(e -> Console.error(logPrefix + "⛔️  Failed to update gatewayResponse for payment " + paymentPk, e))
                .mapEmpty();
        }

        return PAYPAL_HISTORY_USER_ID.callAndReturn(() ->
            PaymentService.updatePaymentStatus(
                UpdatePaymentStatusArgument.createCapturedStatusArgument(
                    paymentPk, textPayload, transactionRef, gatewayStatus, pending, successful, PaymentFormType.REDIRECTED, null))
                .onSuccess(v -> Console.log(logPrefix + "✅  Updated status=" + gatewayStatus + " for payment " + paymentPk))
                .onFailure(e -> Console.error(logPrefix + "⛔️  Failed to update status=" + gatewayStatus + " for payment " + paymentPk, e))
        );
    }

    /**
     * Refuses to cancel a payment that already succeeded, before anything is written.
     *
     * <p>{@code updatePaymentStatusImpl} already holds this rule, and its javadoc states the
     * principle it rests on: <em>"Gateways and the server's own jobs pass false -- a gateway
     * reporting a reversal is entitled to change a recorded outcome; a client is not."</em> That is
     * right. The defect was that this route was counted on the gateway's side of it. It is not
     * PayPal speaking: it is the payer's browser following a redirect to a public URL with a
     * sequential money_transfer id in its path, which anyone can call with any id and any HTTP verb.
     * So it was handed a gateway's entitlement to overwrite a recorded success, and
     * {@code setSuccessful(false)} ran unconditionally -- the prior value was not even loaded,
     * because {@code fieldsToLoad} only gains {@code successful} when the caller is a client or the
     * outcome is unknown, and a cancel is neither.
     *
     * <p>The guard is here, at the HTTP boundary, rather than reached by passing
     * {@code clientCancellation = true} down the SPI. Those are not the same change.
     * {@code PaymentServiceProvider} has a second implementor, {@code RemotePaymentServiceProvider},
     * which is the client-side one backed by the bus -- so a "cancel as a client" method on that
     * interface would create a new client-callable way to cancel a payment, in order to fix a
     * client-reachable cancel. The rule belongs at each trust boundary that needs it:
     * {@code :839} guards the bus, this guards the redirect.
     *
     * <p>An abandonment is untouched. A payer closing the PayPal window leaves a transfer that is
     * not successful, so this returns succeeded and the recording that follows is exactly what it
     * was before -- same flags, same history comment. Only an already-successful transfer is
     * refused, matching {@code :839} exactly, including an authorised one (pending and successful),
     * since that also has {@code successful} true.
     *
     * <p>An id that matches no transfer is refused rather than passed through: not being able to
     * check whether a payment is already paid is not a reason to go ahead and unpay it.
     */
    private static Future<Void> refuseCancelOfSuccessfulPayment(Object paymentPk, String logPrefix) {
        return EntityStore.create()
            .<MoneyTransfer>executeQuery("select successful from MoneyTransfer where id=$1", paymentPk)
            .compose(transfers -> {
                if (transfers.isEmpty()) {
                    Console.log("\uD83D\uDEE1 REFUSED a payment cancel: no payment " + paymentPk + " to cancel");
                    return Future.failedFuture("[PaymentNotFoundError] No payment " + paymentPk);
                }
                if (Booleans.isTrue(transfers.get(0).isSuccessful())) {
                    // Ids only: this reaches a log no erasure routine rewrites.
                    Console.log("\uD83D\uDEE1 REFUSED a payment cancel: payment " + paymentPk
                        + " is already successful, and this route is a browser redirect, not PayPal");
                    return Future.failedFuture("[PaymentAlreadySuccessfulError] Payment " + paymentPk
                        + " has already succeeded and cannot be cancelled");
                }
                return Future.succeededFuture();
            });
    }

    /**
     * Whether to refuse a capture whose response carries NO {@code reference_id} at all, as opposed
     * to one carrying a different payment's.
     *
     * <p>A mismatch is refused from the start: it is not ambiguous. A missing reference is not the
     * same thing — it would mean PayPal did not echo back what we sent, which should never happen
     * and which no log has ever shown, but if it did happen this flag is the difference between a
     * warning and a payer who cannot complete a payment they have already been charged for. It
     * stays false for one release while the logs are watched, then flips. Same staging as the
     * webhook signature work and as {@code PAYMENT_TOKEN_ENFORCING}.
     */
    private static final boolean REFUSE_CAPTURE_WITHOUT_REFERENCE = false;

    /**
     * The reason this capture must not be written to this payment, or null when it may be.
     *
     * <p>This is the PayPal counterpart of Stripe's {@code proveIntentBelongsToPayment}. The return
     * URL is a public, unauthenticated endpoint carrying a sequential money_transfer id in its path,
     * and the PayPal order id in its query string: two attacker-choosable halves. What binds them is
     * that every order KBS3 creates carries the money_transfer key as
     * {@code purchase_units[0].reference_id} -- set at {@code PayPalPaymentGateway}'s order-creation
     * body, and set there since the gateway's first commit (a29577c83, 2026-04-19). PayPal echoes it
     * in the capture response, which is why this can be checked without a second API call.
     *
     * <p>Before this check the capture response was passed straight to
     * {@code createCapturedStatusArgument} and persisted to {@code money_transfer.gatewayResponse},
     * so on a mismatch the evidence was written to the database and never read.
     *
     * <p>Every order that can be in flight across the deploy of this check already carries a
     * reference, so a payment started under the old code and returning under the new one compares
     * equal and proceeds. That is why this can ship without a migration window.
     *
     * @param captureResponse the raw capture response body, as PayPal returned it
     * @param moneyTransferId the payment named in the return URL's path
     */
    private static String orderPaymentMismatch(String captureResponse, String moneyTransferId, String logPrefix) {
        String referenceId = captureResponse == null ? null : extractReferenceIdFromOrderEvent(captureResponse);
        if (referenceId == null) {
            String reason = "the PayPal capture response for payment " + moneyTransferId
                + " carries no purchase_units[0].reference_id, so the order cannot be tied to the payment";
            if (REFUSE_CAPTURE_WITHOUT_REFERENCE)
                return reason;
            Console.warn(logPrefix + "\u26A0\uFE0F  WOULD REFUSE a payment capture: " + reason
                + " \u2014 proceeding, because REFUSE_CAPTURE_WITHOUT_REFERENCE is false");
            return null;
        }
        if (samePaymentKey(referenceId, moneyTransferId))
            return null;
        // Ids only. This line reaches the server log, which no erasure routine rewrites, so it never
        // widens to the amount, the payer or the gateway payload.
        return "the PayPal order was created for payment " + referenceId
             + ", but the return URL names payment " + moneyTransferId;
    }

    /**
     * Whether two spellings name the same money_transfer. Compared as text first, then as numbers,
     * so that a difference of spelling alone -- a leading zero, a trailing {@code .0} from some
     * future formatting change -- cannot refuse a payer whose money has already left their account.
     * Only a genuinely different key gets refused.
     */
    private static boolean samePaymentKey(String a, String b) {
        if (a == null || b == null)
            return false;
        a = a.trim();
        b = b.trim();
        if (a.equals(b))
            return true;
        Object na = Numbers.toShortestNumber(a), nb = Numbers.toShortestNumber(b);
        return na != null && nb != null && na.toString().equals(nb.toString());
    }

    /**
     * Extracts {@code purchase_units[0].reference_id} from a raw PayPal order-event JSON body
     * using a simple string search (avoids requiring array-aware AST traversal).
     */
    private static String extractReferenceIdFromOrderEvent(String jsonBody) {
        int purchaseUnitsPos = jsonBody.indexOf("\"purchase_units\"");
        if (purchaseUnitsPos < 0)
            return null;
        int referenceIdPos = jsonBody.indexOf("\"reference_id\"", purchaseUnitsPos);
        if (referenceIdPos < 0)
            return null;
        int colonPos = jsonBody.indexOf(":", referenceIdPos + "\"reference_id\"".length());
        if (colonPos < 0)
            return null;
        int start = jsonBody.indexOf("\"", colonPos) + 1;
        int end   = jsonBody.indexOf("\"", start);
        if (start <= 0 || end <= start)
            return null;
        return jsonBody.substring(start, end);
    }

    /**
     * Extracts {@code purchase_units[0].payments.captures[0].id} from a raw PayPal order-event
     * JSON body by delegating to {@link PayPalPaymentGateway#extractFirstCaptureId}.
     */
    private static String extractCaptureIdFromOrderEvent(String jsonBody) {
        int purchaseUnitsPos = jsonBody.indexOf("\"purchase_units\"");
        if (purchaseUnitsPos < 0)
            return null;
        return PayPalPaymentGateway.extractFirstCaptureId(jsonBody.substring(purchaseUnitsPos));
    }
}
