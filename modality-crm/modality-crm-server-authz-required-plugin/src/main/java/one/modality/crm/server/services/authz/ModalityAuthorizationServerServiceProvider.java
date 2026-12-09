package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Batch;
import dev.webfx.platform.async.CompositeFuture;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Booleans;
import dev.webfx.platform.util.Strings;
import dev.webfx.stack.authn.AuthenticationService;
import dev.webfx.stack.authz.core.InMemoryAuthorizationRuleRegistry;
import dev.webfx.stack.authz.core.operation.OperationAuthorizationRuleParser;
import dev.webfx.stack.authz.server.spi.impl.AuthorizationServerServiceProviderBase;
import dev.webfx.stack.com.bus.DeliveryOptions;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.Entities;
import dev.webfx.stack.orm.entity.EntityList;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.push.server.PushServerService;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.entities.*;
import one.modality.crm.server.authn.gateway.shared.SuperAdminMembership;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;

/**
 * @author Bruno Salmon
 */
public final class ModalityAuthorizationServerServiceProvider extends AuthorizationServerServiceProviderBase {

    // TODO: Share these constants with the client counterpart (ModalityInMemoryUserAuthorizationChecker).
    private final static String CLIENT_AUTHZ_SERVICE_ADDRESS = "modality/service/authz";

    // On a deploy every client reconnects within seconds and each reconnection triggers a push, so the grants
    // computation (1 query for the public set, 4+ queries per logged-in user) is cached for a short period.
    // A pending future doubles as in-flight dedup; grants change rarely, and a fresh login always computes
    // fresh (no cache entry yet), so the TTL only bounds how long admin grant edits take to reach clients
    // that are already connected.
    private static final long AUTHZ_CACHE_TTL_MILLIS = 120_000;
    // Above this size, expired entries are swept on lookup (the map otherwise only replaces entries in place).
    private static final int AUTHZ_CACHE_PRUNE_SIZE = 100;

    /**
     * Whether a role's free-text AuthorizationRule rows are added to the grants it pushes. Switched off on 2026-09-18.
     *
     * <p>A rule's text is pasted as it is, line by line, after its role's context line, so it can grant anything, and a
     * rule containing a line break can open a context of its own and escape its role's organization. Nothing else reads
     * rules: the server-side checks (SuperAdminMembership, RoleOperationMembership), the data audits and the role
     * screens all reason about the operations granted to a role, so a power granted by rule was invisible to every one
     * of them. One role used rules - a "Super user" granting operation:* and route:* - whose holder is to be given
     * operations or super-admin membership by hand. The rows are kept; while this is false GrantTableWritePolicy
     * refuses creating or changing one, and the back office stops offering to (its RULES_APPLIED).
     *
     * <p>Revokes go too: a rule is the only place a {@code revoke} line can come from, so any access a rule took away
     * comes back. Check that no rule revokes anything before relying on this.
     *
     * <p>To switch rules back on: first refuse rule text that holds a line break or starts a line with
     * {@code context:} (the registry treats any such line as a context switch, so it would escape its role's
     * organization), then teach RoleOperationMembership and the audits to read rules, and only then set this to true
     * - with the back office's RULES_APPLIED. While it is true, the OperationAuthority seam (the erasure endpoints'
     * DataProtection check) refuses everybody: a rule could grant that operation, and nothing checks what a rule
     * grants. Lift that in ProtectedEntityWritesJob only once rules cannot name an explicit-only operation.
     */
    static final boolean RULE_GRANTS_APPLIED = false;

    // The public principal has no userId; this sentinel keys its 2 cache entries (frontoffice & backoffice)
    private static final Object PUBLIC_PRINCIPAL = "PUBLIC";

    private record AuthzCacheKey(Object principal, boolean backoffice) {}
    private record CachedAuthz(Future<String> future, long computedAtMillis) {}

    // Was a plain HashMap while pushAuthorizations() was the only caller and AuthorizationServerJob
    // funnelled it through the Vert.x event loop. isAuthorized() is called from whatever thread is
    // handling a request, so the single-threaded assumption no longer holds. Concurrent now: two
    // threads can briefly compute the same grants, which wastes a query and cannot be wrong, whereas
    // serialising every authorization check through one thread would put the enforcement path behind
    // a queue.
    private final Map<AuthzCacheKey, CachedAuthz> authzCache = new ConcurrentHashMap<>();

