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
 * The id of THIS device's push subscription row, given the push endpoint the browser holds — the one lookup the
 * front office makes on {@code PushSubscription}, before refreshing its keys or deleting it on unsubscribe.
 *
 * <p><b>Why an endpoint.</b> The browser used to run {@code select id from PushSubscription where endpoint=$1}
 * itself. A device row has no owner column, so no row rule could scope the table, and the stopgap
 * (TokenBoundReadPolicy binding every non-back-office read to {@code endpoint}) was not a closure: any member holds
 * an endpoint, and a second read of the table inside an endpoint-bound statement read it all. With the lookup here
 * the table is declared {@code bo}, and no front-office statement reaches it at all.
 *
 * <p><b>What it answers.</b> Only the id, and only for an exact endpoint. The endpoint is the capability: a push
 * service URL with a long random token, held by the browser it was issued to and unreadable by any client
 * (ClientReadSecrets denies it except in an equality match). Answering "which id has this endpoint" to its holder
 * tells them nothing they could not already do with the endpoint. It is not an oracle on other devices: guessing an
 * endpoint is guessing the token.
 *
 * <p><b>Who may ask.</b> A verified member ({@link MemberSessionGuard}) — the callers the {@code fo} tier admitted
 * to the table read it replaces, so nothing that worked stops working and nothing new is opened.
 *
 * <p><b>Only old tabs ask now (2026-12-15).</b> The front office subscribes and unsubscribes through
 * {@link SubscribePushDeviceEndpoint} and {@link RemovePushDeviceEndpoint}, which take the endpoint itself, and
 * PushSubscriptionWritePolicy refuses the writes by id that used to follow this lookup. It can go once no bundle
 * from before that date is open.
 *
 * <p><b>Argument</b>: {@code [endpoint]}, an https URL of at most {@link #MAX_ENDPOINT_LENGTH} characters.
 * <b>Reply</b>: {@code {id: n}}, or {@code {id: null}} when no row has it.
 *
 * @author Claude Code
 */
public final class PushSubscriptionIdEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the shared push-notifications module (push-subscription-lookup.ts). */
    public static final String PUSH_SUBSCRIPTION_ID_ADDRESS = "modality/service/push/subscriptionId";

    /** Push service endpoints are ~100-200 characters (longest on staging: 102); this is far beyond any real one. */
    static final int MAX_ENDPOINT_LENGTH = 2048;

    static final String ID_SQL = "select id from push_subscription where endpoint = $1";

    public PushSubscriptionIdEndpoint() {
        super(PUSH_SUBSCRIPTION_ID_ADDRESS, argument -> {
            String endpoint = endpoint(argument);
            return MemberSessionGuard.whenCallerIsVerifiedMember((personId, accountId) ->
                endpoint == null ? MemberSessionGuard.refused()
                    : ServerWrite.asServer(() -> QueryService.executeQuery(new QueryArgumentBuilder()
                            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                            .setStatement(ID_SQL)
                            .setParameters(endpoint)
                            .build()))
                        .map(PushSubscriptionIdEndpoint::toReply));
        });
    }

    /** The one argument: an https URL, alone or as the only element of the array, of bounded length. */
    static String endpoint(Object argument) {
        Object value = argument instanceof Object[] array ? (array.length == 1 ? array[0] : null) : argument;
        if (!(value instanceof String url) || url.length() > MAX_ENDPOINT_LENGTH || !url.startsWith("https://"))
            return null;
        return url;
    }

    /** {@code {id}} — an object, so the reply can gain a field without changing shape. */
    static Object toReply(QueryResult result) {
        AstObject reply = AST.createObject();
        reply.setScalar("id", result == null || result.getRowCount() == 0 ? null : result.getValue(0, 0));
        return reply;
    }
}
