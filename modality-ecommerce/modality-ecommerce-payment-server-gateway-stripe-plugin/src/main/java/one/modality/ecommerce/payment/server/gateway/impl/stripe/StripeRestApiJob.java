package one.modality.ecommerce.payment.server.gateway.impl.stripe;

import com.stripe.StripeClient;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;
import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.boot.spi.ApplicationJob;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.collection.Collections;
import dev.webfx.platform.util.http.HttpResponseStatus;
import dev.webfx.platform.util.vertx.VertxInstance;
import io.vertx.core.http.HttpHeaders;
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
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookPayloadLog;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookVerificationOutcome;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.session.state.SystemUserId;

import java.util.Map;

import static one.modality.ecommerce.payment.server.gateway.impl.stripe.StripeAsync.executeBlocking;
import static one.modality.ecommerce.payment.server.gateway.impl.stripe.StripeAsync.retryingRequestOptions;

/**
 * Vert.x router bindings for the Stripe gateway:
 *
 * <ul>
 *   <li>{@code /payment/stripe/paymentForm/:htmlCacheKey} — serves the cached embedded form HTML
 *       (parallel to the Square plugin's one-time cache pattern).</li>
 *   <li>{@code /payment/stripe/live/webhook} and {@code /payment/stripe/sandbox/webhook} —
 *       receive Stripe webhook events ({@code payment_intent.succeeded},
 *       {@code payment_intent.payment_failed}, {@code payment_intent.canceled}, and
 *       {@code checkout.session.completed}) and update the MoneyTransfer status.</li>
 * </ul>
 *
 * <p>Webhook handling intentionally re-fetches the PaymentIntent from Stripe before updating the
 * DB, so the <b>status</b> comes from Stripe's API rather than from the (untrusted) webhook payload.
 * Be precise about what that does and does not buy, because the earlier wording here claimed more
 * than it delivered and the claim outlived the gap it was hiding: re-fetching makes the status
 * authoritative, it does NOT make the PAIRING authoritative. The payload picks both which intent to
 * fetch and which of our rows to write, so the two can be taken from different payments unless
 * something checks. {@link #proveIntentBelongsToPayment} is that check, and its javadoc carries the
 * attack it exists for.
 *
 * <p>Signature verification is still best-effort: if the account has a {@code webhook_secret}
 * GatewayParameter the signature is required, otherwise a warning is logged and processing
 * continues. No account has one today, so that branch is the normal case rather than the exception
 * — which is why the binding check above is written to stand on its own, without assuming a
 * signature was ever verified.
 *
 * @author Bruno Salmon
 */
public final class StripeRestApiJob implements ApplicationJob {

    static final String STRIPE_PAYMENT_FORM_ENDPOINT = "/payment/stripe/paymentForm/:htmlCacheKey";

    private static final String STRIPE_LIVE_WEBHOOK_ENDPOINT    = "/payment/stripe/live/webhook";
    private static final String STRIPE_SANDBOX_WEBHOOK_ENDPOINT = "/payment/stripe/sandbox/webhook";

    /**
     * Does a delivery with <b>no configured {@code webhook_secret}</b> get refused?
     *
     * <h3>Why this is off, and what has to be true before it goes on</h3>
     *
     * <p>A secret that exists is already enforced: a bad signature has always been a refusal. This
     * constant governs only the other case — an account with no secret at all — and that case is
     * currently <b>every</b> account. At the last count 0 of 8 Stripe accounts had a
     * {@code webhook_secret}, 3 of which hold an {@code api_secret_key} and take real money. So
     * turning this on before those rows exist would not harden anything; it would stop every Stripe
     * payment status update, and the symptom (bookings quietly not showing as paid) looks like a
     * booking bug rather than a control working as designed.
     *
     * <p>A compile-time constant rather than configuration, following the house pattern in
     * {@code NoPrincipalReadPolicy}: turning it on should be a change somebody reviews, not a
     * silent flip in an environment. The observing line exists first for the same reason it does
     * there — so the logs can be read before the refusals start.
     *
     * <h3>The order, which matters</h3>
     *
     * <ol>
     *   <li>Create one {@code webhook_secret} GatewayParameter per Stripe account <b>per mode</b> —
     *       never one row with both {@code live} and {@code test} set, or the staging anonymiser
     *       overwrites its value with the literal {@code ANONYMISED} and staging then mismatches
     *       every sandbox delivery with nothing in the logs to say why.</li>
     *   <li>Watch the observing warnings stop. A remaining warning names an account still missing a
     *       row, and is exactly the breakage this constant would otherwise have caused.</li>
     *   <li>Then flip this to {@code true}, in its own reviewable commit.</li>
     * </ol>
     *
     * <p>Note what does <em>not</em> wait on this: {@link #proveIntentBelongsToPayment} is written
     * to stand on its own, precisely because the signature is unverified today.
     */
    static final boolean ENFORCING = false;

    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";

