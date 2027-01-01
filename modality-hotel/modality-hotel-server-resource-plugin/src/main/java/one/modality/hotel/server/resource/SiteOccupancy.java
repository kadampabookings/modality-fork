package one.modality.hotel.server.resource;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * The rule behind {@link SiteOccupancyEndpoint}: the stays in the rooms of a site over some nights.
 *
 * <h3>It answers across the read scope, deliberately</h3>
 *
 * <p>Staff read the bookings of the events they are granted. A festival held at a centre belongs to another organisation,
 * so the centre's staff may not read its bookings, and their own rooms would look free. Bruno decided on 2026-12-30 that
 * each side sees the other's stays <b>by booking reference and without a name</b>, to run the building
 * (docs/design/site-occupancy-endpoint.md in the aggregate).
 *
 * <p><b>What crosses is the seven columns of {@link #STAYS_SQL} and nothing else.</b> No name, person, booking or line id,
 * gender, ordination, note, arrival or payment. SiteOccupancyDbCheck pins the seven, so an eighth has to be decided.
 *
 * <h3>Who may ask</h3>
 *
 * <p>The site comes from the client, so it is the target of the check and not a value trusted. The grant must be held in
 * the organisation that owns the site ({@code site.organization_id}, which V0206 keeps from changing), and every refusal
 * says the same thing, so nobody learns which sites exist. The festival way in names an event only, and is kept to
 * organisation {@link #FESTIVAL_ORGANIZATION_ID}: an event may be given its venue late, so without that limit anyone
 * granted an event without one could name another centre and read its rooms.
 *
 * @author Claude Code
 */
final class SiteOccupancy {

    private SiteOccupancy() {
    }

    /** The rooms page; {@link #mayReachRooms} says which other screens are enough. */
    static final String REGISTRATION_ROUTE = "/registration";

    /** NKT, whose festivals are the only events held at another organisation's centre (Bruno, 2026-12-30). */
    static final int FESTIVAL_ORGANIZATION_ID = 1;

    /** The most nights asked at once: the rooms page loads 180 days and 14 on each side. */
    static final int MAX_NIGHTS = 230;
    /**
     * The most nights of a festival, early arrivals and late departures included. The longest hosted one had 19 (2026). An
     * event's dates are columns its staff may write, so without a limit of its own they could be stretched over months of
     * the host's calendar.
     */
    static final int MAX_FESTIVAL_NIGHTS = 31;
    /** How far back and ahead of today the nights may lie, as on the arrivals page. */
    static final int MAX_DAYS_BACK = 400;
    static final int MAX_DAYS_AHEAD = 730;

    /** The first and last night asked for, both included. */
    record Nights(LocalDate first, LocalDate last) {
    }

    /** What to read once the caller has been allowed, and the target the grant is checked against. */
    record Target(int siteId, Nights nights, int organizationId, Integer eventId) {
    }

    /**
     * A site's owner. The site's own event, which KBS2's sites have, is not asked for: those rooms are copies of the
     * centre's, so a grant for that one event would show every event's guests. {@code $1} = site.
     */
    static final String SITE_SQL = "select s.organization_id from site s where s.id = $1::int";

    /**
     * A festival's venue and nights, from its early-arrival day to its late-departure day: its guests sleep there on those
     * too, beside the centre's own (Bruno, 2027-01-01). Neither can shorten the festival's own dates.
     * {@code $1} = event, {@code $2} = the organisation that runs festivals.
     */
    static final String FESTIVAL_SQL =
        "select e.venue_id, least(e.start_date, e.pre_date), greatest(e.end_date, e.post_date) from event e" +
        " where e.id = $1::int and e.organization_id = $2::int and e.venue_id is not null";

    /**
     * The stays. {@code $1} = site, {@code $2} = first night, {@code $3} = last night.
     *
     * <p>{@code keys}: the site's rooms as the pages know them. A KBS2 copy stands for the global room it is linked to, but
     * only when both belong to the same centre: the link is a column staff may write, and following it further would show
     * another centre's guests to whoever pointed a room at it.
     * The other way round, a booking's room stands for the centre's room it is linked to only when it is the centre's own
     * or a festival's: otherwise pointing another centre's room at one's own would show who sleeps there.
     *
     * <p>{@code line}: the bookings of those nights, first, through the active-lines date index; starting from the rooms
     * would read every copy each past event made of them. They count as on the rooms page: nothing cancelled, abandoned
     * or released.
     *
     * <p>{@code run}: a stay with nights missing gives one row per unbroken stretch of the nights attended, so a room free
     * in between reads as free. Flagged but without any night on record, it is shown whole rather than not at all.
     *
     * <p>A stay of an event that is neither the centre's nor a festival's comes without its event and reference: the room is
     * taken, and that is all. There is none on staging (2026-12-30), but a set-up may be moved to another room by a write.
     */
    static final String STAYS_SQL = """
        with keys as materialized (
          select distinct case when gs.organization_id = s.organization_id then g.id else r.id end as room_id
          from resource r
            join site s on s.id = r.site_id
            left join resource g on g.id = r.kbs2_to_kbs3_global_resource_id
            left join site gs on gs.id = g.site_id
          where r.site_id = $1::int),
        line as materialized (
          select dl.id, dl.document_id, dl.item_id, dl.resource_configuration_id, dl.quantity,
            dl.start_date, dl.end_date, dl.has_attendance_gap
          from document_line dl
          where dl.resource_configuration_id is not null and not dl.cancelled
            and not dl.abandoned and not dl.backend_released
            and dl.start_date <= $3::date and dl.end_date >= $2::date),
        stay as materialized (
          select coalesce(linked.room_id, own.room_id) as room_id, line.*,
            case when e.id is not null then d.event_id end as event_id, case when e.id is not null then d.ref end as ref
          from line
            join site asked on asked.id = $1::int
            join resource_configuration rc on rc.id = line.resource_configuration_id
            join resource r on r.id = rc.resource_id
            join site rs on rs.id = r.site_id
            left join keys own on own.room_id = r.id
            left join keys linked on linked.room_id = r.kbs2_to_kbs3_global_resource_id
              and rs.organization_id in (asked.organization_id, %1$d)
            join document d on d.id = line.document_id
            left join event e on e.id = d.event_id and e.organization_id in (asked.organization_id, %1$d)
            join item i on i.id = line.item_id
            join item_family f on f.id = i.family_id
          where coalesce(linked.room_id, own.room_id) is not null
            and f.code = 'acco' and not d.cancelled and not d.abandoned),
        night as (
          select stay.id, a.date, a.date - (dense_rank() over (partition by stay.id order by a.date))::int as run
          from stay join attendance a on a.document_line_id = stay.id and a.present
          where stay.has_attendance_gap),
        run as (
          select id, min(date) as first_night, max(date) as last_night from night group by id, run)
        select stay.room_id, stay.resource_configuration_id, stay.event_id, stay.ref,
          coalesce(run.first_night, stay.start_date) as first_night,
          coalesce(run.last_night, stay.end_date) as last_night,
          stay.quantity
        from stay left join run on run.id = stay.id
        where coalesce(run.first_night, stay.start_date) <= $3::date
          and coalesce(run.last_night, stay.end_date) >= $2::date
        order by 1, 5, 3, 4
        """.formatted(FESTIVAL_ORGANIZATION_ID);

    /** The nights between two dates the wire carried, or null when they are not a range that may be asked. */
    static Nights nightsOf(LocalDate today, Object first, Object last) {
        LocalDate from = SameGuests.dateOf(first);
        LocalDate to = SameGuests.dateOf(last);
        return from == null || to == null || to.isBefore(from)
            || ChronoUnit.DAYS.between(from, to) + 1 > MAX_NIGHTS
            || from.isBefore(today.minusDays(MAX_DAYS_BACK)) || to.isAfter(today.plusDays(MAX_DAYS_AHEAD))
            ? null : new Nights(from, to);
    }

    /** The stays of the site or festival asked for. Must be called on the caller's thread. */
    static Future<Object> load(Object argument) {
        if (!(argument instanceof Object[] arguments) || arguments.length != 1 && arguments.length != 3)
            return RouteAccessGuard.refused();
        Integer id = RoomAccess.positiveIntOf(arguments[0]);
        Nights nights = arguments.length == 3 ? nightsOf(LocalDate.now(), arguments[1], arguments[2]) : null;
        if (id == null || arguments.length == 3 && nights == null)
            return RouteAccessGuard.refused();
        // Read now: the caller's state is gone once the first async step returns. A caller the guard would refuse
        // whatever the target is refused before the database is asked anything.
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        if (RouteAccessGuard.backOfficeCallerPersonId(state) == null)
            return RouteAccessGuard.refused();
        return (nights == null ? festivalTarget(id) : siteTarget(id, nights))
            .compose(target -> target == null ? RouteAccessGuard.refused()
                : mayReachRooms(state, target).compose(may -> may ? stays(target) : RouteAccessGuard.refused()));
    }

    /** A site as the target of the check, or null when there is none. */
    private static Future<Target> siteTarget(int siteId, Nights nights) {
        return query(SITE_SQL, siteId).map(site -> site.getRowCount() == 0 ? null
            : new Target(siteId, nights, RoomAccess.positiveIntOf(site.getValue(0, 0)), null));
    }

    /** A festival's venue over its nights, or null when the event is no festival, has no venue, is too long or lies too far away. */
    private static Future<Target> festivalTarget(int eventId) {
        return query(FESTIVAL_SQL, eventId, FESTIVAL_ORGANIZATION_ID).map(event -> {
            Nights nights = event.getRowCount() == 0 ? null
                : nightsOf(LocalDate.now(), event.getValue(0, 1), event.getValue(0, 2));
            return nights == null || ChronoUnit.DAYS.between(nights.first(), nights.last()) + 1 > MAX_FESTIVAL_NIGHTS ? null
                : new Target(RoomAccess.positiveIntOf(event.getValue(0, 0)), nights, FESTIVAL_ORGANIZATION_ID, eventId);
        });
    }

    /**
     * Whether the caller may open Registration or Household for the target, or, when it is the centre's own site, Reception,
     * which shows today's rooms there, or Rooms set-up, which must know who is in a room before changing it. Neither has a
     * use for a festival by its event. Asked before the read, never around it.
     */
    private static Future<Boolean> mayReachRooms(Object state, Target target) {
        return RoomAccess.mayReach(state, REGISTRATION_ROUTE, target.organizationId(), target.eventId())
            .compose(may -> may ? Future.succeededFuture(true)
                : RoomAccess.mayReach(state, HouseholdAccess.HOUSEHOLD_ROUTE, target.organizationId(), target.eventId()))
            .compose(may -> may || target.eventId() != null ? Future.succeededFuture(may)
                : RoomAccess.mayReach(state, RoomAccess.RECEPTION_ROUTE, target.organizationId()))
            .compose(may -> may || target.eventId() != null ? Future.succeededFuture(may)
                : RoomAccess.mayReach(state, RoomAccess.ROOMS_SETUP_ROUTE, target.organizationId()));
    }

    private static Future<Object> stays(Target target) {
        return query(STAYS_SQL, target.siteId(), target.nights().first(), target.nights().last())
            .map(result -> toReply(result, target.nights()));
    }

    /** Runs a read as the server, across the caller's read scope. A failure is logged by the query service, not repeated to the caller. */
    private static Future<QueryResult> query(String statement, Object... parameters) {
        return RoomAccess.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
            .setStatement(statement)
            .setParameters(parameters)
            .build())).recover(failure -> Future.failedFuture("The rooms could not be read"));
    }

    /**
     * The rows as {@code {firstNight, lastNight, stays: [{roomId, configurationId, eventId, ref, firstNight, lastNight, people}]}},
     * nights as ISO text. The outer two are the nights read: whoever asks by a festival does not choose them, and must not
     * take a night that was not read for a free one.
     */
    static Object toReply(QueryResult result, Nights nights) {
        AstArray stays = AST.createArray();
        for (int row = 0; row < result.getRowCount(); row++) {
            AstObject stay = AST.createObject();
            Object firstNight = result.getValue(row, 4), lastNight = result.getValue(row, 5);
            stay.setScalar("roomId", result.getValue(row, 0));
            stay.setScalar("configurationId", result.getValue(row, 1));
            stay.setScalar("eventId", result.getValue(row, 2));
            stay.setScalar("ref", result.getValue(row, 3));
            stay.setScalar("firstNight", firstNight.toString());
            stay.setScalar("lastNight", lastNight.toString());
            stay.setScalar("people", result.getValue(row, 6));
            stays.push(stay);
        }
        AstObject reply = AST.createObject();
        reply.setScalar("firstNight", nights.first().toString());
        reply.setScalar("lastNight", nights.last().toString());
        reply.setArray("stays", stays);
        return reply;
    }
}
