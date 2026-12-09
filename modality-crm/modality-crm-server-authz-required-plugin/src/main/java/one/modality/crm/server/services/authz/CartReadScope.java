package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for {@code Cart}: whose cart uuids a caller may read.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} gives: {@code ClientReadScope} holds
 * exactly ONE provider and {@code registerProvider} REPLACES it. {@link ChatReadScope} stays the registered
 * provider and delegates here.
 *
 * <h3>Why this exists</h3>
 *
 * <p>A cart's {@code uuid} is a bearer credential. {@code /pay-cart/:uuid} shows and pays every booking in the
 * cart with nobody signed in, and {@code ModalityGuestAuthenticationGateway.authenticateWithCart} mints a guest
 * session from the uuid alone. {@code Cart} is declared {@code reviewed} — governed by its own rule rather than
 * a tier — and until this file it had none, so the tiers skipped it and no scope narrowed it. Measured on
 * staging 2026-12-08 with the CLI: a member, a guest AND a caller with no session each counted all 247,816
 * carts, and {@code select uuid from Cart} with no session returned real uuids. The member's own bookings use
 * 116 of them.
 *
 * <p>{@code cart.uuid} had been WATCHED as a capability column (ClientReadSecrets) on the theory that a
 * deny-except-equality rule would close it. It would have, and broken five live readers: the back office's
 * pay-cart link builders ({@code use-booking-links.ts}, {@code program-queries.ts}) and the front office's
 * orders page, account-member service and booking wizard, each of which selects the uuid of the caller's OWN
 * cart. The column is not the problem; whose rows reach it is. So the rule is on the rows.
 *
 * <h3>The rules</h3>
 * <ul>
 *   <li><b>A member</b> reads the carts of their account's bookings — the bookings {@code DocumentReadScope}
 *       already lets them read, so every reader above keeps its link.</li>
 *   <li><b>A guest</b> reads the one cart their link stands for.</li>
 *   <li><b>A caller with no session</b> reads NOTHING: {@link ChatReadScope} answers NOTHING for every root
 *       whose member rule is non-null, and no anonymous reader of {@code Cart} exists — /pay-cart reads through
 *       the guest arm and the cart endpoints.</li>
 *   <li><b>The back office</b> reads the carts of the bookings of its granted events, a rule
 *       {@link BackofficeReadScope} holds and switches apart from this class; a platform super
 *       administrator is UNRESTRICTED.</li>
 * </ul>
 *
 * <p><b>Joins too.</b> A scope condition is injected at the select root AND at every join, so this also
 * covers {@code select cart.uuid from Document …} and any other path into {@code Cart} — which a rule keyed on
 * the statement's root could not. A bare {@code cart} foreign key is a pruned join and reads only the id,
 * which is not the credential.
 *
 * <p><b>Cost</b>, measured on staging for the heaviest account (24916, 546 bookings): the orders page's shape
 * (that account's bookings for one event, cart joined) 6.5 ms; every cart of the account counted at once
 * 393 ms.
 *
 * @author Claude Code
 */
final class CartReadScope {

    /**
     * Enforced on staging AND on production, by decision (Bruno, 2026-12-08): unlike the other new scopes this
     * one does not land on {@code prod} observing first, because the exposure it closes is open to callers with
     * no session at all. A prod merge carries this line as it is. Any later change to it should conflict and
     * be decided per branch, as {@link HistoryReadScope} documents for the other scopes.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("Cart"); // staging and prod: enforcing (2026-12-08)

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /** The carts of the bookings of the people on the caller's account. */
    static final String MY_ACCOUNT_CARTS =
        "id in (select cart from Document where person in " + PersonReadScope.myAccountPersonIds() + ")";

    /** The one cart the guest's link stands for. */
    static final String MY_CART = "uuid = CALLER_CART_UUID";

    /**
     * The rule for one entity under one scope, or null when this scope does not narrow it.
     *
     * <p>Package-private and taking strings for the same reason the others are: the check asserts the rules
     * themselves, with no domain model to parse them against.
     */
    static String conditionDql(String entityName, Object scopeToken) {
        if (!"Cart".equals(entityName))
            return null;
        if (ChatReadScope.MEMBER.equals(scopeToken))
            return MY_ACCOUNT_CARTS;
        if (ChatReadScope.GUEST.equals(scopeToken))
            return MY_CART;
        // BACKOFFICE: never reaches here -- ChatReadScope hands it to BackofficeReadScope. UNRESTRICTED: no predicate.
        // ANONYMOUS never reaches here with its own token: ChatReadScope answers NOTHING for every root whose
        // MEMBER rule is non-null, which this is.
        return null;
    }

    private CartReadScope() {}
}
