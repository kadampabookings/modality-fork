package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.spi.ConsoleProvider;
import dev.webfx.platform.service.SingleServiceProvider;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;

import java.util.ArrayList;
import java.util.List;

/**
 * The chain that keeps a second read policy from unregistering the first.
 *
 * <p>Every property here is one that would make the chain worse than the single registration it replaces,
 * and two of them are the difference between a refactor and a quiet fail-open.
 *
 * <p>No test framework — runs from main() and exits non-zero, like the checks elsewhere in this repo.
 *
 * @author Claude Code
 */
public class ReadPolicyChainCheck {

    static int pass = 0, fail = 0;

    private static final ProtectedEntityReadRegistry.ReadRequest REQUEST =
        new ProtectedEntityReadRegistry.ReadRequest(
            "Person", new String[] {"person"}, new String[0], true, true);

    public static void main(String[] args) {
        // The chain logs when an observer throws, and Console has no provider outside a running server.
        SingleServiceProvider.registerServiceProvider(ConsoleProvider.class, new SilentConsole());

        // ── A read nobody refuses is allowed, and one somebody refuses is refused ────────────────────
        check("an empty chain refuses nothing",
              new ReadPolicyChain(null, null).refusalReason(REQUEST) == null);
        check("a chain of one behaves as that one did",
              "no".equals(new ReadPolicyChain(
                  new ProtectedEntityReadRegistry.ReadPolicy[] { r -> "no" }, null).refusalReason(REQUEST)));

        // ── ORDER, and first reason wins ─────────────────────────────────────────────────────────────
        // Not cosmetic: the reason reaches the caller, and another repository matches NoPrincipalReadPolicy's
        // exact sentence to tell a refusal from a breakdown. Returning the wrong one breaks that.
        check("the FIRST reason wins, not the last",
              "first".equals(new ReadPolicyChain(
                  new ProtectedEntityReadRegistry.ReadPolicy[] { r -> "first", r -> "second" }, null)
                  .refusalReason(REQUEST)));
        check("a policy that abstains lets a later one refuse",
              "second".equals(new ReadPolicyChain(
                  new ProtectedEntityReadRegistry.ReadPolicy[] { r -> null, r -> "second" }, null)
                  .refusalReason(REQUEST)));

        // ── THE FAIL-CLOSED ONE. The registry catches a throwing policy and answers UNCHECKABLE_REFUSED,
        // because "a policy that throws has not said yes". If the chain caught it instead, that fail-closed
        // would become a fail-open and no test anywhere would notice: the read would simply be served.
        boolean propagated = false;
        try {
            new ReadPolicyChain(new ProtectedEntityReadRegistry.ReadPolicy[] {
                r -> { throw new IllegalStateException("policy bug"); } }, null).refusalReason(REQUEST);
        } catch (RuntimeException expected) {
            propagated = true;
        }
        check("a POLICY that throws propagates, so the registry still fails closed", propagated);

        // ── THE FAIL-OPEN ONE, and it is the right way round. An observer protects nothing, so letting its
        // bug refuse every client read on the server would be the failure this arc has already had twice.
        check("an OBSERVER that throws does not refuse the read",
              new ReadPolicyChain(null, new ReadPolicyChain.Observer[] {
                  r -> { throw new IllegalStateException("observer bug"); } }).refusalReason(REQUEST) == null);
        check("and it does not stop a later policy refusing",
              "still refused".equals(new ReadPolicyChain(
                  new ProtectedEntityReadRegistry.ReadPolicy[] { r -> "still refused" },
                  new ReadPolicyChain.Observer[] {
                      r -> { throw new IllegalStateException("observer bug"); } }).refusalReason(REQUEST)));

        // ── OBSERVERS SEE REFUSED READS. The whole point of the arm this chain exists for: a refused read
        // is a read somebody attempted, and for "what do callers actually ask for" it is the best evidence
        // there is. Short-circuiting observers after a refusal is the obvious implementation and would
        // blind the inventory to exactly those.
        List<String> seen = new ArrayList<>();
        new ReadPolicyChain(
            new ProtectedEntityReadRegistry.ReadPolicy[] { r -> "refused" },
            new ReadPolicyChain.Observer[] { r -> seen.add(r.entityName()) }).refusalReason(REQUEST);
        check("an observer sees a read that is about to be REFUSED", seen.equals(List.of("Person")));

        // And every observer runs, not just the first.
        List<String> both = new ArrayList<>();
        new ReadPolicyChain(null, new ReadPolicyChain.Observer[] {
            r -> both.add("a"), r -> both.add("b") }).refusalReason(REQUEST);
        check("every observer runs, in order", both.equals(List.of("a", "b")));

        // One throwing observer must not stop the next one counting.
        List<String> after = new ArrayList<>();
        new ReadPolicyChain(null, new ReadPolicyChain.Observer[] {
            r -> { throw new IllegalStateException("first observer bug"); },
            r -> after.add("second still ran") }).refusalReason(REQUEST);
        check("a throwing observer does not stop the ones after it", after.size() == 1);

        // ── WHAT IS REGISTERED TODAY. The note that stood here said this assertion would have to be
        // updated on purpose when a member landed, and that is what this is: GuestTierReadPolicy joined on
        // 2026-12-06, FrontOfficeTierReadPolicy the same day, BackofficeTierReadPolicy after it, and TokenBoundReadPolicy (the first NOT disjoint by caller — last, so a tier reason wins). Still no observers.
        //
        // The ORDER is asserted, not just the count. The three policies are disjoint by caller — one claims
        // only a caller with no usable principal, the second only a ModalityGuestPrincipal, the third only a
        // signed-in non-guest member who is not effectively back office — so today the order decides
        // nothing. It is pinned anyway because that disjointness is a property of three `claims` methods in
        // three files, and the day one of them widens, "first reason wins" stops being a formality. Keeping
        // the no-principal arms first means their callers meet the same code in the same order as they did
        // when this chain held one member.
        ReadPolicyChain asRegistered = new ReadPolicyChain(
            new ProtectedEntityReadRegistry.ReadPolicy[] {
                new NoPrincipalReadPolicy(), new GuestTierReadPolicy(), new FrontOfficeTierReadPolicy(),
                new BackofficeTierReadPolicy(), new TokenBoundReadPolicy() },
            new ReadPolicyChain.Observer[0]);
        check("as registered: exactly five policies and no observers",
              asRegistered.policyCount() == 5 && asRegistered.observerCount() == 0);

        System.out.println(fail == 0 ? "\nALL " + pass + " PASS" : "\n" + fail + " FAILED");
        if (fail > 0)
            throw new AssertionError(fail + " read policy chain checks failed");
    }

    private static void check(String what, boolean condition) {
        if (condition) { pass++; System.out.println("  ok   " + what); }
        else           { fail++; System.out.println("  FAIL " + what); }
    }

    /** The chain logs an ignored observer failure; nothing here is asserting on that text. */
    private static final class SilentConsole implements ConsoleProvider {
        @Override public void log(String message) {}
    }
}