    /**
     * Discards the PUSHED grants as well as the parsed registries.
     *
     * <p>Two caches hold a principal's rights: the base class's registries, which answer
     * {@code isAuthorized} and therefore decide what the server refuses, and {@link #authzCache} here,
     * which holds the string pushed to the browser and therefore decides what the screen offers. The
     * invalidation hook on an authorization write used to clear only the first.
     *
     * <p>That is the dangerous direction, and it was observed: a grant edited to read-only took effect
     * on the server at once while the browser kept being offered the old tiles for up to the TTL — a
     * button the server refuses, which is the exact drift the shared grant string exists to prevent.
     * The TTL still bounded it at two minutes, but that bound is there for the instances that did NOT
     * see the write, not for the one that did.
     *
     * <p>Overridden rather than cleared beside the call, because the bug was somebody clearing one cache
     * and not the other: a caller who remembers this method is now enough.
     */
    @Override
    public void invalidateAllRuleRegistries() {
        super.invalidateAllRuleRegistries();
        authzCache.clear();
        // The read scope is derived from the same grant rows, so an edit that invalidates one invalidates the
        // other. Clearing only this one is the bug the override above exists to prevent, one cache further on.
        CallerReadScope.clearCache();
    }

    @Override
    public Future<Void> pushAuthorizations() {
        // Capturing userId and runId from the thread local state holder (won't be present on later async callbacks)
        Object userId = ThreadLocalStateHolder.getUserId();
        String runId = ThreadLocalStateHolder.getRunId();
        // The verified audience where there is one (StateAccessor.isEffectivelyBackoffice). The push right after a
        // login runs on a state rebuilt from the session, before the new token has come back, so it still reads the
        // claim there — what it pushes is the UI's hints; every server-side check (isAuthorized) reads a verified
        // audience, since a signed-in caller always presents a token.
        // No principal is never back office: with no token, isEffectivelyBackoffice() would read the client's claim
        // (the same rule as isAuthorized, 2026-12-09).
        boolean backoffice = !LogoutUserId.isLogoutUserIdOrNull(userId) && ThreadLocalStateHolder.isEffectivelyBackoffice();
        return getOrComputeAuthorizations(userId, backoffice)
            .compose(pushObject -> pushAuthorizationsObject(pushObject, runId));
    }

    /**
     * Build a rule registry for this principal from the very grants that get pushed to the browser.
     *
     * <p>Same string, same parser, same semantics — deliberately. The alternative was a second
     * server-side notion of what a user may do, and two implementations of one policy drift: the day
     * they disagree, the UI shows a button the server refuses, or worse, hides one the server allows.
     * Reusing getOrComputeAuthorizations() also reuses its cache, so enforcement costs no extra queries
     * on a user whose grants were already computed to be pushed.
     *
     * <p>Only the operation parser is registered. Route rules are a client concern — they decide which
     * screen opens — and a server asked whether a screen may open would be answering the wrong
     * question. Unparsed lines are dropped, so route grants simply do not participate here.
     */
    @Override
    protected Future<InMemoryAuthorizationRuleRegistry> createUserRuleRegistry(Object userId, boolean backoffice) {
        return getOrComputeAuthorizations(userId, backoffice)
            .map(ModalityAuthorizationServerServiceProvider::parseRuleRegistry);
    }

    /**
     * For a fresh check (an irreversible action): the grants computed now, past the pushed-grants cache as well as
     * the base class's registry cache, so a role revoked a moment ago no longer answers. The grants are not cached
     * from it: the answer is for this one question.
     *
     * <p>Two caches it does NOT bypass, both outside this class:
     * <ul>
     *   <li>the user-claims cache of the authentication portal (60 s): the live session check this computation starts
     *       with ({@link AuthenticationService#getUserClaims}) may answer from it, so an account disabled, or stripped
     *       of back-office access, less than a minute ago still passes that check here. The grants themselves are
     *       read from the database;</li>
     *   <li>the caller's read scope ({@link CallerReadScope#load}), which a back-office computation primes as every one
     *       does: it is filled on a miss and otherwise left as it is.</li>
     * </ul>
     * Several queries per call, and no dedup: for the endpoints that ACT irreversibly, not for a check made on every
     * page.
     */
    @Override
    protected Future<InMemoryAuthorizationRuleRegistry> createFreshUserRuleRegistry(Object userId, boolean backoffice) {
        return computeAuthorizations(userId, LogoutUserId.isLogoutUserIdOrNull(userId), backoffice)
            .map(ModalityAuthorizationServerServiceProvider::parseRuleRegistry);
    }

