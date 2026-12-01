package one.modality.crm.server.person;

import dev.webfx.platform.async.Batch;
import dev.webfx.platform.async.Future;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.submit.SubmitArgument;
import dev.webfx.stack.db.submit.SubmitService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;
import one.modality.crm.server.authn.gateway.shared.SuperAdminMembership;

import java.util.List;

/**
 * Creates a per-person back-office login, and optionally moves a member of staff onto it — see
 * {@link BackofficeLoginRules} for what is written.
 *
 * <p>Argument: {@code [login, firstName, lastName, email, actingOrganizationId, sourcePersonId | null]}. Answer: the
 * new staff person's id, which has no organization.
 *
 * <p><b>Who may.</b> Creating a login is granting back-office access, so it takes the operation that grants it,
 * {@code ManageBackofficeAccess}, held in the organization the caller acts in — the one selected in their back office,
 * sent for this question only and never stored (a super administrator of it passes, as for any operation that is not
 * explicit-only). The login reaches nothing until a role is given, through the role screen's own checks. Moving an existing member of staff onto it takes
 * more: it moves every grant they hold, anywhere, and ends their back-office sign-in — acting on their account, which
 * is what {@link SuperAdminMembership#mayActOnStaff} answers: a platform super administrator, or a scoped one whose
 * organizations cover every grant of theirs, and never onto another super administrator. A centre administrator who
 * could move people would be moving grants they could not give.
 *
 * @author Claude Code
 */
public final class CreateBackofficeLoginEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    /** The bus address — mirrored in the React client's BUS_ADDRESSES.CREATE_BACKOFFICE_LOGIN. */
    public static final String CREATE_BACKOFFICE_LOGIN_ADDRESS = "modality/service/person/createBackofficeLogin";

    static final String MANAGE_BACKOFFICE_ACCESS = "ManageBackofficeAccess";

    public CreateBackofficeLoginEndpoint() {
        super(CREATE_BACKOFFICE_LOGIN_ADDRESS, argument -> {
            Object parsed = BackofficeLoginRules.parse(argument instanceof Object[] array ? array : null);
            if (parsed instanceof String key)
                return refusal(key);
            BackofficeLoginRules.Request request = (BackofficeLoginRules.Request) parsed;
            // Everything about the caller is read here, on their thread, before the first async step
            Object state = ThreadLocalStateHolder.getThreadLocalState();
            Object callerUserId = StateAccessor.getUserId(state);
            Object callerPersonId = RouteAccessGuard.backOfficeCallerPersonId(state);
            if (callerPersonId == null)
                return RouteAccessGuard.refused();
            return RouteAccessGuard.whenCallerHoldsOperation(state, MANAGE_BACKOFFICE_ACCESS, request.actingOrganizationId(), null,
                () -> mayMoveSource(callerPersonId, request)
                    .compose(mayMove -> Boolean.TRUE.equals(mayMove) ? createdBySuperAdmin(callerPersonId) : RouteAccessGuard.refused())
                    .compose(bySuperAdmin -> create(request, callerUserId, bySuperAdmin)));
        });
    }

    private static Future<Boolean> mayMoveSource(Object callerPersonId, BackofficeLoginRules.Request request) {
        if (request.sourcePersonId() == null)
            return Future.succeededFuture(true);
        EntityStore entityStore = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
        return ServerWrite.asServer(() -> SuperAdminMembership.mayActOnStaff(callerPersonId, request.sourcePersonId(), entityStore));
    }

    /**
     * Whether the caller is a PLATFORM super administrator — recorded on the login (V0192), because only such a login's
     * first sign-in device is approved without another super administrator (FactorRequest): the creator has then
     * already checked the person. A centre administrator may create logins too, and must not be able to give one a
     * lasting device on a mailbox they control. A failed read records false: the device then waits, as before.
     */
    private static Future<Boolean> createdBySuperAdmin(Object callerPersonId) {
        EntityStore entityStore = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
        return ServerWrite.asServer(() -> SuperAdminMembership.isPlatformSuperAdmin(callerPersonId, entityStore))
            .map(Boolean.TRUE::equals)
            .otherwise(e -> false);
    }

    private static Future<Object> create(BackofficeLoginRules.Request request, Object callerUserId, boolean createdBySuperAdmin) {
        return ServerWrite.asServer(() -> BackofficeLoginRules.refusalIfAny(request))
            .compose(refusal -> {
                if (refusal != null)
                    return refusal(refusal);
                List<SubmitArgument> statements = BackofficeLoginRules.statements(request, createdBySuperAdmin);
                return ServerWrite.asServerActingFor(callerUserId,
                        () -> SubmitService.executeSubmitBatch(new Batch<>(statements.toArray(new SubmitArgument[0]))))
                    .map(results -> {
                        Object[] personKeys = results.getArray()[1].getGeneratedKeys();
                        return (Object) (personKeys == null || personKeys.length == 0 ? null : personKeys[0]);
                    })
                    // Two people creating the same login at once: the unique index answers, and it is the same
                    // refusal as the read above. Anything else is reported as not done, without the database's text
                    .recover(e -> refusal(String.valueOf(e.getMessage()).contains("frontend_account_backoffice_login_unique")
                                          || String.valueOf(e.getMessage()).contains("frontend_account_corporation_id_username")
                        ? BackofficeLoginRules.LOGIN_TAKEN_KEY : StaffPersonRules.NOT_UPDATED_KEY));
            });
    }

    private static <T> Future<T> refusal(String key) {
        return Future.failedFuture("[" + key + "] The back-office login was not created");
    }
}
