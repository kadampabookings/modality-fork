package one.modality.crm.server.person;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;

/**
 * "What gender will a booking for each of my linked members carry?" — the booking form's room check.
 *
 * <p>Takes no argument. Reply: {@code {male: [...], female: [...], unknown: [...]}} — the ids of <b>this
 * caller's own</b> member rows that are linked to another person, sorted by the gender recorded on the
 * person the link points to.
 *
 * <h3>Why the booking form needs it</h3>
 *
 * <p>A booking for a linked member takes its personal details from the person the link points to, not
 * from the booker's copy ({@code trigger_document_auto_person_details}: {@code if p.account_person_id is
 * not null then select into p * from person where id = p.account_person_id}), and the bed allocation
 * then admits or refuses the booking on that gender. The form could only see the booker's copy, which
 * nothing uses: measured on staging 2026-12-08, of 1,291 linked members 158 have no gender on the copy
 * while only 16 have none on the person linked to, and for 12 the two disagree. So the form asked a
 * question whose answer was already recorded, greyed out rooms on a value the server ignores, and let
 * through bookings the allocation then refused as "sold out".
 *
 * <h3>THIS DISCLOSES PERSONAL DATA ACROSS ACCOUNTS, on purpose, and only this much</h3>
 *
 * <p>{@code PersonReadScope} withdrew the arm that let an inviter read the person a link points to
 * (security review of 2026-11-29: "They consented to booking, not to disclosure"), because it exposed
 * the whole row — passport, nationality, address, phone. This endpoint crosses that same line for
 * <b>one column</b>, {@code male}, and nothing else: not the linked person's id, name, address or
 * account. It is the one personal detail the booker's choice of room depends on, and one the booking
 * they make already carries ({@code document.person_male}, readable to them as their own booking).
 *
 * <p>Decided by Bruno, 2026-12-08, on the ground that a person who accepts "you may book for me" has
 * agreed to what making that booking needs. <b>It narrows a reviewed decision and has not itself been
 * through that review</b> — see the open question in the change that introduced it. Do not widen the
 * select list on the strength of this note: a second column is a second decision.
 *
 * <h3>Only a link the linked person agreed to — a link alone is not that</h3>
 *
 * <p>{@code account_person_id} is written by server rules only ({@code ClientWriteSecrets} denies it to
 * clients), but <b>not every one of those rules is the linked person's consent</b>.
 * {@code MemberClaimRules} links a row to whoever signs up with the address the row carries — an address
 * the row's own account chose — and the sign-up screen runs it with no question asked. A member could
 * seed rows with other people's addresses and read each gender back as they signed up (security review
 * of 2026-12-08). So the link is not the proof here: <b>an accepted invitation between the two parties
 * is</b>, in the direction that link runs —
 * <ul>
 *   <li>{@code inviter_payer}: somebody on the caller's account asked to book for this person, and the
 *       person approved it;</li>
 *   <li>otherwise: this person asked somebody on the caller's account to manage their bookings.</li>
 * </ul>
 * An invitation is accepted only by its invitee, signed in ({@code PersonLinkRules.approve}), and
 * created only by its inviter ({@code InvitationRules}); {@code invitation} is denied to client writes.
 *
 * <p><b>What that costs</b>, measured on staging 2026-12-08: of 1,290 active links, 199 have such an
 * invitation (188 one way, 13 the other, 2 both) and 1,091 do not — invitations start on 2025-12-16, and older links, claimed
 * rows and merged accounts have none. Those members are simply not in the reply: the form reads them
 * as unknown and asks the booker to acknowledge the room's rule, exactly as it did before this
 * endpoint existed. Nothing is refused; the answer is just not disclosed.
 *
 * <p>A linked person whose record was removed is left out the same way.
 *
 * <h3>Revoked links are left out</h3>
 *
 * <p>Unlike {@link AuthorizedMemberLinksEndpoint}, whose page must badge them. A person who withdrew
 * the link withdrew what it disclosed, and the booking form does not offer a revoked member anyway
 * ({@code accountPersonRevokedDate=null} in the member loader).
 *
 * <p>Links that stay within the caller's own account (historical bulk fixes) are included without an
 * invitation: the booking takes its gender through them just the same, and the target is a row the
 * caller may read already, so nothing crosses an account.
 *
 * <p>Behind {@link MemberSessionGuard#whenCallerIsVerifiedMember}, as its siblings are. Best-effort at
 * the caller: a refusal there leaves every linked member's gender unknown, and the form asks the booker
 * to acknowledge the room's rule instead.
 *
 * @author Claude Code
 */
