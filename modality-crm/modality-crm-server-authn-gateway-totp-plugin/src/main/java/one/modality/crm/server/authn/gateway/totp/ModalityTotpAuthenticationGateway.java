package one.modality.crm.server.authn.gateway.totp;

import one.modality.crm.server.authn.gateway.shared.EmailAddresses;
import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.json.Json;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.scheduler.Scheduler;
import dev.webfx.platform.conf.ConfigLoader;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.Strings;
import dev.webfx.stack.authn.UserClaims;
import dev.webfx.stack.authn.logout.server.LogoutPush;
import dev.webfx.stack.authn.server.gateway.spi.ServerAuthenticationGateway;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.domainmodel.DataSourceModel;
import dev.webfx.stack.orm.domainmodel.HasDataSourceModel;
import dev.webfx.stack.orm.entity.EntityList;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.push.server.PushServerService;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import dev.webfx.stack.session.token.SessionAudience;
import dev.webfx.stack.session.token.SessionMethod;
import dev.webfx.stack.session.token.AuthenticatedState;
import dev.webfx.stack.session.token.RevokedFamilies;
import dev.webfx.stack.session.token.SessionFamilyStore;
import dev.webfx.stack.session.token.SessionFamilyStoreRegistry;
import one.modality.base.shared.entities.FrontendAccount;
import one.modality.base.shared.entities.Person;
import one.modality.crm.server.authn.gateway.shared.AccountSignInRestrictionStore;
import one.modality.crm.server.authn.gateway.shared.CredentialChangeProof;
import one.modality.crm.server.authn.gateway.shared.FactorApprovalNotice;
import one.modality.crm.server.authn.gateway.shared.FactorRequest;
import one.modality.crm.server.authn.gateway.shared.PendingSecondFactor;
import one.modality.crm.server.authn.gateway.shared.PendingSecondFactorStore;
import one.modality.crm.server.authn.gateway.shared.SecondFactorAccess;
import one.modality.crm.server.authn.gateway.shared.SecondFactorAccess.ApproverStanding;
import one.modality.crm.server.authn.gateway.shared.SecondFactorAttemptLimiter;
import one.modality.crm.server.authn.gateway.shared.SecondFactorMethod;
import one.modality.crm.server.authn.gateway.shared.SecondFactorPolicy;
import one.modality.crm.server.authn.gateway.shared.SuperAdminMembership;
import one.modality.crm.shared.services.authn.AuthenticateWithTotpBackupCodeCredentials;
import one.modality.crm.shared.services.authn.AuthenticateWithTotpCredentials;
import one.modality.crm.shared.services.authn.CancelSecondFactorCredentials;
import one.modality.crm.shared.services.authn.ConfirmTotpEnrolmentCredentials;
import one.modality.crm.shared.services.authn.DecideSignInApprovalCredentials;
import one.modality.crm.shared.services.authn.ListSecondFactorsCredentials;
import one.modality.crm.shared.services.authn.ListSignInApprovalsCredentials;
import one.modality.crm.shared.services.authn.LookupSecondFactorsCredentials;
import one.modality.crm.shared.services.authn.ModalityAuthenticationI18nKeys;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;
import one.modality.crm.shared.services.authn.OpenEnrolmentWindowCredentials;
import one.modality.crm.shared.services.authn.BlockAccountCredentials;
import one.modality.crm.shared.services.authn.EndSessionsCredentials;
import one.modality.crm.shared.services.authn.ListLiveSessionsCredentials;
import one.modality.crm.shared.services.authn.ListSecurityEventsCredentials;
import one.modality.crm.shared.services.authn.ListSignInRosterCredentials;
import one.modality.crm.shared.services.authn.SetDeviceEmailsCredentials;
import one.modality.crm.shared.services.authn.UnblockAccountCredentials;
import one.modality.crm.shared.services.authn.ProveExistingFactorCredentials;
import one.modality.crm.shared.services.authn.RegenerateTotpBackupCodesCredentials;
import one.modality.crm.shared.services.authn.RemoveTotpCredentials;
import one.modality.crm.shared.services.authn.ResetSecondFactorCredentials;
import one.modality.crm.shared.services.authn.SecondFactorCoverageCredentials;
import one.modality.crm.shared.services.authn.SecondFactorStatusCredentials;
import one.modality.crm.shared.services.authn.StartTotpEnrolmentCredentials;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The TOTP second factor: the code step of a back-office login, and the self-service enrolment and
 * management that stand behind it.
 *
 * <p><b>This gateway never logs anybody in on its own.</b> Every login path here starts from a
 * pending entry that the password step left in {@link PendingSecondFactorStore} under this page's
 * {@code runId} — the password has already been proved. A code with no pending entry is refused
 * like any other failure, so nothing here is a way into an account without the password. And the
 * entry must have advertised {@link SecondFactorMethod#TOTP}: this gateway satisfies the step only
 * for logins that were asked for ITS factor, never for one enrolled in somebody else's.
 *
 * <p><b>Two generic errors on the login path, and neither names an account.</b> Wrong code, replayed
 * code, an account with no confirmed factor and a secret that will not decrypt answer
 * {@code AuthnSecondFactorCodeError}; a runId with no entry — absent, expired, or out of attempts —
 * answers {@code AuthnSecondFactorAttemptsExceededError}, because the store cannot tell those three
 * apart and "start again from the password" is the true instruction for all of them. An account
 * inside its {@link SecondFactorAttemptLimiter} lockout answers with the same key, where that
 * instruction is incomplete rather than untrue — starting again is exactly right, once the window
 * has passed. Telling any of them apart would disclose nothing anyway: the request names no account,
 * and a runId is the caller's own. The management path has its own generic {@code AuthnTotpEnrolmentError}. Reasons go to the
 * log, and the log carries row, person and account ids ONLY: never a code, never a secret, never a
 * username or an email.
 *
 * <p><b>Abuse controls.</b> The per-{@code runId} attempt is spent BEFORE anything is verified, so a
 * caller who floods still pays for every try; the per-account cap
 * ({@link SecondFactorAttemptLimiter}) spans runIds, so restarting from the password does not
 * refresh the budget; {@code last_used_step} refuses a step that was already accepted, which is
 * what closes the ±1 drift window against replay; and the pending entry is released to exactly one
 * caller ({@link PendingSecondFactorStore#consumeAfterSuccess}), so one password plus one correct
 * code is worth exactly one session however many requests carry it.
 *
 * <p><b>Two super-administrator operations, and they answer like everything else here.</b> The
 * lookup ({@code LookupSecondFactorsCredentials}) says what one account is carrying; the reset
 * ({@code ResetSecondFactorCredentials}) clears it. Both re-check membership on every call — never
 * an operation code, never a grant the client pushed — and both refuse everyone else with the same
 * generic management error the rest of that path uses, so the lookup cannot become an
 * account-exists oracle for anyone who is not a super administrator. The lookup matches one exact
 * address and never a prefix, so it cannot be walked across the member table either. Its reply
 * carries an email and a name; neither ever reaches a log line, here or anywhere.
 *
 * <p><b>Inert without a key.</b> {@link TotpKeys} decides that. Enrolment is then refused, and
 * {@link TotpSecondFactorVerifier} reports accounts that hold a row as ENROLLED so their logins are
 * refused rather than downgraded. Backup codes keep working in that state — they are hashed, not
 * encrypted — which is deliberate: the people locked out by a lost key are exactly the ones holding
 * a sheet of codes.
 *
 * @author Claude Code
 */
public final class ModalityTotpAuthenticationGateway implements ServerAuthenticationGateway, HasDataSourceModel {

    private static final String CONFIG_PATH = "modality.crm.server.authn.totp";
    private static final String LOG_PREFIX = "[totp] ";
    /** What the authenticator app shows above the code, and the {@code otpauth://} issuer. */
    private static final String ISSUER = "KBS3";
    private static final int MAX_LABEL_LENGTH = 64;   // totp_credential.label
    private static final int MAX_NOTE_LENGTH = 256;   // second_factor_reset.note
    /** What a super-administrator reset may clear — {@code PASSKEY} belongs to the WebAuthn gateway. */
    private static final String WHAT_TOTP = "TOTP";
    private static final String WHAT_BACKUP_CODES = "BACKUP_CODES";

    // The two super-administrator lookup queries differ only in the WHERE clause between these, and
    // share them so they cannot drift into selecting different fields or breaking a tie differently.
    // The ordering is the magic-link resolution's: live rows before removed ones, the account owner
    // before other members of it, then the lowest id. TWO rows, not one: the second is what makes an
    // address that is on more than one account answerable as ambiguous rather than guessable.
    private static final String LOOKUP_SELECT =
        "select firstName,lastName,frontendAccount.(id,username,backoffice,disabled) from Person p where ";
    private static final String LOOKUP_ORDER = " order by p.removed, p.owner desc, p.id limit 2";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final DataSourceModel dataSourceModel;
    private final TotpCredentialStore credentialStore = new TotpCredentialStore();
    private final SignInApprovals signInApprovals = new SignInApprovals(credentialStore);
    private final SignInSecurityBoard securityBoard = new SignInSecurityBoard(signInApprovals);

    public ModalityTotpAuthenticationGateway() {
        this(DataSourceModelService.getDefaultDataSourceModel());
    }

    public ModalityTotpAuthenticationGateway(DataSourceModel dataSourceModel) {
        this.dataSourceModel = dataSourceModel;
    }

    @Override
    public DataSourceModel getDataSourceModel() {
        return dataSourceModel;
    }

    private static final long SETUP_FIRST_SWEEP_PERIOD_MILLIS = 60 * 60 * 1000;

    @Override
    public void boot() {
        ConfigLoader.onConfigLoaded(CONFIG_PATH, TotpKeys::initFromConfig);
        SecondFactorPolicy.onLoaded(policy -> {
            // The request context (IP, place, browser) is kept 90 days at most — cleared at every boot as well as at
            // every decision, so it ages out even where nobody decides anything (staging, local)
            signInApprovals.clearOldContext();
            // Setup first: once an account is past its deadline under `required`, none of its back-office sessions may
            // stand on fewer factors than the rules now demand — see SignInApprovals.sweepUnprovenBackofficeSessions.
            // Deadlines pass with no deploy and no config load (a grace period ends at midnight, David 2026-11-30),
            // so the sweep also runs every hour; it is idempotent and quiet when nothing is due.
            if (policy.isRequiredConfigured()) {
                signInApprovals.sweepUnprovenBackofficeSessions();
                signInApprovals.warnSuperAdminsWithoutFactor();
            }
        });
        Scheduler.schedulePeriodic(SETUP_FIRST_SWEEP_PERIOD_MILLIS, signInApprovals::sweepUnprovenBackofficeSessions);
    }

    // ===== authenticate path (the second step of a login whose password already passed) ==========

    @Override
    public boolean acceptsUserCredentials(Object userCredentials) {
        return userCredentials instanceof AuthenticateWithTotpCredentials
               || userCredentials instanceof AuthenticateWithTotpBackupCodeCredentials
               || userCredentials instanceof CancelSecondFactorCredentials;
    }

    @Override
    public Future<?> authenticate(Object credentials) {
        // Read at method entry, before the first async hop wipes the thread local. runId is the key
        // of the pending entry the password step left — per page, not per socket, so a reconnect
        // finishes the login and a reload simply starts it again.
        String runId = ThreadLocalStateHolder.getRunId();
        if (credentials instanceof CancelSecondFactorCredentials) {
            // The user backed out. Nothing to report: the entry either existed and is gone, or never did.
            if (runId != null)
                PendingSecondFactorStore.getInstance().drop(runId);
            return Future.succeededFuture();
        }
        if (runId == null)
            return codeFailure();
        // The attempt is spent FIRST, before a single byte is verified: a caller who hangs up
        // mid-verification, or who floods, still pays for the try. Null means there is no entry for
        // this runId, it has expired, or its five attempts are gone — one answer for all three, so
        // none of them confirms the others.
        //
        // The entry to verify against is the one recordAttempt HANDS BACK. The store keeps a spent
        // entry rather than deleting it as it charges the last attempt, so a CORRECT fifth code is
        // still completed ("five attempts means five") and the zero balance is what refuses a sixth.
        PendingSecondFactor entry = PendingSecondFactorStore.getInstance().recordAttempt(runId);
        if (entry == null)
            return attemptsExceededFailure();
        // The per-account cap is consulted BEFORE the code is looked at, which is the only place it
        // can bound anything: the runId budget is the caller's own to reset (new runId, password
        // step again, five more guesses), so without this a guesser who holds the password is
        // limited by the network rather than by us — and three chances in a million per try is a
        // back-office session within hours at that rate. Refused unlooked-at, for a correct code as
        // well as a wrong one; the attempt above is still charged, so this cannot be probed for free.
        // Normalised here and everywhere else this class touches the limiter, so the key it counts a
        // failure under is the key it is later asked about.
        Object cappedAccountId = TotpCredentialStore.normaliseId(entry.accountId());
        if (SecondFactorAttemptLimiter.isLockedOut(cappedAccountId)) {
            Console.log(LOG_PREFIX + "Attempt refused for account " + cappedAccountId
                        + ": too many recent failures on this account");
            return attemptsExceededFailure();
        }
        // THE FACTOR MUST BE ONE THIS LOGIN ADVERTISED. The password step asked every registered
        // verifier what the account holds and stored the answer in the entry; this gateway may only
        // satisfy the step when its own method is in that list. Inert today — TOTP is the only
        // registered verifier, so the list is ["totp"] or empty — and the whole of the cross-factor
        // guard the day a second one exists: without it, an account enrolled in that other factor
        // would be signed in by a TOTP row nothing asked it for, which is the step inverted.
        // A backup code is checked against "totp" rather than a code of its own: it is the TOTP
        // factor's recovery, so it is offered exactly when that factor is, and an account
        // advertising some other factor must not be able to fall back onto this one's sheet.
        // Not charged to the per-account budget — this is a malformed login, not a guess at a code,
        // and charging it would let one client lock an account out of signing in. The runId attempt
        // above is still spent.
        String attemptedMethod = credentials instanceof AuthenticateWithTotpBackupCodeCredentials
            ? SecondFactorMethod.TOTP_BACKUP : SecondFactorMethod.TOTP;
        List<String> advertisedMethods = entry.methods();
        if (advertisedMethods == null || !advertisedMethods.contains(SecondFactorMethod.TOTP)) {
            Console.log(LOG_PREFIX + "Attempt refused for account " + cappedAccountId + ": this login advertised ["
                        + (advertisedMethods == null ? "" : String.join(",", advertisedMethods))
                        + "] and " + attemptedMethod + " was attempted");
            return codeFailure();
        }
        if (credentials instanceof AuthenticateWithTotpCredentials cred)
            return authenticateWithTotp(runId, entry, cred.code());
        if (credentials instanceof AuthenticateWithTotpBackupCodeCredentials cred)
            return authenticateWithBackupCode(runId, entry, cred.code());
        return Future.failedFuture("[%s] requires a TOTP credentials argument".formatted(getClass().getSimpleName()));
    }

    private Future<?> authenticateWithTotp(String runId, PendingSecondFactor entry, String code) {
        Object accountId = TotpCredentialStore.normaliseId(entry.accountId());
        if (Strings.isEmpty(code))
            return failedAttempt(accountId);
        TotpSecretCipher cipher = TotpKeys.cipher();
        if (cipher == null) {
            // Loud, because nothing else will say why every code in the building stopped working.
            // Not an attempt against the account, so the per-account budget is left alone.
            Console.log(LOG_PREFIX + "🛑 Code refused for account " + accountId + ": no encryption key configured");
            return codeFailure();
        }
        return credentialStore.findByAccount(accountId).compose(row -> {
            if (row == null || !row.isConfirmed() || !SecondFactorPolicy.get().factorOpensBackoffice(row.status())) {
                Console.log(LOG_PREFIX + "Code refused for account " + accountId + ": no confirmed, approved TOTP factor");
                return failedAttempt(accountId);
            }
            byte[] secret = cipher.decrypt(row.secretEnc(), accountId);
            if (secret == null) {
                Console.log(LOG_PREFIX + "🛑 TOTP row " + row.id() + " will not decrypt (written by key " + row.keyId()
                            + ") — wrong key, or a row moved between accounts");
                // NOT charged to the account, for the same reason as the missing key above: this is
                // the server's fault, not a guess, and the per-account budget now LOCKS the account
                // out for fifteen minutes when it runs out. Charging here would mean a key rotation
                // that left rows behind also shut the owner out of the backup codes — the one path
                // that is supposed to survive exactly this. The runId attempt is still spent.
                return codeFailure();
            }
            long step = Totp.matchingStep(secret, code, System.currentTimeMillis() / 1000);
            if (step < 0)
                return failedAttempt(accountId);
            // The replay guard is part of verifying, not an afterthought: the ±1 drift window is
            // exactly the room a relay proxy has, and a step already accepted must never be a login.
            return credentialStore.recordUse(row.id(), step).compose(accepted -> {
                if (!Boolean.TRUE.equals(accepted)) {
                    Console.log(LOG_PREFIX + "Replayed step refused on TOTP row " + row.id());
                    return failedAttempt(accountId);
                }
                return completeLogin(runId, entry, accountId, true);
            });
        });
    }

    private Future<?> authenticateWithBackupCode(String runId, PendingSecondFactor entry, String code) {
        Object accountId = TotpCredentialStore.normaliseId(entry.accountId());
        if (Strings.isEmpty(code))
            return failedAttempt(accountId);
        // No key needed: codes are salted hashes, so the everyday recovery path survives a lost
        // encryption key — which is when it is needed most.
        return credentialStore.consumeUnused(accountId, code).compose(consumed -> {
            if (!Boolean.TRUE.equals(consumed))
                return failedAttempt(accountId);
            Console.log(LOG_PREFIX + "Backup code consumed for account " + accountId);
            // The code is spent at this point whether or not the mint below goes through: if the
            // pending login was consumed, dropped or expired while this ran, the sheet has lost a
            // code and the login is refused. That is the fail-closed direction and it costs one of
            // ten codes; the alternative — minting on a login the store no longer holds — is a
            // session nothing released.
            return completeLogin(runId, entry, accountId, false)
                // The identity has been pushed by this point, so the login has HAPPENED. A failure
                // of the count below must not turn it into a reported failure — the caller would
                // show a sign-in error to somebody who is signed in. Unknown drops the field.
                .compose(ignored -> credentialStore.countUnused(accountId)
                    .otherwise(e -> {
                        Console.log(LOG_PREFIX + "Backup code count failed after a successful login for account "
                                    + accountId + " (" + e.getMessage() + ")");
                        return -1;
                    }))
                .map(left -> {
                    // Tells the owner how many codes are left, so they can regenerate before
                    // running out.
                    AstObject response = AST.createObject();
                    if (left >= 0)
                        response.set("backupCodesLeft", left);
                    return Json.formatObject(response);
                });
        });
    }

    /**
     * Consumes the pending entry and mints the session — the only place in this plugin where an
     * identity comes into existence, and only ever with the account the PASSWORD step named.
     *
     * <p>The consume is the gate, not a tidy-up: the store hands the entry to exactly ONE caller, so
     * a correct code that arrives twice — a double-submit, a replayed request, the same still-valid
     * code inside one 30-second step — mints once and is refused the second time.
     *
     * <p><b>And the released entry must be the same login that was verified.</b> {@code runId} is the
     * client's own string and {@link PendingSecondFactorStore#put} REPLACES on it, so a password step
     * for a different account can land on this runId while the code above is in its database round
     * trips. Minting whatever the store holds at that instant would sign the caller in as that other
     * account on a factor it never presented — the whole point of the step, inverted — so the account
     * is compared and a mismatch mints nothing. What is then minted is {@code verified}: the login
     * whose factor actually passed, never the one that merely arrived last.
     *
     * @param verified  the pending login {@code recordAttempt} handed back and whose factor has just
     *                  been proved
     * @param accountId {@code verified}'s account, normalised — what the verification ran against
     * @param withDevice {@code true} for a code from the app, {@code false} for a backup code — only the first proves a device
     */
    private Future<Void> completeLogin(String runId, PendingSecondFactor verified, Object accountId, boolean withDevice) {
        PendingSecondFactor released = PendingSecondFactorStore.getInstance().consumeAfterSuccess(runId);
        if (released == null) {
            // Nothing left to mint FOR: another request already completed this login, the user
            // cancelled it, or it expired while the code was being verified. Not counted against the
            // account — the code was right; it simply arrived second.
            Console.log(LOG_PREFIX + "Correct factor for account " + accountId
                        + " arrived with no pending login left (already completed, cancelled or expired) — not minting");
            return codeFailure();
        }
        Object releasedAccountId = TotpCredentialStore.normaliseId(released.accountId());
        if (!Objects.equals(releasedAccountId, accountId)) {
            // Account ids only. Both logins now restart from their password, which is the safe end
            // for both: nothing is minted for either.
            Console.log(LOG_PREFIX + "🛑 The pending login on this runId changed account between the attempt and its"
                        + " completion (verified " + accountId + ", found " + releasedAccountId + ") — not minting");
            return codeFailure();
        }
        SecondFactorAttemptLimiter.clear(accountId);
        // Password plus an approved code from the app: for five minutes this tab may add another device without waiting
        // for a super administrator (CredentialChangeProof). NOT after a backup code: the sheet is the recovery path of a
        // LOST device, the same reason the step-up refuses it — a device added after one goes to the approval queue.
        if (withDevice)
            CredentialChangeProof.noteStrongFactorProved(runId, accountId);
        // The session tier comes from the flag the PASSWORD step captured and stored in the entry:
        // by now the thread-local has been restored by the database round trips above, so reading it
        // here would answer "front office" for every login (the webauthn gateway's note).
        ModalityUserPrincipal principal = new ModalityUserPrincipal(verified.personId(), verified.accountId());
        // `pwd,totp` — both. Same certainty about the password as the webauthn gateway's completion: the
        // entry this released was created by the password step, and nothing else creates one.
        return AuthenticatedState.createFor(principal, verified.backoffice(),
                SessionAudience.ofBackofficeFlag(verified.backoffice()),
                SessionMethod.of(SessionMethod.PASSWORD, SessionMethod.TOTP))
            .compose(authenticatedState -> PushServerService.pushState(authenticatedState, runId));
    }

    /**
     * One failed try: spends the per-account budget and answers the generic code error, or
     * AttemptsExceeded once the budget is gone. The cap spans runIds, so restarting the login from
     * the password does not refresh it.
     */
    private static <T> Future<T> failedAttempt(Object accountId) {
        return SecondFactorAttemptLimiter.tryConsumeFailure(accountId) ? codeFailure() : attemptsExceededFailure();
    }

    // ===== updateCredentials path (enrolment, management, super-administrator reset) ==============

    @Override
    public boolean acceptsUpdateCredentialsArgument(Object updateCredentialsArgument) {
        return updateCredentialsArgument instanceof StartTotpEnrolmentCredentials
               || updateCredentialsArgument instanceof ConfirmTotpEnrolmentCredentials
               || updateCredentialsArgument instanceof ListSecondFactorsCredentials
               || updateCredentialsArgument instanceof RemoveTotpCredentials
               || updateCredentialsArgument instanceof RegenerateTotpBackupCodesCredentials
               || updateCredentialsArgument instanceof ResetSecondFactorCredentials
               || updateCredentialsArgument instanceof LookupSecondFactorsCredentials
               || updateCredentialsArgument instanceof SecondFactorStatusCredentials
               || updateCredentialsArgument instanceof ProveExistingFactorCredentials
               || updateCredentialsArgument instanceof ListSignInApprovalsCredentials
               || updateCredentialsArgument instanceof DecideSignInApprovalCredentials
               || updateCredentialsArgument instanceof SecondFactorCoverageCredentials
               || updateCredentialsArgument instanceof OpenEnrolmentWindowCredentials
               || isSignInSecurityOperation(updateCredentialsArgument);
    }

    /** The super administrators' Sign-in security page (SignInSecurityBoard): its reads and its controls. */
    private static boolean isSignInSecurityOperation(Object updateCredentialsArgument) {
        return updateCredentialsArgument instanceof ListSignInRosterCredentials
               || updateCredentialsArgument instanceof ListLiveSessionsCredentials
               || updateCredentialsArgument instanceof ListSecurityEventsCredentials
               || updateCredentialsArgument instanceof EndSessionsCredentials
               || updateCredentialsArgument instanceof BlockAccountCredentials
               || updateCredentialsArgument instanceof UnblockAccountCredentials
               || updateCredentialsArgument instanceof SetDeviceEmailsCredentials;
    }

    @Override
    public Future<?> updateCredentials(Object updateCredentialsArgument) {
        if (!acceptsUpdateCredentialsArgument(updateCredentialsArgument))
            return Future.failedFuture(getClass().getSimpleName() + ".updateCredentials() requires a TOTP credentials argument");
        // Enrolment and management require a real logged-in account. A support view is a member of
        // staff looking at a customer's account: letting one plant its OWN second factor there — or
        // list, remove or regenerate the customer's — is exactly the transferable-credential hole the
        // support view mechanism exists to close, so the refusal is blanket. Guests carry a different
        // principal type and are refused by the same check.
        Object userId = ThreadLocalStateHolder.getUserId();
        if (!(userId instanceof ModalityUserPrincipal principal) || principal.isSupportView()) {
            // THE ONE BRANCH HERE THAT RETURNED WITHOUT SAYING WHY, which left its refusals
            // indistinguishable in the log from a real enrolment failure — everything else in this file
            // logs its reason. Three prod censuses running (18, 20 and 22 Nov 2026) spent a detour on
            // AuthnTotpEnrolmentError lines that were not enrolments at all: every one paired, within the
            // same millisecond, with a verifyAuthenticated failure on LOGOUT_USER_ID. That is the back
            // office calling getSecondFactorStatus on a session the server has already ended. Routine, and
            // worth one line that says so.
            //
            // The two cases are logged apart because they mean opposite things. No principal names nobody,
            // so it costs no identifier and is the common, boring one. A support view names the staff
            // account — ids only, this file's convention — and is the case actually worth reading: a
            // support view asking to START an enrolment is the transferable-credential hole this check
            // exists to close, not a stale tab. Naming the argument type is what separates them at a
            // glance, since a status read and an enrolment arrive at the same refusal.
            //
            // The refusal itself stays generic. A caller learns nothing new here, which is the point:
            // the reason goes to the log, never to the client.
            String asked = updateCredentialsArgument.getClass().getSimpleName();
            if (userId instanceof ModalityUserPrincipal supportView)
                Console.log(LOG_PREFIX + "🛑 Refused " + asked + " for a SUPPORT VIEW on account "
                            + TotpCredentialStore.normaliseId(supportView.getUserAccountId()));
            else
                Console.log(LOG_PREFIX + "Refused " + asked + ": no signed-in account on this session"
                            + " — a client asking after its session ended, not a failed enrolment");
            return enrolmentFailure();
        }
        Object accountId = TotpCredentialStore.normaliseId(principal.getUserAccountId());
        if (updateCredentialsArgument instanceof StartTotpEnrolmentCredentials cred)
            return startEnrolment(principal, accountId, cred);
        // The caller's own standing (setup screen, recovery screen); read on this thread — see SignInApprovals
        if (updateCredentialsArgument instanceof SecondFactorStatusCredentials)
            return signInApprovals.statusJson(accountId);
        if (updateCredentialsArgument instanceof ProveExistingFactorCredentials cred)
            return proveExistingFactor(accountId, cred.code());
        if (updateCredentialsArgument instanceof ConfirmTotpEnrolmentCredentials cred)
            return confirmEnrolment(accountId, cred.code());
        if (updateCredentialsArgument instanceof ListSecondFactorsCredentials)
            return listSecondFactorsJson(accountId);
        if (updateCredentialsArgument instanceof RemoveTotpCredentials cred)
            return removeTotp(accountId, cred.totpId());
        if (updateCredentialsArgument instanceof RegenerateTotpBackupCodesCredentials cred)
            return regenerateBackupCodes(accountId, cred.code());
        // Re-checked as a super administrator on EVERY call, never trusted from the client's grant
        // push, and never delegable through an operation code. The check runs BEFORE the argument is
        // used for anything, so a caller who is not one cannot tell the two apart by how long the
        // refusal took, nor which one they sent.
        if (updateCredentialsArgument instanceof ResetSecondFactorCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : resetSecondFactor(principal, accountId, cred.accountId(), cred.what(), cred.note()));
        if (updateCredentialsArgument instanceof LookupSecondFactorsCredentials cred)
            return requireSuperAdmin(principal).compose(ignored ->
                lookupSecondFactors(principal, cred.email()));
        // The approval queue for BOTH factors, the dashboard's coverage card and the 48-hour enrolment window — the
        // same super-administrator fence as above, on every call
        if (updateCredentialsArgument instanceof ListSignInApprovalsCredentials)
            return requireSuperAdmin(principal).compose(ignored -> signInApprovals.listJson(accountId));
        // Deciding is open to a BOOTSTRAP session only for a super administrator's own-kind request (SignInApprovals
        // checks the target): the two-person rule must not rest on a super administrator's password
        if (updateCredentialsArgument instanceof DecideSignInApprovalCredentials cred)
            return requireSuperAdmin(principal)
                .compose(standing -> signInApprovals.decide(principal, accountId, standing,
                    cred.kind(), cred.id(), Boolean.TRUE.equals(cred.approve()), Boolean.TRUE.equals(cred.lockAccount())));
        if (updateCredentialsArgument instanceof SecondFactorCoverageCredentials)
            return requireSuperAdmin(principal).compose(ignored -> signInApprovals.coverageJson());
        if (updateCredentialsArgument instanceof OpenEnrolmentWindowCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : signInApprovals.openWindow(principal, accountId, cred.accountId(), cred.note()));
        // The Sign-in security page: reads behind the same super-administrator fence, writes behind a session that
        // presented a second factor as well (the reset's rule) — signing someone out or blocking them is a decision
        // about somebody else's access, never to rest on a password
        if (updateCredentialsArgument instanceof ListSignInRosterCredentials)
            return requireSuperAdmin(principal).compose(ignored -> securityBoard.rosterJson());
        if (updateCredentialsArgument instanceof ListLiveSessionsCredentials) {
            // Read here, on the caller's thread: the listing marks the caller's own session
            String ownFamilyId = StateAccessor.getSessionFamilyId(ThreadLocalStateHolder.getThreadLocalState());
            return requireSuperAdmin(principal).compose(ignored -> securityBoard.liveSessionsJson(ownFamilyId));
        }
        if (updateCredentialsArgument instanceof ListSecurityEventsCredentials)
            return requireSuperAdmin(principal).compose(ignored -> securityBoard.eventsJson());
        if (updateCredentialsArgument instanceof EndSessionsCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : securityBoard.endSessions(principal, accountId, cred.accountId(), cred.sessionId(), cred.note()));
        if (updateCredentialsArgument instanceof BlockAccountCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : securityBoard.block(principal, accountId, cred.accountId(), cred.note()));
        if (updateCredentialsArgument instanceof UnblockAccountCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : securityBoard.unblock(principal, accountId, cred.accountId(), cred.note()));
        // Who hears about new devices is part of the approval's safety: same session rule as the decisions themselves
        if (updateCredentialsArgument instanceof SetDeviceEmailsCredentials cred)
            return requireSuperAdmin(principal).compose(standing -> standing != ApproverStanding.USED_FACTOR
                ? notPermittedWithoutFactor()
                : securityBoard.setDeviceEmails(principal, cred.accountId(), cred.enabled()));
        // Unreachable while acceptsUpdateCredentialsArgument and this chain list the same types —
        // this arm is what keeps a future type from becoming a ClassCastException
        return enrolmentFailure();
    }

    /**
     * Mints a secret, stores it encrypted and UNCONFIRMED, and hands back the URI and the base32
     * text. Unconfirmed is the whole point: a mistyped secret must fail at the next step, not at
     * the owner's next login.
     */
    private Future<?> startEnrolment(ModalityUserPrincipal principal, Object accountId, StartTotpEnrolmentCredentials credentials) {
        TotpSecretCipher cipher = TotpKeys.cipher();
        if (cipher == null) {
            Console.log(LOG_PREFIX + "🛑 Enrolment refused for account " + accountId + ": no encryption key configured");
            return enrolmentFailure();
        }
        String label = credentials.label();
        // Captured before the async hop, like every other gateway does
        boolean isBackoffice = ThreadLocalStateHolder.isBackoffice();
        // The approval rule and the approver's context (FactorRequest), read on this thread
        FactorRequest.Captured captured = FactorRequest.capture(accountId);
        // No authenticator app until the session proves it may add one — the passkey's rule, which this path lacked
        // until V0155: the current password, a password or passkey sign-in minutes old, or a recovery window. A
        // session alone (a laptop left open) must not plant a factor of its own. Its refusal passes through unchanged
        // so the client can ask for the password and retry. Started here, on the caller's thread.
        Future<Void> proved = CredentialChangeProof.require(credentials.currentPassword(), dataSourceModel);
        // No deadline check: under setup-first an account without a device may always add one (David, 2026-11-07) —
        // as a first factor it waits for a super administrator, whom `required` makes mandatory.
        // Independent reads (both key on ids already at hand) — run them together. The person query
        // carries the same fences as getUserClaims: the session's person must still exist on that
        // account, and the account must still be allowed on this app.
        return proved.compose(ignoredProof -> Future.all(
            EntityStore.create(dataSourceModel)
                .<Person>executeQuery("select frontendAccount.username from Person where id=$1 and frontendAccount.(id=$2 and !disabled and ($3=false or backoffice))",
                    principal.getUserPersonId(), accountId, isBackoffice),
            credentialStore.findByAccount(accountId),
            FactorRequest.resolve(captured, credentials.deviceInfo())
        )).compose(compositeFuture -> {
            List<Person> persons = compositeFuture.resultAt(0);
            TotpCredentialStore.TotpRow existing = compositeFuture.resultAt(1);
            FactorRequest.Resolved request = compositeFuture.resultAt(2);
            if (persons.size() != 1)
                return enrolmentFailure();
            // A confirmed row blocks, a REJECTED one included: the rejection stays on record until a super administrator
            // resets it (see TotpCredentialStore.DELETE_UNCONFIRMED_SQL)
            if (existing != null && existing.isConfirmed()) {
                // One TOTP per account: replacing a confirmed factor goes through remove first, and
                // the new one then needs the password like any device (and, as a first factor, approval).
                Console.log(LOG_PREFIX + "Enrolment refused for account " + accountId + ": a confirmed factor already exists");
                return enrolmentFailure();
            }
            String username = persons.get(0).evaluate("frontendAccount.username");
            byte[] secret = new byte[Totp.SECRET_BYTES];
            SECURE_RANDOM.nextBytes(secret);
            String secretEnc = cipher.encrypt(secret, accountId);
            if (secretEnc == null)
                return enrolmentFailure();
            // The secret is in the reply by necessity — the owner has to type or scan it — so
            // wiping the array here would be theatre. What matters is that it is encrypted at rest
            // and that nothing on this path logs it.
            String base32Secret = Totp.base32Encode(secret);
            return credentialStore.insertUnconfirmed(accountId, secretEnc, cipher.keyId(), sanitizeLabel(label), request)
                .map(ignored -> {
                    AstObject response = AST.createObject();
                    response.set("otpauthUri", otpauthUri(username, base32Secret));
                    response.set("secret", base32Secret);
                    response.set("issuer", ISSUER);
                    response.set("username", username);
                    return Json.formatObject(response);
                });
        });
    }

    /**
     * Turns an unconfirmed row into a factor: one correct code, then the backup codes, shown once
     * and never again.
     *
     * <p>The order is confirm → generate → reply, and every step after the confirm is defensive by
     * design. Once the row is confirmed the enrolment HAS happened and its owner's next back-office
     * login will ask for the code, so no later step may report it as a failure; and the ten codes
     * live in this one reply and nowhere else in readable form, so no later step may lose them
     * either. A failed enrolment must therefore fail BEFORE the confirm, never after it.
     */
    private Future<?> confirmEnrolment(Object accountId, String code) {
        // Where the confirmation came from, for the super administrators' notice — read on this thread
        FactorRequest.Captured captured = FactorRequest.capture(accountId);
        // Whose other sessions end if this becomes a new login's first device — read here, for the same reason
        Object sessionPrincipal = StateAccessor.getUserId(ThreadLocalStateHolder.getThreadLocalState());
        TotpSecretCipher cipher = TotpKeys.cipher();
        if (cipher == null) {
            Console.log(LOG_PREFIX + "🛑 Confirmation refused for account " + accountId + ": no encryption key configured");
            return enrolmentFailure();
        }
        return credentialStore.findByAccount(accountId).compose(startedRow -> {
            if (startedRow == null || startedRow.isConfirmed())
                return enrolmentFailure();
            return verifyFreshCode(startedRow, accountId, cipher, code).compose(verified -> {
                if (!Boolean.TRUE.equals(verified))
                    return enrolmentFailure();
                return stillFirstOfNewLogin(startedRow, accountId, captured);
            }).compose(row -> {
                return credentialStore.confirm(row.id(), accountId).compose(confirmed -> {
                    if (!Boolean.TRUE.equals(confirmed))
                        return enrolmentFailure();
                    Console.log(LOG_PREFIX + "TOTP row " + row.id() + " confirmed for account " + accountId
                                + " (" + row.status() + ")");
                    // Confirmed is when it becomes a request: tell the super administrators if it waits for them, and
                    // its owner either way. The context was stored with the row at the start of the setup.
                    FactorRequest.resolve(captured, null).onSuccess(context ->
                        FactorApprovalNotice.factorAdded(accountId, FactorApprovalNotice.KIND_TOTP, row.label(), null,
                            new FactorRequest.Resolved(row.status(), row.approvalKind(), context.ip(), context.location(),
                                row.requestUserAgent(), context.signInMethod())));
                    // A new login's first device, approved at once: no session opened before it — password only, maybe
                    // somebody else's — may outlive it, as when a super administrator approves a first device. Not
                    // awaited: the backup codes below must reach the reply whatever happens to it, and it never fails.
                    if (FactorRequest.STATUS_APPROVED.equals(row.status()) && FactorRequest.KIND_NEW_LOGIN.equals(row.approvalKind()))
                        endOtherSessions(sessionPrincipal, captured.sessionFamilyId(), accountId);
                    List<String> codes = BackupCodes.generate();
                    return credentialStore.insertGeneration(accountId, codes)
                        .map(generation -> codes)
                        // The factor is ALREADY confirmed by the time this runs, so a failure here
                        // must not be reported as a failed enrolment: its owner would believe they
                        // had not enrolled while their next back-office login asks for the code.
                        // Answer with the factor and no codes — the profile page's regenerate is
                        // the way back — and say so in the log.
                        .otherwise(e -> {
                            Console.log(LOG_PREFIX + "🛑 Backup codes could not be stored for account " + accountId
                                        + " (" + e.getMessage() + ") — the factor IS confirmed; its owner must regenerate");
                            return List.<String>of();
                        })
                        // Re-read so the reply carries the confirmed timestamp the database wrote —
                        // and guarded for the same reason as the insert above, which is the stronger
                        // one here: THE CODES ARE IN THIS REPLY AND ARE SHOWN EXACTLY ONCE. An
                        // unguarded echo would fail the whole future on a pool timeout, so its owner
                        // would read "could not be set up" for a factor that IS set up and would
                        // never see the ten codes that already exist in the database. Null drops the
                        // key (totpJson below), and the client tolerates its absence — the factor is
                        // the profile page's next listing away, the codes are not.
                        .compose(shownCodes -> credentialStore.findByAccount(accountId)
                            .otherwise(e -> {
                                Console.log(LOG_PREFIX + "🛑 The confirmed TOTP row could not be re-read for account "
                                            + accountId + " (" + e.getMessage() + ") — the factor IS confirmed;"
                                            + " replying with the backup codes and no factor detail");
                                return null;
                            })
                            .map(confirmedRow -> {
                                AstObject response = AST.createObject();
                                AstArray codesArray = AST.createArray();
                                for (String plainCode : shownCodes)
                                    codesArray.push(BackupCodes.format(plainCode));
                                response.setArray("codes", codesArray);
                                AstObject totp = totpJson(confirmedRow);
                                if (totp != null)
                                    response.setObject("totp", totp);
                                response.set("backupCodesLeft", shownCodes.size());
                                // The factor's approval state, so the client says "waiting for approval" or "ready"
                                response.set("status", row.status());
                                return Json.formatObject(response);
                            }));
                });
            });
        });
    }

    /**
     * An app set up as a new login's first device ({@code NEW_LOGIN}, decided when the setup started) is decided again
     * at the confirmation, which may come later: if the login's window has closed meanwhile, or another device appeared
     * (a passkey added in between), the row goes back to waiting for a super administrator, with the context of this
     * confirmation for the approver. Any other row is returned as it is.
     */
    private Future<TotpCredentialStore.TotpRow> stillFirstOfNewLogin(TotpCredentialStore.TotpRow row, Object accountId,
                                                                     FactorRequest.Captured captured) {
        if (!FactorRequest.STATUS_APPROVED.equals(row.status()) || !FactorRequest.KIND_NEW_LOGIN.equals(row.approvalKind()))
            return Future.succeededFuture(row);
        return FactorRequest.resolve(captured, null).compose(request -> {
            if (!request.isPending())
                return Future.succeededFuture(row);
            Console.log(LOG_PREFIX + "TOTP row " + row.id() + " of account " + accountId + " no longer qualifies as a new"
                        + " login's first device at confirmation — it waits for a super administrator");
            return credentialStore.requeue(row.id(), accountId, request).compose(requeued -> Boolean.TRUE.equals(requeued)
                ? Future.succeededFuture(row.requeued())
                : ModalityTotpAuthenticationGateway.<TotpCredentialStore.TotpRow>enrolmentFailure());
        });
    }

    /**
     * Ends every live session of {@code sessionPrincipal} except {@code currentFamilyId}, which keeps its reply (the
     * backup codes). Never fails: the factor is already confirmed, so a failure is logged, loudly. A restricted
     * principal (a support view) ends nothing: its principal is the viewed person's.
     */
    private static Future<Void> endOtherSessions(Object sessionPrincipal, String currentFamilyId, Object accountId) {
        SessionFamilyStore store = SessionFamilyStoreRegistry.getStore();
        if (store == null || sessionPrincipal == null || currentFamilyId == null
            || RestrictedPrincipalRegistry.isUserRestrictedOrUnknown(sessionPrincipal)) {
            Console.log(LOG_PREFIX + "⚠️ Account " + accountId + "'s first device was approved at once, but its other"
                        + " sessions could not be ended from this session");
            return Future.succeededFuture();
        }
        Future<List<String>> revoked;
        try {
            revoked = store.revokeOtherFamilies(sessionPrincipal, currentFamilyId, FIRST_DEVICE_REVOKED_REASON);
        } catch (RuntimeException e) {
            revoked = Future.failedFuture(e);
        }
        return revoked.map(familyIds -> {
                long now = System.currentTimeMillis();
                List<SessionFamilyStore.Revocation> revocations = new ArrayList<>(familyIds.size());
                for (String familyId : familyIds)
                    revocations.add(new SessionFamilyStore.Revocation(familyId, now));
                RevokedFamilies.noteAll(revocations);
                Console.log(LOG_PREFIX + "Account " + accountId + "'s first device approved at once (new login):"
                            + " ended " + familyIds.size() + " other session(s)");
                return (Void) null;
            })
            .recover(e -> {
                Console.log(LOG_PREFIX + "🛑 Account " + accountId + "'s first device was approved at once, but its other"
                            + " sessions could not be ended (" + e.getMessage() + ")");
                return Future.succeededFuture();
            });
    }

    // auth_session.revoked_reason is varchar(64)
    private static final String FIRST_DEVICE_REVOKED_REASON = "first-device-approved";

    /** What the profile page shows: the factor (or none) and how many backup codes are left. */
    private Future<String> listSecondFactorsJson(Object accountId) {
        return Future.all(
            credentialStore.findByAccount(accountId),
            credentialStore.countUnused(accountId)
        ).map(compositeFuture -> {
            TotpCredentialStore.TotpRow row = compositeFuture.resultAt(0);
            Integer backupCodesLeft = compositeFuture.resultAt(1);
            AstObject response = AST.createObject();
            AstObject totp = totpJson(row);
            // Absent when there is no factor — which the client reads exactly as null, and which
            // keeps this off the AST's null-value behaviour across its four platform backends.
            if (totp != null)
                response.setObject("totp", totp);
            response.set("backupCodesLeft", backupCodesLeft == null ? 0 : backupCodesLeft);
            return Json.formatObject(response);
        });
    }

    /**
     * Removes the account's app, as easily as a passkey is removed: no code. Asking for one guarded nothing that matters
     * any more — whoever removes a factor gains no way in (a new device needs the password, and under approval a super
     * administrator), and under `required` the account drops back to setup-only — while it locked out the very people
     * who most need to remove an app: whoever lost the phone, or abandoned a setup and never had a code.
     *
     * <p>Code-free only from a back-office session (SecondFactorAccess.callerOpenedForBackoffice), for an app that opens
     * the back office; one that does not (unfinished, or pending under approval) may go from any of the owner's sessions.
     */
    private Future<?> removeTotp(Object accountId, Object totpIdArgument) {
        Long requestedId = Numbers.toLong(totpIdArgument);
        boolean fromBackoffice = SecondFactorAccess.callerOpenedForBackoffice(); // the caller's thread
        return credentialStore.findByAccount(accountId).compose(row -> {
            // The id from the wire never selects the row — the account does. It is checked only so
            // that a client acting on a stale listing is told no instead of removing something else.
            if (row == null || requestedId == null || requestedId != row.id())
                return enrolmentFailure();
            // A REJECTED app stays on record, as a rejected passkey does: its owner removing it (with a code from the very
            // app that was refused) would reopen the re-queue loop. A super administrator's reset clears it.
            if ("REJECTED".equals(row.status())) {
                Console.log(LOG_PREFIX + "Removal refused for account " + accountId + ": the TOTP row was rejected");
                return enrolmentFailure();
            }
            if (!fromBackoffice && row.isConfirmed() && SecondFactorAccess.opensBackoffice(row.status())) {
                Console.log(LOG_PREFIX + "Removal refused for account " + accountId + ": not a back-office session");
                return enrolmentFailure();
            }
            return credentialStore.deleteOwned(accountId)
                // The codes go with the factor: a sheet that outlived its TOTP would be a
                // password-plus-paper login nobody remembers enabling.
                .compose(deleted -> credentialStore.deleteAllFor(accountId))
                .compose(ignored -> {
                    Console.log(LOG_PREFIX + "TOTP row " + row.id() + " removed by its owner (account " + accountId + ")");
                    return listSecondFactorsJson(accountId);
                });
        });
    }

    /** A new generation of backup codes, shown once; the previous generation stops working. */
    private Future<?> regenerateBackupCodes(Object accountId, String code) {
        TotpSecretCipher cipher = TotpKeys.cipher();
        if (cipher == null) {
            Console.log(LOG_PREFIX + "🛑 Regeneration refused for account " + accountId + ": no encryption key configured");
            return enrolmentFailure();
        }
        return credentialStore.findByAccount(accountId).compose(row -> {
            if (row == null || !row.isConfirmed())
                return enrolmentFailure();
            return verifyFreshCode(row, accountId, cipher, code).compose(verified -> {
                if (!Boolean.TRUE.equals(verified))
                    return enrolmentFailure();
                List<String> codes = BackupCodes.generate();
                return credentialStore.insertGeneration(accountId, codes).map(generation -> {
                    Console.log(LOG_PREFIX + "Backup codes regenerated for account " + accountId + " (generation " + generation + ")");
                    AstObject response = AST.createObject();
                    AstArray codesArray = AST.createArray();
                    for (String plainCode : codes)
                        codesArray.push(BackupCodes.format(plainCode));
                    response.setArray("codes", codesArray);
                    response.set("backupCodesLeft", codes.size());
                    return Json.formatObject(response);
                });
            });
        });
    }

    /**
     * Verifies a code against a row and consumes its step, so "fresh" is literal: a code already
     * used — for a login or for another management change — is not fresh and authorises nothing.
     *
     * <p>NOTE, and it is a real gap rather than an oversight: unlike the login path this has no
     * per-account attempt cap, because the cap is the LOGIN budget and spending it here would let a
     * mistyped code on a profile page lock its owner out of signing in. Guessing here needs an
     * already-hijacked session, which can do most of what this protects anyway — but if the cap is
     * ever split into a login budget and a management budget, this is the call site to wire up.
     */
    private Future<Boolean> verifyFreshCode(TotpCredentialStore.TotpRow row, Object accountId,
                                            TotpSecretCipher cipher, String code) {
        if (Strings.isEmpty(code))
            return Future.succeededFuture(false);
        byte[] secret = cipher.decrypt(row.secretEnc(), accountId);
        if (secret == null) {
            Console.log(LOG_PREFIX + "🛑 TOTP row " + row.id() + " will not decrypt (written by key " + row.keyId() + ")");
            return Future.succeededFuture(false);
        }
        long step = Totp.matchingStep(secret, code, System.currentTimeMillis() / 1000);
        if (step < 0)
            return Future.succeededFuture(false);
        return credentialStore.recordUse(row.id(), step);
    }

    /**
     * A current code from the caller's APPROVED authenticator app, given on purpose: for five minutes this tab may add
     * another device without a super administrator (CredentialChangeProof). Consumes the code's step, like every fresh
     * code here. Backup codes are not accepted — they are the recovery sheet, not a device the person holds.
     */
    private Future<?> proveExistingFactor(Object accountId, String code) {
        // Read on this thread, before the first async step
        String runId = ThreadLocalStateHolder.getRunId();
        boolean openedForBackoffice = Boolean.TRUE.equals(
            StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()));
        TotpSecretCipher cipher = TotpKeys.cipher();
        if (cipher == null || runId == null)
            return codeFailure();
        // Only on a session opened FOR the back office — which, for an account holding an approved factor, has already
        // presented it. A front-office, setup-only or recovery-only session (a password or a mailbox, no factor) must
        // not be able to turn a guessed code into an auto-approved device.
        if (!openedForBackoffice)
            return codeFailure();
        // And under the LOGIN's per-account budget: a correct guess here is worth as much as one at the login (an
        // approved device), so guessing here must cost the same — five failures lock the account's codes for fifteen
        // minutes, across this step-up and the login together.
        if (SecondFactorAttemptLimiter.isLockedOut(accountId))
            return attemptsExceededFailure();
        return credentialStore.findByAccount(accountId).compose(row -> {
            if (row == null || !row.isConfirmed() || !TotpCredentialStore.STATUS_APPROVED.equals(row.status()))
                return codeFailure();
            return verifyFreshCode(row, accountId, cipher, code).compose(verified -> {
                if (!Boolean.TRUE.equals(verified))
                    return failedAttempt(accountId);
                CredentialChangeProof.noteStrongFactorProved(runId, accountId);
                Instant until = CredentialChangeProof.strongFactorProofExpiry(runId, accountId);
                AstObject response = AST.createObject();
                // Always present: the client reads its absence as a failed call (the proof was just noted, so a null
                // here could only be a clock edge — five minutes from now is then the truth to within a second)
                response.set("provedUntil", (until != null ? until
                    : Instant.now().plus(CredentialChangeProof.RECENT_PASSWORD_SIGN_IN)).toString());
                return Future.succeededFuture(Json.formatObject(response));
            });
        });
    }

    // ===== super-administrator lookup and reset ==================================================

    /** Fails with the enrolment key unless the principal's person is a super administrator. */
    private Future<ApproverStanding> requireSuperAdmin(ModalityUserPrincipal principal) {
        // Opened FOR the back office, as the token says — not as this message claims. Everything behind
        // this decides something about somebody else's account or reveals a posture meant to be silent,
        // and the `backoffice` flag can say `fo` at login (skipping the account check, the brisk tier and
        // the second factor) then `bo` afterwards to arrive here. The audience was settled when a
        // credential was checked, so it cannot be moved by asking. Read before the async step below,
        // while the thread still holds the caller's state.
        //
        // Deliberately NOT on the dispatch that routes here: that same dispatch carries a member's own
        // passkey enrolment and management, done from the FRONT office, which this would refuse.
        //
        // Note what stays reachable from anywhere: RAISING the alarm, which is not behind this guard.
        // Somebody whose laptop has just been stolen is reporting it from their phone.
        if (!Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()))) {
            // The SAME refusal a non-super-administrator gets, by design: a caller must not be able to
            // tell "you are not one" from "not from here", nor which they sent. Distinguished only in
            // the log, where the operator needs to know which fence fired.
            Console.log(LOG_PREFIX + "Super-administrator second-factor operation refused: person "
                        + principal.getUserPersonId() + " is on a session that was not opened for the back office");
            return enrolmentFailure();
        }
        // ...and the session must have presented a second factor — the rule shared with the passkey gateway
        // (SecondFactorAccess.ApproverStanding). Read on this thread.
        String sessionFamilyId = StateAccessor.getSessionFamilyId(ThreadLocalStateHolder.getThreadLocalState());
        // A PLATFORM super administrator (V0167). These operations list or change every member of staff's factors,
        // and staff belong to no one organization; scoping them to "staff of my organizations" needs every list here
        // filtered, which is a later step of the admin-tiers plan (Phase 2). Until then a scoped super admin is refused.
        return SuperAdminMembership.isPlatformSuperAdmin(principal, dataSourceModel)
            .compose(isSuperAdmin -> {
                if (!Boolean.TRUE.equals(isSuperAdmin)) {
                    // Person id, not email: this lands in a log that ships to aggregation
                    Console.log(LOG_PREFIX + "Super-administrator second-factor operation refused: person "
                                + principal.getUserPersonId() + " is not a platform super administrator");
                    return enrolmentFailure();
                }
                return SecondFactorAccess.approverStanding(sessionFamilyId);
            })
            .compose(standing -> {
                if (standing == ApproverStanding.REFUSED) {
                    Console.log(LOG_PREFIX + "Super-administrator second-factor operation refused: person "
                                + principal.getUserPersonId() + " is on a session that presented no second factor");
                    return notPermittedWithoutFactor();
                }
                if (standing == ApproverStanding.BOOTSTRAP)
                    Console.log(LOG_PREFIX + "⚠️ Bootstrap: person " + principal.getUserPersonId()
                                + " acts on a password session because no super administrator holds an approved factor yet");
                return Future.succeededFuture(standing);
            });
    }

    /** The refusal a super administrator on a session without a second factor gets — a key the client can explain. */
    private static <T> Future<T> notPermittedWithoutFactor() {
        return Future.failedFuture("[%s] Sign in with your passkey or authenticator app to do this".formatted(
            ModalityAuthenticationI18nKeys.AuthnPasskeyAdminNotPermittedError));
    }

    /**
     * Finds ONE account by an exact address and reports what it is carrying — the read half of the
     * rescue, and the reason the reset and the revoke can now be driven from a page instead of by
     * hand.
     *
     * <p><b>Exact, and deliberately useless for sweeping.</b> The whole trimmed string is compared,
     * case-insensitively, against the account username and the person email; there is no prefix
     * match, no {@code like} and no wildcard, so one call confirms one address the approver already
     * had. A super administrator learning that an address is unknown discloses nothing they could
     * not read in the back office anyway — and nobody else ever reaches this method, because
     * {@link #requireSuperAdmin} has already refused them with the same generic error a malformed
     * request gets. "No such account" and "not permitted" are therefore not distinguishable by
     * anyone for whom the difference would be information.
     *
     * <p><b>The login fences are NOT applied</b>, and that is the point: {@code disabled} and
     * {@code backoffice} are REPORTED rather than filtered on, because an approver asking why
     * somebody cannot get in needs to see "this account is disabled" instead of "no such account".
     * The corporation fence stays, as it does on every login query here. Persons are ordered exactly
     * as the magic-link resolution orders them — live before removed, the account owner before other
     * members, then the lowest id — so the name shown is the account's owner and not whichever row
     * happened to be created first.
     *
     * <p><b>The username wins over the person email, and that ordering is the whole reason there are
     * two queries rather than one {@code or}.</b> The username IS the login identity; a person email
     * is a contact field that is neither unique nor tied to the account it is typed against. Matched
     * in one disjunction, an owner person whose EMAIL happens to be the typed address could outrank —
     * on the tiebreak alone — the account whose USERNAME is exactly it, and the approver would then
     * be looking at, and clearing, the wrong account. So the login identity is asked first and the
     * email is only a fallback for the address that is not anybody's username.
     *
     * <p><b>An email that belongs to two accounts is answered as AMBIGUOUS, never as a pick.</b>
     * Nothing makes {@code Person.email} unique — it is a contact field, not an identity — and two
     * accounts that share one look alike on the approver's screen: same person, near-identical
     * username. Choosing between them on a tiebreak would let an approver clear the factors of the
     * account the member does NOT log in with, leave them locked out, and show them nothing that
     * said so. So the email query asks for two rows and, when they name different accounts, the
     * reply is {@code found:false} with {@code ambiguous:true} — a client that has never heard of
     * that key reads "not found", which is the safe half of the answer. The username path cannot be
     * ambiguous: every person it matches shares the one account.
     *
     * <p><b>Nothing personal is logged.</b> The searched address, the username and the name are in
     * the reply and nowhere else; the log line carries the approver's person id and, at most, the
     * account id that matched.
     */
    private Future<?> lookupSecondFactors(ModalityUserPrincipal approver, String email) {
        // The stored spelling (see EmailAddresses): x@googlemail.com finds the account x@gmail.com signs in as.
        String needle = Strings.toSafeString(EmailAddresses.canonical(email));
        if (needle.isEmpty()) // Nothing to match: answered like any other miss, without a query
            return Future.succeededFuture(notFoundJson(false));
        EntityStore entityStore = EntityStore.create(dataSourceModel);
        return findAccountPersonsByUsername(entityStore, needle).compose(byUsername -> {
            if (!byUsername.isEmpty())
                return replyFor(approver, byUsername.get(0));
            return findAccountPersonsByEmail(entityStore, needle).compose(byEmail -> {
                if (namesSeveralAccounts(byEmail)) {
                    // Account ids would be the useful thing to log, and are deliberately left out:
                    // the interesting fact is that the approver must search by username instead, and
                    // the ids of two accounts sharing an address are a small step from the address.
                    Console.log(LOG_PREFIX + "Second-factor lookup by person " + approver.getUserPersonId()
                                + ": that address is on more than one account — not picking one");
                    return Future.succeededFuture(notFoundJson(true));
                }
                return replyFor(approver, byEmail.isEmpty() ? null : byEmail.get(0));
            });
        });
    }

    /** Whether the matched persons belong to more than one account — see {@link #lookupSecondFactors}. */
    private static boolean namesSeveralAccounts(List<Person> persons) {
        for (int i = 1; i < persons.size(); i++)
            if (!Objects.equals(persons.get(0).getFrontendAccountId(), persons.get(i).getFrontendAccountId()))
                return true;
        return false;
    }

    /** The reply for the one person the lookup settled on, or the miss when it settled on nobody. */
    private Future<String> replyFor(ModalityUserPrincipal approver, Person person) {
        // Every matched person joins through frontendAccount, so one is always there — the id check
        // is belt and braces against a null ever reaching getEntity()
        FrontendAccount account = person == null || person.getFrontendAccountId() == null
            ? null : person.getFrontendAccount();
        if (account == null) {
            Console.log(LOG_PREFIX + "Second-factor lookup by person " + approver.getUserPersonId() + ": no match");
            return Future.succeededFuture(notFoundJson(false));
        }
        Object accountId = TotpCredentialStore.normaliseId(account.getPrimaryKey());
        Console.log(LOG_PREFIX + "Second-factor lookup by person " + approver.getUserPersonId()
                    + ": account " + accountId);
        return Future.all(
            credentialStore.findByAccount(accountId),
            credentialStore.countUnused(accountId),
            // Whether its owner stopped their password working: then the rescue may have to reopen it (V0096)
            AccountSignInRestrictionStore.readPasswordClosed(accountId),
            // And whether they disabled the whole account after a theft (V0101) — a different rescue, and the
            // reason the two are told apart at all: this owner is expected back within the hour, an account an
            // administrator disabled is not
            AccountSignInRestrictionStore.readAccountClosed(accountId),
            // Whether setup is reopened for it (V0155) — the rescue for an account the `required` deadline locked out
            SecondFactorAccess.openEnrolmentWindowUntil(accountId)
        ).map(compositeFuture -> {
            TotpCredentialStore.TotpRow row = compositeFuture.resultAt(0);
            Integer backupCodesLeft = compositeFuture.resultAt(1);
            Boolean passwordClosed = compositeFuture.resultAt(2);
            Boolean accountClosed = compositeFuture.resultAt(3);
            AstObject response = AST.createObject();
            response.set("found", Boolean.TRUE);
            response.setObject("account", accountJson(accountId, account, displayName(person)));
            // Absent rather than null when the account holds no TOTP row, exactly as the owner's own
            // listing does it — the client reads the two identically, and it keeps this off the
            // AST's null-value behaviour across its four platform backends.
            AstObject totp = totpJson(row);
            if (totp != null)
                response.setObject("totp", totp);
            response.set("backupCodesLeft", backupCodesLeft == null ? 0 : backupCodesLeft);
            response.set("passwordClosed", Boolean.TRUE.equals(passwordClosed));
            response.set("accountClosed", Boolean.TRUE.equals(accountClosed));
            Instant windowUntil = compositeFuture.resultAt(4);
            if (windowUntil != null)
                response.set("windowUntil", windowUntil.toString());
            return Json.formatObject(response);
        });
    }

    /**
     * The persons of the account whose LOGIN USERNAME is exactly this address, best first — the
     * password gateway's own login query, with the fences that answer a question rather than ask one
     * ({@code !removed}, {@code !disabled}, {@code backoffice}) taken out and reported instead; see
     * {@link #lookupSecondFactors}.
     *
     * <p>Two rows, like the email query, purely so the two read the same; they can only ever name one
     * account, since the username IS an account's.
     */
    private Future<EntityList<Person>> findAccountPersonsByUsername(EntityStore entityStore, String needle) {
        return entityStore.executeQuery(
            LOOKUP_SELECT + "frontendAccount.(corporation=$1 and lower(username)=lower($2))" + LOOKUP_ORDER, 1, needle);
    }

    /**
     * The persons whose CONTACT email is exactly this address, best first — the fallback for an
     * address that is nobody's username. Second, and never merged into the query above: see
     * {@link #lookupSecondFactors} both for why the login identity has to win outright and for why
     * two rows rather than one come back.
     *
     * <p>The corporation fence is spelled flat here rather than inside the {@code frontendAccount.(…)}
     * group the username query uses, and only because it has to be: {@code email} is the PERSON's
     * field, so the two halves of this {@code where} live on different entities.
     */
    private Future<EntityList<Person>> findAccountPersonsByEmail(EntityStore entityStore, String needle) {
        return entityStore.executeQuery(
            LOOKUP_SELECT + "frontendAccount.corporation=$1 and lower(email)=lower($2)" + LOOKUP_ORDER, 1, needle);
    }

    /**
     * Clears somebody else's factor after an out-of-band identity check, ends their live sessions,
     * and writes what was done and on whose word.
     *
     * <p>Never on the approver's own account: a reset one could perform on oneself is a
     * self-service reset wearing a hat, and the factor exists precisely so that a cracked password
     * is not enough. The sessions go too — a reset happens because somebody lost control of a
     * factor, so a session opened by whoever caused it must not outlive it.
     */
    private Future<?> resetSecondFactor(ModalityUserPrincipal approver, Object approverAccountId,
                                        Object targetAccountIdArgument, String what, String note) {
        Object targetAccountId = TotpCredentialStore.normaliseId(targetAccountIdArgument);
        if (targetAccountId == null)
            return enrolmentFailure();
        if (Objects.equals(approverAccountId, targetAccountId)) {
            Console.log(LOG_PREFIX + "Second-factor reset refused: person " + approver.getUserPersonId()
                        + " targeted their own account");
            return enrolmentFailure();
        }
        String resetWhat = WHAT_TOTP.equalsIgnoreCase(Strings.toSafeString(what).trim()) ? WHAT_TOTP
            : WHAT_BACKUP_CODES.equalsIgnoreCase(Strings.toSafeString(what).trim()) ? WHAT_BACKUP_CODES : null;
        if (resetWhat == null)
            return enrolmentFailure();
        String sanitizedNote = sanitizeNote(note);
        // TOTP takes the codes with it (a sheet without a factor is a login nobody remembers
        // enabling); BACKUP_CODES clears only the sheet, for a person who mislaid it but still has
        // the phone.
        Future<Void> cleared = WHAT_TOTP.equals(resetWhat)
            ? credentialStore.deleteOwned(targetAccountId).compose(ignored -> credentialStore.deleteAllFor(targetAccountId))
            : credentialStore.deleteAllFor(targetAccountId);
        return cleared
            .compose(ignored -> EntityStore.create(dataSourceModel)
                // Every person on the account, not just the login one: a session belongs to a
                // person, and the account's other persons hold sessions of their own.
                .<Person>executeQuery("select id from Person where frontendAccount=$1", targetAccountId))
            .compose(persons -> revokeSessionsOf(persons, 0, 0))
            .compose(sessionsRevoked -> credentialStore
                .insertReset(targetAccountId, resetWhat, TotpCredentialStore.normaliseId(approver.getUserPersonId()),
                    sanitizedNote, sessionsRevoked)
                .map(ignored -> {
                    Console.log(LOG_PREFIX + resetWhat + " reset on account " + targetAccountId + " by person "
                                + approver.getUserPersonId() + " — " + sessionsRevoked + " session(s) revoked");
                    AstObject response = AST.createObject();
                    response.set("sessionsRevoked", sessionsRevoked);
                    return Json.formatObject(response);
                }));
    }

    /**
     * Revokes each person's sessions in turn, carrying the running total.
     *
     * <p>Sequential rather than parallel on purpose: an account has a handful of persons, and one
     * statement at a time keeps the count honest and the failure mode obvious.
     */
    private Future<Integer> revokeSessionsOf(List<Person> persons, int index, int revokedSoFar) {
        if (persons == null || index >= persons.size())
            return Future.succeededFuture(revokedSoFar);
        return credentialStore.revokeLiveSessions(TotpCredentialStore.normaliseId(persons.get(index).getPrimaryKey()))
            .compose(revoked -> revokeSessionsOf(persons, index + 1, revokedSoFar + revoked));
    }

    // ===== the rest of the SPI (delegated elsewhere, webauthn/magiclink pattern) ==================

    @Override
    public boolean acceptsUserId() {
        return false; // verify/claims/logout stay with the password gateway
    }

    @Override
    public Future<?> verifyAuthenticated() {
        return Future.failedFuture("%s.verifyAuthenticated() is not supported".formatted(getClass().getSimpleName()));
    }

    @Override
    public Future<UserClaims> getUserClaims() {
        return Future.failedFuture("%s.getUserClaims() is not supported".formatted(getClass().getSimpleName()));
    }

    @Override
    public Future<Void> logout() {
        return LogoutPush.pushLogoutMessageToClient();
    }

    // ===== helpers ===============================================================================

    /** The factor as its owner's UI shows it — never the secret, never the key id. */
    private static AstObject totpJson(TotpCredentialStore.TotpRow row) {
        if (row == null)
            return null;
        AstObject totp = AST.createObject();
        totp.set("id", row.id());
        if (row.label() != null)
            totp.set("label", row.label());
        if (row.createdAt() != null)
            totp.set("createdAt", row.createdAt().toString());
        // Null while an enrolment is half-finished — the client shows "finish setting this up"
        if (row.confirmedAt() != null)
            totp.set("confirmedAt", row.confirmedAt().toString());
        if (row.lastUsedAt() != null)
            totp.set("lastUsedAt", row.lastUsedAt().toString());
        if (row.status() != null)
            totp.set("status", row.status());
        return totp;
    }

    /**
     * The looked-up account as the approver's screen shows it: who it is, and the two flags that
     * explain a refusal the factors alone would not ({@code disabled}, and {@code backoffice} —
     * an account without it is refused the back office before any factor is asked for).
     *
     * <p>Both flags are reported as a definite true/false rather than omitted when null, because
     * "we did not say" and "no" would look the same on the screen and they are not the same fact.
     * The username and the name are personal data; they go to the approver's screen and to no log.
     */
    private static AstObject accountJson(Object accountId, FrontendAccount account, String personName) {
        AstObject json = AST.createObject();
        json.set("id", Numbers.toLong(accountId));
        if (account.getUsername() != null)
            json.set("username", account.getUsername());
        // Absent for a person with neither name recorded, rather than an empty or "null null" string
        if (personName != null)
            json.set("personName", personName);
        json.set("backoffice", Boolean.TRUE.equals(account.isBackoffice()));
        json.set("disabled", Boolean.TRUE.equals(account.isDisabled()));
        return json;
    }

    /**
     * The person's display name, assembled from the two fields the domain model's own
     * {@code fullName} expression uses ({@code firstName + ' ' + lastName}) — but null-safe, which
     * that expression is not: it is here so an approver can confirm out of band that they have the
     * right human, and "null null" would defeat exactly that.
     */
    private static String displayName(Person person) {
        String name = (Strings.toSafeString(person.getFirstName()).trim()
                       + " " + Strings.toSafeString(person.getLastName()).trim()).trim();
        return name.isEmpty() ? null : name;
    }

    /**
     * No account was settled on. Says so and nothing else — no echo of what was searched for.
     *
     * <p>{@code ambiguous} is present only when it is true, and means "that address is on more than
     * one account, so search by the login username instead" rather than "nothing matched". A client
     * that ignores the key falls back on {@code found:false}, which is the safe reading: it shows no
     * account and therefore clears none.
     */
    private static String notFoundJson(boolean ambiguous) {
        AstObject response = AST.createObject();
        response.set("found", Boolean.FALSE);
        if (ambiguous)
            response.set("ambiguous", Boolean.TRUE);
        response.set("backupCodesLeft", 0);
        return Json.formatObject(response);
    }

    /**
     * {@code otpauth://totp/KBS3:<username>?secret=…&issuer=KBS3&algorithm=SHA1&digits=6&period=30}
     * — the label carries the username so a person with several accounts can tell them apart in the
     * app, and the parameters are spelled out rather than left to each app's defaults.
     */
    private static String otpauthUri(String username, String base32Secret) {
        return "otpauth://totp/" + percentEncode(ISSUER + ":" + Strings.toSafeString(username))
               + "?secret=" + base32Secret
               + "&issuer=" + percentEncode(ISSUER)
               + "&algorithm=SHA1&digits=" + Totp.DIGITS + "&period=" + Totp.STEP_SECONDS;
    }

    /**
     * Percent-encodes one URI component.
     *
     * <p>Hand-rolled rather than {@code URLEncoder}, which encodes a space as {@code +} — correct
     * for a form body, wrong inside a path segment, and the label here is an email address that may
     * contain characters the app would otherwise read as part of the URI.
     */
    private static String percentEncode(String value) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                || c == '-' || c == '.' || c == '_' || c == '~')
                encoded.append(c);
            else
                encoded.append('%').append(String.format(Locale.ROOT, "%02X", b & 0xFF));
        }
        return encoded.toString();
    }

    /** User-supplied device name: trimmed, capped to the column, empty collapsed to null. */
    private static String sanitizeLabel(String label) {
        return capped(label, MAX_LABEL_LENGTH);
    }

    /** The approver's record of the out-of-band check: trimmed, capped to the column. */
    private static String sanitizeNote(String note) {
        return capped(note, MAX_NOTE_LENGTH);
    }

    private static String capped(String value, int maxLength) {
        if (value == null)
            return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty())
            return null;
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }

    private static <T> Future<T> codeFailure() {
        // ONE error for wrong, replayed, expired and no-pending — anything else would tell a
        // caller which of those it was, and each of those answers is a fact about the account.
        return Future.failedFuture("[%s] That code was not accepted".formatted(ModalityAuthenticationI18nKeys.AuthnSecondFactorCodeError));
    }

    private static <T> Future<T> attemptsExceededFailure() {
        return Future.failedFuture("[%s] Too many attempts — sign in again".formatted(ModalityAuthenticationI18nKeys.AuthnSecondFactorAttemptsExceededError));
    }

    private static <T> Future<T> enrolmentFailure() {
        // The management path's generic error: "sign-in failed" on a profile page where nobody is
        // signing in was worse (the webauthn gateway's note).
        return Future.failedFuture("[%s] The second-factor change could not be completed".formatted(ModalityAuthenticationI18nKeys.AuthnTotpEnrolmentError));
    }
}
