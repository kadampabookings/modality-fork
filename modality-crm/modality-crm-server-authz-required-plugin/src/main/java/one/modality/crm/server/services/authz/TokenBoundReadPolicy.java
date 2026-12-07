package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ProtectedEntityReadRegistry;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.util.Arrays;
import java.util.Map;

/**
 * Outside the back office, the volunteer tables are read only through their single-use link token.
 *
 * <h3>What this closes</h3>
 *
 * <p>{@code VolunteeringApplication} and {@code VolunteeringDateProposal} are declared {@code public} with
 * {@code bounded = token}: the two public link pages ({@code /volunteer/arrival/:token},
 * {@code /volunteer/dates/:token}) read them with no session, by the token in the link. But {@code token}
 * in the declaration was a note, not a rule — only {@code Document} and {@code MailAccount} had their
 * binding enforced ({@code NoPrincipalReadPolicy.BOUNDED_ONLY_ROOTS}). Measured on staging 2026-12-06 with
 * no session: {@code select count(1) from VolunteeringApplication} answered, and so did a {@code where email
 * like …} filter — an extraction oracle over names, emails, phones and dates of birth. A signed-in member
 * could read the table outright, {@code public} being inside their tier.
 *
 * <h3>Keyed on the TABLES the compiled SQL touches, not only on the root</h3>
 *
 * <p>A root-only rule would let {@code select … from Event where exists (select 1 from
 * VolunteeringApplication where email like 'a%')} through: the root is {@code Event}. {@code touchedTables}
 * lists every table the compiled SQL names, subqueries and CTE bodies included. So: any non-back-office
 * client read that touches a volunteer table must be ROOTED at one of them and bind that root's token
 * field. Rooted at {@code VolunteeringDateProposal} by {@code actionToken}, it may navigate to its
 * application — that is how the dates page reads the volunteer's name and dates.
 *
 * <h3>What it does not close</h3>
 *
 * <p>A caller holding a VALID token could still embed a subquery over the table inside their own
 * token-bound read: the facts this rule sees ({@code touchedTables}, the root's bound fields) do not say
 * whether a second select over the same table is present. Closing that needs the two pages off the generic
 * read endpoint (server endpoints by token, the classes re-declared {@code bo}) — the follow-up.
 *
 * <p><b>{@code PushSubscription}</b> joined on 2026-12-07: a member counted every device row (endpoint
 * hidden, but language, time zone, user agent and last-seen of every subscribed browser). It is read only by
 * its endpoint, so it is bound on that the way the volunteer pages are bound on their tokens. <b>It is weaker
 * here than for the volunteer tables, and it is NOT a closure</b> (security review, 2026-12-07): the gap
 * above needs a VALID token, and a volunteer token is issued by staff, but every member's browser holds a
 * push endpoint and may insert one of its own choosing. So {@code select (select count(1) from
 * PushSubscription) from PushSubscription where endpoint=$1} still reads the table. What this buys is that
 * the plain whole-table read is refused. The closure is the same as above: the browser's lookup moved to a
 * server endpoint and the class re-declared {@code bo}.
 *
 * <p>Who it claims: every client-origin caller that is not effectively back office — no session, guest,
 * member alike. The back office reads these tables in full, under its tier and grants.
 *
 * @author Claude Code
 */
final class TokenBoundReadPolicy implements ProtectedEntityReadRegistry.ReadPolicy {

    /** Its own switch, for the reason the tier arms have theirs. */
    static final boolean ENFORCING = true;

    static final String REFUSED = "This data is only available through its link";

    /**
     * Root class → the token field its read must bind. Every class the declaration marks {@code bounded =
     * token} and does not mark {@code reviewed} must be here — {@code Cart} is {@code reviewed}, governed by
     * its own cart-uuid rule. Pinned by the read-policy check against the declaration.
     */
    static final Map<String, String> TOKEN_FIELD_BY_ROOT = Map.of(
        "VolunteeringApplication", "arrivalConfirmationToken",
        "VolunteeringDateProposal", "actionToken",
        // A device row with no owner column, so no row scope can say whose it is. The browser looks its own
        // subscription up by the push endpoint it holds (use-push-subscription: `where endpoint=$1`), which is
        // equality-only (ClientReadSecrets) -- so the endpoint is its token. NOT a closure: see the class note.
        "PushSubscription", "endpoint");

    /** The SQL tables of those classes, as the compiler names them in {@code touchedTables}. */
    static final Map<String, String> ROOT_BY_TABLE = Map.of(
        "volunteering_application", "VolunteeringApplication",
        "volunteering_date_proposal", "VolunteeringDateProposal",
        "push_subscription", "PushSubscription");

    @Override
    public String refusalReason(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!claims(request))
            return null;
        Console.log("🛡 " + (ENFORCING ? "REFUSED" : "WOULD REFUSE") + " READ of " + request.entityName()
                    + " by a non-back-office client reaching " + Arrays.toString(request.touchedTables())
                    + " without its link token");
        return ENFORCING ? REFUSED : null;
    }

    /** Whether this read touches a token-bound table without being a token-bound read of it. */
    boolean claims(ProtectedEntityReadRegistry.ReadRequest request) {
        if (!ThreadLocalStateHolder.isClientOrigin())
            return false;
        // The VERIFIED audience only — never isEffectivelyBackoffice(), which falls back to the client's own
        // `backoffice` claim whenever no token verified. That is exactly the caller this rule exists for: one
        // with NO session, sending `backoffice: true` and no token, was exempted here and read the volunteer
        // tables in full, since the no-session arm admits them as `public` (security review, 2026-12-07).
        // A signed-in caller always has a verified audience, so the back office loses nothing.
        if (isVerifiedBackoffice())
            return false;
        if (!touchesTokenBoundTable(request.touchedTables()))
            return false;
        String tokenField = TOKEN_FIELD_BY_ROOT.get(request.entityName());
        return tokenField == null || !contains(request.boundFields(), tokenField);
    }

    /** True only for an audience signed into a token this server verified; null (no token) is not. */
    static boolean isVerifiedBackoffice() {
        return Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()));
    }

    private static boolean touchesTokenBoundTable(String[] tables) {
        if (tables != null)
            for (String table : tables)
                if (table != null && ROOT_BY_TABLE.containsKey(table.toLowerCase()))
                    return true;
        return false;
    }

    private static boolean contains(String[] values, String wanted) {
        if (values != null)
            for (String v : values)
                if (wanted.equals(v))
                    return true;
        return false;
    }
}
