package one.modality.ecommerce.payment.server.gateway.impl.anet;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Builds and reads the Authorize.net JSON API messages (https://developer.authorize.net/api/reference/).
 * Pure functions, no I/O.
 *
 * <p>Two rules of that API that the SDK used to hide:
 * <ul>
 *   <li><b>Key order matters.</b> The API turns the JSON into XML and validates it against the XSD, whose elements
 *       are {@code xs:sequence}s: a key out of order is refused with {@code E00003}. Every builder here adds keys in
 *       schema order, and {@link JsonObject} keeps insertion order.</li>
 *   <li><b>A list may come back as a single object</b> (the JSON is mapped from XML), and some lists come wrapped
 *       ({@code {"error": [...]}}) - {@link #objects} accepts every shape.</li>
 * </ul>
 *
 * @author Claude Code
 */
final class AnetJson {

    static final String SANDBOX_URL = "https://apitest.authorize.net/xml/v1/request.api";
    static final String LIVE_URL    = "https://api2.authorize.net/xml/v1/request.api";

    /** Authorize.net's duplicate transaction window, in seconds (its own default). */
    static final String DUPLICATE_WINDOW_SECONDS = "120";

    static final int INVOICE_NUMBER_MAX_LENGTH = 20;

    private AnetJson() { }

    static String apiUrl(boolean live) {
        return live ? LIVE_URL : SANDBOX_URL;
    }

    /** Exact decimal amount from cents ("12.34", "0.05"), never a binary floating-point value. */
    static String amount(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    /**
     * The invoice number of a payment: unique per money transfer, so that Authorize.net's duplicate check refuses a
     * replay of the same payment but accepts a second payment on the same booking, and so that a payment with an
     * unknown outcome can be found again by its invoice number.
     *
     * <p>The order id is {@code E<event>-REF<ref>-MT<moneyTransfer>} (or {@code E<event>-MT<moneyTransfer>} for a
     * payment spread over several bookings). When it is too long for the 20 characters Authorize.net allows, the
     * booking ref goes (it is still in the order description) and the event and money transfer ids stay. Cutting the
     * id to its first 20 characters, as before, dropped the money transfer id, which made two payments on the same
     * booking look like duplicates.
     */
    static String invoiceNumber(String orderId) {
        if (orderId == null)
            return null;
        if (orderId.length() <= INVOICE_NUMBER_MAX_LENGTH)
            return orderId;
        int mtIndex = orderId.lastIndexOf("-MT");
        int firstDash = orderId.indexOf('-');
        if (mtIndex > 0 && firstDash > 0) {
            String shorter = orderId.substring(0, firstDash) + orderId.substring(mtIndex); // E<event>-MT<moneyTransfer>
            if (shorter.length() <= INVOICE_NUMBER_MAX_LENGTH)
                return shorter;
            String mtOnly = orderId.substring(mtIndex + 1); // MT<moneyTransfer>
            if (mtOnly.length() <= INVOICE_NUMBER_MAX_LENGTH)
                return mtOnly;
        }
        // Unknown format: the end of the id is the most specific part
        return orderId.substring(orderId.length() - INVOICE_NUMBER_MAX_LENGTH);
    }

    // ================================================ Requests ======================================================

    /** The fields of a charge, already truncated to the API's lengths. Null or blank fields are left out. */
    record Charge(
        String refId,
        String amount,
        String opaqueDataDescriptor,
        String opaqueDataValue,
        String invoiceNumber,
        String orderDescription,
        String lineItemId,
        String lineItemName,
        String lineItemDescription,
        String lineItemUnitPrice,
        String customerId,
        String customerEmail,
        String billToFirstName,
        String billToLastName,
        String billToAddress,
        String billToCity,
        String billToState,
        String billToZip,
        String billToCountry,
        String billToPhoneNumber,
        String billToEmail
    ) { }

    static JsonObject merchantAuthentication(String apiLoginID, String transactionKey) {
        return new JsonObject()
            .put("name", apiLoginID)
            .put("transactionKey", transactionKey);
    }

    /** {@code createTransactionRequest} for an {@code authCaptureTransaction} paid with Accept.js opaque data. */
    static JsonObject createTransactionRequest(String apiLoginID, String transactionKey, Charge c) {
        JsonObject transactionRequest = new JsonObject() // transactionRequestType sequence order
            .put("transactionType", "authCaptureTransaction")
            .put("amount", c.amount())
            .put("payment", new JsonObject()
                .put("opaqueData", new JsonObject()
                    .put("dataDescriptor", c.opaqueDataDescriptor())
                    .put("dataValue", c.opaqueDataValue())));
        JsonObject order = new JsonObject();
        putIfPresent(order, "invoiceNumber", c.invoiceNumber());
        putIfPresent(order, "description", c.orderDescription());
        if (!order.isEmpty())
            transactionRequest.put("order", order);
        JsonObject lineItem = new JsonObject();
        putIfPresent(lineItem, "itemId", c.lineItemId());
        putIfPresent(lineItem, "name", c.lineItemName());
        putIfPresent(lineItem, "description", c.lineItemDescription());
        lineItem.put("quantity", "1");
        putIfPresent(lineItem, "unitPrice", c.lineItemUnitPrice());
        transactionRequest.put("lineItems", new JsonObject().put("lineItem", new JsonArray().add(lineItem)));
        JsonObject customer = new JsonObject().put("type", "individual");
        putIfPresent(customer, "id", c.customerId());
        putIfPresent(customer, "email", c.customerEmail());
        transactionRequest.put("customer", customer);
        JsonObject billTo = new JsonObject(); // customerAddressType: nameAndAddressType sequence, then phoneNumber, faxNumber, email
        putIfPresent(billTo, "firstName", c.billToFirstName());
        putIfPresent(billTo, "lastName", c.billToLastName());
        putIfPresent(billTo, "address", c.billToAddress());
        putIfPresent(billTo, "city", c.billToCity());
        putIfPresent(billTo, "state", c.billToState());
        putIfPresent(billTo, "zip", c.billToZip());
        putIfPresent(billTo, "country", c.billToCountry());
        putIfPresent(billTo, "phoneNumber", c.billToPhoneNumber());
        putIfPresent(billTo, "email", c.billToEmail());
        if (!billTo.isEmpty())
            transactionRequest.put("billTo", billTo);
        transactionRequest.put("transactionSettings", new JsonObject()
            .put("setting", new JsonArray().add(new JsonObject()
                .put("settingName", "duplicateWindow")
                .put("settingValue", DUPLICATE_WINDOW_SECONDS))));
        return new JsonObject().put("createTransactionRequest", new JsonObject()
            .put("merchantAuthentication", merchantAuthentication(apiLoginID, transactionKey))
            .put("refId", c.refId())
            .put("transactionRequest", transactionRequest));
    }

    /** The API's maximum page size for transaction lists. */
    static final int PAGE_SIZE = 1000;

    /** {@code getUnsettledTransactionListRequest}: one page (1-based) of the unsettled transactions, newest first. */
    static JsonObject unsettledTransactionListRequest(String apiLoginID, String transactionKey, int page) {
        return new JsonObject().put("getUnsettledTransactionListRequest", new JsonObject()
            .put("merchantAuthentication", merchantAuthentication(apiLoginID, transactionKey))
            .put("sorting", newestFirst())
            .put("paging", page(page)));
    }

    /** {@code getSettledBatchListRequest} for the batches settled between the two instants (at most 31 days apart). */
    static JsonObject settledBatchListRequest(String apiLoginID, String transactionKey, Instant from, Instant to) {
        return new JsonObject().put("getSettledBatchListRequest", new JsonObject()
            .put("merchantAuthentication", merchantAuthentication(apiLoginID, transactionKey))
            .put("includeStatistics", "false")
            .put("firstSettlementDate", from.truncatedTo(ChronoUnit.SECONDS).toString())
            .put("lastSettlementDate", to.truncatedTo(ChronoUnit.SECONDS).toString()));
    }

    /** {@code getTransactionListRequest}: one page (1-based) of the transactions of a settled batch, newest first. */
    static JsonObject batchTransactionListRequest(String apiLoginID, String transactionKey, String batchId, int page) {
        return new JsonObject().put("getTransactionListRequest", new JsonObject()
            .put("merchantAuthentication", merchantAuthentication(apiLoginID, transactionKey))
            .put("batchId", batchId)
            .put("sorting", newestFirst())
            .put("paging", page(page)));
    }

    private static JsonObject newestFirst() {
        return new JsonObject().put("orderBy", "submitTimeUTC").put("orderDescending", "true");
    }

    /** Paging: {@code offset} is the 1-based page number, not a row offset. */
    private static JsonObject page(int page) {
        return new JsonObject().put("limit", String.valueOf(PAGE_SIZE)).put("offset", String.valueOf(page));
    }

    /** How many transactions a list page holds (to know whether there is a next page). */
    static int transactionCount(JsonObject listResponse) {
        return objects(listResponse.getValue("transactions"), "transaction").size();
    }

    private static void putIfPresent(JsonObject json, String key, String value) {
        if (value != null && !value.isBlank())
            json.put(key, value);
    }

    // =========================================== Unknown-outcome marker =============================================

    /**
     * What is stored with a payment whose outcome is unknown, to find its transaction later: the invoice number, the
     * request's refId and when it was sent. No personal data, no credential.
     */
    static String unknownOutcomeMarker(String invoiceNumber, String refId, Instant sentAt) {
        return new JsonObject()
            .put("anetOutcome", "unknown")
            .put("invoiceNumber", invoiceNumber)
            .put("refId", refId)
            .put("sentAt", sentAt.truncatedTo(ChronoUnit.SECONDS).toString())
            .encode();
    }

    // ================================================ Responses =====================================================

    /** Parses a response body: drops the UTF-8 byte order mark Authorize.net puts in front of its JSON. */
    static JsonObject parseResponse(String body) {
        if (body == null)
            throw new IllegalArgumentException("empty body");
        if (body.startsWith("﻿"))
            body = body.substring(1);
        return new JsonObject(body.trim());
    }

    /** {@code messages.resultCode}: "Ok", "Error", or null when absent. */
    static String resultCode(JsonObject response) {
        JsonObject messages = response == null ? null : objectOrNull(response.getValue("messages"));
        return messages == null ? null : stringOrNull(messages.getValue("resultCode"));
    }

    /** {@code messages.message[]} as "code: text" strings (codes and texts are Authorize.net's own, no personal data). */
    static List<String> messages(JsonObject response) {
        JsonObject messages = response == null ? null : objectOrNull(response.getValue("messages"));
        if (messages == null)
            return Collections.emptyList();
        List<String> list = new ArrayList<>();
        for (JsonObject m : objects(messages.getValue("message"), "message"))
            list.add(stringOrNull(m.getValue("code")) + ": " + stringOrNull(m.getValue("text")));
        return list;
    }

    /** {@code transactionResponse.errors[]} as {errorCode, errorText} pairs. */
    static List<String[]> transactionErrors(JsonObject transactionResponse) {
        if (transactionResponse == null)
            return Collections.emptyList();
        List<String[]> list = new ArrayList<>();
        for (JsonObject e : objects(transactionResponse.getValue("errors"), "error"))
            list.add(new String[]{ stringOrNull(e.getValue("errorCode")), stringOrNull(e.getValue("errorText")) });
        return list;
    }

    /**
     * The objects of a list node, whatever its shape: an array of objects, a single object, or a wrapper object
     * holding either under {@code itemKey}. Null or anything else gives an empty list.
     */
    static List<JsonObject> objects(Object node, String itemKey) {
        if (node instanceof JsonObject o && o.size() == 1 && o.containsKey(itemKey)) {
            Object inner = o.getValue(itemKey);
            if (inner instanceof JsonArray || inner instanceof JsonObject)
                node = inner;
        }
        List<JsonObject> list = new ArrayList<>();
        if (node instanceof JsonArray a) {
            for (int i = 0; i < a.size(); i++) {
                Object item = a.getValue(i);
                if (item instanceof JsonObject o)
                    list.add(o);
            }
        } else if (node instanceof JsonObject o)
            list.add(o);
        return list;
    }

    static JsonObject objectOrNull(Object node) {
        return node instanceof JsonObject o ? o : null;
    }

    /** A scalar as a string (the API sends most numbers as strings, but not always). */
    static String stringOrNull(Object node) {
        return node == null || node instanceof JsonObject || node instanceof JsonArray ? null : node.toString();
    }

    /** Whether a settle amount from the API ("12.3", "12.30", 12.3) is exactly that many cents. */
    static boolean isAmount(Object settleAmount, long cents) {
        String s = stringOrNull(settleAmount);
        if (s == null)
            return false;
        try {
            return new BigDecimal(s).compareTo(BigDecimal.valueOf(cents, 2)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
