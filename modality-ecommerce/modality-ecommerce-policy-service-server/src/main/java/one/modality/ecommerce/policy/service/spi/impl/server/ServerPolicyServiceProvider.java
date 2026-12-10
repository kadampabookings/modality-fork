package one.modality.ecommerce.policy.service.spi.impl.server;

import dev.webfx.platform.async.Batch;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.entity.DqlQueries;
import one.modality.base.shared.entities.Event;
import one.modality.base.shared.entities.ScheduledItem;
import one.modality.ecommerce.policy.service.LoadPolicyArgument;
import one.modality.ecommerce.policy.service.PolicyAggregate;
import one.modality.ecommerce.policy.service.spi.PolicyServiceProvider;

import java.time.LocalDate;

/**
 * @author Bruno Salmon
 */
public final class ServerPolicyServiceProvider implements PolicyServiceProvider {

    // ── Shared DQL fragments for scheduled items queries (loadPolicy & loadAvailabilities) ──

    // Labels are selected as BARE FKs everywhere below: the domain model auto-loads a bare Label
    // FK's language columns (Label foreignFields rule — the persistent terms of Label.text's
    // per-language switch, all 9 languages since the `el` branch was added to that switch), so no
    // explicit label.(de,el,…,zht) expansion is needed.

    // Per-rc availability — reserved-partition model (docs/pool-allocation-removal-plan.md, replaces
    // PoolAllocation):
    //  • public beds = rc.max − rc.maxReserved, bookable online iff rc.online. documentLine.reserved
    //    is the partition marker: reserved-bed bookings (reserved=true) never count against the
    //    public partition. documentLine.pool is informative only (the reason, mirroring rc.pool).
    //  • greatest(..., 0) floors the reserved-partition arithmetic at 0: a room whose reserved
    //    partition overlaps an unreserved booking (e.g. maxReserved=1 + 1 public booking on a
    //    1-bed room) must not go negative and cancel out other rooms' availability (found on the
    //    staging rehearsal: ITTP female availability summed to 0 because of two such rooms).
    //  • least(...) then caps by physical occupancy (max − ALL live lines), deliberately NOT
    //    floored: a physically overbooked room contributes negatively so that its overflow
    //    guests consume the pool's remaining free beds (US NEDC twins: 3 free rooms + 1 room
    //    overbooked by 2 → 4 bookable beds, not 6 — matches the former PoolAllocation figures).
    // Both booking sums come from the single-pass `sums` LATERAL below; this expression is pure
    // arithmetic on them, so repeating it in the 4 gender/ordination sum args costs nothing.
    private static final String RC_AVAIL_EXPR =
        "(!rc.online ? 0 : least(greatest(rc.max - coalesce(rc.maxReserved,0) - sums.unreservedQty, 0), rc.max - sums.totalQty))";

    // The scheduled items of the event (alias si): bound to it (or its repeatedEvent), or unbound but at
    // the event venue during the event period or one of its parts. Shared by the main query and the sd CTE
    // (the range of nights its availability is computed for). Reads the e and ep CTEs.
    private static final String SCHEDULED_ITEMS_SCOPE =
        " and (si.event = (select e.finalEvent from e)" +
        "      or si.event=null and si.site = (select e.venue from e) and (si.date >= (select coalesce(e.preDate, e.startDate) from e) and si.date <= (select coalesce(e.postDate, e.endDate) from e) or exists(select ep where si.date>=ep.bstart and si.date<=ep.bend)))";