    private static final SystemUserId STRIPE_HISTORY_USER_ID = new SystemUserId(StripePaymentGateway.GATEWAY_NAME);

    @Override
    public void onInit() {
        Router router = VertxInstance.getHttpRouter();

        /*====================================== EMBED PAYMENT FORM REST API =========================================*/

        // Mirror of the Square iframe pattern: when the embedded form can't be loaded as direct
        // HTML content (e.g. when iframe.src must point to an https URL), it's stashed in the
        // one-time cache by StripePaymentGateway.initiatePaymentEmbedded() and served here.
        router.route(STRIPE_PAYMENT_FORM_ENDPOINT)
            .handler(ctx -> {
                String cacheKey = ctx.pathParam("htmlCacheKey");
                String html = RestApiOneTimeHtmlResponsesCache.getOneTimeHtmlResponse(cacheKey);
                if (html != null) // The cache key is one-time, and rejected if malformed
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

        router.route(STRIPE_LIVE_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create())
            .handler(ctx -> handleWebhook(ctx, true));

        router.route(STRIPE_SANDBOX_WEBHOOK_ENDPOINT)
            .handler(BodyHandler.create())
            .handler(ctx -> handleWebhook(ctx, false));
    }

    private void handleWebhook(RoutingContext ctx, boolean live) {
        String textPayload = ctx.body().asString();
        String sigHeader = ctx.request().getHeader(STRIPE_SIGNATURE_HEADER);
        handleWebhook(textPayload, sigHeader, ctx, live);
    }

    /** Visible-for-testing entry that doesn't require a RoutingContext. */
    void handleWebhook(String textPayload, String sigHeader, boolean live) {
        handleWebhook(textPayload, sigHeader, null, live);
    }

    private void handleWebhook(String textPayload, String sigHeader, RoutingContext ctx, boolean live) {
        String logPrefix = "[Stripe] " + (live ? "Live" : "Sandbox") + " webhook - ";
        // The body is a card payment record: payer name, email, billing address, card last four.
        // CloudWatch is reached by no erasure routine, so only its shape is logged. See WebhookPayloadLog.
        Console.log(logPrefix + "Called with payload: " + WebhookPayloadLog.describe(textPayload));

        // Parse the payload (untrusted) just enough to identify the linked payment.
        // The authoritative status will be re-fetched from Stripe's API below.
        ReadOnlyAstObject payload = AST.parseObjectSilently(textPayload, "json");
        if (payload == null) {
            Console.warn(logPrefix + "Could not parse webhook payload as JSON");
            respond(ctx, HttpResponseStatus.BAD_REQUEST_400);
            return;
        }
        String eventId = payload.getString("id");
        String eventType = payload.getString("type");
        if (!isHandledEventType(eventType)) {
            Console.log(logPrefix + "Ignoring event type: " + eventType);
            respond(ctx, HttpResponseStatus.OK_200);
            return;
        }

        WebhookTarget target = extractTarget(payload);
        if (target == null) {
            Console.warn(logPrefix + "Could not extract paymentIntentId / paymentId from event " + eventType);
            respond(ctx, HttpResponseStatus.BAD_REQUEST_400);
            return;
        }

        processWebhook(target, eventId, eventType, textPayload, sigHeader, live, logPrefix)
            .onSuccess(v -> respond(ctx, HttpResponseStatus.OK_200))
            .onFailure(ex -> {
                if (ex.getMessage() != null && ex.getMessage().contains("Could not find MoneyTransfer")) {
                    Console.error(logPrefix + "Assuming this payment is from another system 🤷️", ex);
                    respond(ctx, HttpResponseStatus.OK_200);
                } else {
                    Console.error(logPrefix + "An error occurred while processing the webhook", ex);
                    respond(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR_500);
                }
            });
    }

    private static boolean isHandledEventType(String eventType) {
        return "payment_intent.succeeded".equals(eventType)
            || "payment_intent.payment_failed".equals(eventType)
            || "payment_intent.canceled".equals(eventType)
            || "checkout.session.completed".equals(eventType)
            || "checkout.session.async_payment_succeeded".equals(eventType)
            || "checkout.session.async_payment_failed".equals(eventType);
    }

    /**
     * Locates the linked MoneyTransfer (either by paymentIntentId stored as transactionRef, or by
     * the modality paymentId carried in metadata / client_reference_id), looks up the account
     * parameters needed for signature verification + Stripe API access, then re-fetches the
     * PaymentIntent from Stripe and updates the local payment status accordingly.
     */
    /**
     * One line per delivery saying whether the signature was checked and what it said.
     *
     * <p>It exists because the success path was silent: a verified delivery logged nothing, so
     * "did Stripe verify this?" could only be answered by reasoning about which WARN lines were
     * ABSENT. An audit that depends on noticing an absence is not an audit.
     *
     * <p>Format deliberately matches Square and PayPal ({@code verify - result=...}), so one log
     * query spans all three gateways. Two differences are real rather than oversights: Stripe can
     * name the payment, because unlike the other two it verifies AFTER locating the MoneyTransfer;
     * and it cannot name the source address, because the RoutingContext is not on this path. That
     * costs the (result, source) pair Square relies on to tell a wrong key from a forgery — for
     * Stripe, a wrong key shows instead as MISMATCH on every delivery of a mode from a sharp start.
     */
    private static void logVerification(WebhookVerificationOutcome outcome, String eventId, String eventType,
                                        MoneyTransfer payment, boolean live) {
        Object paymentPk = payment == null ? null : payment.getPrimaryKey(); // Object local: see the note at updatePaymentStatus
        String line = "[Stripe] " + (live ? "Live" : "Sandbox") + " webhook verify - result=" + outcome
            + " event=" + eventId + " type=" + eventType + " payment=" + paymentPk;
        if (outcome.isVerified())
            Console.log(line);
        else
            Console.warn(line);
    }

    private static Future<Void> processWebhook(WebhookTarget target, String eventId, String eventType,
                                               String textPayload, String sigHeader, boolean live, String logPrefix) {
        // Step 1: locate the MoneyTransfer in our DB.
        return locateMoneyTransfer(target, logPrefix)
            // Step 2: load the account's api_secret_key (and webhook_secret if present).
            .compose(located -> loadAccountParameters(located.payment(), live, logPrefix)
                .compose(accountParams -> {
                    // Step 3: the signature. A secret that exists has always been enforced; what
                    // ENFORCING decides is whether a MISSING secret is a refusal or a shrug.
                    if (accountParams.webhookSecret() != null) {
                        try {
                            Webhook.constructEvent(textPayload, sigHeader, accountParams.webhookSecret());
                        } catch (SignatureVerificationException ex) {
                            // constructEvent raises the same exception for a wrong signature and for a
                            // body outside its 300s tolerance; only the message separates them.
                            boolean stale = ex.getMessage() != null && ex.getMessage().contains("tolerance");
                            logVerification(stale ? WebhookVerificationOutcome.STALE : WebhookVerificationOutcome.MISMATCH,
                                eventId, eventType, located.payment(), live);
                            return Future.failedFuture(logPrefix + "Signature verification failed: " + ex.getMessage());
                        }
                        logVerification(WebhookVerificationOutcome.VERIFIED, eventId, eventType, located.payment(), live);
                    } else if (ENFORCING) {
                        logVerification(WebhookVerificationOutcome.NOT_CONFIGURED, eventId, eventType, located.payment(), live);
                        return Future.failedFuture(logPrefix + "⛔️  Refusing: no webhook_secret is configured for this account, "
                            + "so this delivery cannot be authenticated at all");
                    } else {
                        logVerification(WebhookVerificationOutcome.NOT_CONFIGURED, eventId, eventType, located.payment(), live);
                        Console.warn(logPrefix + "⚠️  No webhook_secret configured — the signature is NOT being verified (observing). "
                            + "This delivery is accepted on the strength of the binding check alone.");
                    }
                    // Step 4: re-fetch the authoritative PaymentIntent from Stripe.
                    return executeBlocking(() -> retrievePaymentIntent(target, accountParams.apiSecretKey()))
                        // Step 5: prove the intent we just fetched is really THIS payment's intent.
                        .compose(paymentIntent -> proveIntentBelongsToPayment(located, target, paymentIntent, accountParams, logPrefix)
                            // Step 6: write the new status into the DB.
                            .compose(ignored -> updatePaymentStatus(located.payment(), paymentIntent, textPayload, target.formType(), logPrefix)));
                }));
    }

    private static Future<LocatedPayment> locateMoneyTransfer(WebhookTarget target, String logPrefix) {
        EntityStore store = EntityStore.create();
        // Prefer the transactionRef lookup (set by completePayment on the embedded flow).
        if (target.paymentIntentId() != null) {
            return store.<MoneyTransfer>executeQuery("select pending,successful,status,gatewayResponse from MoneyTransfer where transactionRef = $1", target.paymentIntentId())
                .compose(matches -> {
                    MoneyTransfer payment = Collections.first(matches);
                    if (payment != null)
                        // OUR row names this intent, so the link is a fact we already hold.
                        return Future.succeededFuture(new LocatedPayment(payment, Binding.PROVEN_BY_TRANSACTION_REF));
                    // Fall back to the modality paymentId carried in metadata / client_reference_id
                    // — needed for the redirect flow where completePayment never runs.
                    if (target.modalityPaymentId() == null)
                        return Future.failedFuture(logPrefix + "Could not find MoneyTransfer for paymentIntentId=" + target.paymentIntentId());
                    return store.<MoneyTransfer>executeQuery("select pending,successful,status,gatewayResponse from MoneyTransfer where id = $1", Numbers.toShortestNumber(target.modalityPaymentId()))
                        .map(byId -> {
                            MoneyTransfer found = Collections.first(byId);
                            if (found == null)
                                throw new RuntimeException(logPrefix + "Could not find MoneyTransfer for modalityPaymentId=" + target.modalityPaymentId());
                            // The payload PICKED this row. Nothing is proven yet.
                            return new LocatedPayment(found, Binding.CLAIMED_BY_PAYLOAD);
                        });
                });
        }
        // No paymentIntentId — only the modality paymentId is available (Checkout-session flow before payment_intent.* arrives).
        if (target.modalityPaymentId() != null) {
            return store.<MoneyTransfer>executeQuery("select pending,successful,status,gatewayResponse from MoneyTransfer where id = $1", Numbers.toShortestNumber(target.modalityPaymentId()))
                .map(matches -> {
                    MoneyTransfer payment = Collections.first(matches);
                    if (payment == null)
                        throw new RuntimeException(logPrefix + "Could not find MoneyTransfer for modalityPaymentId=" + target.modalityPaymentId());
                    return new LocatedPayment(payment, Binding.CLAIMED_BY_PAYLOAD);
                });
        }
        return Future.failedFuture(logPrefix + "Webhook target has neither paymentIntentId nor modalityPaymentId");
    }

    private static Future<AccountParameters> loadAccountParameters(MoneyTransfer payment, boolean live, String logPrefix) {
        // The account is the payment's toMoneyAccount -- the money ACCOUNT the payment lands in,
        // which is what GatewayParameter.account points at. This is the form ServerPaymentServiceProvider
        // and PayPalRestApiJob both use; the earlier `moneyAccount.account` named a field MoneyTransfer
        // does not have (it has fromMoneyAccount / toMoneyAccount), so this query could not compile and
        // every real delivery would have failed here. Nothing noticed because no Stripe webhook had ever
        // been delivered to KBS3 -- the configured endpoint still pointed at a KBS2 path.
        // Note there is no company-level fallback here (`or account==null and company.name='Stripe'`):
        // the parameters this reads are per money account, so a row with a null account_id is not found.
        return payment.getStore().<GatewayParameter>executeQuery(
            "select name,value from GatewayParameter p where account.gatewayCompany.name='Stripe' and name in ('api_secret_key','webhook_secret') and ($1 ? live : test) and account = (select toMoneyAccount from MoneyTransfer where id = $2) order by name",
            live, payment.getPrimaryKey())
            .map(params -> {
                String apiSecretKey = null;
                String webhookSecret = null;
                for (GatewayParameter param : params) {
                    if ("api_secret_key".equals(param.getName()))      apiSecretKey  = param.getValue();
                    else if ("webhook_secret".equals(param.getName())) webhookSecret = param.getValue();
                }
                if (apiSecretKey == null)
                    throw new RuntimeException(logPrefix + "No api_secret_key found for the payment's Stripe account (live=" + live + ")");
                return new AccountParameters(apiSecretKey, webhookSecret);
            });
    }

    /**
     * Proves that the PaymentIntent just fetched from Stripe is really the intent belonging to the
     * MoneyTransfer we are about to update — <b>not merely a real intent on the same account</b>.
     *
     * <h3>Why re-fetching is not enough on its own</h3>
     *
     * <p>Step 4 makes the <em>status</em> authoritative: it comes from Stripe over TLS with the
     * account's own key, so a forged webhook cannot invent a success. It does not make the
     * <em>pairing</em> authoritative, and the payload chooses both halves of it: which intent to
     * fetch ({@code paymentIntentId}) and which of our rows to write ({@code modality_paymentId} /
     * {@code client_reference_id}). Left unchecked, the two can be taken from different payments.
     *
     * <p>Concretely, and the reason this method exists: pay a small amount to a centre and abandon
     * the return leg, so the intent succeeds while {@code completePayment} never records it as a
     * {@code transactionRef} — a state this file documents elsewhere as expected. Then post a
     * webhook naming that intent and somebody else's payment id. Stripe truthfully answers
     * "succeeded", and the success lands on the other person's booking, whose deposit
     * {@code defer_compute_document_deposit} then sums as paid. MoneyTransfer ids are sequential.
     *
     * <h3>What counts as proof</h3>
     *
     * <p>Only a value that came back <b>from Stripe</b>, never one taken from the request body:
     * <ul>
     *   <li><b>Already proven</b> — the row was found by {@code transactionRef = the intent id}, so
     *       our own database names this intent. Nothing further to ask.</li>
     *   <li><b>Embedded flow</b> — {@code createPaymentIntent} writes our payment id into the
     *       intent's {@code modality_paymentId} metadata, and step 4 read that metadata back from
     *       Stripe. It must name the row being updated.</li>
     *   <li><b>Checkout flow</b> — Checkout creates the intent, so it carries no metadata of ours;
     *       the id lives on the Session as {@code client_reference_id}. So fetch the Session too
     *       and require BOTH that it names this row AND that its {@code payment_intent} is the
     *       intent we fetched. The second half matters: without it, quoting a victim's session id
     *       beside an attacker's intent would still pass.</li>
     * </ul>
     *
     * <p>Anything else — no metadata and no session id, a mismatch, a session that cannot be
     * read — is refused. The webhook is then not applied, which for a genuine delivery means a
     * status update is missed and logged, recoverable and visible; the alternative is writing a
     * success onto a row nothing has tied to the money.
     */
    private static Future<Void> proveIntentBelongsToPayment(LocatedPayment located, WebhookTarget target, PaymentIntent paymentIntent, AccountParameters accountParams, String logPrefix) {
        Object paymentPk = located.payment().getPrimaryKey(); // Object local on purpose: String.valueOf on a generic getter infers char[]
        Map<String, String> metadata = paymentIntent.getMetadata();
        String intentSaysPaymentId = metadata == null ? null : metadata.get("modality_paymentId");
        switch (judgeIntent(located.binding(), paymentPk, intentSaysPaymentId, target.sessionId())) {
            case ACCEPT:
                return Future.succeededFuture();
            case REFUSE_WRONG_PAYMENT:
                // The intent is real and belongs to this Stripe account -- but to a DIFFERENT payment
                // of ours. That is the confused-deputy case, not a configuration problem.
                return Future.failedFuture(logPrefix + "⛔️  Refusing: intent " + paymentIntent.getId()
                    + " belongs to payment " + intentSaysPaymentId + ", not to payment " + paymentPk);
            case REFUSE_NOTHING_TO_CHECK:
                return Future.failedFuture(logPrefix + "⛔️  Refusing: intent " + paymentIntent.getId()
                    + " carries no modality_paymentId and the event names no Checkout session, so nothing ties it to payment " + paymentPk);
            case ASK_CHECKOUT_SESSION:
                return executeBlocking(() -> retrieveCheckoutSession(target.sessionId(), accountParams.apiSecretKey()))
                    .compose(session -> sessionProves(paymentPk, session.getClientReferenceId(), session.getPaymentIntent(), paymentIntent.getId())
                        ? Future.<Void>succeededFuture()
                        : Future.<Void>failedFuture(logPrefix + "⛔️  Refusing: Checkout session " + target.sessionId()
                            + " references payment " + session.getClientReferenceId() + " and intent " + session.getPaymentIntent()
                            + "; expected payment " + paymentPk + " and intent " + paymentIntent.getId()));
            default:
                // A verdict added later lands here and is REFUSED, rather than inheriting whichever
                // arm happened to be written last. The write path is the wrong place to be generous
                // about a case nobody has thought about yet.
                return Future.failedFuture(logPrefix + "⛔️  Refusing: unhandled binding verdict for payment " + paymentPk);
        }
    }

    /** What the binding evidence supports, decided without touching Stripe or the database. */
    enum BindingVerdict { ACCEPT, REFUSE_WRONG_PAYMENT, REFUSE_NOTHING_TO_CHECK, ASK_CHECKOUT_SESSION }

    /**
     * The policy half of {@link #proveIntentBelongsToPayment}, kept free of entities and Stripe
     * objects so the checks can walk every branch offline. Note what is NOT an input: anything
     * read from the request body. {@code intentSaysPaymentId} is metadata Stripe returned.
     */
    static BindingVerdict judgeIntent(Binding binding, Object paymentPk, String intentSaysPaymentId, String sessionId) {
        if (binding == Binding.PROVEN_BY_TRANSACTION_REF)
            return BindingVerdict.ACCEPT;
        if (intentSaysPaymentId != null)
            return sameId(paymentPk, intentSaysPaymentId) ? BindingVerdict.ACCEPT : BindingVerdict.REFUSE_WRONG_PAYMENT;
        return sessionId != null ? BindingVerdict.ASK_CHECKOUT_SESSION : BindingVerdict.REFUSE_NOTHING_TO_CHECK;
    }

    /**
     * Both halves must hold, and the second is the one that is easy to leave out: a victim's session
     * id quoted beside an attacker's intent would otherwise pass the first.
     */
    static boolean sessionProves(Object paymentPk, String sessionClientReferenceId, String sessionPaymentIntentId, String fetchedIntentId) {
        return sameId(paymentPk, sessionClientReferenceId)
            && sessionPaymentIntentId != null
            && sessionPaymentIntentId.equals(fetchedIntentId);
    }

    /**
     * Our payment id as Stripe holds it (always a String there) against the row's primary key.
     * Exact match first; a numeric comparison only as a fallback, so that an Integer/Long/text
     * difference in how the id was written cannot refuse a genuine payment, while nothing looser
     * than numeric equality is ever accepted.
     */
    static boolean sameId(Object paymentPk, String stripeSideId) {
        if (stripeSideId == null)
            return false;
        String pk = String.valueOf(paymentPk).trim();
        String other = stripeSideId.trim();
        if (pk.equals(other))
            return true;
        try {
            return new java.math.BigDecimal(pk).compareTo(new java.math.BigDecimal(other)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static Session retrieveCheckoutSession(String sessionId, String apiSecretKey) throws Exception {
        StripeClient client = new StripeClient(apiSecretKey);
        return client.v1().checkout().sessions().retrieve(sessionId, retryingRequestOptions(null));
    }

    private static PaymentIntent retrievePaymentIntent(WebhookTarget target, String apiSecretKey) throws Exception {
        StripeClient client = new StripeClient(apiSecretKey);
        // For a Checkout-session event with no payment_intent yet, target.paymentIntentId() may be
        // null — but callers only reach this method when we have a paymentIntentId to query.
        // Read-only retrieve — no idempotency key needed, but we want network retries on 429/5xx.
        PaymentIntent paymentIntent = client.v1().paymentIntents().retrieve(target.paymentIntentId(), retryingRequestOptions(null));
        // Receipt backstop for the payer who paid but never got back to us (tab closed, network
        // dropped after confirmPayment): completePayment() never ran, so nothing else would fill
        // in a missing receipt_email. Restricted to intents WE created in the embedded flow — a
        // Checkout payment sends its own receipt, and target.formType() can't be used to tell the
        // two apart (extractTarget() hard-codes EMBEDDED for every payment_intent.* event,
        // including the ones Checkout raises). The metadata key is only ever set by
        // StripePaymentGateway.createPaymentIntent(), so it identifies them exactly.
        Map<String, String> metadata = paymentIntent.getMetadata();
        if (metadata != null && metadata.containsKey("modality_paymentId"))
            StripePaymentGateway.sendMissingReceiptEmail(client, paymentIntent);
        return paymentIntent;
    }

    private static Future<Void> updatePaymentStatus(MoneyTransfer payment, PaymentIntent paymentIntent, String textPayload, PaymentFormType formType, String logPrefix) {
        GatewayCompletePaymentResult result = StripePaymentGateway.buildResultFromPaymentIntent(paymentIntent);
        PaymentStatus paymentStatus = result.paymentStatus();
        String stripeStatus = paymentIntent.getStatus();
        boolean pending = paymentStatus.isPending();
        boolean successful = paymentStatus.isSuccessful();
        Object paymentPk = payment.getPrimaryKey();
        // Skip no-op updates: Stripe sends multiple events for the same transition and we don't
        // want to spam the payment history with identical entries.
        if (payment.isPending() == pending && payment.isSuccessful() == successful && stripeStatus != null && stripeStatus.equalsIgnoreCase(payment.getStatus())) {
            Console.log(logPrefix + "Skipping event — status already up-to-date on payment " + paymentPk);
            return Future.succeededFuture();
        }
        return STRIPE_HISTORY_USER_ID.callAndReturn(() ->
            PaymentService.updatePaymentStatus(UpdatePaymentStatusArgument.createCapturedStatusArgument(
                paymentPk, textPayload, paymentIntent.getId(), stripeStatus, pending, successful, formType, null))
                .onFailure(e -> Console.error(logPrefix + "⛔️️  Failed to update status " + stripeStatus + " for payment " + paymentPk, e))
                .onSuccess(v -> Console.log(logPrefix + "✅  Successfully updated status " + stripeStatus + " for payment " + paymentPk))
        );
    }

    /**
     * Extracts the payment-identifying fields (paymentIntentId, modality paymentId, form type)
     * from a Stripe webhook payload, accounting for both {@code payment_intent.*} and
     * {@code checkout.session.*} events.
     */
    static WebhookTarget extractTarget(ReadOnlyAstObject payload) {
        String eventType = payload.getString("type");
        ReadOnlyAstObject object = AST.lookupObject(payload, "data.object");
        if (object == null)
            return null;
        if (eventType != null && eventType.startsWith("payment_intent.")) {
            String paymentIntentId = object.getString("id");
            String modalityPaymentId = AST.lookupString(object, "metadata.modality_paymentId");
            // No session id on a payment_intent.* event: if this metadata is a forgery there is
            // nothing left to prove the link with, and proveIntentBelongsToPayment refuses.
            return new WebhookTarget(paymentIntentId, modalityPaymentId, null, PaymentFormType.EMBEDDED);
        }
        if (eventType != null && eventType.startsWith("checkout.session.")) {
            String paymentIntentId = object.getString("payment_intent");
            String modalityPaymentId = object.getString("client_reference_id");
            // Both of those came from the body; the session id is what lets us ask Stripe itself.
            return new WebhookTarget(paymentIntentId, modalityPaymentId, object.getString("id"), PaymentFormType.REDIRECTED);
        }
        return null;
    }

    private static void respond(RoutingContext ctx, int statusCode) {
        if (ctx == null) return; // direct unit-test entry
        ctx.response().setStatusCode(statusCode).end();
    }

    /** A webhook event resolved to enough info to find the matching MoneyTransfer in our DB. */
    record WebhookTarget(String paymentIntentId, String modalityPaymentId, String sessionId, PaymentFormType formType) {}

    /** How a MoneyTransfer was found, which decides whether the link still has to be proven. */
    enum Binding {
        /** Found by {@code transactionRef} = the intent id: our own row names this intent. */
        PROVEN_BY_TRANSACTION_REF,
        /** Found by an id the (untrusted) payload supplied: proof must come from Stripe. */
        CLAIMED_BY_PAYLOAD
    }

    private record LocatedPayment(MoneyTransfer payment, Binding binding) {}

    private record AccountParameters(String apiSecretKey, String webhookSecret) {}
}
