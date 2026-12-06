package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;

import java.util.Arrays;
import java.util.Set;

/**
 * No principal, therefore no people: a client caller who is nobody may not select FROM {@code Person} or
 * {@code FrontendAccount}.
 *
 * <p>The first arm of step 3 of the read-authorization plan, and the first thing on the read side that
 * refuses rather than counts. It is deliberately the smallest rule the mechanism can carry — "an empty set
 * of rows" needs no grant model, no audience decision and no migration — so that the machinery is exercised
 * by something whose blast radius is known before the per-entity catalogue arrives.
 *
 * <h3>What it is actually for</h3>
 *
 * <p><b>An endpoint does not close an oracle while the raw statement still runs.</b> The write session
 * replaced the client's email lookups with a rate-limited {@code emailHasAccount}, and then found in its own
 * review that an anonymous caller could still send {@code select id,firstName,lastName from Person where
 * lower(email)=$1} straight to the generic query endpoint, where there is no rate limit either. Closing the
 * path an app uses says nothing about the protocol.
 *
 * <p><b>The set is NOT empty, and the first census said it was only because it measured half of it.</b>
 * The 2026-10-19 reading covered ANONYMOUS callers, where both shapes were the lookups that session
 * deleted. The signed-out half — the larger one, see below — is live traffic. A back-office session that
 * idles out with the customers list open re-runs it on the operator's next keystroke, and until this
 * flipped the server answered with fifty people's names, emails, phones, passports and dates of birth,
 * twenty milliseconds after ruling that same caller {@code LOGOUT_USER_ID}. So this arm closes a
 * disclosure that is happening, not a regression that might.
 *
 * <h3>Two things that would each have made it wrong</h3>
 *
 * <p><b>ROOT ENTITY, NEVER THE TABLE.</b> Anonymous callers legitimately reach {@code person}: pay-cart and
 * resume-payment read {@code Document … tables=[document, money_transfer, person]} to show the booker's name
 * through a join. An arm keyed on the touched tables would refuse that and break the page finding 6 closed.
 * The per-entity catalogue later does key on tables, for the opposite and equally good reason — see
 * {@link ProtectedEntityReadRegistry} — which is why both facts are carried and neither is a default.
 *
 * <p><b>"No principal" is TWO populations, and the smaller one is the one that comes to mind.</b> The
 * production caller breakdown over that week: 2,278 {@code ModalityUserPrincipal}, 99 restricted, <b>245
 * {@code String}</b>, 120 {@code anonymous}. That {@code String} is the {@code LOGOUT_USER_ID} sentinel a
 * client sends after signing out, so a caller who has logged out is NOT anonymous, and a rule keyed on
 * {@code userId == null} would have missed twice as many callers as it caught. The condition is "no USABLE
 * principal", which is exactly what {@link LogoutUserId#isLogoutUserIdOrNull} answers.
 *
 * <h3>Enforcing, and what was measured before it was</h3>
 *
 * <p>{@link #ENFORCING} is a compile-time constant rather than configuration, so that turning it on is a
 * change somebody reviews — and the observing line existed first, because a refused read changes results
 * silently and gets reported as a data bug rather than as a control working.
 *
 * <p>The fear that kept it off was that refusing would break the page. It does not. The same scenario was
 * run twice against a local server with session lifetimes scaled: observing, the statement executed in
 * 621ms and returned fifty rows; enforcing, it never reached the database. The operator saw the sign-in
 * page in BOTH runs, because the redirect is driven by the identity verdict and not by the query — so
 * refusing costs the user nothing and saves the rows. The refusal removes the disclosure and nothing else.
 *
 * @author Claude Code
 */
final class NoPrincipalReadPolicy implements ProtectedEntityReadRegistry.ReadPolicy {

