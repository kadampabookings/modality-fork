package one.modality.ecommerce.payment.server.gateway.impl.square;

import com.squareup.square.AsyncSquareClient;
import com.squareup.square.core.Environment;
import com.squareup.square.types.GetOrdersRequest;
import com.squareup.square.types.Order;
import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.platform.boot.spi.ApplicationJob;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.collection.Collections;
import dev.webfx.platform.util.http.HttpResponseStatus;
import dev.webfx.platform.util.vertx.VertxInstance;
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
import one.modality.ecommerce.payment.server.gateway.impl.util.RestApiOneTimeHtmlResponsesCache;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookRequestOrigin;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookVerificationOutcome;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookPayloadLog;

/**
 * @author Bruno Salmon
 */
public final class SquareRestApiJob implements ApplicationJob {

    static final String SQUARE_PAYMENT_FORM_ENDPOINT = "/payment/square/paymentForm/:htmlCacheKey";
    // Scroll down to the second section for the webhook REST API constants

    @Override
    public void onInit() {
        Router router = VertxInstance.getHttpRouter();

        /*====================================== EMBED PAYMENT FORM REST API =========================================*/

        // This endpoint is called by the Modality front-office when the web payment form can't be initialized through
        // some direct HTML content, but requires this HTML content to be loaded through a later server REST call.
        // Typically, when it is embedded in an iFrame, iFrame.src is set to that endpoint to load the HTML code and
        // start the web payment form.
        router.route(SQUARE_PAYMENT_FORM_ENDPOINT)
            .handler(ctx -> {
                // Because it is a later call just after SquarePaymentGateway.initiatePayment(), we expect the
                // content to be present in the HTML cache, as set by initiatePayment() just before.
                String cacheKey = ctx.pathParam("htmlCacheKey");
                String html = RestApiOneTimeHtmlResponsesCache.getOneTimeHtmlResponse(cacheKey);
                // And we return that content, if found (the cache key is one-time, and rejected if malformed)
                if (html != null)
                    ctx.response()
                        .putHeader(HttpHeaders.CONTENT_TYPE, "text/html; charset=UTF-8")
                        // The form embeds the gateway's client secret for this payment and the payer's billing
                        // details, so it must not sit in the browser cache after the payment
                        .putHeader(HttpHeaders.CACHE_CONTROL, "no-store")
                        .end(html);
                else // Not found (note: the key is not echoed back in the response)
                    ctx.response()
                        .setStatusCode(HttpResponseStatus.BAD_REQUEST_400)
                        .end("No value for that cache key");
            });

        /*=========================================== WEBHOOKS REST API ==============================================*/

        // Endpoint for live payments Square web hook
        router.route(SQUARE_LIVE_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create()) // To ensure that the whole payload is loaded before calling the next handler
            .handler(ctx -> handleWebhook(ctx, true));

        // Same endpoint but for sandbox payments
        router.route(SQUARE_SANDBOX_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create()) // To ensure that the whole payload is loaded before calling the next handler
            .handler(ctx -> handleWebhook(ctx, false));

        // Loads the webhook signature keys into memory and keeps them fresh. Deliberately a timer and
        // not a load on the request path: this endpoint is unauthenticated, so anything a request can
        // trigger, anyone can trigger (see WebhookSecretSnapshot).
        SquareWebhookVerifier.startPeriodicRefresh();
    }


    private static final String SQUARE_LIVE_WEBHOOK_ENDPOINT = "/payment/square/live/webhook";
    private static final String SQUARE_SANDBOX_WEBHOOK_ENDPOINT = "/payment/square/sandbox/webhook";

    private static final SystemUserId SQUARE_HISTORY_USER_ID = new SystemUserId(SquarePaymentGateway.GATEWAY_NAME);

