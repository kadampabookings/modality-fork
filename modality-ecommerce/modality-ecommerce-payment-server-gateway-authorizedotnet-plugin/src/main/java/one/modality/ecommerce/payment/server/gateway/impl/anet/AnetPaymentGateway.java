package one.modality.ecommerce.payment.server.gateway.impl.anet;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.resource.Resource;
import dev.webfx.platform.util.Strings;
import dev.webfx.platform.util.uuid.Uuid;
import io.vertx.core.json.JsonObject;
import one.modality.ecommerce.payment.*;
import one.modality.ecommerce.payment.server.gateway.*;
import static one.modality.ecommerce.payment.server.gateway.impl.util.GatewayEmail.emailOrNull;
import one.modality.ecommerce.payment.server.gateway.impl.util.RestApiOneTimeHtmlResponsesCache;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static one.modality.ecommerce.payment.server.gateway.impl.anet.AnetRestApiJob.AUTHORIZE_PAYMENT_FORM_LOAD_ENDPOINT;

/**
 * @author Bruno Salmon
 */
public final class AnetPaymentGateway implements PaymentGateway {

    static final String GATEWAY_NAME = "Authorize.net";
    private static final String ACCEPT_JS_TEST_URL = "https://jstest.authorize.net/v3/AcceptUI.js";
    private static final String ACCEPT_JS_LIVE_URL = "https://js.authorize.net/v3/AcceptUI.js";

    private static final String HTML_TEMPLATE = Resource.getText(Resource.toUrl("modality-anet-payment-form-iframe.html", AnetPaymentGateway.class));

    private static final SandboxCard[] SANDBOX_CARDS = {
        new SandboxCard("Visa - Success", "4111 1111 1111 1111", null, "123", "46282"),
        new SandboxCard("Mastercard - Success", "5424 0000 0000 0015", null, "123", "46282"),
        new SandboxCard("Discover - Success", "6011 0000 0000 0012", null, "123", "46282"),
        new SandboxCard("American Express - Success", "3700 0000 0000 0002", null, "1234", "46282"),
        new SandboxCard("JCB - Success", "3088 0000 0000 0017", null, "123", "46282"),
        new SandboxCard("Dinners Club - Success", "3800 0000 0000 06", null, "123", "46282"),
        new SandboxCard("Wrong CVV", "4111 1111 1111 1111", null, "901", "46282"),
    };

    private static final List<GatewayPaymentMethodInfo> SUPPORTED_METHODS = List.of(
        new GatewayPaymentMethodInfo(PaymentMethod.CARD, PaymentFormType.EMBEDDED)
    );

    @Override
    public String getName() {
        return GATEWAY_NAME;
    }

    @Override
    public List<GatewayPaymentMethodInfo> getSupportedPaymentMethods() {
        return SUPPORTED_METHODS;
    }

    @Override
    public Future<GatewayInitiatePaymentResult> initiatePayment(GatewayInitiatePaymentArgument argument) {
        // Integrating the Authorize.net Embedded Payment Form inside the Modality page
        try {
            boolean live = argument.isLive();
            String apiLoginID = argument.getRequiredAccountParameter("apiLoginID");
            String clientKey = argument.getRequiredAccountParameter("clientKey");
            String acceptUIFormHeaderTxt = argument.getAccountParameter("acceptUIFormHeaderTxt", "");
            String acceptUIJsURL = live ? ACCEPT_JS_LIVE_URL : ACCEPT_JS_TEST_URL;
            boolean seamless = false; //argument.favorSeamless();

            String paymentFormContent = HTML_TEMPLATE
                .replace("${apiLoginID}", apiLoginID)
                .replace("${clientKey}", clientKey)
                .replace("${acceptUIFormHeaderTxt}", acceptUIFormHeaderTxt)
                .replace("${acceptUIFormHeaderTxt}", acceptUIFormHeaderTxt)
                .replace("${acceptUIJsURL}", acceptUIJsURL)
                ;

            SandboxCard[] sandboxCards = live ? null : SANDBOX_CARDS;
            if (seamless) {
                return Future.succeededFuture(GatewayInitiatePaymentResult.createEmbeddedContentInitiatePaymentResult(live, true, paymentFormContent, true, sandboxCards));
            } else { // In other cases, we embed the page in a WebView/iFrame that can be loaded through https (assuming this server is on https)
                String htmlCacheKey = RestApiOneTimeHtmlResponsesCache.generateKey();
                RestApiOneTimeHtmlResponsesCache.registerOneTimeHtmlResponse(htmlCacheKey, paymentFormContent);
                String url = AUTHORIZE_PAYMENT_FORM_LOAD_ENDPOINT.replace(":htmlCacheKey", htmlCacheKey);
                return Future.succeededFuture(GatewayInitiatePaymentResult.createEmbeddedUrlInitiatePaymentResult(live, false, url, true, sandboxCards));
            }
        } catch (Exception e) {
            return Future.failedFuture(GATEWAY_NAME + " initiatePayment() failed: " + e.getMessage());
        }
    }

