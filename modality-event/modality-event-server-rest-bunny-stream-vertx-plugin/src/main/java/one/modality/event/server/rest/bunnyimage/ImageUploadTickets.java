package one.modality.event.server.rest.bunnyimage;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The permission to upload ONE image to ONE key, handed out by {@link PrepareImageUploadEndpoint} and spent by
 * {@code POST /rest/cloud-image/upload} — the shape {@code AudioUploadTickets} gave the audio upload, for the same
 * reason: the bytes travel over HTTP, where no route can tell who is calling, so the caller is judged on the
 * bus and what they were allowed is written into the ticket.
 *
 * <p>256 random bits, sent in a header (never a URL), spent on first use whatever the outcome, lapsed after
 * {@link #LIFETIME}. In memory: one server instance, and a restart costs an upload in flight a retry.
 */
final class ImageUploadTickets {

    /** A ticket is asked for at the moment of sending; this only has to outlast a slow start. */
    static final Duration LIFETIME = Duration.ofMinutes(10);
    /** Unspent tickets one server holds. Past it, asking for another fails until some lapse. */
    static final int MAX_LIVE = 10_000;

    record Ticket(ImagePurpose purpose, long targetId, String key, Instant expiresAt) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();
    private static Clock clock = Clock.systemUTC();

    private ImageUploadTickets() {
    }

    /** A new ticket, or null when the server already holds {@link #MAX_LIVE} unspent ones. */
    static String issue(ImagePurpose purpose, long targetId, String key) {
        Instant now = clock.instant();
        TICKETS.values().removeIf(ticket -> !now.isBefore(ticket.expiresAt()));
        if (TICKETS.size() >= MAX_LIVE)
            return null;
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        TICKETS.put(token, new Ticket(purpose, targetId, key, now.plus(LIFETIME)));
        return token;
    }

    /** The ticket, spent: a second request with the same token finds nothing. Null when unknown or lapsed. */
    static Ticket consume(String token) {
        if (token == null)
            return null;
        Ticket ticket = TICKETS.remove(token);
        return ticket != null && clock.instant().isBefore(ticket.expiresAt()) ? ticket : null;
    }

    /** For the checks: move time without waiting for it. */
    static void useClock(Clock testClock) {
        clock = testClock;
    }

    static void clear() {
        TICKETS.clear();
    }
}
