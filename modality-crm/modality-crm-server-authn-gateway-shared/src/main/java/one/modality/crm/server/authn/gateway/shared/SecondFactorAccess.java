package one.modality.crm.server.authn.gateway.shared;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.Numbers;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import dev.webfx.stack.session.state.StateAccessor;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * What the account may do in the back office under "setup first" — the facts every gateway needs and must read the same
 * way: how many APPROVED second factors it holds, and which sessions may change them.
 *
 * <p>An account with no approved factor gets a setup-only session at every password sign-in, the deadline included
 * (David, 2026-11-07): refusing it left a super administrator with no device locked out. The 48-hour enrolment window
 * that used to reopen setup after the deadline therefore no longer gates anything; its rows stay as an audit.
 *
 * <h3>Why a session without an approved factor is a FRONT-OFFICE session</h3>
 *
 * <p>Under {@code required} ({@link SecondFactorPolicy#isSetupFirst}), a password sign-in of an account with no
 * approved factor — and an emailed link or code of an account that must present one — still mints a session, because
 * setting up a device and choosing a new password both need to know whose account it is. But it mints it with the
 * FRONT-OFFICE audience ({@code $aud=fo}). Every back-office guard demands {@code bo} (M1: RouteAccessGuard, the
 * super-administrator operations), so the session reaches nothing in the back office, and what it CAN reach is exactly
 * what the same person's member account reaches on the front office already. A guard that tested "has an approved
 * factor" at each back-office entry point would not do: client reads and writes are not all behind RouteAccessGuard,
 * and an audience is a fact the token carries, settled when the credential was checked.
 *
 * <p>The setup and recovery calls are not back-office guarded — they act on the caller's own account and are fenced
 * by their own proofs — so they keep working on such a session; that is the whole of what it is for.
 *
 * @author Claude Code
 */
public final class SecondFactorAccess {

    /** How long a super administrator's reopened setup lasts. */
    public static final int ENROLMENT_WINDOW_HOURS = 48;

    // Approved = what opens the back office under the current approval switch: APPROVED only while it is on, anything
    // but REJECTED while it is off — the same rule as factorOpensBackoffice, bound as approvedStatuses()
    private static final String COUNT_APPROVED_SQL = "SELECT " + approvedFactorCountSql("$1", "$2, $3");

    private static final String OPEN_WINDOW_SQL =
        "SELECT max(window_until) FROM second_factor_reset" +
        " WHERE frontend_account_id = $1 AND what = 'ENROLMENT_WINDOW' AND window_until > now()";

    // How many live PLATFORM super administrators hold an approved factor — the bootstrap test of approverStanding.
    // Platform only (V0167): only they approve, so a scoped one holding a factor must not end the bootstrap for them.
    private static final String SUPER_ADMINS_WITH_FACTOR_SQL =
        "SELECT count(DISTINCT a.id) FROM authorization_super_admin s" +
        "  JOIN person p ON p.id = s.super_admin_id JOIN frontend_account a ON a.id = p.frontend_account_id" +
        " WHERE s.organization_id IS NULL AND p.removed IS NOT TRUE AND a.disabled IS NOT TRUE AND " + approvedFactorCountSql("a.id", "$1, $2") + " > 0";

    /**
     * What a super administrator's session is worth for the second-factor operations — the ONE rule every such
     * operation (in the passkey and the TOTP gateways alike) applies, so an older endpoint cannot become the way round
     * a newer one:
     * <ul>
     *   <li>{@link #USED_FACTOR} — the session presented {@code pk} or {@code totp} ({@code auth_session.methods}): may
     *       do anything a super administrator may;</li>
     *   <li>{@link #BOOTSTRAP} — a password session while NO super administrator holds an approved factor yet: nobody
     *       could approve the first one otherwise, so it may read, and approve a SUPER ADMINISTRATOR's factor — never a
     *       staff member's, never reopen setup, never reset or revoke;</li>
     *   <li>{@link #REFUSED} — a password session once some super administrator holds a factor.</li>
     * </ul>
     */
    public enum ApproverStanding {USED_FACTOR, BOOTSTRAP, REFUSED}

    private SecondFactorAccess() {}

    /** The standing of the session {@code sessionFamilyId} — see {@link ApproverStanding}. Fails closed to REFUSED. */
    public static Future<ApproverStanding> approverStanding(String sessionFamilyId) {
        return FactorRequest.sessionMethods(sessionFamilyId).compose(methods -> {
            if (FactorRequest.includesSecondFactor(methods))
                return Future.succeededFuture(ApproverStanding.USED_FACTOR);
            Object[] statuses = approvedStatuses();
            return RawSql.query(SUPER_ADMINS_WITH_FACTOR_SQL, statuses[0], statuses[1])
                .map(result -> result.getRowCount() == 1 && intValue(result.getValue(0, 0)) == 0
                    ? ApproverStanding.BOOTSTRAP : ApproverStanding.REFUSED);
        }).otherwise(e -> ApproverStanding.REFUSED);
    }

    /** Whether {@code accountId} belongs to a live super administrator — what a BOOTSTRAP approval may decide. */
    public static Future<Boolean> isSuperAdminAccount(Object accountId) {
        return RawSql.query(SUPER_ADMIN_ACCOUNT_SQL, normaliseId(accountId))
            .map(result -> result.getRowCount() > 0)
            .otherwise(e -> false);
    }

    // A PLATFORM super administrator's account (V0167): the bootstrap exists so the first approvers can be approved
    private static final String SUPER_ADMIN_ACCOUNT_SQL =
        "SELECT 1 FROM authorization_super_admin s JOIN person p ON p.id = s.super_admin_id" +
        " WHERE s.organization_id IS NULL AND p.frontend_account_id = $1 AND p.removed IS NOT TRUE LIMIT 1";

    /**
     * The SQL expression (parenthesised) counting the approved factors of {@code account} — a placeholder or a column —
     * passkeys and authenticator app together: the one place every "approved factor" query takes its rule from.
     * {@code statuses} names the two placeholders bound to {@link #approvedStatuses()}. A TOTP counts only once
     * confirmed: an unconfirmed row is a setup in progress, not a factor.
     */
    public static String approvedFactorCountSql(String account, String statuses) {
        return "((SELECT count(*) FROM webauthn_credential c WHERE c.frontend_account_id = " + account +
               " AND c.status IN (" + statuses + "))" +
               " + (SELECT count(*) FROM totp_credential t WHERE t.frontend_account_id = " + account +
               " AND t.confirmed_at IS NOT NULL AND t.status IN (" + statuses + ")))";
    }

    /** The two statuses that count as approved under the current approval switch, for {@link #approvedFactorCountSql}. */
    public static Object[] approvedStatuses() {
        boolean approvalOn = SecondFactorPolicy.get().isFactorApprovalRequired();
        return new Object[]{"APPROVED", approvalOn ? "APPROVED" : "PENDING"};
    }

    /** Whether a factor in {@code status} opens the back office — APPROVED, or PENDING too while approval is off. */
    public static boolean opensBackoffice(String status) {
        Object[] statuses = approvedStatuses();
        return statuses[0].equals(status) || statuses[1].equals(status);
    }

    /**
     * Whether the CALLER's session was opened for the back office ({@code $aud=bo}); read it on the caller's thread,
     * before any asynchronous step. What it buys: removing a factor asks for no code, so only such a session may remove
     * one that opens the back office. A {@code bo} session of an account holding that factor has necessarily presented
     * it, whereas a front-office login, a setup-only or a recovery-only session (all {@code fo}) proves the password or
     * the mailbox at most — and stripping the factor from one would turn either into the whole back office while the
     * policy is {@code optional}.
     */
    public static boolean callerOpenedForBackoffice() {
        return Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()));
    }

    /** The account's approved factors, passkeys and authenticator app together. A database error fails the future. */
    public static Future<Integer> approvedFactorCount(Object accountId) {
        Object[] statuses = approvedStatuses();
        return RawSql.query(COUNT_APPROVED_SQL, normaliseId(accountId), statuses[0], statuses[1])
            .map(result -> result.getRowCount() == 1 ? intValue(result.getValue(0, 0)) : 0);
    }

    // V0187's creation date, as a day in the database's time zone (null for accounts created before it)
    private static final String ACCOUNT_CREATED_SQL =
        "select to_char(creation_date, 'YYYY-MM-DD') from frontend_account where id = $1";

    /**
     * The account's creation day, or null when unknown (created before V0187) or unreadable. Null gives the EARLIEST
     * deadline ({@link SecondFactorPolicy#deadlineFor}), so a read error errs towards setup, not towards grace.
     */
    public static Future<LocalDate> accountCreationDate(Object accountId) {
        return RawSql.query(ACCOUNT_CREATED_SQL, normaliseId(accountId))
            .map(result -> {
                Object value = result.getRowCount() == 1 ? result.getValue(0, 0) : null;
                return value == null ? null : LocalDate.parse(value.toString());
            })
            .otherwise(e -> null);
    }

    /** This account's set-up-by day under {@code required} ({@link SecondFactorPolicy#deadlineFor}), or null. */
    public static Future<LocalDate> deadlineOf(Object accountId) {
        SecondFactorPolicy policy = SecondFactorPolicy.get();
        if (!policy.isRequiredConfigured())
            return Future.succeededFuture(null);
        return accountCreationDate(accountId).map(policy::deadlineFor);
    }

    /**
     * Whether this account is past its deadline, so that without an approved factor it gets the setup screen only
     * (David, 2026-11-30: a grace period, then mandatory). False when {@code required} is not in force.
     */
    public static Future<Boolean> isSetupFirstFor(Object accountId) {
        SecondFactorPolicy policy = SecondFactorPolicy.get();
        if (!policy.isRequiredConfigured())
            return Future.succeededFuture(false);
        return accountCreationDate(accountId).map(policy::isSetupFirstFor);
    }

    /** When the open enrolment window closes, or null when there is none. Fails closed: an error reads as none. */
    public static Future<Instant> openEnrolmentWindowUntil(Object accountId) {
        return RawSql.query(OPEN_WINDOW_SQL, normaliseId(accountId))
            .map(result -> result.getRowCount() == 1 ? instantOf(result.getValue(0, 0)) : null)
            .otherwise(e -> null);
    }

    static Instant instantOf(Object value) {
        if (value instanceof Instant instant)
            return instant;
        if (value instanceof OffsetDateTime offset)
            return offset.toInstant();
        if (value instanceof ZonedDateTime zoned)
            return zoned.toInstant();
        if (value instanceof LocalDateTime local) // a timestamptz read back without its zone is UTC
            return local.toInstant(ZoneOffset.UTC);
        return null;
    }

    private static Object normaliseId(Object id) {
        Long normalised = Numbers.toLong(id);
        return normalised != null ? normalised : id;
    }

    private static int intValue(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }
}
