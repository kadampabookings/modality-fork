package one.modality.ecommerce.document.service.spi.impl.server;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.Map;
import java.util.Set;

/**
 * The rule behind {@code DocumentService.loadBookingReplay}: the recorded events of a booking, for the back office to
 * show the booking as it was after each change. Design: docs/design/booking-history-replay.md (aggregate repo).
 *
 * <p><b>Why an endpoint, and not a query on {@code History.changes}.</b> That column holds the events whole: the name,
 * the email and the request as they were submitted. And no row rule narrows a back office's reads of {@code History} to
 * its own events ({@code HistoryReadScope} only observes). So this asks for the grant on THIS booking, and gives out the
 * fields of {@link #ALLOWED_FIELDS} and no others.
 *
 * <p><b>Who.</b> A verified back-office session of a person of their own, who may reach {@link #REGISTRATION_ROUTE} in the
 * organisation and event that OWN the booking, as the database says. The booking is the only thing the call names. A
 * missing booking and somebody else's get the same refusal, so this is no oracle for booking ids.
 *
 * <p><b>An allow list, by event type.</b> A field added to an event later, or a new event, stays on the server until it is
 * listed here; the row then says it is not complete. BookingReplayCheck fails when an event's codec has a field that is
 * neither allowed nor in its list of fields kept back.
 *
 * <p>Room-mates' names are given: the Options tab shows them. Nothing read here is logged.
 *
 * @author Claude Code
 */
final class BookingReplay {

    /** The screen a booking's detail panel belongs to. */
    static final String REGISTRATION_ROUTE = "/registration";

    static final String NOT_READ = "The booking's history could not be read";

    /** Who owns the booking: event, organisation. */
    static final String OWNER_SQL =
        "select e.id, e.organization_id from document d join event e on e.id = d.event_id where d.id = $1";

    /** The history in the order it was written, which is the order the events are played in. */
    static final String HISTORY_SQL = "select h.id, h.changes from history h where h.document_id = $1 order by h.id";

    private static final String CODEC = "$codec";

    /**
     * What is given of each event, beside its type and its booking. Left out on purpose: who the booking is for
     * ({@code AddDocumentEvent}), what they wrote ({@code AddRequestEvent}), their carers, the facility fee (which says
     * something of their means or health), and the persons and bookings other events point to — except the room owner's
     * line, by its id alone. Such an event is still given, so the screen can say that it happened.
     */
    static final Map<String, Set<String>> ALLOWED_FIELDS = Map.ofEntries(
        // The booking
        Map.entry("AddDocumentEvent", Set.of("event", "inPerson", "earlyBird", "creationDate")),
        Map.entry("CancelDocumentEvent", Set.of("cancelled", "read")),
        Map.entry("AddRequestEvent", Set.of()),
        Map.entry("ApplyFacilityFeeEvent", Set.of()),
        Map.entry("EditCarersInfoEvent", Set.of()),
        Map.entry("ConfirmDocumentEvent", Set.of("confirmed", "read")),
        Map.entry("FlagDocumentEvent", Set.of("flagged")),
        Map.entry("MarkDocumentAsArrivedEvent", Set.of("arrived", "read")),
        Map.entry("MarkDocumentAsCheckedOutEvent", Set.of("checkedOut", "read")),
        Map.entry("MarkDocumentAsReadEvent", Set.of("read")),
        Map.entry("MarkDocumentAsWillPayEvent", Set.of("willPay")),
        Map.entry("MarkDocumentPassAsReadyEvent", Set.of("passReady", "read")),
        Map.entry("MarkDocumentPassAsUpdatedEvent", Set.of("read")),
        Map.entry("MarkDocumentAsKnownEvent", Set.of()),
        Map.entry("MarkDocumentAsUnknownEvent", Set.of()),
        Map.entry("MarkDocumentAsVerifiedEvent", Set.of()),
        Map.entry("MarkDocumentAsUncheckedEvent", Set.of()),
        Map.entry("CancelOtherMultipleBookingsEvent", Set.of()),
        Map.entry("GetBackCancelledMultipleBookingsDepositEvent", Set.of()),
        Map.entry("MergeMultipleBookingsOptionsEvent", Set.of()),
        Map.entry("MarkNotMultipleBookingEvent", Set.of()),
        // Its options
        Map.entry("AddDocumentLineEvent", Set.of("documentLine", "site", "item", "allocate", "pool", "breakfastIncluded")),
        Map.entry("RemoveDocumentLineEvent", Set.of("documentLine")),
        Map.entry("CancelDocumentLineEvent", Set.of("documentLine", "cancelled", "read")),
        Map.entry("PriceDocumentLineEvent",
            Set.of("documentLine", "price_net", "price_minDeposit", "price_custom", "price_discount")),
        Map.entry("AllocateDocumentLineEvent", Set.of("documentLine", "resourceConfiguration", "item", "reserved", "pool")),
        Map.entry("ReleaseDocumentLineEvent", Set.of("documentLine", "released")),
        Map.entry("MarkDocumentLineAsSystemAllocatedEvent", Set.of("documentLine", "systemAllocated")),
        Map.entry("EditShareMateInfoDocumentLineEvent", Set.of("documentLine", "ownerName")),
        Map.entry("EditShareOwnerInfoDocumentLineEvent", Set.of("documentLine", "matesNames", "quantity")),
        Map.entry("LinkMateToOwnerDocumentLineEvent", Set.of("documentLine", "ownerDocumentLine")),
        // Their days
        Map.entry("AddAttendancesEvent", Set.of("documentLine", "attendances", "scheduledItems", "dates", "vod")),
        Map.entry("RemoveAttendancesEvent", Set.of("documentLine", "attendances", "scheduledItems", "dates")),
        Map.entry("SetAttendancesVideoAccessEvent", Set.of("documentLine", "attendances", "scheduledItems", "dates", "vod")),
        // The payments
        Map.entry("AddMoneyTransferEvent", Set.of("moneyTransfer", "amount", "pending", "successful")),
        Map.entry("UpdateMoneyTransferEvent", Set.of("moneyTransfer", "amount", "pending", "successful")),
        Map.entry("RemoveMoneyTransferEvent", Set.of("moneyTransfer"))
    );

