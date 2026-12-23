package one.modality.hotel.server.resource;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/**
 * Which guests leaving a room are the ones arriving in it the same day, on another booking: somebody staying on from one
 * event to the next. Household sees a turnover there and prepares the room for a stranger; it has no name to tell by, on
 * purpose, so the server compares and answers.
 *
 * <p><b>What crosses is pairs of booking-line ids, and nothing about who.</b> Household already reads those lines, without
 * any personal field. Do not add a name, an address, a person id or the reason of a match to this reply. The comparison
 * includes bookings another organisation made in the centre's own rooms (the lines Household shows as anonymous); that
 * two of them are one guest is all it says.
 *
 * <p><b>The same person record, or the same name AND the same email.</b> Never the name alone: a wrong match leaves a room
 * uncleaned for a new guest. Never the email alone: a family books under one address. 41% of the largest centre's room
 * bookings have no person record (kbs_local, 2026-12-23), hence the second rule.
 *
 * @author Claude Code
 */
final class SameGuests {

    private SameGuests() {
    }

    /** The longest range asked at once; the Gantt loads whole weeks round the dates on screen. */
    static final int MAX_WINDOW_DAYS = 200;

    /** What was asked: the centre, and the first and last arrival day, both included. */
    record Window(int organizationId, LocalDate from, LocalDate to) {
    }

    /**
     * The pairs (line leaving, line arriving). {@code $1} = organization, {@code $2} = first arrival day, {@code $3} = last.
     * The stays are materialised so the active-lines date index decides once which lines are read, and the self-join
     * then compares a few hundred of them. The filters are the household page's own: a room, nothing cancelled, abandoned
     * or released.
     */
    static final String PAIRS_SQL =
        "with own as materialized (select r.id from" + RoomAccess.OWN_ROOMS + " where o.id = $1::int)," +
        " stay as materialized (" +
        "select dl.id, dl.document_id, coalesce(r.kbs2_to_kbs3_global_resource_id, r.id) as room, dl.start_date, dl.end_date," +
        " d.person_id, lower(btrim(d.person_email)) as email, lower(btrim(d.person_abc_names)) as names" +
        " from document_line dl" +
        " join document d on d.id = dl.document_id" +
        " join resource_configuration rc on rc.id = dl.resource_configuration_id" +
        " join resource r on r.id = rc.resource_id" +
        " where dl.resource_configuration_id is not null and not dl.cancelled and not dl.abandoned and not dl.backend_released" +
        " and not d.cancelled and not d.abandoned" +
        " and dl.end_date >= $2::date - 1 and dl.start_date <= $3::date" +
        " and coalesce(r.kbs2_to_kbs3_global_resource_id, r.id) in (select id from own))" +
        " select l.id, a.id from stay l" +
        " join stay a on a.room = l.room and a.start_date = l.end_date + 1 and a.document_id <> l.document_id" +
        " where a.start_date >= $2::date and (a.person_id = l.person_id" +
        " or a.email = l.email and a.names = l.names and a.email <> '' and a.names <> '')" +
        " order by l.id, a.id";

    /**
     * The window an argument asks for, {@code [organizationId, fromDate, toDate]} exactly, or null when it is not one: two
     * dates (a {@code LocalDate} or its ISO text), in order, at most {@link #MAX_WINDOW_DAYS} days.
     */
    static Window windowOf(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length != 3)
            return null;
        Integer organizationId = RoomAccess.positiveIntOf(arguments[0]);
        LocalDate from = dateOf(arguments[1]);
        LocalDate to = dateOf(arguments[2]);
        if (organizationId == null || from == null || to == null || to.isBefore(from)
            || ChronoUnit.DAYS.between(from, to) >= MAX_WINDOW_DAYS)
            return null;
        return new Window(organizationId, from, to);
    }

    /** A date from what the wire carries, its year bounded: Java parses years PostgreSQL cannot store. */
    private static LocalDate dateOf(Object value) {
        LocalDate day = null;
        if (value instanceof LocalDate already)
            day = already;
        else if (value instanceof String text) {
            try {
                day = LocalDate.parse(text);
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        return day == null || day.getYear() < 1900 || day.getYear() > 2200 ? null : day;
    }

    /** The pairs of the centre's rooms over the window. Must be called on the caller's thread. */
    static Future<Object> load(Object argument) {
        Window window = windowOf(argument);
        if (window == null)
            return RouteAccessGuard.refused();
        return HouseholdAccess.whenMayUse(window.organizationId(), () ->
            RoomAccess.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(PAIRS_SQL)
                .setParameters(window.organizationId(), window.from(), window.to())
                .build()))
            .map(SameGuests::toReply));
    }

    /** The rows as {@code {pairs: [{leavingLineId, arrivingLineId}]}}. */
    static Object toReply(QueryResult result) {
        AstArray pairs = AST.createArray();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++) {
                AstObject pair = AST.createObject();
                pair.setScalar("leavingLineId", result.getValue(row, 0));
                pair.setScalar("arrivingLineId", result.getValue(row, 1));
                pairs.push(pair);
            }
        AstObject reply = AST.createObject();
        reply.setArray("pairs", pairs);
        return reply;
    }
}
