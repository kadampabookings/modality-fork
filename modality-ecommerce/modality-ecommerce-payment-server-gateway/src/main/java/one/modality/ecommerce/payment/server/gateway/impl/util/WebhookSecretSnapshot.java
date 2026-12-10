package one.modality.ecommerce.payment.server.gateway.impl.util;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The webhook secrets for one gateway and one mode, held in memory and refreshed out of band.
 *
 * <h3>Why this is not a cache with a loader on the read path</h3>
 *
 * <p>A webhook endpoint is <b>unauthenticated</b>. Anything it triggers, anyone on the internet can
 * trigger — so a read that can fall through to a database query, or worse to a provider API call, is
 * an amplifier rather than a cache. What such an amplifier exhausts (a connection pool, an API rate
 * limit) is exactly what verifying a genuine delivery then needs, so the failure mode is not a slow
 * endpoint: it is payments quietly ceasing to be recorded while the flood runs.
 *
 * <p>Hence the shape here. {@link #value()} is a volatile field read and nothing else — no I/O, no
 * lock, no fallback — and every load happens on a timer that no request can influence. A delivery
 * arriving before the first load reads {@code null} and is reported {@code NOT_CONFIGURED}, which is
 * the honest answer and, in warn-only, harmless.
 *
 * <p>Square gives a second reason: it classes a response slower than ten seconds as a failed delivery
 * and starts redelivering. A request path that may block on anything at all is spending a budget it
 * does not own.
 *
 * <h3>A failed refresh keeps the last good value</h3>
 *
 * <p>The one decision in this class worth arguing about. A transient database failure must not blank
 * the secrets, because blanking turns every subsequent delivery into {@code NOT_CONFIGURED} — a
 * warning storm today, and once a mode is enforcing, a refusal of every genuine webhook for as long
 * as the failure lasts. Stale secrets are wrong only after a rotation; absent secrets are wrong
 * immediately. So a failure logs and returns, leaving {@link #value()} as it was.
 *
 * <h3>This class never stringifies the value</h3>
 *
 * <p>{@code T} holds signature keys. {@code toString()} on a record prints its components, so one
 * careless log line would put a live secret in CloudWatch, which no erasure routine reaches. The
 * caller therefore supplies its own {@code describe} function, and it is the caller's job to make
 * that description counts rather than contents.
 *
 * @author Claude Code
 */
public final class WebhookSecretSnapshot<T> {

    private final String name;
    /** Collapses overlapping refreshes: the timer and a manual refresh must not both load at once. */
    private final AtomicBoolean refreshing = new AtomicBoolean();

    private volatile T value;
    private volatile long loadedAtMillis;
    private volatile String lastDescription;

    public WebhookSecretSnapshot(String name) {
        this.name = name;
    }

    /** The current secrets, or null when none has been loaded yet. Read-only, no I/O: safe on the request path. */
    public T value() {
        return value;
    }

    public boolean isLoaded() {
        return loadedAtMillis != 0;
    }

    public long loadedAtMillis() {
        return loadedAtMillis;
    }

    /** A non-secret description of what is currently held, for a log line or a status page. */
    public String description() {
        String description = lastDescription;
        return description == null ? "not loaded" : description;
    }

    /**
     * Loads the secrets and replaces the snapshot on success. Never throws, never blocks the caller,
     * and on failure leaves the previous value in place (see the class comment).
     *
     * @param loader   produces the new value; called at most once per refresh
     * @param describe a NON-SECRET summary of a loaded value, e.g. "3 keys, 1 url" — never its contents
     */
    public void refresh(Supplier<Future<T>> loader, Function<T, String> describe) {
        if (!refreshing.compareAndSet(false, true))
            return; // a refresh is already in flight; a second one would load the same rows twice
        Future<T> future;
        try {
            future = loader.get();
        } catch (Throwable t) { // a loader that throws synchronously must not leave the latch stuck
            refreshing.set(false);
            Console.warn("[webhook] " + name + " - refresh could not start, keeping " + description() + ": " + t);
            return;
        }
        future
            .onSuccess(loaded -> {
                String description = loaded == null ? "none" : describe.apply(loaded);
                boolean changed = !description.equals(lastDescription);
                value = loaded;
                loadedAtMillis = System.currentTimeMillis();
                lastDescription = description;
                refreshing.set(false);
                // Only on a change: a periodic refresh that reports the same thing every ten minutes
                // is the kind of line that trains people to stop reading the channel it sits in. A
                // rotation, a first load and a disappearance all change the description and so all
                // get said.
                if (changed)
                    Console.log("[webhook] " + name + " - now holding " + description);
            })
            .onFailure(e -> {
                refreshing.set(false);
                Console.warn("[webhook] " + name + " - refresh FAILED, keeping " + description() + ": " + e);
            });
    }
}