    /** Given with every event: the booking asked for. */
    static final String DOCUMENT = "document";

    private BookingReplay() {
    }

    /**
     * {@code {rows: [{id, isComplete, events: [{$codec, …}]}]}}, oldest first; {@code id} is the history row's.
     *
     * @param state the caller's state, captured on the caller's own thread before the first async step
     */
    static Future<Object> load(Object state, Object documentId) {
        Integer bookingId = MoneyTransferVerification.positiveInt(documentId);
        // Before anything is read: a caller the guard would refuse whatever the booking makes the server look nothing up
        if (bookingId == null || RouteAccessGuard.backOfficeCallerPersonId(state) == null)
            return RouteAccessGuard.refused();
        return query(OWNER_SQL, bookingId).compose(owner -> {
            if (owner.getRowCount() == 0)
                return RouteAccessGuard.refused();
            Object eventId = owner.getValue(0, 0), organizationId = owner.getValue(0, 1);
            // The guard reads the caller from the thread, and the query above has left it
            return ThreadLocalStateHolder.runWithState(state, () ->
                RouteAccessGuard.whenCallerMayReach(REGISTRATION_ROUTE, organizationId, eventId, () ->
                    query(HISTORY_SQL, bookingId).map(BookingReplay::toReply)));
        });
    }

    /** Runs a read as the server: {@code changes} is not for client statements. A failure is not repeated to the caller. */
    private static Future<QueryResult> query(String statement, Object parameter) {
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), () ->
            QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(statement)
                .setParameters(parameter)
                .build()))
            .recover(failure -> {
                Console.log("[BookingReplay] a read failed: " + failure.getClass().getSimpleName());
                return Future.failedFuture(NOT_READ);
            });
    }

    private static Object toReply(QueryResult history) {
        AstArray rows = AST.createArray();
        for (int row = 0; row < history.getRowCount(); row++)
            rows.push(toRow(history.getValue(row, 0), history.getValue(row, 1)));
        AstObject reply = AST.createObject();
        reply.setArray("rows", rows);
        return reply;
    }

    /**
     * One history row. {@code isComplete} is false when something of it is not in {@code events}: nothing was recorded, it
     * does not parse, or it holds an event or a value this class does not know. A field kept back on purpose does not
     * count: it is never missing from what the screen shows.
     */
    static AstObject toRow(Object historyId, Object changes) {
        AstArray events = AST.createArray();
        boolean isComplete = false;
        ReadOnlyAstArray recorded = parse(changes);
        if (recorded != null) {
            isComplete = recorded.size() > 0;
            for (int i = 0; i < recorded.size(); i++) {
                Object element = recorded.getElement(i); // an Object local: inferred, it is cast to a node, and a number throws
                AstObject event = element instanceof ReadOnlyAstObject object ? allowedEvent(object) : null;
                if (event == null)
                    isComplete = false;
                else
                    events.push(event);
            }
        }
        AstObject row = AST.createObject();
        row.setScalar("id", historyId);
        row.setScalar("isComplete", isComplete);
        row.setArray("events", events);
        return row;
    }

    /** What may be given of an event, or null when its type is not known or an allowed field holds something unexpected. */
    private static AstObject allowedEvent(ReadOnlyAstObject recorded) {
        Object codec = recorded.get(CODEC);
        Set<String> fields = codec instanceof String ? ALLOWED_FIELDS.get(codec) : null;
        if (fields == null)
            return null;
        AstObject event = AST.createObject();
        event.setScalar(CODEC, codec);
        if (!copy(DOCUMENT, recorded, event))
            return null;
        for (String field : fields)
            if (!copy(field, recorded, event))
                return null;
        return event;
    }

    /** Copies a plain value, or a list of them. An object is refused: nobody has said what may be in it. */
    private static boolean copy(String field, ReadOnlyAstObject from, AstObject to) {
        Object value = from.get(field);
        if (value == null)
            return true;
        if (AST.isArray(value)) {
            ReadOnlyAstArray list = (ReadOnlyAstArray) value;
            AstArray copy = AST.createArray();
            for (int i = 0; i < list.size(); i++) {
                Object element = list.getElement(i);
                if (AST.isNode(element))
                    return false;
                copy.push(element);
            }
            to.setArray(field, copy);
            return true;
        }
        if (AST.isNode(value))
            return false;
        to.setScalar(field, value);
        return true;
    }

    /** The recorded events, or null when there are none to read (a KBS2 row, a note, a text that is not a JSON list). */
    private static ReadOnlyAstArray parse(Object changes) {
        if (!(changes instanceof String json) || json.isBlank())
            return null;
        try {
            return AST.parseArray(json, "json");
        } catch (RuntimeException e) {
            return null; // the text itself is never logged
        }
    }
}
