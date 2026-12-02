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
 * {@link PersonReadScope#MY_ACCOUNT_PEOPLE} verbatim rather than restating it, so "who is on my account"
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
     * <b>Enforced on BOTH branches since 2026-11-30</b>, flipped with {@link PersonReadScope} and
     * deliberately, as part of that decision rather than carried along by it.
     *
     * <p><b>The tripwire that protected {@code Person} could not protect this root, and the reason
     * generalises.</b> {@code Person}'s line existed on both branches reading different values, so every
     * merge down conflicted and somebody had to resolve it on purpose; that is what made its flip a
     * decision. This file did not exist on the old {@code prod} branch at all, so the merge had NOTHING to
     * disagree with and would have enforced this root silently inside an unrelated release. A line can
     * only trip a merge if the receiving branch has a line. <b>So a new enforced root needs its assertion
     * written on the receiving branch BEFORE the merge, not after</b> — which is the opposite of the
     * instinct to add the file where the work is happening and merge it down when it is ready.
     *
     * <p><b>This paragraph used to say the tripwire was spent, and the revert overtook it.</b> It read
     * "both branches read {@code Set.of("Document")}, so this line no longer conflicts and protects
     * nothing" — true when written, false since {@code prod} went back to {@code Set.of()} on
     * 2026-11-30. The two lines diverge again.
     *
     * <p><b>But diverging is not the same as stopping a merge, and that is the correction worth
     * carrying.</b> Measured on 2026-12-02 by dry-running the merge onto {@code prod} rather than
     * reasoning about it: this file merged CLEAN and unasked, keeping prod's {@code Set.of()}, while
     * {@link HistoryReadScope}'s freshly diverged pair conflicted at both of its points. Git compares
     * each side against the MERGE BASE, and the base is a staging commit already holding
     * {@code Set.of("Document")}: {@code prod} changed that line, this branch did not, so prod's version
     * is taken silently.
     *
     * <p>Two consequences, and the second is the one that will catch somebody. No merge asks about this
     * root any more unless THIS branch edits the line again — benign in direction, since the silent
     * answer is {@code Set.of()} and prod cannot start enforcing by accident, but nobody is being asked.
     * And <b>merging this branch into {@code prod} does NOT re-enable the root there</b>, however natural
     * it is to assume that merging a branch holding {@code Set.of("Document")} would. Re-enabling means
     * editing prod's own line, deliberately, together with {@code ChatReadScopeCheck}'s assertion.
     *
     * <p>A tripwire protects against a CHANGE to the line, not against every release. That is still the
     * guarantee that was wanted; it is just narrower than this file claimed.
     *
     * <p><b>What the gate asked for, and what was done.</b> The four-identity rehearsal happened on
     * staging on 2026-11-30 and is recorded in {@code docs/security/person-read-rehearsal-runbook.md}: the
     * back-office arm through two real grants, every count equal to the database (467/450 for an event
     * grant, 78,599/13,999 for an organisation-wide one, 0 for an event the caller holds no grant on,
     * {@code unenforced-root} steady at 36). The guest arm — which the member arm would otherwise answer
     * zero for, the gap written up in {@code docs/security/guest-read-scope-gap.md} — was built on
     * 2026-11-29 and run against a real server on 2026-11-30, cart-keyed, through {@code scripts/kbs
     * guest}.
     *
     * <p><b>Not established here:</b> the second half of what this gate originally asked for — an answer
     * for front-office reads that NAVIGATE to a booking rather than rooting at it. {@code Person}'s own
     * select-list finding of 2026-11-25 was measured and closed on 2026-11-30, and the same shape applies
     * to this root unchanged (a select-list navigation outer-joins and NULLs its columns; {@code fk.id} is
     * pruned and never scoped). Whether the equivalent front-office reads were walked for {@code Document}
     * is not recorded anywhere this comment could find. Treat it as open until somebody says otherwise.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("Document");

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /** The bookings of the people on the caller's own account. */
    private static final String MY_ACCOUNT_BOOKINGS =
        "person in (select id from Person where " + PersonReadScope.MY_ACCOUNT_PEOPLE + ")";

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
