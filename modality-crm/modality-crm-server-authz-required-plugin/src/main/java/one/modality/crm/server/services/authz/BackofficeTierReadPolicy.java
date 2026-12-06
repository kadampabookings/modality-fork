package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.Arrays;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A BACK OFFICE may read {@code public}, {@code g}, {@code fo} and {@code bo} classes; a PLATFORM super
 * administrator adds {@code super}. Nobody reads {@code server} or {@code none} from a client.
 *
 * <h3>The fourth tier rule, and the population the other three leave</h3>
 *
 * <p>{@link NoPrincipalReadPolicy} claims a caller with no usable principal, {@link GuestTierReadPolicy} a
 * {@code ModalityGuestPrincipal}, {@link FrontOfficeTierReadPolicy} a signed-in caller who is NOT effectively
 * back office. This claims the remainder: a client-origin caller with a real, non-guest principal whose
 * VERIFIED session audience is back office ({@code isEffectivelyBackoffice()}, never the client's re-sent
 * {@code backoffice} flag). That is the population {@code ChatReadScope.tokenForCaller} hands {@code
 * BACKOFFICE} or {@code UNRESTRICTED}, derived in the same order, so the four arms stay disjoint by caller.
 *
 * <h3>What a back office could read before this</h3>
 *
 * <p>Everything. A back office was allow-by-default at the tier level: {@code server} classes ({@code
 * AuthorizationSuperAdmin}, {@code Channel}, {@code KdmCenter}), the {@code super} one ({@code DevIssue}) and
 * the {@code none} one ({@code Error}) all answered any back-office session. This is a pure NARROWING over
 * that — it refuses roots, never widens one, and changes nothing for any other caller. It does not replace
 * the grant-keyed ROW scope, which still decides which rows of a {@code bo} class a centre sees.
 *
 * <h3>{@code super} is decided from the scope cache, and fails closed with a retriable reason</h3>
 *
 * <p>A platform super administrator is the one back office whose scope is {@code unrestricted} in {@link
 * CallerReadScope}. The cache is the only place that knows it without a database round trip on the read
 * path, and it can be missing (TTL lapsed, pruned, or never asked for this caller yet). Missing does not
 * mean "not a super admin", so it is refused with {@link #SUPER_SCOPE_UNAVAILABLE_REFUSED} — worded as the
 * other retriable refusals are — and {@link CallerReadScope#peek} starts the re-warm on that same miss, so
 * the caller's next attempt about a second later is answered. A cached scope that is not unrestricted is a
 * plain refusal. This matches the compiler seam: {@code tokenForCaller} hands {@code UNRESTRICTED} only on
 * that same cached answer, so a {@code super} root nested in a CTE or subquery is refused under {@code
 * BACKOFFICE} exactly when it would be refused here as the root.
 *
 * <h3>What was measured before this was switched on</h3>
 *
 * <p>A trace of every client read of the six classes that were above {@code bo}. Two were read by a client
 * and were re-declared {@code bo} in the same change: {@code AuthorizationOrganizationAdmin} ({@code server}),
 * by the legacy JavaFX Administrators screen, and {@code DevIssue} ({@code super}), by the React {@code
 * /dev-issues} page AND by every support agent's conversation view — so the {@code super} tier is empty
 * today, and its cache path waits for the first class declared there. The four left ({@code
 * AuthorizationSuperAdmin}, {@code Channel}, {@code KdmCenter} {@code server}; {@code Error} {@code none})
 * have no client reader. The trace is a floor; the {@code 🛡 REFUSED … by a back office} log is what
 * surfaces anything it missed, as a one-row declaration fix.
 *
 * @author Claude Code
 */
final class BackofficeTierReadPolicy implements ProtectedEntityReadRegistry.ReadPolicy {

    /**
     * <b>ENFORCING on {@code staging}</b>. Its own switch, so revoking the back-office rule cannot disarm the
     * three below it, and a compile-time constant for the reason they are.
     */
    static final boolean ENFORCING = true;

    /** A class no back office roots a read at: {@code server}, {@code none}, or no row in the declaration. */
    static final String REFUSED = "This data is not available to the back office";

    /** A {@code super} class, and the caller's cached scope says they are not a platform super administrator. */
    static final String SUPER_ONLY_REFUSED = "This data is only available to a platform administrator";

    /**
     * A {@code super} class, and the caller's scope is not cached yet. Retriable on purpose, worded like
     * {@code ServerCallerParameters.CALLER_VALUE_UNAVAILABLE_REFUSED}: the miss itself starts the re-warm.
     */
    static final String SUPER_SCOPE_UNAVAILABLE_REFUSED =
        "The caller's permissions are not ready yet, so this query was not run — retry";

    /** Person id → cached scope; {@link CallerReadScope#peek} in production, a fixed answer in the checks. */
    private final Function<Object, CallerReadScope.Scope> scopeLookup;
    /**
     * Whether a root is declared {@code super}; {@link DomainClassVisibility#isSuperTier} in production. A
     * seam because the declaration holds NO {@code super} class today (DevIssue moved to {@code bo}), and the
     * checks must still exercise the cache path a future {@code super} class will take.
     */
    private final Predicate<String> superTier;

    BackofficeTierReadPolicy() {
        this(CallerReadScope::peek, DomainClassVisibility::isSuperTier);
    }

    BackofficeTierReadPolicy(Function<Object, CallerReadScope.Scope> scopeLookup, Predicate<String> superTier) {
        this.scopeLookup = scopeLookup;
        this.superTier = superTier;
    }

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!claims(request))
            return null;
        String root = request.entityName();
        String reason;
        String caller;
        if (superTier.test(root)) {
            CallerReadScope.Scope scope = cachedScopeOfCaller();
            if (scope != null && scope.unrestricted())
                return null; // a platform super administrator: the one caller the super tier exists for
            reason = scope == null ? SUPER_SCOPE_UNAVAILABLE_REFUSED : SUPER_ONLY_REFUSED;
            caller = scope == null ? "a back office whose scope is not cached" : "a back office that is not a super admin";
        } else {
            reason = REFUSED;
            caller = "a back office";
        }
        // Same shield as the arms next door; caller by KIND only, never identity or statement literals.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " READ of " + root
                    + " by " + caller + " reaching " + Arrays.toString(request.touchedTables())
                    + (request.bounded() ? "" : " UNBOUNDED")
                    + " declared " + declaredTierFor(root));
        return ENFORCING ? reason : null;
    }

    /**
     * Whether this arm claims the read: a back-office client caller rooting a class it may not read without
     * the super tier — i.e. anything not {@code public|g|fo|bo} and not {@code reviewed}. Whether a {@code
     * super} root is then allowed is {@link #refusalReason}'s, because it needs the cache.
     */
    boolean claims(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId instanceof ModalityGuestPrincipal)
            return false; // the guest arm's
        if (LogoutUserId.isLogoutUserIdOrNull(userId))
            return false; // the no-principal arm's
        if (!ThreadLocalStateHolder.isEffectivelyBackoffice())
            return false; // the front-office arm's — VERIFIED audience, never the re-sent claim
        String root = request.entityName();
        if (root == null)
            return false;
        return !DomainClassVisibility.isBackofficeReadable(root)
               && !DomainClassVisibility.isGovernedElsewhere(root);
        // A `super` root is claimed here too (not back-office readable); refusalReason lets it through for
        // a platform super administrator.
    }

    /** The cached scope of the signed-in caller, or null when there is no person or nothing is cached. */
    private CallerReadScope.Scope cachedScopeOfCaller() {
        Object personId;
        try {
            personId = ModalityUserPrincipal.getUserPersonId(ThreadLocalStateHolder.getUserId());
        } catch (Throwable e) {
            personId = null;
        }
        if (personId == null)
            return null; // no person cannot be a super admin; refused (retriably, harmlessly) below
        return scopeLookup.apply(personId);
    }

    private static String declaredTierFor(String root) {
        String tier = DomainClassVisibility.tierOf(root);
        return tier != null ? tier : "NOTHING (no row in the declaration)";
    }
}