    @Override
    public Future<GatewayCompletePaymentResult> completePayment(GatewayCompletePaymentArgument argument) {
        boolean live = argument.isLive();
        String apiLoginID;
        String apiTransactionKey;
        AnetJson.Charge charge;
        try {
            // Capturing argument parameters
            apiLoginID = argument.getAccountParameter("apiLoginID");
            apiTransactionKey = argument.getAccountParameter("apiTransactionKey");
            charge = buildCharge(argument);
        } catch (Exception e) {
            return Future.failedFuture(GATEWAY_NAME + " completePayment() failed: " + e.getMessage());
        }
        // Stored with the payment if no usable answer comes back, to find the transaction later (no personal data)
        String unknownOutcomeMarker = AnetJson.unknownOutcomeMarker(charge.invoiceNumber(), charge.refId(), Instant.now());
        return AnetApiClient.post(live, AnetJson.createTransactionRequest(apiLoginID, apiTransactionKey, charge))
            .map(response -> interpretChargeResponse(response, live, unknownOutcomeMarker))
            .recover(e -> {
                if (e instanceof AnetApiClient.NotSentException) {
                    // The request never reached Authorize.net, so nothing was charged: a plain failure, retryable
                    Console.log(GATEWAY_NAME + " payment request not sent (" + e.getMessage() + "), invoice " + charge.invoiceNumber());
                    return Future.succeededFuture(new GatewayCompletePaymentResult(null, null, null, PaymentStatus.FAILED, PaymentFailureReason.GATEWAY_ERROR));
                }
                // The request may have been processed: the card may have been charged. Recorded PENDING, never FAILED
                // (a failed payment can be paid again), until resolveUnknownOutcome() finds the transaction.
                Console.log(GATEWAY_NAME + " payment outcome unknown (" + e.getMessage() + "), invoice " + charge.invoiceNumber() + ", refId " + charge.refId());
                return Future.succeededFuture(GatewayCompletePaymentResult.unknownOutcome(live, unknownOutcomeMarker));
            });
    }