    private void handleWebhook(RoutingContext ctx, boolean live) {
        // The signature covers the notification URL plus the body EXACTLY as it arrived, so the body
        // is read and checked BEFORE anything parses it: asJsonObject().encode() reorders keys and
        // reformats numbers, and an HMAC taken over that re-encode could never match.
        String rawBody = ctx.body().asString();
        WebhookVerificationOutcome outcome;
        try {
            outcome = SquareWebhookVerifier.verify(
                rawBody, ctx.request().getHeader(SquareWebhookVerifier.SIGNATURE_HEADER), live);
        } catch (RuntimeException e) {
            // Warn-only must never be the reason an event goes unprocessed. Nothing in the verifier
            // should throw -- it catches per key attempt -- but the invariant is worth enforcing
            // structurally rather than by reading the code and concluding it holds.
            Console.warn("[Square] webhook verify - threw before it could answer: " + e);
            outcome = WebhookVerificationOutcome.ERROR;
        }
        JsonObject vertxPayload;
        try {
            vertxPayload = ctx.body().asJsonObject();
        } catch (RuntimeException e) {
            vertxPayload = null; // not JSON at all
        }
        // Null covers both an unparseable body and an EMPTY one -- asJsonObject() returns null for the
        // latter rather than throwing, and the encode() below would then NPE. Answered 400 here rather
        // than left to throw, for two reasons: the router's decode failure handler recognises only
        // Netty codec failures, so neither a Vert.x DecodeException nor an NPE matches it and both
        // reach the default handler, logging "Unhandled exception in router" at ERROR -- an
        // unauthenticated endpoint anyone can use to fill the error channel; and the verification
        // outcome above would be computed and then thrown away, which is the one thing this stage
        // exists to record.
        if (vertxPayload == null) {
            logVerification(outcome, null, ctx, live);
            ctx.response().setStatusCode(HttpResponseStatus.BAD_REQUEST_400).end();
            return;
        }
        String textPayload = vertxPayload.encode();
        ReadOnlyAstObject payload = AST.createObject(vertxPayload);
        logVerification(outcome, payload, ctx, live);
        // WARN-ONLY. The outcome is recorded and the event is processed whatever it says. Enforcement
        // is a later stage, decided per money account after the payment has been resolved, and it must
        // never arrive here by accident: see docs/security/payment-webhook-authentication.md.
        handleWebhook(textPayload, payload, ctx, live);
    }

    /**
     * One line per delivery, carrying what is known at verification time. Deliberately not the
     * payment or the account: neither is known yet, and nothing in a Square payload resolves to one
     * (merchant_id is recorded for 2 of 40 accounts, location_id has 3 distinct values across all
     * 40). The payment is logged by the processing path below, under the same event id.
     *
     * <p>What makes the line useful is the pair (result, source): a wrong key fails for every
     * delivery of a mode from a sharp start, all of them from the provider's own addresses, while a
     * forgery is a handful against a background of VERIFIED and comes from somewhere else.
     */
    private static void logVerification(WebhookVerificationOutcome outcome, ReadOnlyAstObject payload, RoutingContext ctx, boolean live) {
        String line = "[Square] " + (live ? "Live" : "Sandbox") + " webhook verify - result=" + outcome
            + " event=" + (payload == null ? "unparsed" : AST.lookupString(payload, "event_id"))
            + " type=" + (payload == null ? "unparsed" : AST.lookupString(payload, "type"))
            + " source=" + WebhookRequestOrigin.of(
                ctx.request().headers().getAll("X-Forwarded-For"),
                ctx.request().remoteAddress() == null ? null : ctx.request().remoteAddress().hostAddress())
            + " config=" + SquareWebhookVerifier.configurationDescription(live);
        if (outcome.isVerified())
            Console.log(line);
        else
            Console.warn(line);
    }

    private void handleWebhook(String textPayload, boolean live) { // Can be use for testing
        handleWebhook(textPayload, AST.parseObjectSilently(textPayload, "json"), null, live);
    }

    private void handleWebhook(String textPayload, ReadOnlyAstObject payload, RoutingContext ctx, boolean live) {
        String logPrefix = "[Square] " + (live ? "Live" : "Sandbox") + " webhook - ";
        // The body is a card payment record: payer name, email, billing address, card last four.
        // CloudWatch is reached by no erasure routine, so only its shape is logged. See WebhookPayloadLog.
        Console.log(logPrefix + "Called with payload: " + WebhookPayloadLog.describe(textPayload));
        String squareEventType = AST.lookupString(payload, "type");
        if (!"payment.updated".equals(squareEventType)) {
            Console.warn(logPrefix + "Received an event type that is not managed by this webhook: " + squareEventType);
            ctx.response().setStatusCode(HttpResponseStatus.OK_200).end();
        } else {
            // If the payment was created through the embedded payment form, the Square payment id has been recorded
            // as transactionRef by `ServerPaymentServiceProvider.completePayment()`. So we can find it by this id.
            String transactionRef = AST.lookupString(payload, "data.object.payment.id");
            if (transactionRef == null) {
                Console.warn(logPrefix + "Couldn't find data.object.payment.id in the payload!");
                ctx.response().setStatusCode(HttpResponseStatus.BAD_REQUEST_400).end();
            } else
                loadAndUpdatePaymentStatus("transactionRef", transactionRef, live, payload, textPayload, logPrefix)
                    .onSuccess(v -> ctx.response().setStatusCode(HttpResponseStatus.OK_200).end())
                    .onFailure(ex -> {
                        // Null-safe because a Throwable may carry no message at all, and the old
                        // ex.getMessage().contains(...) would then throw INSIDE the failure handler --
                        // leaving the webhook with no response at all, so Square waits for its timeout and
                        // redelivers. Same classification, one less way to hang.
                        String message = ex.getMessage() == null ? "" : ex.getMessage();
                        if (message.contains("No referenceId was found")) {
                            // NOT an error, and the code beside it already says so: this branch answers 200 and
                            // moves on, while the real failure below answers 500. Logged at ERROR it was 363 lines
                            // a day and, with the SockJS close noise, 92% of the whole error channel — which is why
                            // 180 genuine authorization failures sat unread behind it. No stack trace either: an
                            // expected outcome has nothing to diagnose.
                            Console.log(logPrefix + "Payment is from another POS (Café or Shop), no referenceId 🤷️");
                            ctx.response().setStatusCode(HttpResponseStatus.OK_200).end();
                        } else if (message.contains(PaymentService.PAYMENT_ROW_NOT_UPDATED)) {
                            // PERMANENT, so 200 rather than 500. A 500 asks Square to redeliver, and this
                            // condition does not heal: the row will still be missing on the fifth delivery
                            // and the fiftieth, so a 500 buys a retry loop and an error channel full of the
                            // same line. Logged at log level with the message's own detail -- the payment's
                            // primary key and which statement of the batch answered zero -- and no stack
                            // trace, because an expected outcome has nothing to diagnose.
                            //
                            // Unreachable until the 2026-12-09 VertxSqlUtil fix made a submit report its
                            // real row count, so there is no history to say how often it fires. If it turns
                            // out to be frequent, the thing to question is the guard, not this arm.
                            Console.log(logPrefix + "⚠️ " + message);
                            ctx.response().setStatusCode(HttpResponseStatus.OK_200).end();
                        } else {
                            Console.error(logPrefix + "An error occurred while processing the Square webhook", ex);
                            ctx.response().setStatusCode(HttpResponseStatus.INTERNAL_SERVER_ERROR_500).end();
                        }
                    });
        }
    }

