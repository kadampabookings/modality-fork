package one.modality.event.server.rest.bunnyimage;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

/**
 * The lookups {@link ImageAuthority} makes, run as the SERVER, the way {@code AudioServerSql} runs the audio
 * endpoints' own: they read who owns a row in order to decide whether the caller may touch its image, so they
 * cannot themselves be subject to what the caller may read. Every statement is a constant; callers pass one id,
 * always as a parameter.
 */
final class ImageServerSql implements ImageAuthority.Rows {

    static final ImageServerSql INSTANCE = new ImageServerSql();

    private ImageServerSql() {
    }

    @Override
    public Future<Object> eventOrganization(long eventId) {
        return firstValue("select organization_id from event where id = $1", eventId);
    }

    @Override
    public Future<Object> seriesOrganization(long seriesId) {
        return firstValue("select organization_id from series where id = $1", seriesId);
    }

    @Override
    public Future<Object> buildingOrganization(long buildingId) {
        return firstValue("select s.organization_id from building b join site s on s.id = b.site_id where b.id = $1", buildingId);
    }

    @Override
    public Future<Object> conversationMember(long conversationId) {
        return firstValue("select viewer_person_id from conversation where id = $1", conversationId);
    }

    @Override
    public Future<Object> personAccount(long personId) {
        return firstValue("select frontend_account_id from person where id = $1", personId);
    }

    /** The first column of the first row, or null when there is no row. Read on THIS thread, before the async hop. */
    private static Future<Object> firstValue(String sql, long id) {
        return ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), () ->
            QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement(sql)
                .setParameters(id)
                .build())
        ).map(result -> result.getRowCount() == 0 ? null : result.getValue(0, 0));
    }
}
