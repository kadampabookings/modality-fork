package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for {@code Document} — a booking — for the two callers that should not read all of them.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} gives: {@code ClientReadScope} holds
 * exactly ONE provider and {@code registerProvider} REPLACES it, so a second registration would silently
 * unregister {@link ChatReadScope} and turn the live chat control off. {@link ChatReadScope} stays the
 * registered provider and delegates here.
 *
 * <h3>Why this exists at all</h3>
 *
 * <p>Until 2026-11-29 {@code Document} appeared in no read scope. The only rule touching it was
 * {@link NoPrincipalReadPolicy}'s bounded-only arm, which stops a caller with NO session asking for the
 * whole table — the anonymous exposure closed on 2026-11-27. Every SIGNED-IN caller read all 294,713 of
 * them: a member, a centre operator and a platform super administrator got the same number, and
 * {@code document} carries 56 denormalised {@code person_} columns holding names, e-mail, phone and
 * passport. Closing {@code Person} to a member never closed the copy of it living here.
 *
 * <h3>The two rules, and why the back-office one is nearly free</h3>
 *
 * <p><b>A member</b> reads the bookings OF the people on their own account — reusing
 * {@link PersonReadScope#myAccountPersonIds} verbatim rather than restating it, so "who is on my account"
 * cannot drift into two different answers. The path {@code person.frontendAccount} is refused in a scope
 * condition at both injection points, hence the subquery.
 *
 * <p><b>A back office</b> reads the bookings of events it is granted, which is
 * {@link ChatReadScope#GRANTED_EVENTS} applied directly: {@code Document.event} is a foreign key on the
 * row itself, so no subquery over people is needed and no {@code exists} either. Measured on staging
 * 2026-11-29: <b>49 ms</b> for organisation 1 — 162,360 of 294,713 documents — against 997 ms for the
 * Person rule over the same grant. The expensive direction is people, not bookings.
 *
 * <p>A platform super administrator is UNRESTRICTED and gets no predicate, as everywhere else.
 *
 * <h3>What this does not narrow</h3>
 *
 * <p>Reads that reach a booking by NAVIGATION rather than by rooting at it. The scope binds at both
 * injection points, so a statement that navigates to {@code document} is in scope too — but a select-list
 * navigation compiles to a LEFT OUTER join and returns NULL columns rather than dropping the row, and
 * {@code fk.id} is pruned to the foreign-key column with no join at all and is never scoped. That is the
 * 2026-11-25 finding recorded on {@link PersonReadScope}, and it applies here unchanged.
 *
 * <p>And it does not touch what a caller with no session may do: that is {@link NoPrincipalReadPolicy},
 * which refuses an unbounded ask outright rather than narrowing it. The two are complementary and neither
 * replaces the other — a signed-in caller is never "nobody", so the bounded-only arm never sees them.
 *
 * @author Claude Code
 */
final class DocumentReadScope {

    /**
     * <b>Empty on {@code prod} since 2026-11-30 — ENFORCED, THEN REVERTED THE SAME EVENING, because it
     * broke a live payment page.</b> Do not read this empty set as "the flip never happened". It did, at
     * 17:15; this is the second decision, not the absence of a first.
     *
     * <h3>What it broke</h3>
     *
     * <p>{@code /pay-cart/:cartUuid} reads {@code from Document where cart.uuid=$1 and !cancelled and
     * event.state in (payable)} — rooted here, and authorised by the CART UUID, which is a bearer token.
     * Enforcing this root ANDs the caller's own rule into that read, so the uuid stopped authorising it.
     * A visitor with no session read zero rows; so did a signed-in member following a pay-balance link
     * for a cart on somebody else's account. The page renders zero rows as "This link is not valid" — it
     * cannot tell a refused cart from an unknown one, deliberately, so that it cannot be used to ask
     * whether a cart uuid exists. The payer is told their link is broken and sent to reception.
     *
     * <p>Confirmed on production the same evening, not inferred: cart of document 332509, event
     * {@code OPEN}, not cancelled, its person on front-office account 33863, read by a signed-in member
     * on a different account. Every conjunct of that query is satisfied except the injected scope.
     *
     * <h3>Why the obvious repairs do not fit</h3>
     *
     * <p><b>Not a rule for this root.</b> The page's authorisation is the cart uuid IN ITS STATEMENT, and
     * a scope condition is keyed on the CALLER. No value of this set can express "whoever holds the link".
     *
     * <p><b>Not the guest fallback {@code /cart/:uuid} uses.</b> Signing in with the link
     * ({@code authenticateWithCart}) is cart-keyed and would be exactly right — for the carts that have
     * a link. {@code GuestLinkRefusal} measured all 240,780 carts with bookings on 2026-11-04:
     * <b>72.37% refuse with ACCOUNT_REQUIRED</b> (the booker has an account, so no guest link exists) and
     * only 25.07% are eligible. The production case above is in the 72%. A fallback that repairs a
     * quarter of a payment outage is not a repair.
     *
     * <p><b>The fix built instead</b> is a server endpoint for the cart read, the shape
     * resume-payment's primary path already uses ({@code ServerPaymentServiceProvider.resumePayment}): a
     * server-origin read takes no scope, and the endpoint authorises on the uuid, which is the thing the
     * caller actually holds. {@code GuestLinkRefusal}'s own javadoc states the assumption this root's
     * enforcement broke — "whoever has it can already list the cart's bookings ... and pay them at
     * /pay-cart".
     *
     * <h3>Re-enabling: the precondition is now MET, and the flip is still a separate decision</h3>
     *
     * <p><b>That endpoint has shipped.</b> {@code LoadCartBookingsMethodEndpoint} carries the cart read
     * on the server, {@code PaymentService.loadCartBookings} is what the page's {@code useCartDocuments}
     * now calls, and the browser composes no statement rooted here at all — the columns are chosen
     * server-side, where the client cannot widen them. The condition this empty set was waiting on is
     * satisfied by the very release this merge carries.
     *
     * <p><b>It stays empty all the same, and that is the resolution being taken deliberately.</b> The
     * revert asked for the flip to happen "not as part of another change", and a staging &rarr; prod
     * merge is precisely another change — the one place where re-enabling would arrive by default
     * instead of by decision. So the merge keeps {@code Set.of()}; re-enabling is its own commit, on its
     * own evidence, with {@code /pay-cart} opened against a real cart on prod first. The page that broke
     * is the page that has to be seen working, and nothing short of prod can show it: staging's carts
     * are anonymised copies and its payment gateway is a sandbox.
     *
     * <p>The line therefore still diverges from {@code staging}'s {@code Set.of("Document")}. <b>What
     * this paragraph used to conclude from that was wrong</b>, and wrong in the direction that matters:
     * it said the tripwire "stays ARMED rather than being spent: every staging &rarr; prod merge keeps
     * conflicting here and somebody keeps resolving it on purpose". Nobody is resolving anything.
     *
     * <p>Measured on 2026-12-02 by dry-running the merge rather than reasoning about it: this file merged
     * CLEAN and unasked, keeping {@code Set.of()}, while {@link HistoryReadScope}'s freshly diverged pair
     * conflicted at both of its points. Git compares each side against the MERGE BASE, and since the
     * 2026-11-30 resolution the base is a staging commit holding {@code Set.of("Document")}: this branch
     * changed the line, {@code staging} did not, so this branch's version is taken silently. Divergence
     * is not what stops a merge; a CHANGE to the line on both sides is.
     *
     * <p>Two consequences, and the second is the one that will catch somebody. No merge asks about this
     * root any more unless {@code staging} edits the line again — benign in direction, because the
     * silent answer is {@code Set.of()} and this branch cannot begin enforcing by accident, but the
     * decision this comment promised would keep being taken is not being taken. And <b>merging
     * {@code staging} here does NOT re-enable the root</b>, however natural it is to assume that merging
     * a branch holding {@code Set.of("Document")} would: re-enabling means editing THIS line, here,
     * deliberately.
     *
     * <p>Keep {@code Set.of()} when a conflict does arise, unless re-enabling is the decision being
     * taken. {@code ChatReadScopeCheck} asserts {@code !isEnforced("Document")} and has to be flipped in
     * the same commit, or the checks fail — which is what makes the pair a gate rather than a comment,
     * and it is the half that still works as advertised.
     *
     * <p>{@link PersonReadScope#ENFORCED_ROOTS} stays enforced: {@code /pay-cart} selects the as-booked
     * {@code person_firstName}/{@code person_lastName} columns on {@code document} and joins no person at
     * all, so that root is not implicated. Revert the thing that broke, not the release.
     */
    // RE-ENFORCED on prod 2026-12-09, as its own commit and on its own evidence, as the javadoc above asks: /pay-cart
    // reads through LoadCartBookingsMethodEndpoint (no Document statement from the browser), the 7-day prod census
    // showed every member/guest/anonymous Document shape as one the rule narrows and none failing to compile, and
    // the back-office misses it would refuse were one cache clear after a grant edit (2026-12-03 19:04, retriable).
    // Still to SEE after the deploy: /pay-cart on a real prod cart, signed in on another account and signed out.
    private static final Set<String> ENFORCED_ROOTS = Set.of("Document"); // prod: re-enforced 2026-12-09

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /** The bookings of the people on the caller's own account. */
    private static final String MY_ACCOUNT_BOOKINGS =
        "person in " + PersonReadScope.myAccountPersonIds();

    /**
     * A guest reads the bookings of the ONE cart their link stands for — not every booking made under
     * their email address.
     *
     * <p><b>Why not the address, which is the rule everyone proposes first.</b> A guest principal's email
     * is whatever the booker typed; nothing verifies it. And
     * {@code ModalityGuestAuthenticationGateway.authenticateWithCart} mints a guest from a cart uuid alone,
     * which the booker's own browser holds from the moment they book. So an address-keyed rule is: book
     * anything, type somebody else's address, sign in with your own cart uuid, and read every booking ever
     * made under theirs — names, phones, passports, payment history — having received no mail at all. That
     * is the escalation closed on 2026-09-25 (a BOOKING_ACCESS link deliberately resolves to no account,
     * "even when one exists for its address") rebuilt one layer down, and worse, since it needs no link.
     *
     * <p>A cart covers several documents — a family booking is one cart — so this grants exactly what the
     * cart page already shows and nothing beyond it. A guest with no cart binds null here and reads
     * nothing, which is the intended answer for a LOGIN link to an address that has no account.
     *
     * <p>{@code cart.uuid} rather than the cart's id: it is what both sign-in paths hold without a further
     * query, and adding an async lookup to a login path is where this system's subtler failures live. The
     * join costs nothing at the volume measured — 20 guest cart reads in fourteen days of production.
     *
     * <p>Repeat guests lose nothing by this: {@code sendBookingAccessEmail} mails a {@code /cart/:cartUuid}
     * link for EACH of their carts, to the address, so they reach all of their bookings one link at a time.
     * What they do not get is every booking on one page in one session, and the designed answer for someone
     * wanting that is an account — {@code GuestPersonLinker} attaches their person-less guest bookings on
     * first sign-in.
     * <p>A SUBQUERY rather than {@code cart.uuid}, which is a path — and a path in a scope condition is
     * refused at both injection points, the same reason {@link #MY_ACCOUNT_BOOKINGS} and
     * {@code ChatReadScope.GRANTED_EVENTS} are shaped this way.
     *
     * <p><b>The regrouping this used to claim immunity from was real, and it was on the other side.</b>
     * The compiler parenthesises the rule it injects, so a rule with a top-level {@code or} is safe — but
     * until 2026-11-29 it did NOT parenthesise the CALLER's own filter, so {@code A or B} plus
     * {@code and (rule)} compiled to {@code A or (B and rule)} and any statement of the form
     * {@code where <anything> or <anything>} read the whole table through any scope. Fixed in
     * {@code ExpressionSqlCompiler.buildCommonSqlOrder}, pinned by {@code ClientReadScopeCheck}'s
     * caller-filter cases. This rule was never the problem; the sentence that used to sit here would have
     * stopped the next reader looking.
     */
    private static final String MY_CART_BOOKINGS =
        "cart in (select id from Cart where uuid = CALLER_CART_UUID)";

    /**
     * The rule for one entity under one scope, or null when this scope does not narrow it.
     *
     * <p>Package-private and taking strings for the same reason the others are: the check asserts the rules
     * themselves, with no domain model to parse them against.
     */
    static String conditionDql(String entityName, Object scopeToken) {
        if (!"Document".equals(entityName))
            return null;
        if (ChatReadScope.MEMBER.equals(scopeToken))
            return MY_ACCOUNT_BOOKINGS;
        if (ChatReadScope.BACKOFFICE.equals(scopeToken))
            return ChatReadScope.GRANTED_EVENTS;
        if (ChatReadScope.GUEST.equals(scopeToken))
            return MY_CART_BOOKINGS;
        if (ChatReadScope.ANONYMOUS.equals(scopeToken))
            // NOTHING, and this line was null for the length of one security review. The reasoning for
            // null is written out below because it is plausible, it was acted on, and it would have
            // re-opened the anonymous exposure of 2026-11-27 wider than it ever was.
            //
            // THE ARGUMENT THAT WAS WRONG: a caller with no principal is already governed by
            // NoPrincipalReadPolicy's BOUNDED_ONLY_ROOTS, so a second rule narrowing them to nothing
            // adds no control and only breaks /pay-cart, which reads this root with nobody signed in.
            //
            // WHY IT IS WRONG, and the rule to carry away: YOU MAY ONLY DELEGATE A CONTROL TO AN ARM
            // THAT CAN SEE WHAT YOU ARE DELEGATING. That arm is keyed on the statement's ROOT --
            // ProtectedEntityReadRegistry.ReadRequest.entityName() is "the entity the statement is
            // ROOTED at", and claimsUnbounded tests BOUNDED_ONLY_ROOTS.contains(root). A scope condition
            // is injected at TWO points, the select root and every JOIN. So the arm cannot see the join
            // at all, and a statement rooted at any unscoped entity -- MoneyTransfer, DocumentLine,
            // Attendance, History -- is a free hop into this one and its 56 denormalised person_
            // columns: names, email, phone, PASSPORT, street, carer names, none of them on any deny
            // list. Measured anonymously on staging 2026-11-30, the two halves of that sentence:
            // `count(1) from MoneyTransfer where document.id != null` answers 487,561 (the pruned fk,
            // which registers no join and so is never scoped) and `where document.ref != null` answers
            // 0 -- 0 only because this predicate is injected into the join. Return null and the second
            // becomes the first, to a caller holding no session.
            //
            // And the arm does not even hold the root. `bounded` is satisfied by ANY equality against a
            // constant, so `from Document where cancelled=false` and `from Document where event=1933`
            // are both allowed past it -- confirmed on staging the same day, answering (not refusing)
            // with 0. They answer 0 for one reason only: this predicate.
            //
            // So this root keeps a predicate for an anonymous caller, and /pay-cart is repaired where
            // its authorisation actually lives -- in the statement's cart uuid, which only an identity
            // (the GUEST arm, keyed on the cart the caller's link names) or a server endpoint can test.
            // See docs/security/anonymous-document-exposure.md.
            return ChatReadScope.NOTHING;
        // UNRESTRICTED reads everything by design, and gets no predicate at all.
        return null;
    }

    private DocumentReadScope() {}
}
