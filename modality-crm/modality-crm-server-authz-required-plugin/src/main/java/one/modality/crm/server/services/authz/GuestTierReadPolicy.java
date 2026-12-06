package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;

import java.util.Arrays;

/**
 * A GUEST may read {@code public} and {@code g} classes, and nothing else.
 *
 * <h3>Why this is not a fourth arm of {@link NoPrincipalReadPolicy}</h3>
 *
 * <p>Every arm in that class begins with {@code LogoutUserId.isLogoutUserIdOrNull}, and a guest fails it:
 * {@code ModalityGuestPrincipal} is a real principal object, so a guest is not "a caller with no usable
 * principal" by any of the three tests there. That is not a technicality — it is the reason a guest kept
 * reading what an anonymous visitor had already been refused, and {@code docs/security/guest-read-scope-gap.md}
 * records the inversion: an anonymous caller keeps the cart lookup that a guest, who is strictly more
 * authenticated, loses to a different rule.
 *
 * <p>So a fourth arm whose first line was the NEGATION of the other three's would make the class name a
 * lie, and would put a guest's switch where somebody looking for "the no-principal rules" would flip it
 * by accident. A separate policy with a separate switch, chained beside it, is the same shape
 * {@link ReadPolicyChain} exists for.
 *
 * <h3>What a guest could read before this, which is the thing to understand first</h3>
 *
 * <p><b>Nearly everything.</b> {@code ChatReadScope.tokenForCaller} hands a guest the {@code GUEST} token,
 * and a token only selects which scope CONDITION applies — a root with no rule compiles unscoped. Only
 * {@code Document} and {@code Person} carry a guest rule (the cart-keyed arm of 2026-11-29), so the other
 * hundred-odd classes in the model answered a guest in full: {@code Letter}, {@code Mail}, {@code History},
 * {@code MoneyTransfer}, {@code AuthorizationRule}. This policy is therefore a pure NARROWING. It can
 * refuse a root; it can never widen one, and it changes nothing for any caller who is not a guest.
 *
 * <h3>The two tiers, and why {@code reviewed} is skipped rather than refused</h3>
 *
 * <p>{@link DomainClassVisibility#isGuestReadable} is {@code public} or {@code g} — 43 + 2 classes as this
 * is written. {@code reviewed} is skipped, as it is by the anonymous tier arm and for a sharper reason
 * here: {@code Document}, {@code Person} and {@code Cart} are all {@code reviewed}, and refusing the tier
 * would close the booking page the guest's link exists to open — the live payment path, by the shortest
 * route available. Be precise about WHY each is skipped, because they are not the same: {@code Document}
 * and {@code Person} are narrowed, for a guest, by the cart-keyed scope arm ({@code DocumentReadScope} /
 * {@code PersonReadScope}), so skipping the tier hands them to that rule rather than to nobody. {@code
 * Cart} is NOT narrowed by any read scope — its {@code uuid} is a watched capability that {@code pay-cart}
 * looks up by, and an unbounded {@code select uuid from Cart} still answers (it is on the credential-column
 * watch list, a pre-existing matter this rule does not change). So {@code Cart} is skipped because it is
 * {@code reviewed} — governed by a rule this file does not restate — and not because this rule has shown it
 * to be safe. The distinction is worth keeping: a future reader must not read "skipped" as "scoped".
 *
 * <p>A root the declaration has no row for is REFUSED, like the anonymous arm: unknown falls through both
 * tests, which is the fail-closed direction, and means a class added to the model is unreadable by a guest
 * until somebody declares it. {@code check-visibility-declaration.py} fails the build on that gap, so the
 * refusal should never be how it is discovered.
 *
 * <h3>What was measured before this was switched on</h3>
 *
 * <p>Two methods, which agree — and they were run BECAUSE the anonymous arm's first pass found a wrong row
 * rather than a clean sweep ({@code MailAccount}, declared {@code bo}, read by two public token pages).
 *
 * <ol>
 *   <li><b>Production, fourteen days</b> — the read inventory's guest section. Six roots:
 *       {@code Document} ({@code reviewed}, skipped), {@code DocumentLine} ({@code g}), {@code Person}
 *       ({@code reviewed}, skipped), {@code Event} and {@code Organization} ({@code public}) — and
 *       {@code Attendance}, which was declared {@code fo} and would have been refused.</li>
 *   <li><b>A static trace of the front office</b>, which is the wider question: the census says what
 *       guests DID, and a guest is {@code isAuthenticated} in the router, so every protected route is
 *       reachable. Of the 27 roots {@code frontoffice/} and {@code shared/} read, SIX fall outside
 *       {@code public|g|reviewed}: {@code Attendance}, {@code Invitation}, {@code MediaConsumption},
 *       {@code SupportReport}, {@code PushSubscription}, {@code PushSubscriptionRecipient}. (The trace
 *       strips comments before extracting literals — an earlier pass that did not missed {@code
 *       SupportReport}, because an apostrophe in a {@code //} comment threw off its quote-pairing. The
 *       trace is a FLOOR either way; the census is the authoritative measurement of what runs.)</li>
 * </ol>
 *
 * <p>{@code Invitation}, {@code MediaConsumption} and {@code SupportReport} are guarded by {@code enabled:
 * personId != null} / {@code enabled: userId !== null} / a null-{@code viewerPersonId} early return on an
 * ACCOUNT or person id — a guest has none, so those reads never fire, and the caller swallows failure
 * besides. The census agrees: zero guest reads of any of them in fourteen days. The two Push tables are
 * reachable in principle (a guest's email is on the principal, and {@code useChannelSubscription} takes it)
 * and are left refused: production measured zero guest reads of them over the same fortnight, the reads are
 * an email oracle rather than the guest's own booking, and a guest losing the audio-recordings opt-in is a
 * banner that shows its primary CTA rather than a payment path that stops.
 *
 * <p><b>{@code Attendance} was re-declared {@code g}</b>, which is the finding this trace exists to
 * produce. {@code load-pending-bookings.ts} reads it on the explicit guest branch, bound through
 * {@code documentLine.document}, and the call carries {@code .catch(() => [])} — so a refusal would not
 * have raised anything, it would have shown a guest their booking with every attendance silently missing.
 * Moving a row from {@code fo} to {@code g} widens nothing for the anonymous tier ({@code g} is still not
 * {@code public}, so that arm refuses it exactly as before); it widens one class for guests, which is the
 * declaration catching up with what the front office has always done.
 *
 * @author Claude Code
 */
