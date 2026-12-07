package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for three small tables a member reads about themselves: {@code Invitation},
 * {@code SupportReport} and {@code PushSubscriptionRecipient}.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} gives: {@code ClientReadScope} holds
 * exactly ONE provider and {@code registerProvider} REPLACES it. {@link ChatReadScope} stays the registered
 * provider and delegates here.
 *
 * <h3>Why this exists</h3>
 *
 * <p>All three are {@code fo}: the tier lets any member read them, and none had a row rule. On staging a
 * member counted 268 invitations (who invited whom, under what alias, and the answer), 95 support reports
 * (which person reported which issue, at which event) and 24 push recipients (a person, their address and
 * their booking).
 *
 * <h3>The rules, from the statements that read them</h3>
 *
 * <p>Every front-office reader binds the caller's own person, so each rule is "a party to the row is on the
 * caller's account" — {@link PersonReadScope#myAccountPersonIds}, reused rather than restated:
 * <ul>
 *   <li><b>Invitation</b> — {@code inviter=$1} or {@code invitee=$1} on /members, and {@code token=$1} on the
 *       e-mail link page, opened by the invitee. The rule admits a row when EITHER party is on the account.
 *       An {@code or} across two columns, accepted here because the table is a few hundred rows.</li>
 *   <li><b>SupportReport</b> — {@code person=$1 and event=$2} in the support chat.</li>
 *   <li><b>PushSubscriptionRecipient</b> — {@code email=$1 and document=$2} / {@code context=$2}, the
 *       caller's own address. The row's {@code person} is the caller's own whenever it is set
 *       ({@link PushSubscriptionWritePolicy}); all 24 rows on staging carry one. A row with NO person is
 *       admitted by its address, and only by an address the account has PROVED — the owner's email or the
 *       login — the same line the write policy draws, so a typed address never reads somebody's rows.</li>
 * </ul>
 *
 * <p>{@code PushSubscription} is NOT here: a device row has no owner column. It is token-bound on its
 * {@code endpoint} instead ({@link TokenBoundReadPolicy}), which refuses the plain whole-table read and is NOT
 * a closure — see that class. A row rule through the recipient rows was considered and rejected: the
 * endpoint is UNIQUE, so a device row the member cannot see (another account signed in on the same browser,
 * a subscription with no recipient left) makes the browser's re-insert fail and the member can never
 * subscribe again. The closure is a server endpoint for the lookup, with the class re-declared {@code bo}.
 *
 * <h3>What is held back</h3>
 *
 * <p><b>SupportReport is written but OBSERVED</b>, logged as WOULD SCOPE. Found by the security review
 * (2026-12-07) after the trace missed it: the livestream support wizard
 * ({@code use-livestream-support.ts}) reads EVERY active report on the scheduled item, through
 * {@code useReactiveQuery({entity: 'SupportReport'})} rather than a {@code from SupportReport} string, to show
 * "N people reporting" and "you, with N others". The member rule would reduce that to the viewer's own
 * reports. It needs a server endpoint returning per-issue counts (no persons) before this root can be
 * enforced. It does read {@code person.id} of every reporter today, which is the disclosure the endpoint
 * removes.
 *
 * <p><b>A guest and a caller with no session read NOTHING</b>: the tiers refuse all three classes to both
 * already, and NOTHING keeps that true if a tier is ever loosened. <b>The back office is not narrowed</b>
 * (the back-office row-scope phase); a platform super administrator is UNRESTRICTED.
 *
 * <h3>What changes for a page</h3>
 *
 * <p>The e-mail link page, opened while signed in to an account that is not the invitee's, used to read the
 * invitation (both parties' names and addresses) and then be told "not yours" by the approve endpoint. It
 * now reads nothing and shows the link as invalid: the disclosure goes, and with it the friendlier
 * "wrong account" message.
 *
 * @author Claude Code
 */
final class MemberRecordsReadScope {

    /**
     * Enforced on staging, except {@code SupportReport}, which is OBSERVED: see "What is held back" above.
     * <b>The trailing marker is a TRIPWIRE</b>, the design {@link HistoryReadScope}
     * documents: this file reaches {@code prod} first with an empty set and a {@code prod:} marker, so the
     * line exists on both branches and differs, and a merge that carries a change to it conflicts instead of
     * enforcing these roots silently inside an unrelated release. Resolve it by keeping the receiving
     * branch's line, unless enforcing on production is the decision being taken.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("Invitation", "PushSubscriptionRecipient"); // staging: enforcing — see the TRIPWIRE note above

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /** The addresses the caller's account has proved: its login... */
    static final String MY_PROVED_ADDRESSES =
        "(select lower(username) from FrontendAccount where id=CALLER_ACCOUNT)";
    /** ...and its owner person's email ({@link PushSubscriptionWritePolicy} counts the same two). */
    static final String MY_OWNER_ADDRESS =
        "(select lower(email) from Person where frontendAccount=CALLER_ACCOUNT and owner)";

    static String conditionDql(String entityName, Object scopeToken) {
        if (!ChatReadScope.MEMBER.equals(scopeToken))
            // GUEST: the guest tier refuses these classes; NOTHING keeps it so if the tier moves.
            // ANONYMOUS never reaches here with its own token (ChatReadScope answers NOTHING for every root
            // whose MEMBER rule is non-null). BACKOFFICE: a later phase. UNRESTRICTED: no predicate.
            return ChatReadScope.GUEST.equals(scopeToken) ? ChatReadScope.NOTHING : null;
        String mine = PersonReadScope.myAccountPersonIds();
        switch (entityName) {
            case "Invitation":
                return "inviter in " + mine + " or invitee in " + mine;
            case "SupportReport":
                return "person in " + mine;
            case "PushSubscriptionRecipient":
                                // lower() on both sides: the write policy compares addresses lower-cased, so must this.
                return "person in " + mine + " or (person=null and (lower(email) in " + MY_PROVED_ADDRESSES
                       + " or lower(email) in " + MY_OWNER_ADDRESS + "))";
            default:
                return null;
        }
    }

    private MemberRecordsReadScope() {}
}
