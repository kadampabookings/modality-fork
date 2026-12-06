package one.modality.crm.server.services.authz;

import dev.webfx.stack.orm.dql.sqlcompiler.ClientReadTier;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;

/**
 * The tier arms, expressed at the compiler's select-root seam instead of (only) in the guard's shape read.
 *
 * <p>{@link NoPrincipalReadPolicy#claimsNonPublicTier}, {@link GuestTierReadPolicy#claims} and {@link
 * FrontOfficeTierReadPolicy#claims} decide the same thing this does — may this caller's tier ROOT a read at
 * this class — but they decide it once, over the one root the guard's shape attributes to the statement
 * ({@code ReadRequest.entityName()}). That attribution takes
 * a union's first branch and a {@code WithSelect}'s MAIN select, so a back-office class named only in a CTE body
 * or a subquery, under a {@code public} main select, is never the root they see. {@code
 * docs/security/read-shape-root-attribution.md} measured it against staging with no session:
 * {@code with l as (select id from Letter) select … from Event} answered. {@link ClientReadTier} asks this once
 * per select the compiler BUILDS, so the same decision reaches the CTE body and the subquery where the shape
 * read cannot.
 *
 * <h3>Keyed on the token, because thread state is gone by compile time</h3>
 *
 * <p>The arms read {@code ThreadLocalStateHolder} — the principal is still on the thread when the guard runs at
 * the endpoint. The compiler runs later, from a cache, sometimes on a push re-fire with no thread state at all,
 * so this cannot. It keys on the scope TOKEN, which {@link ChatReadScope#tokenForCaller()} computes at the
 * endpoint from that same thread state and rides to the compiler on the {@code QueryArgument}. The mapping is
 * exact by construction: {@code tokenForCaller} returns {@link ChatReadScope#GUEST} for a {@code
 * ModalityGuestPrincipal} and {@link ChatReadScope#ANONYMOUS} for {@code LogoutUserId.isLogoutUserIdOrNull} —
 * the populations {@link GuestTierReadPolicy} and {@link NoPrincipalReadPolicy}'s tier arm name, and {@link
 * ChatReadScope#MEMBER} for a front-office caller, the population {@link FrontOfficeTierReadPolicy} names, and
 * {@link ChatReadScope#BACKOFFICE} / {@link ChatReadScope#UNRESTRICTED} for a back office, the population {@link
 * BackofficeTierReadPolicy} names — {@code UNRESTRICTED} exactly when the cached scope is, which is the same
 * test that arm applies to a {@code super} root.
 *
 * <h3>Defers to the arms' own switches — ONE source of truth for "is this tier enforced"</h3>
 *
 * <p>It does not re-decide enforcement: it reads {@link NoPrincipalReadPolicy#NON_PUBLIC_TIER_ENFORCING},
 * {@link GuestTierReadPolicy#ENFORCING} and {@link FrontOfficeTierReadPolicy#ENFORCING}, and the reasons
 * those were made compile-time constants in another file hold here too. {@code reviewed} is skipped exactly
 * as the arms skip it — {@code Document}, {@code Person} and {@code Cart} are governed elsewhere, and
 * refusing the tier would close the booking or account page a caller's link exists to open. A root the
 * declaration has no row for falls through {@code isPublic}/{@code isGuestReadable}/{@code
 * isFrontOfficeReadable} and is refused, which is the fail-closed direction the arms take.
 *
 * <h3>Why it is a backstop rather than a replacement</h3>
 *
 * <p>{@link #ENFORCING} is {@code true} (since 2026-12-06): the seam refuses a non-root select — a CTE body,
 * a subquery, a union branch — rooted at a class the caller's tier may not root, which is the one shape the
 * endpoint arms' single-root shape read never attributes. The three arms still enforce the ordinary rooted
 * case at the endpoint, where the refusal carries a clean message and the {@code 🛡} log a human greps; this
 * seam adds only the coverage they cannot reach. Each tier here is gated by that arm's OWN switch, so a seam
 * refusal can never outlive the endpoint rule it mirrors.
 *
 * <p>It is a backstop and not the arms' replacement for a structural reason: this seam fires only while the
 * scope token is flowing, which is only while {@code ChatReadScope.enforcesAnything()} — the arms read thread
 * state and do not depend on it. Were every data scope ever disabled while a tier arm stayed on, the token
 * would be null and this would ask nothing; the arm would still refuse. The two together are belt and braces,
 * which is why the arms are not removed when this is switched on.
 *
 * @author Claude Code
 */
final class TierReadScope implements ClientReadTier.Provider {