    /** The charge request fields, from the client payload with the server-side snapshot as fallback. */
    private static AnetJson.Charge buildCharge(GatewayCompletePaymentArgument argument) {
        GatewayCustomer serverSideCustomer = argument.customer();
        GatewayOrder serverOrder = argument.order();
        // Reading the payload generated by the script in modality-anet-payment-form-iframe.html
        ReadOnlyAstObject payload = AST.parseObject(argument.payload(), "json");
        String dataDescriptor      = payload.getString("anet_dataDescriptor");
        String dataValue           = payload.getString("anet_dataValue");
        String clientSideFirstName = payload.getString("modality_firstName");
        String clientSideLastName  = payload.getString("modality_lastName");
        String clientSideEmail     = payload.getString("modality_email");
        String clientSidePhone     = payload.getString("modality_phone");
        String clientSideAddress   = payload.getString("modality_address");
        String clientSideCity      = payload.getString("modality_city");
        String clientSideState     = payload.getString("modality_state");
        String clientSideZipCode   = payload.getString("modality_zipCode");
        String clientCountry       = payload.getString("modality_country");

        // Use the client-supplied value when non-blank; fall back to the server-side snapshot
        // (denormalized person_* fields on the Document). The React client always sends strings
        // (never null), so a plain != null check would silently accept empty strings and
        // bypass the fallback — !Strings.isBlank() avoids that pitfall.
        // Email is the one billing field where a bad value costs the payment rather than just
        // AVS quality — Authorize.net rejects the transaction on a malformed address, and
        // person.email is free text. Same client-first precedence as the fields below, but the
        // criterion is the first VALID address rather than the first non-blank one.
        String billingEmail = emailOrNull(clientSideEmail);
        if (billingEmail == null && serverSideCustomer != null)
            billingEmail = emailOrNull(serverSideCustomer.email());

        // Unique per request, for traceability (Authorize.net echoes it back)
        String refId = "mod-" + Uuid.randomUuid().substring(0, 8);

        // Some fields are limited in length, so we truncate them if necessary
        // (Source: https://api.authorize.net/xml/v1/schema/anetapischema.xsd)
        // TODO: create one line per serverOrder.items()
        return new AnetJson.Charge(
            refId,
            AnetJson.amount(argument.amount()), // the modality amount is in cents
            dataDescriptor,
            dataValue,
            AnetJson.invoiceNumber(serverOrder.id()), // unique per money transfer, see AnetJson.invoiceNumber()
            Strings.truncate(serverOrder.shortName(), 255),
            Strings.truncate(serverOrder.id(),        31),
            Strings.truncate(serverOrder.shortName(), 31),
            Strings.truncate(serverOrder.longName(),  255),
            AnetJson.amount(serverOrder.amount()),
            serverSideCustomer == null ? null : Strings.truncate(serverSideCustomer.id(), 20),
            serverSideCustomer == null ? null : emailOrNull(serverSideCustomer.email()),
            Strings.truncate(firstNonBlank(clientSideFirstName, serverSideCustomer == null ? null : serverSideCustomer.firstName()), 50),
            Strings.truncate(firstNonBlank(clientSideLastName,  serverSideCustomer == null ? null : serverSideCustomer.lastName()),  50),
            Strings.truncate(firstNonBlank(clientSideAddress,   serverSideCustomer == null ? null : serverSideCustomer.address()),   60),
            Strings.truncate(firstNonBlank(clientSideCity,      serverSideCustomer == null ? null : serverSideCustomer.city()),      40),
            Strings.truncate(firstNonBlank(clientSideState,     serverSideCustomer == null ? null : serverSideCustomer.state()),     40),
            Strings.truncate(firstNonBlank(clientSideZipCode,   serverSideCustomer == null ? null : serverSideCustomer.zipCode()),   20),
            Strings.truncate(firstNonBlank(clientCountry,       serverSideCustomer == null ? null : serverSideCustomer.country()),   60),
            Strings.truncate(firstNonBlank(clientSidePhone,     serverSideCustomer == null ? null : serverSideCustomer.phone()),     25),
            Strings.truncate(billingEmail, 255)
        );
    }

    private static String firstNonBlank(String clientSide, String serverSide) {
        return !Strings.isBlank(clientSide) ? clientSide : serverSide;
    }

