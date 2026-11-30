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
 * "Which of my own member rows are linked to somebody on ANOTHER account?" — the /members page's badge.
 *
 * <p>Takes no argument. Reply: {@code {personIds: [...]}} — the ids of <b>this caller's own</b> member
 * rows whose {@code accountPerson} link points at a person holding a different account. Those are the
 * rows {@code /members} shows as Authorized, or as Revoked when the row's own
 * {@code accountPersonRevokedDate} is set.
 *
 * <h3>Why this exists instead of a read-scope arm</h3>
 *
 * <p>The page used to ask the question itself, by selecting
 * {@code accountPerson.(id,firstName,lastName,email,frontendAccount)} and testing whether the target's
 * account differed from its own. Once {@code PersonReadScope} narrows {@code Person} to the caller's own
 * account that target matches no arm, a select-list navigation outer-joins it to NULL, and the page
 * silently reclassifies every real authorisation as an unlinked member — hiding a live authorisation on
 * the screen whose job is to show it.
 *
 * <p>The arm that would have fixed it — letting a member read the people their rows link TO — was
 * written on 2026-11-29 and withdrawn on 2026-11-30. It granted the WHOLE person row (passport,
 * nationality, birthdate, address, phone; no {@code person} column is on {@code ClientReadSecrets}' read
 * deny list) for four display fields, reachable through the ordinary invitation flow. And it inverted
 * the relationship: a link means "that account may read the bookings made for THIS row", a grant over
 * bookings in one direction, which says nothing about either party reading the other's record.
 * {@code PersonReadScope}, "THE ARM THAT IS NOT HERE", carries the full reasoning.
 *
 * <h3>Nothing about the other person crosses the wire</h3>
 *
 * <p>Not their id, not their name, not their address, not their account. The reply is ids of rows on the
 * caller's own account — rows {@code PersonReadScope}'s first arm already permits them to read — and the
 * answer is a membership test over them. This is the shape {@link MembersWithOwnAccountEndpoint}
 * describes for its own reply, and the reason that one is thin applies here unchanged.
 *
 * <h3>And its input cannot be chosen, which that sibling's can</h3>
 *
 * <p>{@link MembersWithOwnAccountEndpoint}'s own javadoc draws this line: {@link ClaimableMembersEndpoint}
 * and {@link ManagerAccountOwnersEndpoint} are safe because their derived input is "an address only the
 * server writes, and a link the caller cannot create alone", while its own input is {@code person.email}
 * on the caller's rows, which a member sets at will — making it a membership oracle.
 *
 * <p><b>This endpoint is on the safe side of that line.</b> Its input is {@code account_person_id}, which
 * {@code ClientWriteSecrets} denies to clients outright — its comment calls an unguarded write there "the
 * single worst thing a client could still do to a person" — and which only four server rules write:
 * approving an invitation, revoking, the customer merge, and the claim. A caller cannot manufacture a
 * link to a person of their choosing and read back whether it landed: the other party has to approve.
 * So there is no oracle here and nothing to meter.
 *
 * <h3>Two things deliberately NOT filtered</h3>
 *
 * <p><b>The revoked date.</b> A withdrawn link still belongs on the page, badged — "a withdrawn link is
 * still a link; the other person keeps everything already booked for them" — and the caller reads
 * {@code accountPersonRevokedDate} on their OWN row, so the split costs nothing here. Including revoked
 * rows keeps the Revoked group populated; excluding them would re-create, for exactly those rows, the
 * defect this endpoint exists to fix.
 *
 * <p><b>The target's {@code removed} flag.</b> The grant does not check it —
 * {@code document.person.accountPerson.frontendAccount} authorises regardless — so filtering on it here
 * would hide a live authorisation from the only screen that can revoke it.
 *
 * <p>Behind {@link MemberSessionGuard#whenCallerIsVerifiedMember}, as its siblings are.
 *
 * @author Claude Code
 */
public final class AuthorizedMemberLinksEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the React client's BUS_ADDRESSES.AUTHORIZED_MEMBER_LINKS. */
    public static final String AUTHORIZED_MEMBER_LINKS_ADDRESS =
        "modality/service/person/authorizedMemberLinks";

    /**
     * The caller's own member rows whose link points at a person on a different account.
     *
     * <p>Every condition on {@code m} is the caller's own account's: {@code frontend_account_id = $1}
     * is what makes the whole reply rows they may already read, and {@code owner = false} /
     * {@code removed = false} match what {@code MEMBERS_QUERY} itself lists, so the reply never names a
     * row the page does not show.
     *
     * <p>{@code t} is the link target, joined only to read its account. {@code t.frontend_account_id
     * <> $1} is the whole test — a link within the caller's own account authorises nothing, which is why
     * the page has always compared the two accounts rather than trusting a non-null link (888 such rows
     * on production in 2026-08, from historical bulk fixes). The {@code is not null} beside it is
     * explicit rather than load-bearing: {@code <> $1} already excludes NULL under three-valued logic.
     *
     * <p>Parameter: {@code $1} the caller's account, from the principal.
     */
    private static final String AUTHORIZED_MEMBER_LINKS_SQL =
        "select m.id from person m" +
        " join person t on t.id = m.account_person_id" +
        " where m.frontend_account_id = $1 and m.owner = false and m.removed = false" +
        "   and t.frontend_account_id is not null and t.frontend_account_id <> $1";

    public AuthorizedMemberLinksEndpoint() {
        super(AUTHORIZED_MEMBER_LINKS_ADDRESS, argument ->
            MemberSessionGuard.whenCallerIsVerifiedMember((callerPersonId, callerAccountId) ->
                ServerWrite.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                    .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                    .setStatement(AUTHORIZED_MEMBER_LINKS_SQL)
                    .setParameters(callerAccountId)
                    .build())
                ).map(AuthorizedMemberLinksEndpoint::toReply)));
    }

    /**
     * The ids as {@code {personIds: [...]}}.
     *
     * <p>An object rather than a bare array, so the reply can gain a field later without changing shape,
     * and so it reads like its siblings. {@code pushScalar} because a bare {@code Object} matches both
     * {@code push(ReadOnlyAstArray)} and {@code push(String)}, and casting to pick one would decide the
     * wire type by which cast was written.
     */
    private static Object toReply(QueryResult result) {
        AstArray personIds = AST.createArray();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++)
                personIds.pushScalar(result.getValue(row, 0));
        AstObject reply = AST.createObject();
        reply.setArray("personIds", personIds);
        return reply;
    }
}
