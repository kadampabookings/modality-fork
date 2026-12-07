package one.modality.ecommerce.payment.spi.impl.server;

import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.async.Batch;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.entity.DqlQueries;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The booking wizard's read-back of the bookings it has just submitted, for a GUEST — somebody booking without
 * an account, who has no session at all.
 *
 * <p><b>Why an endpoint.</b> After a guest submits, the summary, payment and confirmation steps read the new
 * bookings back ({@code loadPendingBookings} in the front office): the document, its attendances, its room,
 * recording and room-mate lines. A guest submits with no session and the client stays without one, so those
 * reads meet the signed-out caller's rules: {@code DocumentLine} and {@code Attendance} are refused outright
 * (the anonymous tier, live since 2026-12-06 — the summary silently lost its class counts and stay dates), and
 * once {@code Document} is a scoped root its read answers nothing, which on staging left the guest on an
 * empty payment page with nothing to pay. About one booking in five is a guest booking (no person row:
 * 4,089 of 23,333 in 2026 on staging). Measured on staging, 2026-12-07, document 332220.
 *
 * <p><b>The credential is the cart uuid</b>, which the submit reply hands the client
 * ({@code SubmitDocumentChangesResult.cartUuid}) and which is already the bearer credential for
 * {@code /cart/:uuid} and {@code /pay-cart/:uuid} ({@code LoadCartBookingsArgument} records why possession of
 * it is the ownership check). The client names a cart, the event and the booking ids it holds; every statement
 * is this file's, and each is bounded by {@link #SCOPE}.
 *
 * <p><b>It discloses no more than the cart page.</b> A {@code /pay-cart} link is one the booker is INVITED to
 * forward, and that page deliberately shows no e-mail and joins no person row ({@code LoadCartBookingsCheck}). So
 * neither does this: the documents carry the as-booked first and last name only, and the room lines no room-mate
 * names (other people's names, typed by the booker). The wizard does not need them back — the guest's e-mail is
 * still in its own state, and room-mate names only drive "Book their place", which matches them against an
 * account's members, and a guest has none (security review, 2026-12-07: an earlier draft returned both).
 * Three further conjuncts confine the read to the wizard's read-back:
 * <ul>
 *   <li>{@code person=null} — GUEST bookings only. A member's booking (person set) is read under the member's
 *       own session, never here; so a member's forwarded cart link reads nothing, and no person row is joined.</li>
 *   <li>{@code creationDate>=$4}, now minus {@link #READ_BACK_WINDOW} — the summary, payment and confirmation
 *       steps follow the submit within minutes; a day covers a slow gateway round trip and a tab left open.</li>
 *   <li>{@code id in $3} — the ids the client holds; ids are sequential, so this narrows, it does not guard.</li>
 * </ul>
 *
 * <p><b>Read as the server</b>: the caller's state is replaced by an empty one, so no client read policy or
 * scope applies — the cart conjunct is the boundary. The statements mirror the front office's loader, which
 * rebuilds entities from the reply exactly as it does from {@code executeQueryBatch}; keep the two in step.
 *
 * <p><b>Argument</b>: {@code [cartUuid, eventId, includeCancelled, [documentId, …]]}.
 * <b>Reply</b>: a {@code Batch} of five {@code QueryResult}s WITH metadata, in the loader's order — documents,
 * attendances, room lines, recording lines, linked room-mate lines. A malformed argument is refused; an
 * unknown cart reads empty, like the cart endpoints.
 *
 * <p>The uuid is a capability: it is not logged here, and must not be added to any line that is.
 *
 * @author Claude Code
 */
public final class CartPendingBookingsEndpoint extends AsyncFunctionBusCallEndpoint<Object, Batch<QueryResult>> {

    /** Mirrored in the front office (cart-pending-bookings-service.ts). */
    public static final String CART_PENDING_BOOKINGS_ADDRESS = "modality/service/payment/cartPendingBookings";

    /** A cart uuid is 36 characters; this only stops a megabyte of text reaching the statement. */
    static final int MAX_CART_UUID_LENGTH = 64;

    /** A wizard session books a handful of people; far beyond any real one. */
    static final int MAX_DOCUMENT_IDS = 50;

    /** How long after its submit a guest booking can be read back here. */
    static final Duration READ_BACK_WINDOW = Duration.ofHours(24);

    /**
     * The bound every statement shares: the event, THIS cart, the ids the client holds — and only guest bookings
     * submitted within {@link #READ_BACK_WINDOW}. Every value is a bound parameter.
     */
    static final String SCOPE = "event=$1 and cart.uuid=$2 and id in $3 and person=null and creationDate>=$4";

    static final String DOCUMENTS_DQL =
        "select id,ref,person_firstName,person_lastName,"
        + "price_net,price_deposit,price_minDeposit,inPerson,confirmed from Document where %s order by ref";

    /** Every attendance (the stay range spans nights and meals); the class count filters on the family. */
    static final String ATTENDANCES_DQL =
        "select id,date,documentLine.document.id,scheduledItem.item.family.code from Attendance"
        + " where documentLine.(!cancelled and document.(%s))";

    /** Room lines — without the room-mate name slots, which are other people's names (see the class comment). */
    static final String ROOM_LINES_DQL =
        "select document.id,share_mate,share_owner,"
        + "item.(share_mate,name,label.(en,fr,de,es,pt)) from DocumentLine"
        + " where !cancelled and document.(%s) and item.family.code='acco'";

    static final String RECORDING_LINES_DQL =
        "select document.id from DocumentLine where !cancelled and document.(%s) and item.family.code='record'";

    /** Mates linked to one of these bookings' rooms: only the OWNER's document id, which is in the cart. */
    static final String LINKED_MATE_LINES_DQL =
        "select share_mate_ownerDocumentLine.document.id from DocumentLine"
        + " where !cancelled and share_mate_ownerDocumentLine.document.(%s)";

    public CartPendingBookingsEndpoint() {
        super(CART_PENDING_BOOKINGS_ADDRESS, CartPendingBookingsEndpoint::load);
    }

    /** The validated argument. */
    record Request(String cartUuid, long eventId, boolean includeCancelled, Long[] documentIds) {
    }

    static Future<Batch<QueryResult>> load(Object argument) {
        Request request = parse(argument);
        if (request == null)
            return Future.failedFuture("Invalid cart bookings request");
        Batch<QueryArgument> batch = new Batch<>(queries(request, Instant.now()).toArray(new QueryArgument[0]));
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(),
            () -> QueryService.executeQueryBatch(batch));
    }

    /** The five statements, each bounded by {@link #SCOPE}, in the loader's order. */
    static List<QueryArgument> queries(Request request, Instant now) {
        String scope = SCOPE + (request.includeCancelled() ? "" : " and !cancelled");
        Object[] parameters = { request.eventId(), request.cartUuid(), request.documentIds(), now.minus(READ_BACK_WINDOW) };
        List<QueryArgument> queries = new ArrayList<>();
        for (String dql : statements(scope))
            queries.add(DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(dql, parameters));
        return queries;
    }

    static List<String> statements(String scope) {
        return List.of(
            String.format(DOCUMENTS_DQL, scope),
            String.format(ATTENDANCES_DQL, scope),
            String.format(ROOM_LINES_DQL, scope),
            String.format(RECORDING_LINES_DQL, scope),
            String.format(LINKED_MATE_LINES_DQL, scope));
    }

    /** {@code [cartUuid, eventId, includeCancelled, [ids…]]}, or null when anything is off. */
    static Request parse(Object argument) {
        List<Object> items = asList(argument);
        if (items == null || items.size() != 4)
            return null;
        if (!(items.get(0) instanceof String cartUuid) || cartUuid.isBlank() || cartUuid.length() > MAX_CART_UUID_LENGTH)
            return null;
        Long eventId = positiveId(items.get(1));
        if (eventId == null || !(items.get(2) instanceof Boolean includeCancelled))
            return null;
        List<Object> rawIds = asList(items.get(3));
        if (rawIds == null || rawIds.isEmpty() || rawIds.size() > MAX_DOCUMENT_IDS)
            return null;
        Long[] ids = new Long[rawIds.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = positiveId(rawIds.get(i));
            if (ids[i] == null)
                return null;
        }
        return new Request(cartUuid, eventId, includeCancelled, ids);
    }

    /** An array however the bus delivered it: a Java array, an AST array, or a list. */
    static List<Object> asList(Object value) {
        if (value instanceof Object[] array)
            return new ArrayList<>(Arrays.asList(array));
        if (value instanceof ReadOnlyAstArray ast) {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < ast.size(); i++)
                list.add(ast.getElement(i));
            return list;
        }
        if (value instanceof List<?> list)
            return new ArrayList<>(list);
        return null;
    }

    /** A positive whole number (JSON may send 5 as 5.0), or null. */
    static Long positiveId(Object value) {
        if (!(value instanceof Number n))
            return null;
        double d = n.doubleValue();
        if (d <= 0 || d != Math.rint(d) || d > Long.MAX_VALUE)
            return null;
        return n.longValue();
    }
}
