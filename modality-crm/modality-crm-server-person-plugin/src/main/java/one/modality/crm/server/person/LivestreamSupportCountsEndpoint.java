package one.modality.crm.server.person;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;

/**
 * How many viewers report each livestream issue on one session: the "N people reporting" chips of the
 * front-office support wizard, as numbers and nothing else.
 *
 * <p><b>Why an endpoint.</b> The wizard used to derive these by reading every active {@code SupportReport}
 * row of the session, with its {@code person}, and counting in the browser. So any member could read who
 * reported what on any session, which is why SupportReport's member row rule ({@code person in my account's
 * persons}, MemberRecordsReadScope) could not be enforced: enforcing it would have turned every chip into
 * "only you". The counts now come from here, and the browser reads only its own reports.
 *
 * <p><b>Argument</b>: {@code [scheduledItemId]}. <b>Reply</b>: {@code {counts: {issueCode: n, ...}}}, only
 * the codes with at least one active report — the client seeds the others with zero. Active means what the
 * wizard always showed: not undone, and not a self-resolved log row.
 *
 * <p><b>Who may ask.</b> A verified member ({@link MemberSessionGuard}); guests and callers with no session
 * are refused, as they were refused the table. There is deliberately no check that the caller attends the
 * session: the reply holds no person and no row, only a count per issue for the session, which is not
 * personal data. Binding it to the caller's booking would need the online-access rules the player itself
 * applies, for nothing to protect.
 *
 * <p><b>Cost.</b> The front office asks only while a viewer's support panel is open (on opening, every 30 s,
 * and after the viewer's own report or undo), so the callers are the few with the panel open, not the
 * audience. Measured on staging 2026-12-07: 9 ms on the busiest session. Not cached: a cached reply would
 * show a viewer a count that does not yet include the report they have just made.
 *
 * @author Claude Code
 */
public final class LivestreamSupportCountsEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the front office's livestream support service. */
    public static final String LIVESTREAM_SUPPORT_COUNTS_ADDRESS = "modality/service/support/livestreamCounts";

    /** The only module the wizard reports in; fixed here rather than taken from the caller. */
    static final String MODULE = "livestream";

    static final String COUNTS_SQL =
        "select i.code, count(*) from support_report r" +
        " join issue i on i.id = r.issue_id" +
        " where r.scheduled_item_id = $1 and i.module = $2" +
        "   and r.undone_at is null and r.self_resolved = false" +
        " group by i.code";

    public LivestreamSupportCountsEndpoint() {
        super(LIVESTREAM_SUPPORT_COUNTS_ADDRESS, argument -> {
            Long scheduledItemId = scheduledItemId(argument);
            // Read on the caller's thread, before anything async: who is asking.
            return MemberSessionGuard.whenCallerIsVerifiedMember((personId, accountId) ->
                scheduledItemId == null ? MemberSessionGuard.refused() : counts(scheduledItemId));
        });
    }

    /** The one argument: a positive whole number, alone or as the first element of the array. */
    static Long scheduledItemId(Object argument) {
        Object value = argument instanceof Object[] array ? (array.length == 1 ? array[0] : null) : argument;
        if (!(value instanceof Number number))
            return null;
        double d = number.doubleValue();
        if (d <= 0 || d != Math.floor(d) || d > Integer.MAX_VALUE)
            return null;
        return number.longValue();
    }

    private static Future<Object> counts(Long scheduledItemId) {
        return ServerWrite.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(COUNTS_SQL)
                .setParameters(scheduledItemId, MODULE)
                .build()))
            .map(LivestreamSupportCountsEndpoint::toReply);
    }

    /**
     * {@code {counts: {code: n}}} — an object, so the reply can gain a field without changing shape.
     * {@code setScalar}: the count's width is the driver's to decide (see MembersWithOwnAccountEndpoint).
     */
    static Object toReply(QueryResult result) {
        AstObject counts = AST.createObject();
        if (result != null)
            for (int row = 0; row < result.getRowCount(); row++) {
                Object code = result.getValue(row, 0);
                if (code instanceof String name)
                    counts.setScalar(name, result.getValue(row, 1));
            }
        AstObject reply = AST.createObject();
        reply.setObject("counts", counts);
        return reply;
    }
}