    /** The grant string parsed as the server judges it: the operation parser only, line by line. */
    static InMemoryAuthorizationRuleRegistry parseRuleRegistry(String authorizations) {
        InMemoryAuthorizationRuleRegistry registry = new InMemoryAuthorizationRuleRegistry();
        registry.setAuthorizationRuleParser(new OperationAuthorizationRuleParser());
        if (authorizations != null)
            for (String line : authorizations.split("\n")) {
                line = line.trim();
                if (!line.isEmpty())
                    registry.registerAuthorizationRule(line);
            }
        return registry;
    }

    private Future<String> getOrComputeAuthorizations(Object userId, boolean backoffice) {
        boolean isPublic = LogoutUserId.isLogoutUserIdOrNull(userId);
        AuthzCacheKey key = new AuthzCacheKey(isPublic ? PUBLIC_PRINCIPAL : userId, backoffice);
        CachedAuthz cached = authzCache.get(key);
        long now = System.currentTimeMillis();
        // Reusable while still in-flight (dedup) or completed successfully and younger than the TTL
        if (cached != null && (!cached.future.isComplete() || cached.future.succeeded() && now - cached.computedAtMillis < AUTHZ_CACHE_TTL_MILLIS))
            return cached.future;
        if (authzCache.size() > AUTHZ_CACHE_PRUNE_SIZE)
            authzCache.values().removeIf(c -> c.future.isComplete() && now - c.computedAtMillis >= AUTHZ_CACHE_TTL_MILLIS);
        Future<String> future = computeAuthorizations(userId, isPublic, backoffice);
        authzCache.put(key, new CachedAuthz(future, now));
        // A failed computation must not be served to subsequent callers
        future.onFailure(e -> {
            CachedAuthz current = authzCache.get(key);
            if (current != null && current.future == future)
                authzCache.remove(key);
        });
        return future;
    }

    private Future<String> computeAuthorizations(Object userId, boolean isPublic, boolean backoffice) {
        // Returning the public operations only when the user is logged out or null (i.e., not logged in)
        if (isPublic) {
            EntityStore entityStore = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
            return entityStore.<Operation>executeQuery("select operationCode, grantRoute from Operation op where ($1 and backoffice or !$1 and frontoffice) and public", backoffice)
                .map(operations -> grantOperations(operations, new StringBuilder("logout\n")).toString());
        }
        // Otherwise reading the authorizations from the database.
        // Step 1: we ask the user claims. Not for what they say (see step 2) but because asking is the live check on
        // the session: the gateway fails it for a person that no longer exists, a disabled account, or a back-office
        // session on an account without back-office access, and no grants are computed for any of those.
        return AuthenticationService.getUserClaims()
            // Step 2: we load the user authorizations from the database
            .compose(ignoredClaims ->
                loadUserAuthorizations(userId, backoffice)
            );
    }

