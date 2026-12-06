package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;

import java.util.Arrays;

/**
 * A FRONT-OFFICE MEMBER may read {@code public}, {@code g} and {@code fo} classes, and nothing else.
 *
 * <h3>The third rule of this kind, and the third population — the one the other two name by exclusion</h3>
 *
 * <p>{@link NoPrincipalReadPolicy} claims a caller with no usable principal; {@link GuestTierReadPolicy}
 * claims a {@code ModalityGuestPrincipal}. This claims the caller both of those pass over: a client-origin
 * caller holding a real, non-guest principal, whose session is NOT effectively back office. That is exactly
 * the population {@code ChatReadScope.tokenForCaller} hands the {@code MEMBER} token, derived the same way
 * and in the same order — guest first, then logged-out/anonymous, then {@code !isEffectivelyBackoffice()}.
 * Keeping the three {@code claims} tests in lockstep with that one method is what makes "the member tier"
 * mean the same thing at the endpoint arm and at the compiler seam.
 *
 * <p><b>{@code isEffectivelyBackoffice()}, never {@code isBackoffice()}.</b> The second is the client's own
 * re-sent flag; the first is the audience signed into the session token at login. A front-office session
 * cannot claim its way out of this rule by sending {@code backoffice=true} — that would be judged by
 * back-office grants its login never earned — and it cannot claim its way IN to wider reads either: a real
 * back office is {@code effectivelyBackoffice} and this arm leaves it alone, to be governed by the
 * grant-keyed read scope rather than by a tier.
 *
 * <h3>What a member could read before this, which is the thing to understand first</h3>
 *
 * <p><b>Everything a guest could, and the forty-six roots a guest could not.</b> A member is
 * allow-by-default: a {@code MEMBER} token only selects which scope CONDITION applies, and a root with no
 * member rule compiles unscoped. So every {@code bo}, {@code server}, {@code super} and {@code none} class
 * — {@code MoneyFlow}, {@code Letter}, {@code AuthorizationRule}, {@code Pool}, the volunteering planning
 * tables — answered a signed-in member in full. This policy is a pure NARROWING: it can refuse a root, it
 * can never widen one, and it changes nothing for a guest, an anonymous caller or a back office.
 *
 * <h3>The three tiers, and why {@code reviewed} is skipped rather than refused</h3>
 *
 * <p>{@link DomainClassVisibility#isFrontOfficeReadable} is {@code public}, {@code g} or {@code fo} — the
 * lattice {@code public ⊂ g ⊂ fo}, so a member sits one step above the guest and reads the guest tier too.
 * {@code reviewed} is skipped, exactly as the other two arms skip it and for the same reason: {@code
 * Document} and {@code Person} are narrowed, for a member, by their own scope ({@code CALLER_PERSON} /
 * {@code CALLER_ACCOUNT}), and {@code Cart} is governed by a rule this file does not restate. A tier
 * refusal that swallowed them would close the member's own booking and account pages. "Skipped" is not
 * "scoped": it means another rule decides, not that this one has shown it safe.
 *
 * <p>A root the declaration has no row for is REFUSED, like the other arms — unknown falls through the
 * tier test, which is the fail-closed direction, and {@code check-visibility-declaration.py} fails the
 * build on that gap so the refusal is never how it is discovered.
 *
 * <h3>What was measured before this was switched on</h3>
 *
 * <p>A static trace of {@code frontoffice/} and {@code shared/} — every {@code select … from X} the front
 * office roots a read at — against the declaration. Of the forty-six roots this arm refuses, the front
 * office roots a read at exactly ONE: {@code MediaConsumption}, read by {@code use-audio-tracks.ts} and
 * {@code use-video-sessions.ts} as {@code select … from MediaConsumption where
 * …person.frontendAccount=$1} — a member's own play/download state. Its row was moved {@code bo → fo} in
 * the same change, the way {@code Attendance} moved {@code fo → g} for the guest arm: a declaration
 * catching up with what the front office has always done. (The one other {@code bo} name the trace turned
 * up, {@code Mail}, is a comment — {@code EmailDeliveryBadge} renders Mail fields reached by navigation
 * from a {@code Document}-rooted read, not a {@code from Mail} root, so it stays refused.)
 *
 * <p>The trace is a FLOOR, as the guest arm's was: it sees literal {@code from} roots, not a read built
 * at runtime or reached from a route it did not enumerate. The authoritative measurement is the production
 * member read census; this arm's {@code 🛡 REFUSED … by a member} log is what surfaces anything the floor
 * missed, as a one-row declaration fix ({@code bo → fo}) rather than an outage.
 *
 * @author Claude Code
 */