    // CTEs + SELECT fields + availability subquery (via LATERAL) + FROM + common WHERE conditions
    private static final String SCHEDULED_ITEMS_DQL_BASE =
        "with e as (select coalesce(repeatedEvent,id) as finalEvent,startDate,endDate,preDate,postDate,venue from Event where id=$1)" +
        // Event-part date windows, resolved ONCE. MATERIALIZED is load-bearing: PG12+ inlines a
        // single-reference CTE back into the correlated EXISTS below, re-joining boundaries and
        // scheduled items for EVERY candidate row (231 evaluations / 4.8k buffers for event 1898).
        // The scheduledItem hops use ?. so a boundary carrying an explicit date with no
        // scheduledItem keeps its window (the old inner-join traversal silently dropped such
        // event parts — latent only, no such rows exist today).
        ", ep as materialized (select coalesce(startBoundary.date, startBoundary.scheduledItem?.date) as bstart, coalesce(endBoundary.date, endBoundary.scheduledItem?.date) as bend from EventPart where event=(select e.finalEvent from e))" +
        // The nights the availability is computed for — the first and last date of the scheduled items
        // below. It bounds the event configurations considered: a scheduled item bound to the event or in
        // one of its parts can fall outside the event's own dates.
        // (An aggregate CTE without GROUP BY: the DQL compiler gives it row_number() as its id because
        // min/max are flagged as aggregates — webfx-stack Function, same change.)
        ", sd as materialized (select min(si.date) as sdFirst, max(si.date) as sdLast from ScheduledItem si where bookableScheduledItem=id" +
        SCHEDULED_ITEMS_SCOPE + ")" +
        // Candidate resource configurations, resolved ONCE (materialized, same reason as ep): every
        // global configuration, and the event configurations of any event still running when this
        // one starts. Which one is in force is decided per night in the availability subquery below
        // (room-configuration-override-plan §1, kbs3-aggregate): an EVENT configuration is the
        // room's configuration for its event's nights — from the first night (preDate, else
        // startDate) through its end date (postDate, else endDate), which some events sell — seen by
        // EVERY event, not only its own; otherwise the global configuration covering the night. So a
        // dorm ITTP takes offline is offline for a course held during ITTP. Consecutive events may
        // share nights (the departing event's late-departure nights, the arriving one's early-arrival
        // nights): the ARRIVING event's configuration is in force on them (V0186), and the database
        // refuses one event's window inside another's, so one configuration per room and night.
        // An event configuration may change the room's item
        // and/or capacity (e.g. a 'Cabin' offered as a 'Standard twin' during the event).
        // `x.event?.` (outer joins): a plain dotted path is an inner join, which would drop every
        // global row. Scope = sites of this event's bookable scheduled items (NOT just the venue —
        // event-bound items can sit at other sites); date params $2/$3 are ignored here (harmless
        // superset).
        // Except a MEAL event configuration (a sitting, V0178): it serves only its own event's bookings,
        // so another event's form must not see it — the allocation trigger leaves that event's meal lines
        // unallocated and never refuses them on a sitting's capacity. Its own event matches by id or by the
        // event it repeats, as the trigger's doc.event_id / repeated_event_id. coalesce: an item with no
        // family is not a meal (none on staging, 2026-11-19).
        ", rc as materialized (select x.resource.id as rcResource, x.resource.site.id as rcSite, x.item, x.online, x.allowsMale, x.allowsFemale, x.allowsLay, x.allowsOrdained, x.max, x.maxReserved, x.startDate, x.endDate" +
        ", coalesce(x.event?.preDate, x.event?.startDate) as rcFirst, coalesce(x.event?.postDate, x.event?.endDate) as rcLast" +
        // The beds a WHOLE-ROOM booking of this room's item needs free (V0141: share_owner_quantity := item
        // capacity), read by the whole-room counts below. 1 for an item with no capacity, which is not a
        // whole-room type: clients do not read the counts for it.
        ", coalesce(x.item.capacity, 1) as rcCapacity" +
        " from ResourceConfiguration x" +
        " where (x.event=null or coalesce(x.event?.postDate, x.event?.endDate) >= (select sd.sdFirst from sd)" +
        " and coalesce(x.event?.preDate, x.event?.startDate) <= (select sd.sdLast from sd))" +
        " and (x.event=null or x.event=$1 or x.event=(select e.finalEvent from e) or coalesce(x.item.family?.code, '')!='meals')" +
        " and exists(select ScheduledItem si2 where bookableScheduledItem=id and si2.site=x.resource.site and (si2.event=(select e.finalEvent from e) or si2.event=null and si2.site=(select e.venue from e))))" +
        // The windows of those event configurations, by room — whatever their item: a global
        // configuration is not in force on a night an event configuration of its room covers, nor
        // is an event configuration on a night another one of the room, arriving later, covers (V0186).
        // Its own CTE so the per-night test below reads it without re-joining Event. Bounded to the
        // events meeting those nights (only they can be asked about); V0122's index on
        // event_id lets it start from those events instead of scanning every configuration.
        ", ec as materialized (select x.resource.id as ecResource, coalesce(x.event.preDate, x.event.startDate) as ecFirst, coalesce(x.event.postDate, x.event.endDate) as ecLast" +
        " from ResourceConfiguration x where x.event!=null" +
        " and coalesce(x.event.postDate, x.event.endDate) >= (select sd.sdFirst from sd)" +
        " and coalesce(x.event.preDate, x.event.startDate) <= (select sd.sdLast from sd))" +
        // Beds still free for sharers, per room item, resolved ONCE (room-mate plan §1c). For each live
        // whole-room booking of this event (share_owner): the item's bed capacity — the same figure the
        // invite link's guard uses, so a card never offers a bed that linking would refuse — minus the
        // booker's own bed minus the mates linked to it, floored at 0 per room so an over-linked room cannot
        // eat another room's free bed. A mate whose booking was cancelled keeps counting until unlinked, as
        // in the link guard: reinstating that booking must not overfill the room. A sharing card sums this
        // over the room items it pairs with. Only counts leave the server — never who booked. The mate count
        // is an index probe (document_line_share_mate_owner_document_line_id_idx).
        // The item is As-ALIASED (like rcSite above): only an aliased CTE column is referenced by its literal
        // name. A bare `o.item` is resolved through the domain model as sb.item_id, which this grouped CTE
        // does not produce — "column sb.item_id does not exist".
        // Beds are capped at the room's PUBLIC beds once it is allocated — its max less its reserved beds, as in
        // RC_AVAIL_EXPR — so a room whose beds are all reserved offers nothing to public sharers. The cap only
        // ever lowers the item's capacity, so a card still never offers a bed the invite link's guard refuses.
        // No item-family filter, although only accommodation rows read this figure. `o.item.family.code='acco'`
        // lets Postgres start from the ~400 accommodation items and read every line of each across ALL events
        // (~143k lines for staging event 1898: 28.5s, most of the policy load) before checking the event on the
        // 7.7k room bookings among them. Without it the plan starts from this event's documents
        // (document_event_id_idx, then document_line_document_id_idx): 119ms. The extra groups are harmless:
        // share_owner is also set on parking, teaching and meal lines, but those items have no capacity (so their
        // rows below read null) and clients read freeSharedBeds on accommodation rows only.
        ", sb as materialized (select o.item.id as sbItem, sum(greatest(least(o.item.capacity," +
        " coalesce(o.resourceConfiguration?.max - coalesce(o.resourceConfiguration?.maxReserved, 0), o.item.capacity)) - 1" +
        " - (select count(1) from DocumentLine m where m.share_mate_ownerDocumentLine=o and !m.cancelled), 0)) as freeBeds" +
        " from DocumentLine o where o.share_owner and !o.cancelled and o.document.(!cancelled and event=$1)" +
        // A room allocated to an OFFLINE configuration is not on offer to the public — the regular room cards
        // count its beds as 0 (RC_AVAIL_EXPR) — so its empty bed is not offered to sharers either. A booking not
        // allocated yet still counts: it will normally land in an online room. (An invite link names its room
        // and is checked on its own, so a mate invited into an offline room is unaffected.)
        " and (o.resourceConfiguration=null or o.resourceConfiguration?.online)" +
        " group by o.item.id)" +
        // Sharing places booked but not linked yet, for the WHOLE event: each is a claim on a free bed that the
        // count above cannot see — an uninvited sharer is only linked later, by the back office — so every card
        // subtracts them, or one free bed could be sold to every sharer who asks. Event-wide and carried on every
        // accommodation row, because a sharing item often has no scheduled item of its own (staging event 1957's
        // "Sharing a room" has none): a per-item figure on its own rows never reached the booking form. It can
        // only err towards offering too little once pairings are configured, never a bed twice.
        // No item-family filter here either, for the same reason as above: every sharing item is an accommodation
        // item, so it would narrow nothing, yet it lets the plan start from the items rather than this event's documents.
        // A sharing place is recognised by the LINE's own flag or by its item's, the way IS_SHARE_MATE_LINE
        // already recognises one: a virtual sharing option (room-mate plan Part B) names the ROOM's item and
        // says what it is on the line, so asking the item alone would miss it and its claimed bed would be
        // offered to somebody else as well.
        //
        // A claim is a line that WANTS a bed and has none yet, so a line flagged on its own is only counted
        // while it holds no bed -- quantity 0, which is what a virtual sharing option carries until it is
        // linked (V0117). A sharing ITEM needs no such test: it has no capacity, so it never held one.
        // Without that, the legacy rows that carry the flag on a room they actually occupy would be counted
        // as claims on top of the bed they already have. They are not hypothetical: event 1957's bookings
        // 93 and 105 are single rooms with the flag ticked by mistake -- the registration team then set a
        // custom price, which is what stopped the database charging them 0 -- and counting them would have
        // taken two beds off every sharing card at a live event.
        //
        // "A room with beds" is spelled `capacity>1` and NOT `item.family.code='acco'`, for a reason worth
        // keeping: the family form joins item_family, and the planner then drives the whole CTE from it --
        // 410 accommodation items, an index scan of document_line for each, 143k rows and 57k buffer reads.
        // Measured on staging at event 1898: 31,477 ms, against 72 ms for this form and 15 ms for the
        // item-flag-only query it replaces. capacity>1 also says what is actually meant, since it is exactly
        // the set V0117 governs: a bed in a room that has more than one.
        ", ps as materialized (select count(1) as claims" +
        " from DocumentLine l where (l.item.share_mate or (l.share_mate and l.quantity=0 and l.item.capacity>1))" +
        " and l.share_mate_ownerDocumentLine=null and !l.cancelled" +
        " and l.document.(!cancelled and event=$1))" +
        " select name,label,comment,site.(name,terminal,selfArranged,label),arrivalSite.(name,terminal,selfArranged,label),item.(name,label,perResourceLabel,code,temporal,family.(code,name,label,ord),capacity,share_mate,breakfastIncluded,ord,layAllowed,ordainedAllowed,displayOnly),date,startTime,endTime,timeline?.(site,item,startTime,endTime),cancelled,resource,buddha.hyt" +
        // Availability: for each applicable configuration (from the rc CTE above, matched on the
        // scheduled item's site & item), LATERAL computes availability once, then distributes it
        // to 4 categories. This replaces the former scheduled_resource grid: rc is matched to the
        // scheduled item directly, so no scheduled_resource rows need to exist. Scanning the
        // materialized ~68-row CTE per item replaced the old per-item resource fan-out
        // (16.5k probes / 36k buffers → in-memory scans; 53ms → 25ms for event 1898).
        // `from rc rc`: the FROM-with-LATERAL grammar requires an explicit alias, and it must
        // equal the CTE name — As-aliased CTE columns (rcSite) resolve against the CTE alias.
        ",(select [" +
        "sum(!rc.(allowsMale and allowsLay) ? 0 : " + RC_AVAIL_EXPR + ")," +       // lay male
        "sum(!rc.(allowsFemale and allowsLay) ? 0 : " + RC_AVAIL_EXPR + ")," +     // lay female
        "sum(!rc.(allowsMale and allowsOrdained) ? 0 : " + RC_AVAIL_EXPR + ")," +  // monk
        "sum(!rc.(allowsFemale and allowsOrdained) ? 0 : " + RC_AVAIL_EXPR + ")," + // nun
        // Then the same four categories counted in ROOMS that are entirely free: a whole-room booking is allocated
        // into ONE room with every bed free on every night (deferred_allocate_document_line: partition and
        // physical room both >= share_owner_quantity, the item's capacity). The bed sums above cannot say that --
        // one stray single-bed booking in each of two twins reads as 2 free beds, and event 1957 offered its
        // last Standard twin bed as "Book the room", refused at submit. Appended, so a client reading only the
        // first four elements is unaffected.
        "sum((!rc.(allowsMale and allowsLay) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)," +       // lay male rooms
        "sum((!rc.(allowsFemale and allowsLay) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)," +     // lay female rooms
        "sum((!rc.(allowsMale and allowsOrdained) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)," +  // monk rooms
        "sum((!rc.(allowsFemale and allowsOrdained) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)," + // nun rooms
        // Then the beds, and the entirely free rooms, open to EITHER sex -- the only ones a booking with no
        // gender can have: the allocation trigger (V0154) gives document.person_male null nothing but a
        // configuration with allows_male AND allows_female. The four sums above cannot say it, since a mixed
        // bed is counted once as a man's and once as a woman's: "10 and 10" is ten mixed beds, or ten men's
        // beds and ten women's -- and in the second case a booking without a gender is refused as sold out
        // while the client, reading 10 and 10, saw no reason to ask for one (event 1987's Dormitory).
        // Lay and ordained apart, as the trigger treats an unknown ordination as lay. Appended, like the
        // rooms, so a client reading only the first eight elements is unaffected.
        "sum(!rc.(allowsMale and allowsFemale and allowsLay) ? 0 : " + RC_AVAIL_EXPR + ")," +       // either sex, lay
        "sum(!rc.(allowsMale and allowsFemale and allowsOrdained) ? 0 : " + RC_AVAIL_EXPR + ")," +  // either sex, ordained
        "sum((!rc.(allowsMale and allowsFemale and allowsLay) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)," +      // either-sex lay rooms
        "sum((!rc.(allowsMale and allowsFemale and allowsOrdained) or " + RC_AVAIL_EXPR + " < rc.rcCapacity) ? 0 : 1)" +  // either-sex ordained rooms
        "] from rc rc" +
        // Both booking sums in ONE pass over this room's live attendances (full-select LATERAL — a
        // one-row aggregate, so the cross join never drops rc rows and Postgres cannot pull it up:
        // it runs exactly once per rc row). unreservedQty excludes reserved-bed bookings (they never
        // count against the public partition), totalQty is ALL live lines for physical occupancy.
        // Counted per ROOM and NIGHT (documentLine.resourceConfiguration.resource, date=si.date), across
        // its configurations and scheduled items: a booking made before an event configuration existed
        // still points at the global row, and one booked under another room type (an event
        // configuration changing it) points at another scheduled item — both still take their bed
        // (plan §5). Staging, event 1898: 12 such beds the per-scheduled-item count offered twice.
        ", lateral (select" +
        " coalesce(sum(!documentLine.reserved ? documentLine.quantity : 0),0) as unreservedQty," +
        " coalesce(sum(documentLine.quantity),0) as totalQty" +
        " from Attendance where date=si.date and present and documentLine.resourceConfiguration.resource=rc.rcResource and !documentLine.frontend_released) sums" +
        // Configurations applicable to this scheduled item: same site & item (site scope folded
        // into the rc CTE).
        " where rc.rcSite=si.site and rc.item=si.item" +
        // In force on this night: an event configuration whose event covers it (first night through
        // its end date — except a night that an event configuration of the room arriving LATER also
        // covers: the arriving event wins the nights two events share, V0186), else a global one
        // covering it (mirrors kbs_overlaps(si.date,si.date,start,end)) with no event configuration
        // of the room on that night. Same rule as resource_configuration_applies_on() in the
        // allocation trigger (V0123, V0186).
        " and (rc.rcFirst!=null and rc.rcFirst<=si.date and rc.rcLast>=si.date" +
        "         and !exists(select ec where ec.ecResource=rc.rcResource and ec.ecFirst>rc.rcFirst and ec.ecFirst<=si.date and ec.ecLast>=si.date)" +
        "      or rc.rcFirst=null and (rc.startDate=null or rc.startDate<=si.date) and (rc.endDate=null or rc.endDate>=si.date)" +
        "         and !exists(select ec where ec.ecResource=rc.rcResource and ec.ecFirst<=si.date and ec.ecLast>=si.date))" +
        // group by rc.item → exactly one group when configs exist for this item, and zero groups (→ null array,
        // meaning "not resource-managed") for items that have no resource configuration.
        " group by rc.item)" +
        " as " + ScheduledItem.maleFemaleAvailabilities +
        // 0 when no room of this item is booked. Null when the item has no capacity set: it is not a whole-room
        // type (a dormitory, a per-person room), and clients leave it out. pendingSharers, just below, is never
        // null here — which is how a client tells this server from an older one that sends neither.
        ",(si.item.capacity=null ? null : coalesce((select sb.freeBeds from sb sb where sb.sbItem=si.item), 0)) as " + ScheduledItem.freeSharedBeds +
        ",coalesce((select ps.claims from ps ps), 0) as " + ScheduledItem.pendingSharers +
        " from ScheduledItem si" +
        " where bookableScheduledItem=id" +
        // bound to this event (or its repeatedEvent), or unbound but happening at the event venue during the event period.
        // e is read via scalar sub-selects, NOT joined in FROM: joined, this OR is a join clause that Postgres only
        // applies AFTER all the display joins have run over every scheduled item in the DB (the bookableScheduledItem=id
        // column=column predicate gets a default 0.5% selectivity estimate — ~122 rows instead of ~22k — which makes
        // that full-scan pipeline look cheap, and no statistics object can fix a bare col=col clause). As scalar
        // InitPlan params the OR stays a restriction clause the planner turns into a BitmapOr on the partial index
        // scheduled_item_self_bookable_event_site_date_idx (V0049), so only this event's ~300 rows reach the display
        // joins: 310ms → 80ms for event 1898.
        SCHEDULED_ITEMS_SCOPE;
    // Accommodation filter appended by each caller

