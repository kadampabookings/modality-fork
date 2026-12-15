package one.modality.event.server.rest.bunnyimage;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.stack.cloud.image.CloudImageService;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

import java.util.List;

/**
 * What the two image endpoints do once their argument is read: judge the caller ({@link ImageAuthority}), then
 * issue a ticket or remove the image.
 *
 * <p>Every way of not being allowed says the same thing — {@code RouteAccessGuard}'s refusal — whether the
 * purpose is unknown, the row does not exist, or the caller may not touch it: these endpoints are asked about
 * rows by sequential id, and a refusal that explained itself would say which ids exist.
 */
final class ImageBus {

    /** Too many unspent tickets on this server; the client may try again. */
    static final String BUSY = "image.busy";
    /** Anything unforeseen: its detail is logged here, not sent. */
    static final String UNEXPECTED = "image.unexpected";

    private ImageBus() {
    }

    /**
     * The storage zone, behind a seam for the checks.
     *
     * <p>REMOVAL ONLY, AND DELIBERATELY SO. {@code CloudImageService.exists} is not here because it must not be
     * asked: against Bunny it is a HEAD on the storage API that answers false for keys that are plainly there,
     * and {@code BunnyImageProvider.exists} turns any failure into a quiet false (it logs only a 401). The React
     * client has worked around the same false negatives for as long as it has had an image: see the comment on
     * {@code useEventImage}, which probes the CDN with an {@code <img>} rather than ask this question.
     */
    interface Storage {
        Future<Void> delete(String key);
    }

    static final Storage CLOUD_IMAGES = key -> CloudImageService.delete(key, true);

    /** {@code [purpose, targetId, eventId?]} → {@code {"ticket":…,"key":…}}. */
    static Future<String> prepareUpload(Object argument, ImageAuthority.Caller caller, ImageAuthority.Rows rows,
                                        ImageAuthority.Doors doors) {
        Object[] args = array(argument);
        ImagePurpose purpose = ImagePurpose.of(get(args, 0));
        Long targetId = id(get(args, 1));
        Long eventId = id(get(args, 2));
        if (purpose == null || targetId == null || (get(args, 2) != null && eventId == null))
            return refused();
        return publicErrors(ImageAuthority.allows(purpose, targetId, eventId, true, caller, rows, doors).compose(allowed -> {
            if (!Boolean.TRUE.equals(allowed))
                return refused();
            String key = purpose.newKey(targetId);
            String ticket = ImageUploadTickets.issue(purpose, targetId, key);
            return ticket == null ? Future.failedFuture(BUSY)
                : Future.succeededFuture("{\"ticket\":\"" + ticket + "\",\"key\":\"" + key + "\"}"); // neither needs escaping
        }));
    }

    /**
     * {@code [purpose, targetId, key?, eventId?]} → {@code {"deleted":true}} once the zone has been asked to
     * remove every key the row can hold.
     *
     * <p>IT DOES NOT PROMISE THERE WAS SOMETHING THERE, and cannot: the storage provider counts a 404 as done.
     * It said {@code false} for that case until 2026-12-15, by asking whether the key existed first -- which made
     * every removal in the back office a silent no-op reported as a success, because the question is the one
     * {@link Storage} now refuses to carry. No caller reads the value; the React client discards it.
     */
    static Future<String> delete(Object argument, ImageAuthority.Caller caller, ImageAuthority.Rows rows,
                                 ImageAuthority.Doors doors, Storage storage) {
        Object[] args = array(argument);
        ImagePurpose purpose = ImagePurpose.of(get(args, 0));
        Long targetId = id(get(args, 1));
        String namedKey = get(args, 2) instanceof String s ? s : null;
        Long eventId = id(get(args, 3));
        if (purpose == null || targetId == null || (get(args, 2) != null && namedKey == null)
            || (get(args, 3) != null && eventId == null))
            return refused();
        List<String> keys = purpose.removableKeys(targetId, namedKey);
        if (keys.isEmpty())
            return refused();
        return publicErrors(ImageAuthority.allows(purpose, targetId, eventId, false, caller, rows, doors).compose(allowed ->
            Boolean.TRUE.equals(allowed) ? deleteAll(keys, 0, false, storage) : refused()
        ).map(deleted -> "{\"deleted\":" + deleted + "}"));
    }

    /**
     * Asks the zone to remove each key in turn, whether or not it holds anything.
     *
     * <p>ASKING FIRST IS WHAT BROKE IT. A key is cheap to remove and the provider treats a missing one as done,
     * so the only thing a prior existence check bought was the {@code false} in the reply -- and it bought that
     * with a probe that answers false for everything, which skipped the removal itself. An event cover is asked
     * for under each of its three extensions for the same reason: the one that holds the image cannot be known
     * without asking a question this code is no longer willing to ask.
     */
    static Future<Boolean> deleteAll(List<String> keys, int index, boolean deletedSoFar, Storage storage) {
        if (index >= keys.size())
            return Future.succeededFuture(deletedSoFar);
        return storage.delete(keys.get(index)).compose(done -> deleteAll(keys, index + 1, true, storage));
    }

    static <T> Future<T> refused() {
        return RouteAccessGuard.refused();
    }

    private static final String REFUSAL = RouteAccessGuard.refused().cause().getMessage();

    /** A failure as the bus may carry it: the refusal and {@link #BUSY} as themselves, anything else unnamed. */
    private static Future<String> publicErrors(Future<String> future) {
        return future.recover(err -> {
            String message = err == null ? null : err.getMessage();
            if (REFUSAL.equals(message) || BUSY.equals(message))
                return Future.failedFuture(message);
            Console.error("[BUNNY-IMAGE] request failed", err);
            return Future.failedFuture(UNEXPECTED);
        });
    }

    /**
     * The argument as an array. A Java client sends {@code Object[]}; a browser's array arrives as a
     * {@code ReadOnlyAstArray}, which is read here as the {@code Iterable} it is — so the same code is checked
     * with a plain list, with no AST provider on the checks' classpath. At most eight elements are read.
     */
    static Object[] array(Object argument) {
        if (argument instanceof Object[] array)
            return array;
        if (argument instanceof Iterable<?> elements) {
            List<Object> read = new java.util.ArrayList<>(4);
            for (Object element : elements) {
                if (read.size() == 8)
                    break;
                read.add(element);
            }
            return read.toArray();
        }
        return new Object[] { argument };
    }

    private static Object get(Object[] args, int index) {
        return index < args.length ? args[index] : null;
    }

    /** A row id: a positive whole number, sent as a number or as its digits. Null for anything else. */
    static Long id(Object value) {
        long id;
        if (value instanceof Integer || value instanceof Long || value instanceof Short)
            id = ((Number) value).longValue();
        else if (value instanceof Double d && d == Math.rint(d) && d < 1e15)
            id = d.longValue(); // a JSON number may arrive as a double
        else if (value instanceof String s && s.matches("[1-9][0-9]{0,17}"))
            id = Long.parseLong(s);
        else
            return null;
        // Every id column is int4, and the PG client binds a Number to one with intValue(): 2^32 + 7 would
        // look up row 7 while the key was built from the full number. An id no row can have names nothing.
        return id > 0 && id <= Integer.MAX_VALUE ? id : null;
    }
}
