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

    /** The storage zone, behind a seam for the checks. */
    interface Storage {
        Future<Boolean> exists(String key);
        Future<Void> delete(String key);
    }

    static final Storage CLOUD_IMAGES = new Storage() {
        @Override
        public Future<Boolean> exists(String key) {
            return CloudImageService.exists(key);
        }

        @Override
        public Future<Void> delete(String key) {
            return CloudImageService.delete(key, true);
        }
    };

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
     * {@code [purpose, targetId, key?, eventId?]} → {@code {"deleted":true|false}}: false when there was nothing
     * at the key, which the storage provider itself cannot tell from a removal (it counts a 404 as done).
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

    /** Removes each key that holds something, one after the other; true when at least one did. */
    static Future<Boolean> deleteAll(List<String> keys, int index, boolean deletedSoFar, Storage storage) {
        if (index >= keys.size())
            return Future.succeededFuture(deletedSoFar);
        String key = keys.get(index);
        return storage.exists(key).compose(exists -> Boolean.TRUE.equals(exists)
            ? storage.delete(key).compose(done -> deleteAll(keys, index + 1, true, storage))
            : deleteAll(keys, index + 1, deletedSoFar, storage));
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