    /**
     * Reads a {@code createTransactionResponse}. Logs only Authorize.net's codes and texts, the transaction id and
     * the refId - never the request, the billing details or the masked card number.
     */
    static GatewayCompletePaymentResult interpretChargeResponse(JsonObject response, boolean live, String unknownOutcomeMarker) {
        String resultCode = AnetJson.resultCode(response);
        JsonObject transactionResponse = AnetJson.objectOrNull(response.getValue("transactionResponse"));
        List<String[]> errors = AnetJson.transactionErrors(transactionResponse);
        String transId = transactionResponse == null ? null : nonZero(AnetJson.stringOrNull(transactionResponse.getValue("transId")));
        String responseCode = transactionResponse == null ? null : AnetJson.stringOrNull(transactionResponse.getValue("responseCode"));

        // Error 11 = "A duplicate transaction has been submitted": a transaction with the same invoice number (so the
        // same money transfer), amount and card was submitted within the duplicate window. That earlier transaction
        // exists and its outcome is not in this answer - find it rather than report a failure.
        for (String[] error : errors) {
            if ("11".equals(error[0])) {
                Console.log(GATEWAY_NAME + " reported a duplicate of an earlier transaction (error 11) - outcome to be resolved; " + describe(response, errors));
                return GatewayCompletePaymentResult.unknownOutcome(live, unknownOutcomeMarker);
            }
        }

        if ("Ok".equals(resultCode)) { // API request succeeded (doesn't mean the payment is successful)
            if (responseCode == null) { // Ok without a transaction answer: we can't tell what happened
                Console.log(GATEWAY_NAME + " answered Ok without a transaction response - outcome to be resolved; " + describe(response, errors));
                return GatewayCompletePaymentResult.unknownOutcome(live, unknownOutcomeMarker);
            }
            // Response code "4" = held for review (fraud screening) → PENDING, not a failure
            PaymentStatus paymentStatus;
            PaymentFailureReason failureReason = null;
            if ("1".equals(responseCode)) {
                paymentStatus = PaymentStatus.COMPLETED;
            } else if ("4".equals(responseCode)) {
                paymentStatus = PaymentStatus.PENDING;
            } else {
                paymentStatus = PaymentStatus.FAILED;
                // Check transactionResponse errors first — they carry the specific decline reason
                // (e.g., error code 6 = invalid card, 8 = expired, 78 = invalid CVV, 27 = AVS mismatch)
                failureReason = mapTransactionErrorsToFailureReason(errors);
                if (failureReason == null) {
                    // Fall back to the top-level response code
                    failureReason = switch (responseCode) {
                        case "2" -> PaymentFailureReason.DECLINED_BY_BANK;
                        case "3" -> PaymentFailureReason.GATEWAY_ERROR;
                        default  -> PaymentFailureReason.UNKNOWN_REASON;
                    };
                }
            }
            return new GatewayCompletePaymentResult(null, transId, responseCode, paymentStatus, failureReason);
        }

        if ("Error".equals(resultCode)) { // The API refused the request, or the transaction was unsuccessful
            // Map error codes to structured failure reasons rather than throwing a raw error string.
            PaymentFailureReason failureReason = mapTransactionErrorsToFailureReason(errors);
            if (failureReason == null)
                failureReason = PaymentFailureReason.UNKNOWN_REASON;
            // Log the technical detail server-side; return a clean structured result to the client
            Console.log("Authorize payment completion failed: " + describe(response, errors));
            return new GatewayCompletePaymentResult(null, transId, responseCode, PaymentStatus.FAILED, failureReason);
        }

        // No result code: not an answer we can read
        Console.log(GATEWAY_NAME + " answer has no result code - outcome to be resolved; " + describe(response, errors));
        return GatewayCompletePaymentResult.unknownOutcome(live, unknownOutcomeMarker);
    }

    /** Codes and texts only (Authorize.net's own wording, no personal data). */
    private static String describe(JsonObject response, List<String[]> errors) {
        StringBuilder sb = new StringBuilder();
        sb.append("refId = ").append(AnetJson.stringOrNull(response.getValue("refId")));
        for (String[] error : errors)
            sb.append(" errorCode = ").append(error[0]).append(": ").append(error[1]);
        for (String message : AnetJson.messages(response))
            sb.append(" code = ").append(message);
        return sb.toString();
    }

    /** Authorize.net returns transId "0" when no transaction was created. */
    private static String nonZero(String transId) {
        return transId == null || transId.isBlank() || "0".equals(transId) ? null : transId;
    }

    /**
     * Maps Authorize.net transaction error codes to a {@link PaymentFailureReason}.
     * Returns {@code null} if the error list is empty or contains no recognisable code,
     * allowing callers to fall back to a coarser mapping.
     *
     * <p>Error code reference:
     * <a href="https://developer.authorize.net/api/reference/responseCodes.html">Authorize.net Response Codes</a>
     */
    private static PaymentFailureReason mapTransactionErrorsToFailureReason(List<String[]> errors) {
        for (String[] error : errors) {
            PaymentFailureReason reason = mapAnetErrorCode(error[0]);
            if (reason != null)
                return reason; // return on first recognisable code
        }
        return null;
    }

    /**
     * Maps a single Authorize.net error code string to a {@link PaymentFailureReason}.
     * Returns {@code null} for unrecognised codes so the caller can apply a fallback.
     */
    private static PaymentFailureReason mapAnetErrorCode(String errorCode) {
        if (errorCode == null)
            return null;
        return switch (errorCode) {
            case "6"       -> PaymentFailureReason.INVALID_CARD_NUMBER;  // The credit card number is invalid
            case "7"       -> PaymentFailureReason.INVALID_EXPIRY_DATE;  // The expiration date is invalid
            case "8"       -> PaymentFailureReason.EXPIRED_CARD;         // The credit card has expired
            case "17", "28" -> PaymentFailureReason.CARD_TYPE_NOT_ACCEPTED; // Merchant does not accept this card type
            case "27", "45" -> PaymentFailureReason.DECLINED_BY_BANK;   // AVS / CVV+AVS mismatch — bank declined
            // 44 = card code declined by the issuer, 65 = card code rejected by the merchant's CVV filter (seen in the
            // sandbox with CVV 901). 65 was mapped to INSUFFICIENT_FUNDS, which told the payer the wrong thing.
            case "44", "65", "78" -> PaymentFailureReason.INVALID_CVV;  // The CVV is invalid / did not match
            case "33"      -> PaymentFailureReason.BILLING_ADDRESS_REQUIRED; // Bill To Address/Zip is required
            default        -> null;
        };
    }