    private Future<String> loadUserAuthorizations(Object userId, boolean backoffice) {
        // Grants are held by a person, and matched on the person id the server minted into the principal at sign-in
        // - never on an email address. They used to be matched on the claims' email, which is Person.email for a
        // registered user (a field clients can still write) and, for a guest, whatever address the booker typed on
        // the booking form. Either way, naming a super admin's address was enough to be handed their grants.
        // A guest has no person, so holds only what every signed-in caller holds.
        // The id is only as good as the person a sign-in resolves to, which is chosen among the account's persons:
        // hence the person deny rule in ClientWriteSecrets, which stops a client moving somebody's person into an
        // account it controls (a dedicated row rule did this until the table was closed outright). And
        // it is only as good as the principal itself, which production accepts unbound until identity binding is on.
        Object personId = ModalityUserPrincipal.getUserPersonId(userId);
        EntityStore entityStore = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
        // Public and guest operations are automatically granted to all logged-in users (registered or guest users).
        // Non-public/guest operations require explicit grant access from administrators.
        Future<String> loggedInGrantsFuture = entityStore.<Operation>executeQuery("select operationCode, grantRoute from Operation op where ($1 and backoffice or !$1 and frontoffice) and (public or guest)", backoffice)
            .map(operations -> grantOperations(operations, new StringBuilder()).toString());
        if (personId == null)
            return loggedInGrantsFuture;
        Future<String> grantsFuture = Future.all(
            loggedInGrantsFuture,
            // Loading operations (and rules, while RULE_GRANTS_APPLIED) granted to the user
            entityStore.<AuthorizationOrganizationUserAccess>executeQuery(
                    "select organization.id,event.id,eventType.id,role.id,readOnly from AuthorizationOrganizationUserAccess where user=$1 order by organization.id,event?.id", personId)
                .compose(userAccesses -> {
                    int n = userAccesses.size();
                    return new Batch<>(userAccesses.toArray(new AuthorizationOrganizationUserAccess[n]))
                        .executeParallel(CompositeFuture[]::new, userAccess ->
                            Future.all(
                                // A READ-ONLY access grants only the operations marked read_only. The server asks the
                                // same question of the database on every write (RoleOperationMembership,
                                // RouteGrantMembership), so leaving it out here would hand the browser buttons the
                                // server then refuses — the drift the capability catalogue exists to report.
                                entityStore.executeQuery("select operationCode, grantRoute from Operation op where ($1 and backoffice or !$1 and frontoffice)"
                                                         + (Booleans.isTrue(userAccess.isReadOnly()) ? " and op.readOnly" : "")
                                                         + " and exists(select AuthorizationRoleOperation ro where ro.role=$2 and (ro.operation = op or ro.operationGroup = op.group))", backoffice, userAccess.getRole()),
                                // Free-text rules are the one thing a read-only access can never keep: a rule can
                                // grant anything, including a write, and nothing classifies what it grants.
                                RULE_GRANTS_APPLIED && !Booleans.isTrue(userAccess.isReadOnly())
                                    ? entityStore.<AuthorizationRule>executeQuery("select rule from AuthorizationRule where role=$1", userAccess.getRole())
                                    : Future.<EntityList<AuthorizationRule>>succeededFuture(null)
                            )
                        ).map(batch -> {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < n; i++) {
                                AuthorizationOrganizationUserAccess userAccess = userAccesses.get(i);
                                EntityList<Operation> operations = batch.get(i).resultAt(0);
                                EntityList<AuthorizationRule> rules = batch.get(i).resultAt(1);
                                sb.append("context:organizationId=").append(Entities.getPrimaryKey(userAccess.getOrganizationId()));
                                Object eventId = Entities.getPrimaryKey(userAccess.getEventId());
                                if (eventId != null)
                                    sb.append(",eventId=").append(eventId);
                                // The intermediate scope (V0133): every event of one type. At most one
                                // of the two keys is set, so these never both appear on a context line.
                                Object eventTypeId = Entities.getPrimaryKey(userAccess.getEventTypeId());
                                if (eventTypeId != null)
                                    sb.append(",eventTypeId=").append(eventTypeId);
                                sb.append("\n");
                                grantOperations(operations, sb);
                                if (rules != null)
                                    rules.forEach(rule -> sb.append(rule.getRule()).append("\n"));
                            }
                            return sb.toString();
                        });
                }),
            // If the user is also the admin of an organization, we grant him the permissions to manage the organization
            entityStore.<AuthorizationOrganizationAdmin>executeQuery("select organization.id from AuthorizationOrganizationAdmin where admin=$1 order by organization.id", personId)
                .map(organizationAdmins -> {
                    StringBuilder sb = new StringBuilder();
                    organizationAdmins.forEach(organizationAdmin -> {
                        sb.append("context:organizationId=").append(Entities.getPrimaryKey(organizationAdmin.getOrganizationId())).append("\n");
                        sb.append("grant operation:RouteToAdmin\n");
                        sb.append("grant route:/admin*\n");
                    });
                    return sb.toString();
                }),
            // If the user is a super admin: every operation and route - everywhere for a platform one, in their own
            // organizations for a scoped one (V0167)
            SuperAdminMembership.scopeOf(personId, entityStore),
            // The operations a wildcard does not cover (V0166): named in every signed-in person's grants, so that the
            // "grant operation:*" above, and any wildcard to come, leaves them to a grant naming them. Pushed with the
            // grants rather than known to the engine, because the browser's engine knows only what is pushed.
            explicitOnlyDeclarations(entityStore)
        ).map(compositeFuture -> {
            String loggedInGrants   = (String) compositeFuture.list().get(0);
            String userGrants       = (String) compositeFuture.list().get(1);
            String adminGrants      = (String) compositeFuture.list().get(2);
            SuperAdminMembership.Scope superAdmin = (SuperAdminMembership.Scope) compositeFuture.list().get(3);
            String explicitOnly     = (String) compositeFuture.list().get(4);
            return composeGrants(explicitOnly, loggedInGrants, userGrants, adminGrants, superAdmin);
        });
        if (!backoffice)
            return grantsFuture; // the front office reads by its account, not by grants - see CallerReadScope
        // The read scope is primed HERE, on the same trigger as the grants, because the endpoint that binds it
        // runs before the first async hop and cannot await a query. Joined so that a client holding its grants
        // also has a scope computed, rather than racing the first query it then sends.
        //
        // A scope that fails to compute must not take the grants down with it: the caller would be left unable
        // to open anything, where the worst a missing scope costs is a bind that matches nothing and is counted.
        return CallerReadScope.load(personId)
            .recover(e -> {
                Console.error("CallerReadScope: could not compute the read scope for person " + personId, e);
                return Future.succeededFuture(null);
            })
            .compose(ignoredScope -> grantsFuture);
    }

    /**
     * The grant string of a signed-in person, from its parts. A pure function so the composition can be checked
     * without a database (ExplicitOnlyGrantsCheck, SuperAdminScopeGrantsCheck).
     *
     * <p>A PLATFORM super administrator gets the context-free wildcard section in place of the operations every
     * signed-in person holds and of the organization-admin sections, which it covers — but KEEPS their role sections:
     * since V0166 the wildcard does not cover an explicit-only operation, so a super administrator who is also, say,
     * the Data Protection Officer holds that operation only through the role section. Adding role sections only adds
     * grants: no revoke line can reach them while {@link #RULE_GRANTS_APPLIED} is false.
     *
     * <p>A SCOPED super administrator (V0167) gets the wildcard section once per organization they are super
     * administrator of, ADDED to everything an ordinary member of staff gets: the wildcard no longer covers what lies
     * outside those organizations, so nothing it used to replace may be dropped.
     */
    static String composeGrants(String explicitOnly, String loggedInGrants, String userGrants, String adminGrants,
                                SuperAdminMembership.Scope superAdmin) {
        if (superAdmin.platform())
            return explicitOnly + superAdminSections(superAdmin) + userGrants;
        return explicitOnly + loggedInGrants + userGrants + adminGrants + superAdminSections(superAdmin);
    }

    /** The super-administrator wildcard sections: one context-free for a platform super admin, one per organization otherwise. */
    static String superAdminSections(SuperAdminMembership.Scope superAdmin) {
        String wildcards = "grant operation:*\ngrant route:*\n";
        if (superAdmin.platform())
            return "context:any\n" + wildcards;
        StringBuilder sb = new StringBuilder();
        for (Integer organizationId : superAdmin.organizationIds())
            sb.append("context:organizationId=").append(organizationId).append("\n").append(wildcards);
        return sb.toString();
    }

    /**
     * One {@code explicit operation:<code>} line per operation flagged {@code explicitOnly} (V0166).
     *
     * <p>Fails the push if it cannot be read, rather than pushing without it: without the declaration a super
     * administrator's wildcard would cover the flagged operations again, on the server and in the browser alike. The
     * push is retried on the next trigger, and a failed computation is not cached.
     */
    static Future<String> explicitOnlyDeclarations(EntityStore entityStore) {
        return entityStore.<Operation>executeQuery("select operationCode from Operation where explicitOnly order by operationCode")
            .map(operations -> {
                StringBuilder sb = new StringBuilder();
                operations.forEach(operation -> sb.append(InMemoryAuthorizationRuleRegistry.EXPLICIT_OPERATION_PREFIX)
                    .append(operation.getOperationCode()).append("\n"));
                return sb.toString();
            });
    }

    private StringBuilder grantOperations(List<Operation> operations, StringBuilder sb) {
        operations.forEach(operation -> {
            sb.append("grant operation:").append(operation.getOperationCode()).append("\n");
            String grantRoute = operation.getGrantRoute();
            if (!Strings.isEmpty(grantRoute))
                sb.append("grant route:").append(grantRoute).append("\n");
        });
        return sb;
    }

    private <T> Future<T> pushAuthorizationsObject(Object pushObject, Object runId) {
        return PushServerService.push(
            CLIENT_AUTHZ_SERVICE_ADDRESS,
            pushObject,
            new DeliveryOptions(),
            runId);
    }
}
