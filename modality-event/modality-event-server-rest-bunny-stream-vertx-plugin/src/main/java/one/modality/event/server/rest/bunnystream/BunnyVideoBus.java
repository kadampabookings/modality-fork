package one.modality.event.server.rest.bunnystream;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Arrays;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.orm.entity.Entities;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.entities.Event;
import one.modality.base.shared.entities.ScheduledItem;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.function.Supplier;

/**
 * What the ten video endpoints share: reading their argument, and the guard they all apply.
 *
 * <p>This is the whole of the authorisation for Bunny video work. It replaces no check, because until
 * 2026-12-14 the same ten operations were HTTP routes under {@code /rest/videos/*} that established no
 * caller at all: an event id in a query parameter was the entire input, the back office was their only
 * caller by convention, and nothing said so to the server
 * ({@code docs/security/bunny-media-route-entitlement.md}). They are bus endpoints now for the reason
 * that this server has no HTTP authentication to add and should not grow a second one: the principal
 * already exists on the bus, and the sibling audio endpoints already guard themselves with the helper
 * below.
 *
 * <h3>Resolve as the server, then ask on behalf of the caller</h3>
 *
 * <p>Two steps, in this order, and the order is the point. The target's organisation and event are
 * resolved under an EMPTY state, so the lookup is the server's own and does not depend on what the
 * caller may read — a caller who cannot see an event must still be judged against it rather than get a
 * different answer. Only then is {@link RouteAccessGuard#whenCallerMayReach} asked, on the caller's
 * state, about THAT organisation and THAT event. Resolving under the caller's state instead would turn
 * every refusal into whatever the read scope happened to return, which is a different question.
 *
 * <p>An unknown id is refused exactly as an unauthorised one is: the guard never runs, and the caller
 * gets {@link RouteAccessGuard#refused()}'s wording either way, so the pair of answers says nothing
 * about which event ids exist.
 *
 * @author Claude Code
 */
final class BunnyVideoBus {

    /** The screen these endpoints serve; the caller must be able to reach it for the target's organisation. */
    static final String MEDIAS_ROUTE = "/medias";

    private BunnyVideoBus() {
    }

    // ─── Arguments ─────────────────────────────────────────────────────────
    // A bus call carries ONE argument, so the back office sends a flat array of scalars, the shape the
    // audio endpoints next door already take (see AudioBusArguments).

    /** The argument as an array, whichever shape it arrived in. */
    static Object[] array(Object argument) {
        if (argument instanceof Object[] array)
            return array;
        return new Object[] { argument };
    }

    static Object get(Object[] arguments, int index) {
        return index < Arrays.length(arguments) ? arguments[index] : null;
    }

    /** The argument at {@code index} as a long, or null when it is absent or not a number. */
    static Long longArg(Object[] arguments, int index) {
        Object value = get(arguments, index);
        if (value == null)
            return null;
        return Numbers.toLong(value);
    }

    /** The argument at {@code index} as a trimmed non-empty string, or null. */
    /**
     * A video guid, or null when it is absent or shaped like anything but one.
     *
     * <p>Bunny's guids are UUIDs, and the only thing we do with one is paste it into a path — the API
     * path in {@code BunnyStreamApiClient} and the CDN URL in {@code videoDownloadUrl}. Letters, digits,
     * {@code -} and {@code _} pass, which every real guid is; {@code /}, {@code \} and {@code .} do not,
     * so no guid can walk out of the path it was pasted into. The security review of 14 December 2026
     * could not turn that into an exploit (the Stream key is per-library, so an escape answers 401) and
     * filed it as an observation rather than a finding — this is the cheap half of closing it anyway.
     */
    static String guidArg(Object[] arguments, int index) {
        String guid = stringArg(arguments, index);
        if (guid == null)
            return null;
        for (int i = 0; i < guid.length(); i++) {
            char c = guid.charAt(i);
            boolean safe = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '-' || c == '_';
            if (!safe)
                return null;
        }
        return guid;
    }