    // ============================================ Unknown outcomes ==================================================

    /** Below this age, a transaction we can't find yet may still appear: wait rather than call the payment failed. */
    static final Duration NOT_FOUND_GRACE = Duration.ofMinutes(15);

    /**
     * Looks the transaction up by its invoice number (unique per money transfer) and amount: first among the
     * unsettled transactions, then in the batches settled since a day before it was sent. Found → its real status
     * and transaction id. Not found once {@link #NOT_FOUND_GRACE} has passed → FAILED (nothing was charged). Anything
     * else (an API error, a transient failure, a status we don't know) → null: still unknown, asked again later.
     *
     * <p>The list responses hold payer names and masked card numbers: they are matched in memory and never logged.
     */
    @Override
    public Future<GatewayCompletePaymentResult> resolveUnknownOutcome(GatewayResolvePaymentArgument argument) {
        String invoiceNumber;
        Instant sentAt;
        try {
            JsonObject marker = new JsonObject(argument.gatewayResponse());
            invoiceNumber = marker.getString("invoiceNumber");
            sentAt = Instant.parse(marker.getString("sentAt"));
        } catch (Exception e) {
            Console.log(GATEWAY_NAME + " can't resolve an unknown outcome: unreadable marker (" + e.getClass().getSimpleName() + ")");
            return Future.succeededFuture(null);
        }
        if (invoiceNumber == null)
            return Future.succeededFuture(null);
        boolean live = argument.isLive();
        String apiLoginID = argument.getAccountParameter("apiLoginID");
        String apiTransactionKey = argument.getAccountParameter("apiTransactionKey");
        long amount = argument.amount();

        return searchPages(live, page -> AnetJson.unsettledTransactionListRequest(apiLoginID, apiTransactionKey, page), 1, invoiceNumber, amount, "unsettled list")
            .compose(found -> {
                if (found != null)
                    return Future.succeededFuture(found);
                Instant now = Instant.now();
                Instant from = sentAt.minus(Duration.ofDays(1));
                if (Duration.between(from, now).toDays() >= 31) // the API's maximum range
                    from = now.minus(Duration.ofDays(30));
                return AnetApiClient.post(live, AnetJson.settledBatchListRequest(apiLoginID, apiTransactionKey, from, now))
                    .compose(batches -> {
                        if (!"Ok".equals(AnetJson.resultCode(batches)))
                            return Future.failedFuture("settled batch list refused: " + AnetJson.messages(batches));
                        List<String> batchIds = new ArrayList<>();
                        for (JsonObject batch : AnetJson.objects(batches.getValue("batchList"), "batch")) {
                            String batchId = AnetJson.stringOrNull(batch.getValue("batchId"));
                            if (batchId != null)
                                batchIds.add(batchId);
                        }
                        return searchBatches(live, apiLoginID, apiTransactionKey, batchIds, 0, invoiceNumber, amount);
                    })
                    .map(foundInBatches -> {
                        if (foundInBatches != null)
                            return foundInBatches;
                        if (Duration.between(sentAt, Instant.now()).compareTo(NOT_FOUND_GRACE) < 0)
                            return null; // too early to conclude
                        // Every page of every list was read without finding it: the request never became a transaction
                        Console.log(GATEWAY_NAME + " found no transaction for invoice " + invoiceNumber + " - the payment is failed (nothing was charged)");
                        return new GatewayCompletePaymentResult(null, null, "not-found", PaymentStatus.FAILED, PaymentFailureReason.GATEWAY_ERROR);
                    });
            })
            .map(result -> {
                if (result != null && result.gatewayTransactionRef() != null)
                    Console.log(GATEWAY_NAME + " resolved the unknown outcome of invoice " + invoiceNumber + ": transaction " + result.gatewayTransactionRef() + " is " + result.gatewayStatus());
                return result;
            })
            .recover(e -> {
                Console.log(GATEWAY_NAME + " couldn't resolve the unknown outcome of invoice " + invoiceNumber + " yet: " + e.getMessage());
                return Future.succeededFuture(null);
            });
    }