    /**
     * <b>ENFORCING.</b> A compile-time constant for the reason the arms' switches are: turning it on is a commit
     * somebody reviewed, not an environment variable somebody set. Flipped on 2026-12-06 because the gap it
     * closes is not theoretical — an anonymous caller read a {@code bo} aggregate off staging through a
     * field-list scalar subquery ({@code select (select count(1) from AllocationRule) from Book limit 1}), a
     * shape the guard's single-root shape read never attributes. See {@code read-shape-root-attribution.md}.
     *
     * <p>While false this provider refused nothing and the endpoint read-policy arms did all the enforcing;
     * true, it adds the coverage the arms cannot reach — a non-root select (CTE body, subquery, union branch) rooted at a
     * class the caller's tier may not root. It stays a backstop beside the arms, not a replacement: it fires
     * only while the scope token flows (i.e. while {@code ChatReadScope.enforcesAnything()}), and the arms,
     * reading thread state, do not depend on that.
     */
    static final boolean ENFORCING = true;

    static final TierReadScope INSTANCE = new TierReadScope();

    static void register() {
        ClientReadTier.registerProvider(INSTANCE);
    }

    /**
     * A comma-join additional-FROM entity is refused unless it is freely {@code public}, for EVERY client
     * caller — not only the tiered ones. A reviewed or scoped class (Person, Document, Cart) is safe as a
     * SELECTED root because its own read rule narrows it there; comma-joined, it is reached by no rule at all
     * and would be read in full. That is true for a member reading {@code from Event e, Person p} (their
     * person scope is bypassed) as much as for an anonymous caller (the reviewed-class policy is). So the bar
     * here is the same for all: public, which needs no governance. Measured safe because no client read in the
     * system uses a comma-join FROM (the construct is a legacy SQL style; the clients navigate with dot paths
     * and subqueries) — so this refuses nothing that is sent today.
     */
    static final String ADDITIONAL_FROM_REFUSED = "This query may only combine public tables";

    @Override
    public String refusalReason(Object domainClass, Object scopeToken) {
        if (!ENFORCING)
            return null;
        String root = String.valueOf(domainClass);
        // Anonymous: public only, mirroring NoPrincipalReadPolicy's tier arm and gated by its switch.
        if (ChatReadScope.ANONYMOUS.equals(scopeToken))
            return NoPrincipalReadPolicy.NON_PUBLIC_TIER_ENFORCING
                   && !DomainClassVisibility.isPublic(root)
                   && !DomainClassVisibility.isGovernedElsewhere(root)
                   ? NoPrincipalReadPolicy.REFUSED : null;
        // Guest: public or g, mirroring GuestTierReadPolicy and gated by its switch.
        if (ChatReadScope.GUEST.equals(scopeToken))
            return GuestTierReadPolicy.ENFORCING
                   && !DomainClassVisibility.isGuestReadable(root)
                   && !DomainClassVisibility.isGovernedElsewhere(root)
                   ? GuestTierReadPolicy.REFUSED : null;
        // Member (front office): public, g or fo, mirroring FrontOfficeTierReadPolicy and gated by its
        // switch. A back office reaches this method under BACKOFFICE / UNRESTRICTED, not MEMBER, so it is
        // untouched here just as it is by the endpoint arm.
        if (ChatReadScope.MEMBER.equals(scopeToken))
            return FrontOfficeTierReadPolicy.ENFORCING
                   && !DomainClassVisibility.isFrontOfficeReadable(root)
                   && !DomainClassVisibility.isGovernedElsewhere(root)
                   ? FrontOfficeTierReadPolicy.REFUSED : null;
        // Back office: public, g, fo or bo, mirroring BackofficeTierReadPolicy and gated by its switch. `super`
        // is refused here: the endpoint arm allows it only on a cached UNRESTRICTED scope, and that same
        // cached answer is what makes tokenForCaller hand UNRESTRICTED rather than BACKOFFICE.
        if (ChatReadScope.BACKOFFICE.equals(scopeToken))
            return BackofficeTierReadPolicy.ENFORCING
                   && !DomainClassVisibility.isBackofficeReadable(root)
                   && !DomainClassVisibility.isGovernedElsewhere(root)
                   ? BackofficeTierReadPolicy.REFUSED : null;
        // Platform super administrator: everything but server and none (and no-row, fail closed).
        if (ChatReadScope.UNRESTRICTED.equals(scopeToken))
            return BackofficeTierReadPolicy.ENFORCING
                   && !DomainClassVisibility.isSuperAdminReadable(root)
                   && !DomainClassVisibility.isGovernedElsewhere(root)
                   ? BackofficeTierReadPolicy.REFUSED : null;
        // A caller with no token: the seam is not flowing; the endpoint arms still enforce.
        return null;
    }

    @Override
    public String additionalFromRefusalReason(Object domainClass, Object scopeToken) {
        if (!ENFORCING)
            return null;
        // Freely public: no scope, no policy, safe as a bare table for anyone. Everything else — fo, bo, g,
        // and every reviewed/scoped class — relies on root-or-join-keyed governance that a comma-join escapes.
        return DomainClassVisibility.isPublic(String.valueOf(domainClass)) ? null : ADDITIONAL_FROM_REFUSED;
    }
}