    // ItemPolicy exists check (shared by both acco filters)
    private static final String ACCO_ITEM_POLICY_EXISTS =
        "exists(select ItemPolicy ip where item=si.item and scope.(site=si.site and (event=null or event=$1) and (eventType=null or (select type=ip.scope.eventType from Event where id=$1))))";

    private static final String SCHEDULED_ITEMS_DQL_ORDER_BY =
        " order by site?.ord,site.id,item.family.id,item?.ord,item.id,date";

    @Override
    public Future<PolicyAggregate> loadPolicy(LoadPolicyArgument argument) {
        return resolveEventPk(argument.getEventPk())
            .compose(resolvedEventPk -> loadPolicyForResolvedEventPk(resolvedEventPk, argument));
    }

    private Future<PolicyAggregate> loadPolicyForResolvedEventPk(Object resolvedEventPk, LoadPolicyArgument argument) {
        // Managing the case of recurring event only for now
        Number eventPk = Numbers.toShortestNumber(resolvedEventPk);
        LocalDate startDate = argument.getStartDate();
        LocalDate endDate = argument.getEndDate();
        Object accoPk = Numbers.toShortestNumber(argument.getAccommodationItemPk());
        return QueryService.executeQueryBatch(
                new Batch<>(new QueryArgument[]{
                    // 0 - Loading event
                    DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                        "select name, slug, label, state, type.(bookingForm.code,category,supportEmail,noTermsAcceptance,twoCarersForChildren), themeBaseColor, themeAccentColor, themeBorderColor, themeStrongBackground, themeSurfaceColor, theme.(baseColor,accentColor,borderColor,strongBackground,surfaceColor), venue.(name,label,address), startDate, endDate, shortDescriptionLabel, longDescriptionLabel, currency.symbol, organization.(name, includeTeachingsInAccommodationPricesByDefault, currency.symbol, country.(currency.symbol, mainLanguage.iso_639_1), privacyUrlLabel, timezone, language.iso_639_1, supportEmail, inPersonTermsLabel, onlineTermsLabel), openingDate, bookingProcessStart, audioClosingDate, externalAudio, timezone, noAccountBooking, inPersonAllowed, onlineAllowed, vodEnabled, earlyBird, teacher.(name,label)" +
                        // Series = shared content of a term batch of sibling events (GP classes): title/description
                        // labels, colour palette, and the id for the cover-image fallback chain. Event-level fields
                        // override field by field; the client resolvers consult series.* only where the event is unset.
                        ", series.(label, shortDescriptionLabel, longDescriptionLabel, themeBaseColor, themeAccentColor, themeBorderColor, themeStrongBackground, themeSurfaceColor, theme.(baseColor,accentColor,borderColor,strongBackground,surfaceColor))" +
                        ", inPersonTermsLabel,onlineTermsLabel,termsUrlEn" +
                        ", date_part('epoch', openingDate - now()) as " + Event.secondsToOpeningDateAtLoadingTime +
                        ", date_part('epoch', coalesce(bookingProcessStart, openingDate) - now()) as " + Event.secondsToBookingProcessStartAtLoadingTime +
                        " from Event" + " where id=$1", eventPk),
                    // 1 - Loading scheduled items (of this event or of the repeated event if set)
                    // $1=eventPk, $2=startDate (null → no date filter), $3=endDate, $4=accommodationItemPk (null → item-policy check)
                    DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                        SCHEDULED_ITEMS_DQL_BASE +
                        // Accommodation filter: when $4 provided use the specific item, else fall back to the item-policy check
                        " and (si.item.family.code!='acco' or " + ACCO_ITEM_POLICY_EXISTS + " or si.item=$4)" +
                        // Date range filter: limit to volunteer's stay dates when $2/$3 provided
                        " and ($2::date=null or si.date>=$2) and ($3::date=null or si.date<=$3)" +
                        SCHEDULED_ITEMS_DQL_ORDER_BY, eventPk, startDate, endDate, accoPk)
                    // 2 - Loading scheduled boundaries (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent from Event where id=$1)" +
                    " select event,scheduledItem,timeline.(startTime,endTime),atStartTime,date" +
                    " from ScheduledBoundary sb, e where sb.event = e.finalEvent" +
                    " order by scheduledItem.date", eventPk)
                    // 3 - Loading event parts (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent from Event where id=$1)" +
                    " select event,name,label,startBoundary,endBoundary,accommodationChangeAllowed,hyt" +
                    " from EventPart epa, e where epa.event = e.finalEvent" +
                    " order by startBoundary.id", eventPk)
                    // 4 - Loading event selections (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent from Event where id=$1)" +
                    " select event,name,label,inPerson,online,fixed,ord,part1,part2,part3,part4,part5" +
                    " from EventSelection es, e where es.event = e.finalEvent" +
                    // ord is the organizer's chosen display order (V0084); id breaks ties and
                    // orders the rows that carry no ord — which, since Postgres sorts nulls last
                    // in ascending order, keeps an unordered event listing by id exactly as before.
                    " order by ord,id", eventPk)
                    // 5 - Loading event phases (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent from Event where id=$1)" +
                    " select event,name,label,startBoundary,endBoundary" +
                    " from EventPhase eph, e where eph.event = e.finalEvent" +
                    " order by id", eventPk)
                    // 6 - Loading phase coverages (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent from Event where id=$1)" +
                    " select event,name,label,phase1,phase2,phase3,phase4" +
                    " from EventPhaseCoverage epc, e where epc.event = e.finalEvent" +
                    " order by id", eventPk) // Will introduce an ord later
                    // 7 - Loading item family policy (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent,coalesce(repeatedEvent?.type,type) as finalEventType,organization,venue.organization as venue_organization from Event where id=$1)" +
                    " select scope.(organization,site,eventType,event)" +
                    ",itemFamily.ord" +
                    ",applicableToInPerson,applicableToOnline,includedByDefault,askDietForBreakfast,dayVisitorBreakfastAllowed,dayVisitorDinnerAllowed,childAllowed,youngAdultAllowed,adultAllowed" +
                    ",disabled,replacesWiderScopes,displayTimes,minDay,wholeEvent,earlyAccommodationAllowed,lateAccommodationAllowed" +
                    ",eventPhaseCoverage1,eventPhaseCoverage2,eventPhaseCoverage3,eventPhaseCoverage4" +
                    ",noticeLabel,prerequisiteDescriptionLabel,prerequisiteConfirmationLabel" +
                    " from ItemFamilyPolicy ifp, e where ifp.scope.(" +
                    " (organization = e.organization or organization=e.venue_organization)" +
                    " and (site = null or site?.event = null or site?.event = e.finalEvent)" +
                    " and (eventType = null or eventType = e.finalEventType)" +
                    " and (event = null or event = e.finalEvent)" +
                    " )" +
                    " order by itemFamily.ord,id", eventPk)
                    // 8 - Loading item policies (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent,coalesce(repeatedEvent?.type,type) as finalEventType,organization,venue.organization as venue_organization from Event where id=$1)" +
                    " select scope.(organization,site,eventType,event)" +
                    ",item.(name,label,code,temporal,family.(code,name,label,ord),capacity,share_mate,breakfastIncluded,ord,layAllowed,ordainedAllowed,displayOnly)" +
                    ",applicableToInPerson,applicableToOnline,descriptionLabel,titleLabel,noticeLabel,minDay,wholeEvent,default,genderInfoRequired,earlyAccommodationAllowed,lateAccommodationAllowed,minOccupancy,forceSoldOut,autoBookItem,childAllowed,youngAdultAllowed,adultAllowed" +
                    // Which accommodation a sharing item pairs with. Bare FKs: the client only
                    // compares them by id, so there is nothing to expand.
                    ",pairedItem1,pairedItem2,pairedItem3,pairedItem4" +
                    // Whether that sharing option's places come from a space the event does not count
                    // (a family tent, a campervan), in which case no bed arithmetic applies to it.
                    ",sharingNeedsNoBed" +
                    " from ItemPolicy ip, e where ip.scope.(" +
                    " (organization = e.organization or organization=e.venue_organization)" +
                    " and (site = null or site?.event = null or site?.event = e.finalEvent)" +
                    " and (eventType = null or eventType = e.finalEventType)" +
                    " and (event = null or event = e.finalEvent)" +
                    " )" +
                    " order by item.family.ord,item.ord,id", eventPk)
                    // 9 - Loading rates (of this event or of the repeated event if set)
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "with e as (select coalesce(repeatedEvent,id) as finalEvent,coalesce(repeatedEvent?.type,type) as finalEventType,organization,startDate,endDate,venue,venue.organization as venue_organization from Event where id=$1)" +
                    " select site,item,withItem,withAccommodation,earlyBird,breakfastIncluded,price,perDay,perPerson,applicableToInPerson,applicableToOnline,arrivingOrLeaving,facilityFee_price,facilityFee_discount,startDate,endDate,onDate,offDate,minDeposit" +
                    ",cutoffDate,minDeposit2" +
                    // The client only tests whether these are set, to prefer an event or event-type
                    // rate over an equally priced generic one (same rule as V0092). `.id` emits the
                    // FK column with no join; a bare FK would join in Event/EventType display fields.
                    ",event.id,eventType.id" +
                    // Min-stay and deposit-tier fields: the client calculators apply them as
                    // compute_document_prices does, so the booking form shows the stored price and deposit
                    ",minDay,maxDay,minDayCeiling,cutoffDate2,minDeposit3,cutoffDate3,minDeposit4,cutoffDate4,minDeposit5,cutoffDate5,minDeposit6" +
                    ",age1_max,age1_price,age1_discount,age2_max,age2_price,age2_discount" +
                    ",resident_price,resident_discount,resident2_price,resident2_discount" +
                    " from Rate r, e where (" +
                    // Sites dedicated to this event
                    "r.site.event = e.finalEvent" +
                    // or rates explicitly bound to this event. These are intentionally event-specific
                    // (e.g. post-event tour transport dated on the event's postDate, the day after endDate),
                    // so they must load regardless of site and of the in-event-date guard below — which only
                    // spans startDate..endDate and would otherwise drop them.
                    " or r.event = e.finalEvent" +
                    // or global sites of the organization with scheduled items over the period of the event
                    " or r.site.(event = null and (id=e.venue or organization=e.organization or organization=e.venue_organization) and (!r.item.temporal and !r.perDay or exists(select ScheduledItem si where si.site=r.site and si.item=r.item and si.date>=e.startDate and si.date<=e.endDate)))" +
                    "    and (r.event = null or r.event = e.finalEvent)" +
                    "    and (r.eventType = null or r.eventType = e.finalEventType)" +
                    ")" +
                    // Note: TeachingsPricing relies on the following order to work properly
                    " order by site,item,perDay desc,startDate,endDate,price", eventPk)
                    // 10 - Registration's manual sold-out overrides. The row's presence forces the item
                    // sold out; there is no flag to read. Bound to the event itself, NOT the repeated
                    // event: it is operational state about this run, not configuration inherited from
                    // the series.
                    , DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    "select item,site from SoldOutItem where event=$1", eventPk)
                }))
            .map(batch -> new PolicyAggregate(
                batch.get(0),
                batch.get(1),
                batch.get(2),
                batch.get(3),
                batch.get(4),
                batch.get(5),
                batch.get(6),
                batch.get(7),
                batch.get(8),
                batch.get(9),
                batch.get(10)
            ));
    }

    @Override
    public Future<QueryResult> loadAvailabilities(LoadPolicyArgument argument) {
        return resolveEventPk(argument.getEventPk())
            .compose(resolvedEventPk -> QueryService.executeQuery(
                DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(
                    SCHEDULED_ITEMS_DQL_BASE +
                    " and (si.item.family.code!='acco' or " + ACCO_ITEM_POLICY_EXISTS + ")" +
                    SCHEDULED_ITEMS_DQL_ORDER_BY, resolvedEventPk)
            ));
    }

    // Resolves a raw event PK that may be either a numeric ID or a slug (URL-friendly
    // event identifier) to a value usable in DQL `where id=$1` lookups. Numeric Strings
    // and Numbers pass through; non-numeric Strings are looked up via Event.slug.
    private static Future<Object> resolveEventPk(Object rawEventPk) {
        if (rawEventPk == null || rawEventPk instanceof Number) {
            return Future.succeededFuture(rawEventPk);
        }
        if (!(rawEventPk instanceof String s)) {
            return Future.succeededFuture(rawEventPk);
        }
        Long parsedId = Numbers.parseLong(s);
        if (parsedId != null) {
            return Future.succeededFuture(parsedId);
        }
        return QueryService.executeQuery(
                DqlQueries.newQueryArgumentForDefaultDataSource(
                    "select id from Event where slug=$1", s))
            .compose(result -> result.getRowCount() == 0
                ? Future.failedFuture(new IllegalArgumentException("No event found for slug: " + s))
                : Future.succeededFuture(result.getValue(0, 0)));
    }

}
