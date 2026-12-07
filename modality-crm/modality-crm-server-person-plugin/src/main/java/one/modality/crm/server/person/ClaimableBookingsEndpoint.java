package one.modality.crm.server.person;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.Entities;
import dev.webfx.stack.orm.entity.Entity;
import dev.webfx.stack.orm.entity.EntityList;
import dev.webfx.stack.orm.entity.EntityStore;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What was booked on the member rows this caller may claim, that will actually play on the asking media page —
 * the "someone booked this for you" card on the video and audio pages.
 *
 * <p><b>Why an endpoint.</b> The card used to read the bookings itself: a client statement over
 * {@code DocumentLine} rooted at the member rows' persons, which sit in OTHER accounts. The booking-line read
 * scope ({@code BookingLineReadScope}, a member reads their own account's lines and room-mates') rightly
 * refuses those rows, which left the card with nothing to show. The member rows came from
 * {@link ClaimableMembersEndpoint} already; this is the same move for their bookings.
 *
 * <p><b>The caller names no person.</b> The rows are derived exactly as {@link MemberClaimRules#offers} derives
 * them — from the caller's own sign-in address, which only the server writes. Taking member ids as an argument
 * would be an oracle on anybody's bookings. The only argument is which page is asking.
 *
 * <p><b>Argument</b>: {@code [scope]}, {@code "video"} or {@code "audio"}. <b>Reply</b>: {@code {bookings:
 * [{personId, documentId, eventName, settled, fullyPaid, paidSomething}]}}, one entry per booking (document),
 * however many playable lines it has.
 *
 * <p><b>Less than the client used to read.</b> The card needs to know whether a booking is a gift, not how
 * much it cost, so the reply carries the three facts it decides on and no amounts: the booker's spending is
 * theirs. The event name stays — it is what the card says ("booked Summer Festival for you").
 *
 * <p>The statements are the card's own, moved verbatim from {@code claimable-members.ts}
 * ({@code buildClaimBookingsQuery}), so each scope still mirrors its page's access rule; see the notes kept on
 * {@link #VIDEO_DQL} and {@link #AUDIO_DQL}.
 *
 * @author Claude Code
 */
public final class ClaimableBookingsEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the front office's members feature (claimable-bookings-service.ts). */
    public static final String CLAIMABLE_BOOKINGS_ADDRESS = "modality/service/person/claimableBookings";

    /** KnownItemFamily.VIDEO.code — this plugin does not depend on knownitems, so it is spelled here. */
    static final String VIDEO_FAMILY = "video";
    /** KnownItemFamily.AUDIO_RECORDING.code. */
    static final String AUDIO_FAMILY = "record";

    /** Selected off the line's document: access is decided per LINE, what the card says comes from the DOCUMENT. */
    private static final String SELECT =
        "select document.(id,person,price_net,price_deposit,confirmed,event.name)" +
        " from DocumentLine dl" +
        " where !cancelled" +
        " and dl.document.person in (MEMBER_IDS)";

    /**
     * VIDEO (VIDEO_EVENTS_COMMON_WHERE in use-video-events): a kbs3 event with video repetition, the line a video
     * item or carrying videoAccessEnabled attendance, and still inside its VOD window plus the page's 21-day
     * grace. That window is what drops a decade-old festival — the first live card offered Summer Festival 2013.
     * {@code $1} is the family code.
     */
    static final String VIDEO_DQL = SELECT +
        " and dl.document.event.(kbs3 and (repeatedEvent = null or repeatVideo))" +
        " and (" +
        " exists(select Attendance a where videoAccessEnabled and documentLine=dl" +
        " and exists(select ScheduledItem where bookableScheduledItem=a.scheduledItem and item.family.code=$1))" +
        " or item.family.code=$1" +
        " or exists(select Attendance where videoAccessEnabled and documentLine=dl))" +
        " and (document.event.(date_part('epoch', now())" +
        " < date_part('epoch', coalesce(vodExpirationDate, endDate))+21*24*60*60))";

    /**
     * AUDIO (AUDIO_EVENTS_COMMON_WHERE in use-audio-events): a kbs3 event with audio repetition, not delivered
     * outside KBS, an audio item or audio-linked attendance, recordings PUBLISHED to this library (pre-2025
     * events mailed mp3 links and publish nothing here), and not past audioExpirationDate. {@code $1} is the
     * family code.
     */
    static final String AUDIO_DQL = SELECT +
        " and dl.document.event.(kbs3 and !externalAudio and (repeatedEvent=null or repeatAudio))" +
        " and (" +
        " exists(select Attendance a where documentLine=dl and exists(select ScheduledItem where bookableScheduledItem=a.scheduledItem and item.family.code=$1))" +
        " or item.family.code=$1)" +
        " and exists(select ScheduledItem where item.family.code=$1 and published" +
        " and bookableScheduledItem.(event=coalesce(dl.document.event.repeatedEvent,dl.document.event) and item=dl.item))" +
        " and (dl.document.event.audioExpirationDate = null or dl.document.event.audioExpirationDate >= CURRENT_DATE)";

    public ClaimableBookingsEndpoint() {
        super(CLAIMABLE_BOOKINGS_ADDRESS, argument -> {
            String scope = scope(argument);
            return MemberSessionGuard.whenCallerIsVerifiedMember((callerPersonId, callerAccountId) ->
                scope == null ? MemberSessionGuard.refused()
                    : MemberClaimRules.claimableIds(callerAccountId)
                        .compose(ids -> ids.isEmpty() ? Future.succeededFuture(reply(null))
                            : bookings(scope, ids).map(ClaimableBookingsEndpoint::reply)));
        });
    }

    /** {@code "video"} or {@code "audio"}, alone or as the only element of the array; anything else is null. */
    static String scope(Object argument) {
        Object value = argument instanceof Object[] array ? (array.length == 1 ? array[0] : null) : argument;
        return "video".equals(value) || "audio".equals(value) ? (String) value : null;
    }

    /**
     * The statement for a scope, the member ids written in as numbers.
     *
     * <p>Inlined rather than bound: they are the server's own derivation, each passed through
     * {@link Numbers#toLong} (a non-number is dropped), so nothing a caller sent reaches the text.
     */
    static String statement(String scope, List<Object> memberIds) {
        StringBuilder ids = new StringBuilder();
        for (Object id : memberIds) {
            Long number = Numbers.toLong(id);
            if (number == null)
                continue;
            if (ids.length() > 0)
                ids.append(',');
            ids.append(number.longValue());
        }
        return ("video".equals(scope) ? VIDEO_DQL : AUDIO_DQL).replace("MEMBER_IDS", ids.toString());
    }

    private static Future<EntityList<Entity>> bookings(String scope, List<Object> memberIds) {
        String family = "video".equals(scope) ? VIDEO_FAMILY : AUDIO_FAMILY;
        return ServerWrite.asServer(() -> EntityStore.create(DataSourceModelService.getDefaultDataSourceModel())
            .executeQuery(statement(scope, memberIds), family));
    }

    /** One entry per document, with the three facts the card decides on. */
    private static Object reply(EntityList<Entity> lines) {
        AstArray bookings = AST.createArray();
        if (lines != null) {
            Set<Object> seen = new HashSet<>();
            for (Entity line : lines) {
                Entity document = line.getForeignEntity("document");
                if (document == null || !seen.add(Entities.getPrimaryKey(document)))
                    continue;
                Entity event = document.getForeignEntity("event");
                Object eventName = event == null ? null : event.getFieldValue("name");
                Facts facts = Facts.of(document.getFieldValue("price_net"), document.getFieldValue("price_deposit"),
                    document.getFieldValue("confirmed"));
                AstObject booking = AST.createObject();
                booking.setScalar("personId", Entities.getPrimaryKey(document.getForeignEntityId("person")));
                booking.setScalar("documentId", Entities.getPrimaryKey(document));
                booking.setScalar("eventName", eventName instanceof String name && !name.isBlank() ? name : null);
                booking.set("settled", facts.settled());
                booking.set("fullyPaid", facts.fullyPaid());
                booking.set("paidSomething", facts.paidSomething());
                bookings.push(booking);
            }
        }
        AstObject reply = AST.createObject();
        reply.setArray("bookings", bookings);
        return reply;
    }

    /**
     * Whether a booking is a gift — the same tests the card applied, moved with its query.
     *
     * <p>Prices are integer cents and {@code price_deposit} is the amount PAID. A missing price reads as 0, the
     * safe direction. {@code settled}: confirmed and nothing owed (the video page's payment gate);
     * {@code fullyPaid}: nothing owed, confirmed or not; {@code paidSomething}: any money put down.
     */
    record Facts(boolean settled, boolean fullyPaid, boolean paidSomething) {
        static Facts of(Object net, Object deposit, Object confirmed) {
            long n = net instanceof Number number ? number.longValue() : 0;
            long d = deposit instanceof Number number ? number.longValue() : 0;
            boolean fullyPaid = n - d <= 0;
            return new Facts(Objects.equals(Boolean.TRUE, confirmed) && fullyPaid, fullyPaid, d > 0);
        }
    }
}