    private static Future<Void> loadAndUpdatePaymentStatus(String field, Object value, boolean live, ReadOnlyAstObject payload, String textPayload, String logPrefix) {
        return EntityStore.create()
            .<MoneyTransfer>executeQuery("select pending,successful,status,gatewayResponse,fromMoneyAccount.closed,toMoneyAccount.closed from MoneyTransfer where " + field + " = $1", value)
            .onFailure(e -> Console.error(logPrefix + "⛔️️  An error occurred when reading the payment with " + field + " = " + value, e))
            .compose(payments -> {
                int n = payments.size();
                if (n == 1)
                    return updatePaymentStatus(payments.get(0), payload, textPayload, logPrefix);
                else if (n != 0 || "id".equals(field)) {
                    return Future.failedFuture(payments.size() + " payments were found in the database with " + field + " = " + value + " !");
                } else {
                    // We didn't find it, but this can happen with redirected payments because completePayment()
                    // has not been called for them. The way to find a redirected payment is to retrieve its
                    // order in the Square API and then read its referenceId (this is where the payment id is stored).
                    // Because we need to access the Square API, we first need to get the Square access token from the
                    // Modality account parameters.
                    String merchantId = payload.getString("merchant_id");
                    String orderId = AST.lookupString(payload, "data.object.payment.order_id");
                    if (merchantId == null) {
                        return Future.failedFuture("No merchant_id was found in the payload!");
                    } else if (orderId == null) {
                        return Future.failedFuture("No order_id was found in the payload!");
                    } else {
                        return payments.getStore().<GatewayParameter>executeQuery("select value from GatewayParameter p where account.gatewayCompany.name='Square' and name='access_token' and ($1 ? live : test) and exists(select GatewayParameter where account=p.account and name='merchant_id' and value=$2) order by id desc limit 1", live, merchantId)
                            //.onFailure(e -> Console.log(logPrefix + "⛔️️  An error occurred when reading the account parameters", e))
                            .compose(parameters -> {
                                GatewayParameter accessTokenParameter = Collections.first(parameters);
                                if (accessTokenParameter == null)
                                    return Future.failedFuture("No access token was found in the database for the Square account with merchant_id = " + merchantId + " and live = " + live);
                                else {
                                    Promise<Void> promise = Promise.promise();
                                    String accessToken = accessTokenParameter.getValue();
                                    AsyncSquareClient client = AsyncSquareClient.builder()
                                        .environment(live ? Environment.PRODUCTION : Environment.SANDBOX)
                                        .token(accessToken)
                                        .build();
                                    client.orders().get(GetOrdersRequest.builder()
                                        .orderId(orderId)
                                        .build()
                                    ).thenAccept(response -> {
                                        Order order = response.getOrder().orElse(null);
                                        if (order == null)
                                            promise.fail("No order was found in the Square API for orderId = " + orderId);
                                        else {
                                            String referenceId = order.getReferenceId().orElse(null);
                                            if (referenceId == null)
                                                promise.fail("No referenceId was found in the Square API for orderId = " + orderId);
                                            else
                                                // onComplete(promise), NOT promise.handle(future). handle() takes a
                                                // COMPLETED AsyncResult and reads it on the spot: on a future that has
                                                // not completed yet, succeeded() is false and cause() is null, so it
                                                // runs fail(null) -- which tryFail turns into NoStackTraceThrowable(null),
                                                // a failure with no message and no stack. loadAndUpdatePaymentStatus
                                                // always starts with a query, so it is NEVER complete here and this
                                                // failed 100% of the time, before the work it was waiting on even ran.
                                                loadAndUpdatePaymentStatus("id", Numbers.toShortestNumber(referenceId), live, payload, textPayload, logPrefix)
                                                    .onComplete(promise);
                                        }
                                    }).exceptionally(e -> {
                                        promise.tryFail(e);
                                        return null;
                                    });
                                    return promise.future();
                                }
                            });
                    }
                }
            });
    }