final class GuestTierReadPolicy implements ProtectedEntityReadRegistry.ReadPolicy {

    /**
     * <b>ENFORCING on {@code staging}</b>, from the day it was written, on the measurement above.
     *
     * <p>Its own switch, beside {@code NoPrincipalReadPolicy}'s three and not one of them, so that
     * revoking the guest rule cannot disarm the anonymous ones and vice versa. That separation has already
     * paid twice in this arc: the bounded-only arm guards a live payment path and had to be flippable
     * without touching {@code CLOSED_ROOTS}, and the tier arm had to be flippable without touching either.
     *
     * <p>A compile-time constant rather than configuration, deliberately and for the stated reason the
     * others are: turning it on is a commit somebody reviewed, not an environment variable somebody set.
     */
    static final boolean ENFORCING = true;

    /**
     * Not {@code NoPrincipalReadPolicy.REFUSED}, and the difference is operational rather than cosmetic.
     *
     * <p>That one says "This query needs a signed-in caller", which is false of a guest — they ARE signed
     * in, with a principal the server minted and verified — and a support reply telling a guest to sign in
     * would send them round a loop they are already inside. It is also pinned as a literal by a check in
     * another repository, so widening its meaning to cover a caller it was never about is the kind of
     * change that passes CI and misinforms a human.
     */
    static final String REFUSED = "This query needs a full account";

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!claims(request))
            return null;
        // Ends with the same shield as the no-principal arm so one filter catches the read refusals, and
        // names the caller by KIND. Never the guest's email, which is ON the principal and would otherwise
        // be the easiest thing in the world to log; never the statement, whose literals are a cart uuid or
        // somebody's address.
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " READ of " + request.entityName()
                    + " by a guest reaching " + Arrays.toString(request.touchedTables())
                    + (request.bounded() ? "" : " UNBOUNDED")
                    // The tier is the actionable half: a root a guest legitimately needs is a declaration
                    // fix (one row, fo → g), and a root with no row at all is a different bug entirely.
                    + " declared " + declaredTierFor(request.entityName()));
        return ENFORCING ? REFUSED : null;
    }

    /**
     * Whether this arm claims the read — the whole rule, and nothing about the switch or the log.
     *
     * <p>Separate so that it can be asserted directly while {@link #ENFORCING} is whatever it is, which is
     * the lesson {@code NoPrincipalReadPolicy.claims} carries in its own javadoc: a check that decided this
     * from the refusal could say nothing at all on the day the switch is off.
     */
    boolean claims(ProtectedEntityReadRegistry.ReadRequest request) {
        // A server read is not a client read. Same first line as every arm next door, and repeated rather
        // than shared for the reason stated there — a helper answering "is this caller a guest" is the sort
        // of thing a later rule keys on without noticing the client-origin test inside it.
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        // The guest test, mirroring ChatReadScope.tokenForCaller exactly. An `instanceof` on the principal
        // itself: not a label, not a claim the client sent, not an audience string — the object the server
        // minted. Anything weaker here would let a caller choose which rules apply to them.
        if (!(ThreadLocalStateHolder.getUserId() instanceof ModalityGuestPrincipal))
            return false;
        String root = request.entityName();
        if (root == null) // "unknown question", not "unknown class" — the registry already refuses those
            return false;
        // Not guest-readable and not governed elsewhere. Unknown-to-the-declaration falls through both and
        // is claimed, which is the fail-closed direction.
        return !DomainClassVisibility.isGuestReadable(root) && !DomainClassVisibility.isGovernedElsewhere(root);
    }

    /** The declared tier, or a marker for a root the declaration has no row for. Log text only. */
    private static String declaredTierFor(String root) {
        String tier = DomainClassVisibility.tierOf(root);
        return tier != null ? tier : "NOTHING (no row in the declaration)";
    }
}