    /** More pages than this is not a list we can search: the outcome stays unknown (never concluded "not found"). */
    static final int MAX_PAGES = 50;

    private static Future<GatewayCompletePaymentResult> searchBatches(boolean live, String apiLoginID, String apiTransactionKey, List<String> batchIds, int index, String invoiceNumber, long amount) {
        if (index >= batchIds.size())
            return Future.succeededFuture(null);
        String batchId = batchIds.get(index);
        return searchPages(live, page -> AnetJson.batchTransactionListRequest(apiLoginID, apiTransactionKey, batchId, page), 1, invoiceNumber, amount, "batch " + batchId)
            .compose(found -> found != null ? Future.succeededFuture(found)
                : searchBatches(live, apiLoginID, apiTransactionKey, batchIds, index + 1, invoiceNumber, amount));
    }

    /**
     * Searches a paged transaction list, page after page, until the transaction is found or a page comes back short.
     * Fails (so the outcome stays unknown) on an API error or past {@link #MAX_PAGES}: "not found" is only ever
     * concluded from a list read to its end.
     */
    private static Future<GatewayCompletePaymentResult> searchPages(boolean live, Function<Integer, JsonObject> requestForPage, int page, String invoiceNumber, long amount, String listName) {
        return AnetApiClient.post(live, requestForPage.apply(page))
            .compose(response -> {
                if (!"Ok".equals(AnetJson.resultCode(response)))
                    return Future.failedFuture(listName + " refused: " + AnetJson.messages(response));
                GatewayCompletePaymentResult found = findTransaction(response, invoiceNumber, amount);
                if (found != null)
                    return Future.succeededFuture(found);
                if (AnetJson.transactionCount(response) < AnetJson.PAGE_SIZE)
                    return Future.succeededFuture(null); // last page read
                if (page >= MAX_PAGES)
                    return Future.failedFuture(listName + " has more than " + MAX_PAGES + " pages");
                return searchPages(live, requestForPage, page + 1, invoiceNumber, amount, listName);
            });
    }

    /**
     * The transaction of a list response with that invoice number and amount, as a payment result; the most
     * advanced one if there are several (completed, then held, then failed). Null if none, or only ones whose status
     * we don't know how to read.
     */
    static GatewayCompletePaymentResult findTransaction(JsonObject listResponse, String invoiceNumber, long amount) {
        GatewayCompletePaymentResult best = null;
        for (JsonObject t : AnetJson.objects(listResponse.getValue("transactions"), "transaction")) {
            if (!invoiceNumber.equals(AnetJson.stringOrNull(t.getValue("invoiceNumber"))) || !AnetJson.isAmount(t.getValue("settleAmount"), amount))
                continue;
            String transId = nonZero(AnetJson.stringOrNull(t.getValue("transId")));
            String status = AnetJson.stringOrNull(t.getValue("transactionStatus"));
            PaymentStatus paymentStatus = transactionStatusToPaymentStatus(status);
            if (transId == null || paymentStatus == null)
                continue;
            GatewayCompletePaymentResult result = new GatewayCompletePaymentResult(null, transId, status, paymentStatus,
                paymentStatus == PaymentStatus.FAILED ? PaymentFailureReason.UNKNOWN_REASON : null);
            if (best == null || rank(paymentStatus) > rank(best.paymentStatus()))
                best = result;
        }
        return best;
    }

    private static int rank(PaymentStatus status) {
        return status == PaymentStatus.COMPLETED ? 3 : status == PaymentStatus.PENDING ? 2 : 1;
    }

    /**
     * Authorize.net transaction statuses (https://developer.authorize.net/api/reference/features/transaction_reporting.html).
     * Null for a status that is not a final answer for a charge, or that we don't know.
     */
    static PaymentStatus transactionStatusToPaymentStatus(String transactionStatus) {
        if (transactionStatus == null)
            return null;
        return switch (transactionStatus) {
            case "capturedPendingSettlement", "settledSuccessfully" -> PaymentStatus.COMPLETED;
            // Held by the fraud filters, or approved after review and waiting to be captured: the money may still come
            case "FDSPendingReview", "FDSAuthorizedPendingReview", "underReview", "approvedReview", "authorizedPendingCapture" -> PaymentStatus.PENDING;
            case "declined", "voided", "expired", "generalError", "failedReview", "settlementError", "communicationError", "couldNotVoid" -> PaymentStatus.FAILED;
            default -> null;
        };
    }

}
