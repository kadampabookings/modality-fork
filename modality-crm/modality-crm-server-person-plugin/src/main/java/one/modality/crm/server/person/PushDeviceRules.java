package one.modality.crm.server.person;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.SubmitArgument;
import dev.webfx.stack.db.submit.SubmitService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What a device may say when it subscribes to push notifications, and the statements that record or remove it.
 *
 * <p><b>The endpoint is the device's proof.</b> {@code push_subscription} has no owner column and its ids are
 * sequential, so a write naming a row by id says nothing about whose device it is: until 2026-12-15 any caller could
 * overwrite another device's keys, delete it, or attach a recipient to it. The push endpoint is a URL with a long
 * random token, held by the browser it was issued to and unreadable by clients (ClientReadSecrets). So every statement
 * here finds the row by endpoint, and no row id is ever taken from a request.
 *
 * <p><b>The person is the session's, never the argument's.</b> The address and the booking are the caller's choice, and
 * {@link #ALLOWED_SQL} holds them to what PushSubscriptionWritePolicy holds a client write to: an address the caller
 * has proved (their own owner row's email or their account's login, because delivery matches by address across all
 * accounts), and a booking of their account.
 *
 * @author Claude Code
 */
final class PushDeviceRules {

    private PushDeviceRules() {
    }

    /** {@code push_subscription_recipient.context}: the PushContext values of the React push-notifications module. */
    static final Set<String> CONTEXTS = Set.of("booking", "event", "organization", "system", "audio-recordings");

    /** Each text the device sends, with the most characters accepted: the column's width, or a bound for a text column. */
    private static final Map<String, Integer> TEXTS = Map.of(
        "p256dhKey", 128, "authKey", 64, "lang", 8, "timezone", 64, "displayMode", 16, "appTimestamp", 32,
        "vapidPublicKey", 256, "email", 255);

    /** Browsers decide this one's length, so a long one is cut rather than refused. */
    static final int MAX_USER_AGENT_LENGTH = 1000;

    private static final Set<String> IDS = Set.of("document", "event", "organization");

    /** A validated subscription. Ids are null when not named. */
    record Subscription(String endpoint, String p256dhKey, String authKey, String lang, String timezone,
                        String displayMode, String appTimestamp, String userAgent, String vapidPublicKey,
                        String context, String email, Long documentId, Long eventId, Long organizationId) {
    }

    /**
     * Reads {@code [key, value, key, value, ...]}, or returns null when anything in it is unknown, repeated, of the
     * wrong type or too long. A key may carry null, which is the same as leaving it out.
     */
    static Subscription subscriptionOf(Object argument) {
        if (!(argument instanceof Object[] pairs) || pairs.length == 0 || pairs.length % 2 != 0)
            return null;
        Map<String, Object> values = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < pairs.length; i += 2) {
            if (!(pairs[i] instanceof String key) || !seen.add(key))
                return null;
            Object value = pairs[i + 1];
            if (value == null)
                continue;
            Object accepted = accept(key, value);
            if (accepted == null)
                return null;
            values.put(key, accepted);
        }
        // Not null-checked one by one by the table: a missing one would fail there with a constraint message.
        for (String required : new String[] { "endpoint", "p256dhKey", "authKey", "context" })
            if (!values.containsKey(required))
                return null;
        return new Subscription((String) values.get("endpoint"), (String) values.get("p256dhKey"), (String) values.get("authKey"),
            (String) values.get("lang"), (String) values.get("timezone"), (String) values.get("displayMode"),
            (String) values.get("appTimestamp"), (String) values.get("userAgent"), (String) values.get("vapidPublicKey"),
            (String) values.get("context"), (String) values.get("email"),
            (Long) values.get("document"), (Long) values.get("event"), (Long) values.get("organization"));
    }

    /** The value as it will be bound, or null when this key does not take it. */
    private static Object accept(String key, Object value) {
        if (IDS.contains(key))
            return idOf(value);
        if (!(value instanceof String text) || text.isBlank())
            return null;
        if ("endpoint".equals(key))
            return PushSubscriptionIdEndpoint.endpoint(text);
        if ("context".equals(key))
            return CONTEXTS.contains(text) ? text : null;
        if ("userAgent".equals(key))
            return text.length() > MAX_USER_AGENT_LENGTH ? text.substring(0, MAX_USER_AGENT_LENGTH) : text;
        Integer max = TEXTS.get(key);
        return max == null || text.length() > max ? null : text;
    }

    /** A positive whole id that fits the integer columns. */
    private static Long idOf(Object value) {
        if (!(value instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue()))
            return null;
        long id = number.longValue();
        return id > 0 && id <= Integer.MAX_VALUE ? id : null;
    }

    /**
     * One row, one boolean: may this member ($1 person, $2 account) subscribe with this address ($3) and this
     * booking ($4)? Either may be null, which asks nothing. The same two tests as
     * PushSubscriptionWritePolicy.DATABASE_LOOKUP; change them together.
     */
    static final String ALLOWED_SQL =
        "select ($3::text is null or exists(select 1 from person where id = $1::int and owner and lower(trim(email)) = lower(trim($3::text)))"
        + " or exists(select 1 from frontend_account where id = $2::int and lower(trim(username)) = lower(trim($3::text))))"
        + " and ($4::int is null or exists(select 1 from document d join person p on p.id = d.person_id"
        + " left join person ap on ap.id = p.account_person_id where d.id = $4::int"
        + " and ((p.account_person_id is null and p.frontend_account_id = $2::int) or ap.frontend_account_id = $2::int)))";

    /**
     * Records the device and what it wants to hear about, in ONE statement: both or neither.
     *
     * <p>{@code on conflict (endpoint)} is what makes the endpoint the proof: the row refreshed is the one holding the
     * endpoint sent, and nothing else can be named. The keys are refreshed too, because a browser regenerates them
     * even when its endpoint stays the same, and the old ones would encrypt messages it can no longer read.
     */
    static final String SUBSCRIBE_SQL =
        "with device as ("
        + "insert into push_subscription (endpoint, p256dh_key, auth_key, lang, timezone, display_mode, app_timestamp, user_agent, vapid_public_key)"
        + " values ($1, $2, $3, $4, $5, $6, $7, $8, $9)"
        + " on conflict (endpoint) do update set p256dh_key = excluded.p256dh_key, auth_key = excluded.auth_key,"
        + " lang = excluded.lang, timezone = excluded.timezone, display_mode = excluded.display_mode,"
        + " app_timestamp = excluded.app_timestamp, user_agent = excluded.user_agent,"
        + " vapid_public_key = excluded.vapid_public_key, last_seen_at = now()"
        + " returning id)"
        + " insert into push_subscription_recipient (subscription_id, context, person_id, email, document_id, event_id, organization_id)"
        + " select id, $10::text, $11::int, $12::text, $13::int, $14::int, $15::int from device returning id";

    /** Removes the device holding this endpoint; its recipients go with it (on delete cascade). */
    static final String REMOVE_SQL = "delete from push_subscription where endpoint = $1";

    static Future<Boolean> isAllowed(Subscription s, Object personId, Object accountId) {
        return ServerWrite.asServer(() -> QueryService.executeQuery(QueryArgument.builder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(ALLOWED_SQL)
                .setParameters(Numbers.toLong(personId), Numbers.toLong(accountId), s.email(), s.documentId())
                .build()))
            .map(result -> result != null && result.getRowCount() == 1 && Boolean.TRUE.equals(result.getValue(0, 0)));
    }

    static Future<Void> subscribe(Subscription s, Object personId, Object callerUserId) {
        return submit(callerUserId, SUBSCRIBE_SQL, subscribeParameters(s, personId));
    }

    static Object[] subscribeParameters(Subscription s, Object personId) {
        return new Object[] { s.endpoint(), s.p256dhKey(), s.authKey(), s.lang(), s.timezone(), s.displayMode(),
            s.appTimestamp(), s.userAgent(), s.vapidPublicKey(), s.context(), Numbers.toLong(personId), s.email(),
            s.documentId(), s.eventId(), s.organizationId() };
    }

    static Future<Void> remove(String endpoint, Object callerUserId) {
        return submit(callerUserId, REMOVE_SQL, endpoint);
    }

    private static Future<Void> submit(Object callerUserId, String sql, Object... parameters) {
        return ServerWrite.asServerActingFor(callerUserId, () -> SubmitService.executeSubmit(SubmitArgument.builder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(sql) // no setLanguage => raw SQL, native $n placeholders
                .setParameters(parameters)
                .build()))
            .map(ignored -> null);
    }
}