final class FrontOfficeTierReadPolicy implements ProtectedEntityReadRegistry.ReadPolicy {

    /**
     * <b>ENFORCING on {@code staging}</b>, from the day it was written, on the trace above.
     *
     * <p>Its own switch, beside {@code NoPrincipalReadPolicy}'s three and {@code GuestTierReadPolicy}'s
     * one, so that revoking the member rule cannot disarm the guest or no-principal ones and vice versa.
     * A compile-time constant for the reason the others are: turning it on is a commit somebody reviewed,
     * not an environment variable somebody set.
     */
    static final boolean ENFORCING = true;

    /**
     * Not {@code NoPrincipalReadPolicy.REFUSED} ("needs a signed-in caller") nor {@code
     * GuestTierReadPolicy.REFUSED} ("needs a full account"): a member IS a signed-in full account. They
     * are refused because the class is a back-office / internal one the front office has no business
     * rooting a read at — so the message says that, and is distinct from the other two on purpose (a
     * support reply must not tell a signed-in member to sign in, or to get an account they already hold).
     */
    static final String REFUSED = "This data is not available to the front office";

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!claims(request))
            return null;
        // The same shield as the arms next door, so one filter catches every read refusal, and the caller
        // named by KIND. Never the member's identity, which is on the thread; never the statement, whose
        // literals are an account id or somebody's details.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " READ of " + request.entityName()
                    + " by a member reaching " + Arrays.toString(request.touchedTables())
                    + (request.bounded() ? "" : " UNBOUNDED")
                    // The actionable half: a root the front office legitimately needs is a declaration fix
                    // (one row, bo → fo), and a root with no row at all is a different bug entirely.
                    + " declared " + declaredTierFor(request.entityName()));
        return ENFORCING ? REFUSED : null;
    }

    /**
     * Whether this arm claims the read — the whole rule, and nothing about the switch or the log. Mirrors
     * {@code ChatReadScope.tokenForCaller}'s {@code MEMBER} branch exactly, in the same order, so the two
     * cannot disagree about who a member is.
     */
    boolean claims(ProtectedEntityReadRegistry.ReadRequest request) {
        // A server read is not a client read. Same first line as every arm next door, repeated rather than
        // shared for the reason stated there.
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        Object userId = ThreadLocalStateHolder.getUserId();
        // A guest is the guest arm's; checked first because a guest holds a real principal and would
        // otherwise read as a member here.
        if (userId instanceof ModalityGuestPrincipal)
            return false;
        // A caller with no usable principal is the no-principal arm's — never signed in, or the logout
        // sentinel. Checked before the member test for the same reason tokenForCaller checks it there.
        if (LogoutUserId.isLogoutUserIdOrNull(userId))
            return false;
        // A real back office reads under its grant-keyed scope, not under a tier: leave it alone. The
        // VERIFIED audience, never the client's re-sent claim.
        if (ThreadLocalStateHolder.isEffectivelyBackoffice())
            return false;
        String root = request.entityName();
        if (root == null) // "unknown question", not "unknown class" — the registry already refuses those
            return false;
        // Not front-office-readable and not governed elsewhere. Unknown-to-the-declaration falls through
        // both and is claimed, which is the fail-closed direction.
        return !DomainClassVisibility.isFrontOfficeReadable(root)
               && !DomainClassVisibility.isGovernedElsewhere(root);
    }

    /** The declared tier, or a marker for a root the declaration has no row for. Log text only. */
    private static String declaredTierFor(String root) {
        String tier = DomainClassVisibility.tierOf(root);
        return tier != null ? tier : "NOTHING (no row in the declaration)";
    }
}