    /**
     * True since 2026-10-30. See the class javadoc for what was measured first.
     *
     * <p><b>The precondition this used to carry was wrong, and is recorded here because the mistake is
     * the instructive part.</b> It demanded that query 7 of
     * {@code scripts/check-prod-logs-read-aspect.sh} be empty for a week, reasoning that the arm "was
     * built to hold a closed door shut, so anything in it means a client lookup came back". The seven
     * entries that turned up were not a lookup coming back: they were staff whose sessions had ended with
     * a page still open. That set will never empty, because it is not a bug upstream waiting to be fixed
     * — it is what happens when a session ends. Waiting for zero meant waiting for ever with the door open.
     *
     * <p><b>The other precondition stands, and is independent: a production metric filter must match the
     * ENFORCING wording.</b> The observing line says {@code WOULD REFUSE READ} and this one says
     * {@code REFUSED READ}; the {@code kbs3-wg-*} filters were all written for
     * {@code Refused a client write} and match neither. Its purpose has changed, though — nobody is locked
     * out by this, they get the sign-in page — so the filter is for knowing how often a session ends with
     * a page open, not for catching breakage. The write side learned the same lesson the hard way: a new
     * refusal message needs its own filter.
     */
    static final boolean ENFORCING = true;

    /**
     * The roots a caller who is nobody may not select from. Says nothing about the schema to the client.
     *
     * <p><b>ANOTHER REPOSITORY DEPENDS ON THIS EXACT SENTENCE.</b> The read-scope CLI tells a refusal from a
     * breakdown by matching it — narrowly, because "Connection refused", a wrong column and a timeout must
     * stay failures rather than becoming passes — and {@code ReadPolicyRefusalCheck} in {@code kbs3} reads
     * THIS FILE'S SOURCE to assert the literal still equals its own copy. Reword it and that check fails,
     * which is the intended outcome: the alternative is a CLI that quietly stops recognising refusals and
     * reports a working control as a dead bus. Change both together, or neither.
     */
    static final String REFUSED = "This query needs a signed-in caller";

    /**
     * Root entities only — never tables, see the class javadoc. {@code FrontendAccount} joins the list
     * because the sign-in columns are denied outright but the ROW's existence is itself the oracle: "is
     * there an account for this address" is the question the deleted lookups asked.
     */
    static final Set<String> CLOSED_ROOTS = Set.of("Person", "FrontendAccount");

    /**
     * <b>ENFORCING on {@code staging} since 2026-11-27</b>, the same day it was written observing. Separate
     * from {@link #ENFORCING} on purpose and still separate: this arm guards a LIVE PAYMENT PATH and the
     * other does not, so they must stay switchable apart.
     *
     * <p><b>What was checked first</b>, since "it compiled" is not a reason to close a door in front of
     * people who are mid-payment:
     *
     * <ul>
     *   <li><b>The shaper binds a dotted path.</b> {@code DqlClientReadShaper.pathOf} composes a
     *       {@code Dot} into {@code left.right}, so {@code cart.uuid=$1} records a bound field and this arm
     *       never claims that read. Read rather than assumed, because the whole rule turns on it.</li>
     *   <li><b>The three payment-path shapes are asserted</b> in {@code NoPrincipalReadPolicyCheck} —
     *       resume-payment bound on {@code cart.uuid} and reaching {@code person}, the cart existence probe,
     *       and guest pending bookings bound on {@code id}. If the shaper ever stops registering a dotted
     *       bind, that check fails instead of the payment page.</li>
     *   <li><b>Four probes on the deployed staging server</b>, with the arm present and observing, behaved
     *       exactly as predicted — including {@code cart-lookup-without-session} answering, which is the
     *       bounded read this must leave alone.</li>
     * </ul>
     *
     * <p><b>What it is still a bet on</b>, and what to watch: a read shape nobody has thought of. Staging is
     * where that costs nothing. Re-run the four probes after this lands — persons refused, booker-details
     * refused and HOLDING, documents refused, and <b>cart-lookup still answering</b>. The last is the
     * payment path, and it is the one whose failure means revert rather than investigate.
     *
     * <p>{@code prod} does not have this arm at all yet. It arrives there by an ordinary merge, enforcing,
     * so soak it here first.
     */
    static final boolean UNBOUNDED_ENFORCING = true;