public final class LinkedMemberGendersEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the React client's BUS_ADDRESSES.LINKED_MEMBER_GENDERS. */
    public static final String LINKED_MEMBER_GENDERS_ADDRESS =
        "modality/service/person/linkedMemberGenders";

    /**
     * The caller's own linked member rows, each with the gender of the person its link points to.
     *
     * <p>Every condition on {@code m} is the caller's own account's: {@code frontend_account_id = $1} is
     * what makes every id in the reply a row they may already read, and {@code owner = false} /
     * {@code removed = false} match what the member loader lists. {@code t} is the link target, joined
     * to read {@code male} and to find the invitation that makes reading it theirs to allow.
     *
     * <p>The two {@code exists} arms are the two directions an invitation links in (see the class note);
     * {@code o} is the other party to it, who must be on the caller's account. {@code invitation} has
     * no index on either person column and needs none at its size (268 rows on staging, 2026-12-08).
     *
     * <p>Parameter: {@code $1} the caller's account, from the principal.
     */
    private static final String LINKED_MEMBER_GENDERS_SQL =
        "select m.id, t.male from person m" +
        " join person t on t.id = m.account_person_id" +
        " where m.frontend_account_id = $1 and m.owner = false and m.removed = false" +
        "   and m.account_person_revoked_date is null and t.removed = false" +
        "   and (t.frontend_account_id = m.frontend_account_id" +
        "     or exists (select 1 from invitation i join person o on o.id = i.inviter_id" +
        "                where i.accepted and i.inviter_payer and i.invitee_id = t.id" +
        "                  and o.frontend_account_id = m.frontend_account_id)" +
        "     or exists (select 1 from invitation i join person o on o.id = i.invitee_id" +
        "                where i.accepted and not i.inviter_payer and i.inviter_id = t.id" +
        "                  and o.frontend_account_id = m.frontend_account_id))";

    public LinkedMemberGendersEndpoint() {
        super(LINKED_MEMBER_GENDERS_ADDRESS, argument ->
            MemberSessionGuard.whenCallerIsVerifiedMember((callerPersonId, callerAccountId) ->
                ServerWrite.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                    .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                    .setStatement(LINKED_MEMBER_GENDERS_SQL)
                    .setParameters(callerAccountId)
                    .build())
                ).map(LinkedMemberGendersEndpoint::toReply)));
    }

    /**
     * The ids as {@code {male: [...], female: [...], unknown: [...]}}.
     *
     * <p>Three lists of ids rather than a list of {@code {id, male}} pairs: an id is in exactly one of
     * them, so "no gender recorded" is a list the client reads rather than a null it has to tell apart
     * from a missing key. {@code pushScalar} because a bare {@code Object} matches both
     * {@code push(ReadOnlyAstArray)} and {@code push(String)}.
     *
     * <p>Anything that is not {@code Boolean.TRUE} or {@code Boolean.FALSE} is unknown, so a driver
     * returning the column in another type cannot be read as a gender.
     */
    private static Object toReply(QueryResult result) {
        AstArray male = AST.createArray();
        AstArray female = AST.createArray();
        AstArray unknown = AST.createArray();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++) {
                // An Object local: passed straight to an overloaded call, a generic getValue has its
                // type inferred from the overload the compiler happens to pick.
                Object gender = result.getValue(row, 1);
                AstArray list = Boolean.TRUE.equals(gender) ? male : Boolean.FALSE.equals(gender) ? female : unknown;
                list.pushScalar(result.getValue(row, 0));
            }
        AstObject reply = AST.createObject();
        reply.setArray("male", male);
        reply.setArray("female", female);
        reply.setArray("unknown", unknown);
        return reply;
    }
}
