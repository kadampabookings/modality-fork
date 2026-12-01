package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The one read policy this application registers, delegating to several.
 *
 * <h3>Why it exists</h3>
 *
 * <p>{@link ProtectedEntityReadRegistry} holds exactly ONE policy in a {@code volatile} field, and
 * {@code registerReadPolicy} REPLACES it — "last registration wins", as its javadoc says. So a second
 * {@code registerReadPolicy} anywhere in this server would silently unregister
 * {@link NoPrincipalReadPolicy} and switch off the arm that stops a caller with no usable principal
 * selecting from {@code Person} and {@code FrontendAccount}, and asking {@code Document} for the whole
 * table. Nothing would fail; reads would simply start being served.
 *
 * <p><b>That is the second time this exact shape has come up.</b> {@code ClientReadScope} holds one
 * provider the same way, which is why {@code PersonReadScope} and {@code DocumentReadScope} are not
 * providers of their own but delegates of {@code ChatReadScope} — their javadocs record that a second
 * registration there "would silently unregister ChatReadScope and turn the live chat control off". Same
 * seam, same trap. This is that answer made explicit rather than discovered a third time.
 *
 * <h3>Two kinds of member, and the difference is load-bearing</h3>
 *
 * <p><b>A POLICY may refuse.</b> They are consulted in order and the first reason wins. A policy that
 * throws is NOT caught here, deliberately: the registry's own {@code refusalReason} catches it and
 * answers {@code UNCHECKABLE_REFUSED}, on the stated ground that "a policy that throws has not said yes".
 * Swallowing it here would turn that fail-closed into a fail-open, which is the one change this class
 * must not make while claiming to be a refactor.
 *
 * <p><b>An {@link Observer} may not refuse</b>, and cannot: it returns {@code void}. That is the point of
 * giving it a different signature rather than a policy that always answers null — an observer that could
 * return a reason would eventually return one. Its throw IS swallowed, and reported, because an observer
 * protects nothing: letting it fail closed would mean one bug in a counter refusing every client read on
 * the server, which is the failure this arc has already had twice.
 *
 * <p><b>Observers run FIRST, and on every read, including reads that are about to be refused.</b> A
 * refused read is still a read somebody attempted, and for an inventory meant to answer "what do callers
 * actually ask for" the refused ones are the most interesting of all. Short-circuiting them — the obvious
 * implementation — would blind the arm to exactly its best evidence.
 *
 * <h3>What this change does NOT do</h3>
 *
 * <p>It adds no member. With {@link NoPrincipalReadPolicy} as the only policy and no observers, every read
 * gets the same answer from the same code as before, which is what makes it safe to land on its own and
 * what {@code ReadPolicyChainCheck} pins. The inventory arm it exists for comes next, and arrives as an
 * observer so that it cannot disarm anything on its way in.
 *
 * @author Claude Code
 */
final class ReadPolicyChain implements ProtectedEntityReadRegistry.ReadPolicy {

    /**
     * Watches reads without judging them. Void by design — see the class javadoc.
     *
     * <p>Called synchronously on the caller's own thread, before any async hop, for EVERY client read. So
     * it must be cheap and must not await anything: counting in memory is the intended shape, and a
     * periodic rollup is how the counts get out. Anything slower belongs behind the rollup, not here.
     */
    @FunctionalInterface
    interface Observer {
        void observe(ProtectedEntityReadRegistry.ReadRequest request);
    }

    private final ProtectedEntityReadRegistry.ReadPolicy[] policies;
    private final Observer[] observers;

    ReadPolicyChain(ProtectedEntityReadRegistry.ReadPolicy[] policies, Observer[] observers) {
        this.policies = policies == null ? new ProtectedEntityReadRegistry.ReadPolicy[0] : policies.clone();
        this.observers = observers == null ? new Observer[0] : observers.clone();
    }

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        // Observation first, so the inventory sees a read whatever the policies below decide about it.
        for (Observer observer : observers) {
            try {
                observer.observe(request);
            } catch (Throwable observerFailed) {
                reportObserverFailure(observerFailed);
            }
        }
        // Then the policies, in order, first reason wins. No try/catch: see the class javadoc.
        for (ProtectedEntityReadRegistry.ReadPolicy policy : policies) {
            String reason = policy.refusalReason(request);
            if (reason != null)
                return reason;
        }
        return null;
    }

    /** How many times an observer threw. Counted because a silent swallow is how an arm dies unnoticed. */
    private static final AtomicLong OBSERVER_FAILURES = new AtomicLong();

    /**
     * Reported on the first failure and then at powers of ten, the cadence {@code ChatReadScope.report}
     * uses: an observer that throws on every read must not turn one bug into a log flood, and an observer
     * that throws once must not be invisible.
     */
    private static void reportObserverFailure(Throwable failed) {
        long n = OBSERVER_FAILURES.incrementAndGet();
        boolean decade = (n & (n - 1)) == 0 || n % 10 == 0;
        if (n == 1 || decade)
            Console.log("🛡 A read observer threw and was ignored (" + n + " so far): "
                        + failed.getClass().getSimpleName() + " — it refuses nothing, but it is counting"
                        + " nothing either");
    }

    /** For the check: what this chain holds, without exposing the members themselves. */
    int policyCount() {
        return policies.length;
    }

    /** For the check. */
    int observerCount() {
        return observers.length;
    }
}