    /**
     * Roots a caller who is nobody may read only when the statement BINDS something — never as a table.
     *
     * <h3>What this is for</h3>
     *
     * <p>Measured on staging 2026-11-27, with no session at all: {@code select count(1) from Document}
     * answered <b>294,713</b>, and {@code select person_firstName, person_lastName, person_email from
     * Document} returned rows. {@code document} carries 56 denormalised {@code person_} columns — names,
     * email, phone, <b>passport</b>, street and coordinates, carer names — so the copy of a person on their
     * booking is readable by anyone who can reach the bus, while {@link #CLOSED_ROOTS} shuts the front door
     * on {@code Person} itself. See {@code docs/security/anonymous-document-exposure.md}.
     *
     * <h3>Why bounded, rather than closed or column-denied</h3>
     *
     * <p><b>Not {@link #CLOSED_ROOTS}</b>: the class javadoc above records a PRODUCTION measurement of
     * anonymous callers reading {@code Document … tables=[document, money_transfer, person]} — that is
     * resume-payment, and refusing the root outright would break a page people are mid-payment on.
     *
     * <p><b>Not a column deny</b>: {@code ClientReadDenyList} is a static global list consulted without a
     * caller, so denying {@code document.person_first_name} would deny it to the signed-in member and the
     * guest too — and {@code map-order.ts} reads exactly those columns to put a name on an order.
     *
     * <p><b>Bounded is the discriminator the shape already carries</b>, and
     * {@code ProtectedEntityReadRegistry} says what it means: "a statement that is not bounded asks for the
     * table". Every legitimate anonymous read found binds — resume-payment on {@code cart.uuid}, the cart
     * existence probe on {@code cart.uuid}, guest pending bookings on {@code id in $2}. The dump binds
     * nothing, because asking for everybody is the point of it.
     *
     * <h3>What this does NOT close, said plainly</h3>
     *
     * <p>A bounded statement can still be asked 294,713 times with a different id each time. This closes the
     * bulk read, not the per-row oracle, and the honest next step is to require a bound FIELD rather than
     * any binding at all — {@code cart.uuid} or {@code id}. That needs the shaper's field naming confirmed
     * against a real log line first, which is why it is not written here on a guess.
     * <h3>{@code MailAccount} joined it when the tier arm arrived, and it is the reason that arm is not a
     * one-liner</h3>
     *
     * <p>{@link #NON_PUBLIC_TIER_ENFORCING} refuses every root the declaration does not call {@code public}.
     * {@code MailAccount} was declared {@code bo}, so the flat rule would have refused it — and TWO PUBLIC
     * PAGES read it with no session: {@code /volunteer/arrival/$token} and {@code /volunteer/dates/$token}
     * run {@code select id, email from MailAccount where organization=$1} to show the organisation's From:
     * address to a volunteer who arrived from an email link and has never signed in.
     *
     * <p>So the row is now {@code reviewed} and the narrowing is here, where the same sentence already
     * covers {@code Document}: bind something, or ask somebody else. Both pages bind. A dump of every
     * organisation's mail configuration does not. Nothing secret is reachable either way — the SMTP
     * credentials are behind {@code smtp_account_id} ({@code SmtpAccount}, declared {@code bo} and refused
     * by the tier arm), and client WRITES to {@code mail_account} are denied outright by
     * {@code ClientWriteSecrets}, which is the control that matters for a table whose {@code email} decides
     * where an organisation's mail is delivered.
     */
    static final Set<String> BOUNDED_ONLY_ROOTS = Set.of("Document", "MailAccount");

