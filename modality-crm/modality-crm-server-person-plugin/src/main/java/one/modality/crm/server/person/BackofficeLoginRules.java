package one.modality.crm.server.person;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.SubmitArgument;
import dev.webfx.stack.db.submit.SubmitArgumentBuilder;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import one.modality.crm.server.authn.gateway.shared.BackofficeLogins;
import one.modality.crm.server.authn.gateway.shared.EmailAddresses;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Creating a per-person back-office login such as {@code tsalden@manjushri}, and moving a member of staff onto it
 * (managers' decision, November 2026; docs/security/backoffice-logins.md).
 *
 * <p><b>What is created</b>: a new {@code frontend_account} whose username is the login, with back-office access, and
 * a new owner {@code person} — the staff identity — whose email is the account's mailbox. That email may be shared by
 * several logins (a centre's office address); see V0187 and {@code AccountMailbox}. The account gets no usable
 * password: the member of staff sets one with "Forgot password?" and their login, which mails a code to that email.
 * The person has NO organization (David, 2026-11-30): {@code person.organization_id} is the centre a member attends, not
 * where a member of staff works — where they work is what their roles say, each in its own organization.
 *
 * <p><b>Moving a member of staff</b> ({@code sourcePersonId}): in the same transaction, every grant the source person
 * holds — access rows, organization-admin rows, super-administrator rows, management rows on either side — moves to
 * the new person; the source's own account loses back-office access, so its email stops opening the back office at
 * once (David, 2026-11-30: "refuse at once"); and its back-office sessions are revoked. The source person and account
 * otherwise stay as they are: they hold that person's own bookings and family. History is not rewritten.
 *
 * <p>The checks a client could get around are made here, not trusted from the screen: the login's spelling and
 * uniqueness, the email, the names, and that the source is a live account owner whose account is enabled and not
 * already a login. Who may do it is the endpoint's question ({@link CreateBackofficeLoginEndpoint}).
 *
 * @author Claude Code
 */
final class BackofficeLoginRules {

    // Refusal keys, as "[key] message" — the React client maps the key to a translated message
    static final String LOGIN_INVALID_KEY = "BackofficeLoginInvalid";
    static final String LOGIN_TAKEN_KEY = "BackofficeLoginTaken";
    static final String EMAIL_INVALID_KEY = "BackofficeLoginEmailInvalid";
    static final String NAME_INVALID_KEY = "BackofficeLoginNameInvalid";
    static final String ORGANIZATION_INVALID_KEY = "BackofficeLoginOrganizationInvalid";
    static final String SOURCE_INVALID_KEY = "BackofficeLoginSourceInvalid";

    static final int MAX_NAME_LENGTH = 45;   // person.first_name / last_name
    static final int MAX_EMAIL_LENGTH = 127; // person.email

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private BackofficeLoginRules() {}

    /**
     * What the client sent, read and checked. Every field non-null except {@code sourcePersonId}. {@code
     * actingOrganizationId} is the organization the caller acts in (the one selected in the back office): the endpoint
     * asks for the right there. It is never written — the new person has no organization.
     */
    record Request(String login, String firstName, String lastName, String email, Long actingOrganizationId, Long sourcePersonId) {}

    /**
     * Reads {@code [login, firstName, lastName, email, actingOrganizationId, sourcePersonId]}, or returns the refusal
     * key of the first thing wrong. Pure, so the Check can drive it.
     */
    static Object parse(Object[] arguments) {
        if (arguments == null || arguments.length != 6)
            return LOGIN_INVALID_KEY;
        String login = BackofficeLogins.canonical(string(arguments[0]));
        if (!BackofficeLogins.isValidNewLogin(login))
            return LOGIN_INVALID_KEY;
        String firstName = trimmed(arguments[1]), lastName = trimmed(arguments[2]);
        if (firstName == null || lastName == null || firstName.length() > MAX_NAME_LENGTH || lastName.length() > MAX_NAME_LENGTH)
            return NAME_INVALID_KEY;
        String email = EmailAddresses.canonical(string(arguments[3]));
        if (!isValidMailbox(email))
            return EMAIL_INVALID_KEY;
        Long actingOrganizationId = Numbers.toLong(arguments[4]);
        if (actingOrganizationId == null)
            return ORGANIZATION_INVALID_KEY;
        Long sourcePersonId = arguments[5] == null ? null : Numbers.toLong(arguments[5]);
        if (arguments[5] != null && sourcePersonId == null)
            return SOURCE_INVALID_KEY;
        return new Request(login, firstName, lastName, email, actingOrganizationId, sourcePersonId);
    }

    /** An address mail can be sent to — and so never the shape of a login, which would read as one. */
    static boolean isValidMailbox(String email) {
        return email != null && email.length() <= MAX_EMAIL_LENGTH && EMAIL.matcher(email).matches()
               && !BackofficeLogins.isLogin(email);
    }

    // ── Reads made before the write, as the server ──

    /** Is the login (or a case variant of it) taken by any account? */
    static final String LOGIN_TAKEN_SQL =
        "select 1 from frontend_account where lower(username) = lower($1) limit 1";

    /** The organization the caller acts in exists. */
    static final String ORGANIZATION_SQL = "select 1 from organization where id = $1";

    /**
     * The source: a live account owner whose account is not disabled and is not already a login. Its username is read
     * only to answer that last question. Back-office access is NOT required: a person can hold grants after their
     * flag was switched off, and those are exactly what moving them should carry (the close step is conditional).
     */
    static final String SOURCE_SQL =
        "select fa.username from person p join frontend_account fa on fa.id = p.frontend_account_id" +
        " where p.id = $1 and p.owner and p.removed is not true and fa.disabled is not true";

    static Future<String> refusalIfAny(Request request) {
        List<Future<QueryResult>> reads = new ArrayList<>();
        reads.add(read(LOGIN_TAKEN_SQL, request.login()));
        reads.add(read(ORGANIZATION_SQL, request.actingOrganizationId()));
        if (request.sourcePersonId() != null)
            reads.add(read(SOURCE_SQL, request.sourcePersonId()));
        return Future.all(reads).map(all -> {
            if (((QueryResult) all.resultAt(0)).getRowCount() > 0)
                return LOGIN_TAKEN_KEY;
            if (((QueryResult) all.resultAt(1)).getRowCount() == 0)
                return ORGANIZATION_INVALID_KEY;
            if (request.sourcePersonId() != null) {
                QueryResult source = all.resultAt(2);
                if (source.getRowCount() != 1 || BackofficeLogins.isLogin((String) source.getValue(0, 0)))
                    return SOURCE_INVALID_KEY;
            }
            return null;
        });
    }

    // ── The write: one batch, one transaction ──

    // created_by_super_admin (V0192): whether a PLATFORM super administrator created this login — what lets its first
    // sign-in device be approved without another one (FactorRequest). Decided by the server from the caller, never sent
    static final String INSERT_ACCOUNT_SQL =
        "insert into frontend_account (corporation_id, username, salt, password, backoffice, created_by_super_admin)" +
        " values (1, $1, $1, $2, true, $3) returning id";

    /** The staff identity: an owner with no organization (see the class comment). */
    static final String INSERT_PERSON_SQL =
        "insert into person (frontend_account_id, owner, first_name, last_name, email)" +
        " values ($1, true, $2, $3, $4) returning id";

    /** Each moves the source's grants to the new person: $1 = the new person, $2 = the source. */
    static final String[] MOVE_GRANTS_SQL = {
        "update authorization_organization_user_access set user_id = $1 where user_id = $2",
        "update authorization_organization_admin set admin_id = $1 where admin_id = $2",
        "update authorization_super_admin set super_admin_id = $1 where super_admin_id = $2",
        "update authorization_management set manager_id = $1 where manager_id = $2",
        "update authorization_management set user_id = $1 where user_id = $2",
    };

    /** The source's account loses back-office access: its email no longer opens the back office. $1 = the source. */
    static final String CLOSE_SOURCE_ACCOUNT_SQL =
        "update frontend_account set backoffice = false" +
        " where id = (select frontend_account_id from person where id = $1) and backoffice";

    /** And its back-office sessions end now rather than at their next check. $1 = the source. */
    static final String REVOKE_SOURCE_SESSIONS_SQL =
        "update auth_session set revoked = now(), revoked_reason = 'moved-to-backoffice-login'" +
        " where person_id = $1 and revoked is null and (audience = 'bo' or tier = 'bo')";

    static List<SubmitArgument> statements(Request request, boolean createdBySuperAdmin) {
        List<SubmitArgument> batch = new ArrayList<>();
        batch.add(statement(INSERT_ACCOUNT_SQL, request.login(), unusablePassword(), createdBySuperAdmin));
        batch.add(statement(INSERT_PERSON_SQL, new GeneratedKeyReference(0), request.firstName(), request.lastName(),
            request.email()));
        if (request.sourcePersonId() != null) {
            for (String sql : MOVE_GRANTS_SQL)
                batch.add(statement(sql, new GeneratedKeyReference(1), request.sourcePersonId()));
            batch.add(statement(CLOSE_SOURCE_ACCOUNT_SQL, request.sourcePersonId()));
            batch.add(statement(REVOKE_SOURCE_SESSIONS_SQL, request.sourcePersonId()));
        }
        return batch;
    }

    /**
     * 32 random hex characters: the shape of a stored hash (char(32), NOT NULL), but the hash of nothing anybody
     * knows, so no password matches it until the member of staff sets their own through recovery.
     */
    static String unusablePassword() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static SubmitArgument statement(String sql, Object... parameters) {
        return new SubmitArgumentBuilder()
            .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
            .setStatement(sql)
            .setParameters(parameters)
            .build();
    }

    private static Future<QueryResult> read(String sql, Object... parameters) {
        return QueryService.executeQuery(new QueryArgument(
            null, DataSourceModelService.getDefaultDataSourceId(), null, null, sql, parameters, null, false, false));
    }

    private static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    private static String trimmed(Object value) {
        String s = string(value);
        if (s == null)
            return null;
        s = s.trim();
        return s.isEmpty() ? null : s;
    }
}