    static String stringArg(Object[] arguments, int index) {
        Object value = get(arguments, index);
        if (value == null)
            return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    /** The argument at {@code index} as an int, or {@code fallback} when absent or not a number. */
    static int intArg(Object[] arguments, int index, int fallback) {
        Long number = longArg(arguments, index);
        return number == null ? fallback : number.intValue();
    }

    // ─── The guard ─────────────────────────────────────────────────────────

    /**
     * The caller's state, read on THIS thread, or null when the caller cannot pass the guard whatever the
     * target — refused before anything reads the database for them.
     */
    static Object callerState() {
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        return RouteAccessGuard.backOfficeCallerPersonId(state) == null ? null : state;
    }

    static <T> Future<T> refused() {
        return RouteAccessGuard.refused();
    }

    /** Runs {@code work} once the caller may reach {@code /medias} for the event {@code eventId} names. */
    static Future<String> forEvent(Object state, Long eventId, Supplier<Future<String>> work) {
        if (eventId == null)
            return Future.failedFuture(BunnyVideoCodes.BAD_ARGUMENT);
        return scopeOfEvent(eventId).compose(scope -> allow(state, scope, work));
    }

    /**
     * Runs {@code work} once the caller may reach {@code /medias} for the event the scheduled item belongs
     * to — its own event, or its programme item's, which is the same pair of hops the credential loader
     * makes.
     */
    static Future<String> forScheduledItem(Object state, Long scheduledItemId, Supplier<Future<String>> work) {
        if (scheduledItemId == null)
            return Future.failedFuture(BunnyVideoCodes.BAD_ARGUMENT);
        return scopeOfScheduledItem(scheduledItemId).compose(scope -> allow(state, scope, work));
    }

    /**
     * {@code RouteAccessGuard.whenCallerMayReach("/medias", …)}, run with the caller's state restored.
     *
     * <p>MUST be on the caller's state: the guard reads the principal from the thread, and by the time a
     * database lookup has completed this is no longer the thread the call arrived on.
     */
    private static Future<String> allow(Object state, long[] scope, Supplier<Future<String>> work) {
        if (scope == null)
            return refused();
        return ThreadLocalStateHolder.runWithState(state, () -> RouteAccessGuard.whenCallerMayReach(
                MEDIAS_ROUTE, scope[0], scope[1], work));
    }

    /** {@code [organizationId, eventId]} for an event, or null when it or its organisation is unknown. */
    static Future<long[]> scopeOfEvent(long eventId) {
        return asServer(() -> EntityStore.create().<Event>executeQuery(
                        "select id, organization from Event where id=$1", eventId)
                .map(rows -> {
                    if (rows.isEmpty())
                        return null;
                    Event event = rows.get(0);
                    Object organizationId = Entities.getPrimaryKey(event.getForeignEntityId("organization"));
                    return organizationId == null ? null
                            : new long[] { Numbers.longValue(organizationId), eventId };
                }));
    }

    /**
     * {@code [organizationId, eventId]} for a scheduled item, or null when the chain does not resolve.
     *
     * <p>Two queries rather than one three-hop select: the item's event (its own, or its programme
     * item's — the same pair of hops the credential loader makes), then {@link #scopeOfEvent} for that
     * event's organisation. One place maps an event to its organisation, and each hop reads a foreign
     * key the way every proven caller of {@code getForeignEntityId} does.
     */
    static Future<long[]> scopeOfScheduledItem(long scheduledItemId) {
        return asServer(() -> EntityStore.create().<ScheduledItem>executeQuery(
                        "select id, event, programScheduledItem.event from ScheduledItem where id=$1",
                        scheduledItemId)
                .compose(rows -> {
                    if (rows.isEmpty())
                        return Future.succeededFuture(null);
                    ScheduledItem item = rows.get(0);
                    Object eventId = Entities.getPrimaryKey(item.getForeignEntityId("event"));
                    if (eventId == null) {
                        ScheduledItem program = item.getProgramScheduledItem();
                        eventId = program == null ? null
                                : Entities.getPrimaryKey(program.getForeignEntityId("event"));
                    }
                    if (eventId == null)
                        return Future.succeededFuture(null);
                    return scopeOfEvent(Numbers.longValue(eventId));
                }));
    }

    /**
     * {@code call} under an EMPTY state, so the lookup is the server's own.
     *
     * <p>Empty and not null: {@code runWithState(null, …)} leaves the current state in place rather than
     * clearing it, which is the trap ModalityAuthSessionStore documents at length.
     */
    private static <T> Future<T> asServer(Supplier<Future<T>> call) {
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), call);
    }

    // ─── Errors ────────────────────────────────────────────────────────────

    /**
     * {@code future}, its failure replaced by a code the back office can translate.
     *
     * <p>A bus reply carries only a message, and a Bunny failure's message is for the log: it can hold the
     * library id, the upstream body, and in the worst case part of a key. The caller gets a code; the
     * detail stays here.
     */
    static Future<String> withPublicErrors(Future<String> future) {
        return future.recover(err -> Future.failedFuture(BunnyVideoCodes.publicCode(err)));
    }

    /** Logged with the endpoint that raised it, so a code in the client maps to one line in the log. */
    static Future<String> logged(String endpoint, Future<String> future) {
        return future.onFailure(err -> {
            if (!BunnyVideoCodes.isPublic(err))
                Console.error("[BUNNY-STREAM] " + endpoint + " failed", err);
        });
    }
}