    private static Future<Void> updatePaymentStatus(MoneyTransfer payment, ReadOnlyAstObject payload, String textPayload, String logPrefix) {
        ReadOnlyAstObject paymentObject = AST.lookupObject(payload, "data.object.payment");
        String id = paymentObject.getString("id"); // Corresponds to transactionRef in Modality
        String status = paymentObject.getString("status");
        SquarePaymentStatus squarePaymentStatus = SquarePaymentStatus.valueOf(status);
        PaymentStatus paymentStatus = squarePaymentStatus.getGenericPaymentStatus();
        boolean pending = paymentStatus.isPending();
        boolean successful = paymentStatus.isSuccessful();
        Object paymentPk = payment.getPrimaryKey();
        // Guard: never touch a transfer whose money account is closed. Those are decommissioned
        // gateway accounts (e.g. "WorldPay Fall 2013 Euro", id 16) that still hold historical
        // transfers. A re-delivered Square webhook resolves such an old transfer by referenceId->id
        // and would (a) overwrite its transactionRef with the Square payment id + re-write
        // pending/successful, arming the DEFERRABLE money_account balance-recompute trigger, which
        // aborts at COMMIT with "'...' money account is closed" (P0001); the tx rolls back, we'd
        // return HTTP 500 and Square retries forever; and (b) silently corrupt the WorldPay ref of a
        // decade-old record. Nothing can or should be written to a closed account, so we ack (200,
        // via the succeeded future) and stop.
        boolean fromClosed = payment.getFromMoneyAccount() != null && Boolean.TRUE.equals(payment.getFromMoneyAccount().isClosed());
        boolean toClosed   = payment.getToMoneyAccount()   != null && Boolean.TRUE.equals(payment.getToMoneyAccount().isClosed());
        if (fromClosed || toClosed) {
            Console.warn(logPrefix + "Ignoring Square notification for payment " + paymentPk + " (transactionRef=" + id + "): its money account is closed — nothing to do.");
            return Future.succeededFuture();
        }
        // Maybe this Square event doesn't really change the payment status (Square sometimes
        // sends very similar events with the same status, only change is in the payload)
        if (payment.isPending() == pending && payment.isSuccessful() == successful && status.equals(payment.getStatus())) {
            // In that case, we only update the payload in the database (if the version is newer)
            ReadOnlyAstObject dbPayload = AST.parseObject(payment.getGatewayResponse(), "json");
            ReadOnlyAstObject dbPaymentObject = AST.lookupObject(dbPayload, "data.object.payment");
            if (dbPaymentObject != null && dbPaymentObject.getInteger("version") >= paymentObject.getInteger("version")) {
                Console.log(logPrefix + "Skipping this event because it's not newer compared to the database");
                return Future.succeededFuture();
            } else {
                // We do a simple update of the payment gateway response without creating a new history entry
                UpdateStore updateStore = UpdateStore.createAbove(payment.getStore());
                payment = updateStore.updateEntity(payment);
                payment.setGatewayResponse(textPayload);
                return updateStore.submitChanges()
                    .onFailure(e -> Console.error(logPrefix + "⛔️️  Failed to update gatewayResponse for payment " + paymentPk, e))
                    .onSuccess(v -> Console.log(logPrefix + "✅  Successfully updated gatewayResponse for payment " + paymentPk))
                    .mapEmpty();
            }
        } else {
            // We finally update the payment status through the payment service (this will also create a history entry)
            return SQUARE_HISTORY_USER_ID.callAndReturn(() ->
                PaymentService.updatePaymentStatus(UpdatePaymentStatusArgument.createCapturedStatusArgument(paymentPk, textPayload, id, status, pending, successful, PaymentFormType.REDIRECTED, null))
                    .onFailure(e -> Console.error(logPrefix + "⛔️️  Failed to update status " + status + " for transactionRef = " + id, e))
                    .onSuccess(v -> Console.log(logPrefix + "✅  Successfully updated status " + status + " for transactionRef = " + id))
            );
        }
    }

}