    /**
     * <b>ENFORCING on {@code staging}</b>, from the day it was written. A third switch for the same reason
     * the second one exists: this arm is the widest of the three by two orders of magnitude, so it has to be
     * revocable without touching the two that guard {@code Person} and the payment path.
     *
     * <h3>The rule</h3>
     *
     * <p>A client caller with no usable principal may read only what
     * {@code domain-class-visibility.tsv} declares {@code public} — today 43 of 109 classes. Everything
     * else is refused: 53 roots across the {@code bo}, {@code fo}, {@code server}, {@code super},
     * {@code g} and {@code none} tiers. The declaration stopped being a report at that moment and became
     * the rule, which is why it moved into {@code modality-base-shared-domainmodel} where a server can read
     * it: a copy of it in this file would be the exact mistake its own header records.
     *
     * <h3>{@code reviewed} is skipped, and that is the whole safety of it</h3>
     *
     * <p>Thirteen classes are declared {@code reviewed} — "governed by a rule this file does not restate" —
     * and this arm does not touch them. {@code Cart} is read anonymously on {@code cart.uuid} by
     * resume-payment, {@code Document} by the same page, {@code MagicLink} by the sign-in flow,
     * {@code MailAccount} by two public volunteer pages. A flat "refuse everything not public" would have
     * closed a live payment path and a sign-in. They are narrowed by {@link #CLOSED_ROOTS} and
     * {@link #BOUNDED_ONLY_ROOTS} above instead, which is a per-root judgement rather than a tier.
     *
     * <h3>Fail closed, with one deliberate exception</h3>
     *
     * <p>A root whose NAME IS NOT IN THE DECLARATION is refused: that is the fail-closed direction, and it
     * means a class added to the model is unreadable anonymously until somebody declares it rather than
     * readable until somebody notices. {@code check-visibility-declaration.py} fails CI long before that
     * can reach an environment, so this is a backstop and not a workflow.
     *
     * <p><b>A request with NO root at all is NOT claimed</b>, which is the exception and is not an
     * oversight. {@code entityName()} being {@code null} means the registry could not tell what was being
     * asked for — it is "unknown question", not "unknown class" — and refusing on it would refuse on a
     * parsing gap rather than on a judgement. Both arms above already skip it; the gap is shared, named
     * here, and closing it belongs with whatever makes the root always resolvable.
     *
     * <h3>What it was checked against before it shipped</h3>
     *
     * <p>Every PUBLIC route in the front office was traced to the roots it reads — the eleven that hang off
     * {@code rootRoute} rather than the protected layout. Exactly one read a root this arm would refuse,
     * and it is the {@code MailAccount} case above; {@code /support-view/$token} looked like a second until
     * it turned out to redeem its token for a session before reading anything. Guests are unaffected: a
     * guest carries a {@code ModalityGuestPrincipal}, so {@code isLogoutUserIdOrNull} is false for them and
     * {@code DocumentLine} — declared {@code g} and refused here — is still readable on the cart path.
     */
    static final boolean NON_PUBLIC_TIER_ENFORCING = true;

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        boolean closedRoot = claims(request);
        // Checked second and only when the first did not claim it, so a root in both lists would be governed
        // by the stricter arm rather than by whichever test ran first.
        boolean unboundedRoot = !closedRoot && claimsUnbounded(request);
        // Checked last, and it claims only what the other two did not: every root they name is declared
        // `reviewed`, which this arm skips by construction. The order is belt and braces rather than load
        // bearing — but if a `reviewed` row were ever changed, the per-root judgement should still win over
        // the tier, and this ordering is what makes that true.
        boolean nonPublicTier = !closedRoot && !unboundedRoot && claimsNonPublicTier(request);
        if (!closedRoot && !unboundedRoot && !nonPublicTier)
            return null;
        boolean enforcing = closedRoot ? ENFORCING
                          : unboundedRoot ? UNBOUNDED_ENFORCING
                          : NON_PUBLIC_TIER_ENFORCING;
        // Ends every line of this arm, so one log filter catches all of them and nothing else. The caller is
        // named by KIND, never by value — there is no principal to name, and the statement is not logged:
        // its literals are the email somebody was asked about.
        Console.log("🛡 " + (enforcing ? "REFUSED" : "WOULD REFUSE") + " READ of " + request.entityName()
                    + " by " + (ThreadLocalStateHolder.getUserId() == null ? "anonymous" : "a signed-out caller")
                    + " reaching " + Arrays.toString(request.touchedTables())
                    + (request.bounded() ? "" : " UNBOUNDED")
                    // Which arm, so a line is actionable without re-deriving it: the tier is the fix when
                    // the declaration is wrong, and a root with no row at all is a different bug entirely.
                    + (nonPublicTier ? " declared " + declaredTierFor(request.entityName()) : ""));
        return enforcing ? REFUSED : null;
    }

    /**
     * Whether the bounded-only arm claims the read: a client caller who is nobody, asking a
     * {@link #BOUNDED_ONLY_ROOTS} root for the whole table.
     *
     * <p>Deliberately NOT folded into {@link #claims}: the two arms have separate switches, so a caller of
     * either must be able to ask which one it is. The caller tests above are the same and are repeated
     * rather than shared, because a helper that answered "is this caller nobody" would be the sort of thing
     * a later edit keys a third rule on without noticing the client-origin test inside it.
     */
    boolean claimsUnbounded(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        if (!LogoutUserId.isLogoutUserIdOrNull(ThreadLocalStateHolder.getUserId()))
            return false;
        if (request.bounded())
            return false;
        String root = request.entityName();
        return root != null && BOUNDED_ONLY_ROOTS.contains(root);
    }

    /**
     * Whether the tier arm claims the read: a client caller who is nobody, asking for a root the
     * declaration does not call {@code public}.
     *
     * <p>See {@link #NON_PUBLIC_TIER_ENFORCING} for the rule and what it was measured against. Separate
     * from {@link #claims} and {@link #claimsUnbounded} for the reason they are separate from each other —
     * three switches, three questions, and a caller of any of them must be able to ask which one it is.
     */
    boolean claimsNonPublicTier(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        if (!LogoutUserId.isLogoutUserIdOrNull(ThreadLocalStateHolder.getUserId()))
            return false;
        String root = request.entityName();
        if (root == null) // "unknown question", not "unknown class" — see the switch's javadoc
            return false;
        // Not public and not governed elsewhere. Unknown-to-the-declaration falls through both and is
        // claimed, which is the fail-closed direction.
        return !DomainClassVisibility.isPublic(root) && !DomainClassVisibility.isGovernedElsewhere(root);
    }

    /** The declared tier, or a marker for a root the declaration has no row for. Log text only. */
    private static String declaredTierFor(String root) {
        String tier = DomainClassVisibility.tierOf(root);
        return tier != null ? tier : "NOTHING (no row in the declaration)";
    }

    /**
     * Whether this arm claims the read — the whole rule, and nothing about the switch or the log.
     *
     * <p>Separate so that it can be asserted directly. Deciding it from the log line meant a check that
     * passed or failed on how logging happened to be wired, and deciding it from the refusal meant a check
     * that could say nothing at all while {@link #ENFORCING} is false — which is now, and for a while.
     */
    boolean claims(ProtectedEntityReadRegistry.ReadRequest request) {
        // A server read is not a client read. The document service, the mailer and the migration jobs all
        // run with no principal by design, and refusing them would break everything this rule is not about.
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        // "No USABLE principal": null OR the signed-out sentinel, which is the larger of the two populations.
        if (!LogoutUserId.isLogoutUserIdOrNull(ThreadLocalStateHolder.getUserId()))
            return false;
        String root = request.entityName();
        return root != null && CLOSED_ROOTS.contains(root);
    }
}
