package one.modality.crm.server.authn.gateway;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.Strings;
import dev.webfx.platform.util.collection.Collections;
import dev.webfx.stack.authn.*;
import dev.webfx.stack.authn.logout.server.LogoutPush;
import dev.webfx.stack.authn.server.gateway.spi.ServerAuthenticationGateway;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.domainmodel.DataSourceModel;
import dev.webfx.stack.orm.domainmodel.HasDataSourceModel;
import dev.webfx.stack.orm.entity.Entities;
import dev.webfx.stack.orm.entity.EntityList;
import dev.webfx.stack.orm.entity.EntityStore;
import dev.webfx.stack.orm.entity.UpdateStore;
import dev.webfx.stack.push.server.PushServerService;
import dev.webfx.stack.session.state.AuditActorRegistry;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import dev.webfx.stack.session.state.TransactionPreambleRegistry;
import dev.webfx.stack.session.token.AuthenticatedState;
import one.modality.base.shared.entities.FrontendAccount;
import one.modality.base.shared.entities.MagicLink;
import one.modality.base.shared.entities.MagicLinkType;
import one.modality.base.shared.entities.Person;
import one.modality.crm.server.authn.gateway.magiclink.ModalityMagicLinkAuthenticationGateway;
import one.modality.crm.server.authn.gateway.shared.AccountSignInRestrictionStore;
import one.modality.crm.server.authn.gateway.shared.CallerRateLimit;
import one.modality.crm.server.authn.gateway.shared.PasswordClosedNotice;
import one.modality.crm.server.authn.gateway.shared.CredentialChangeProof;
import one.modality.crm.server.authn.gateway.shared.BackofficeLogins;
import one.modality.crm.server.authn.gateway.shared.EmailAddresses;
import one.modality.crm.server.authn.gateway.shared.EmailChangeNotice;
import one.modality.crm.server.authn.gateway.shared.GuestPersonLinker;
import one.modality.base.server.mail.LocalizedMailTemplate;
import one.modality.crm.server.authn.gateway.shared.MagicLinkService;
import one.modality.crm.server.authn.gateway.shared.SetPasswordAfterRecoveryCredentials;
import one.modality.crm.server.authn.gateway.shared.StoredPasswords;
import one.modality.crm.server.authn.gateway.shared.PendingSecondFactor;
import one.modality.crm.server.authn.gateway.shared.PendingSecondFactorStore;
import one.modality.crm.server.authn.gateway.shared.SecondFactorMarker;
import dev.webfx.stack.session.token.SessionAudience;
import dev.webfx.stack.session.token.SessionMethod;
import one.modality.crm.server.authn.gateway.shared.SecondFactorAccess;
import one.modality.crm.server.authn.gateway.shared.SecondFactorPolicy;
import one.modality.crm.server.authn.gateway.shared.SecondFactorVerifiers;
import one.modality.crm.shared.services.authn.ModalityAuthenticationI18nKeys;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.time.Duration;
import java.util.List;
import java.util.Objects;


/**
 * @author Bruno Salmon
 */
public final class ModalityPasswordAuthenticationGateway implements ServerAuthenticationGateway, HasDataSourceModel {

    /** The shortest new password the server accepts — the front office's own minimum, so no form it offers is refused. */
    private static final int MIN_NEW_PASSWORD_LENGTH = 8;

    /**
     * Teaches the stack how to read an actor id out of a Modality principal.
     *
     * <p>The SQL submit provider stamps that id onto every write transaction so the person and
     * account audit triggers can record WHO made a change. It cannot work this out for itself:
     * ThreadLocalStateHolder.getUserId() is a generic Object, and only the side that
     * authenticated it knows that a ModalityUserPrincipal's person is the actor. A gateway is
     * exactly the component that knows, having created the principal in the first place.
     *
     * <p>Registered from boot() rather than a static initialiser so it happens when the gateway
     * is actually loaded. Any gateway would do — the mapping is about the principal TYPE, not
     * about how someone logged in — and registering it twice is harmless. Guests return null and
     * are simply not recorded as an actor.
     */
    @Override
    public void boot() {
        AuditActorRegistry.registerResolver(ModalityUserPrincipal::getUserPersonId);
        RestrictedPrincipalRegistry.setRegisteredUserPredicate(userId -> userId instanceof ModalityUserPrincipal);
        // Tells the SQL submit provider which sessions may only read. Two kinds, for one reason: each is
        // a USE of a credential rather than a holding of one, and neither should be able to change
        // anything. A support view is a member of staff looking at a customer's front office; a device
        // login (V0181) is a session a browser approved for a command-line client, whose holder presented
        // nothing at all. The only place the restriction can be guaranteed is the layer every write passes
        // through. Registered here for the same reason as the resolver above: the gateway is what creates
        // the principal, so it is the component that can interpret one.
        //
        // IT ALSO SETS THE LIFETIME, which is why the device login needs no tier of its own.
        // SessionTokenService.tierForNewSession reads this very predicate and answers SUPPORT_VIEW for
        // anything restricted — thirty minutes idle AND absolute, the hard cap David's review asked for,
        // reached through a code every build already understands rather than a new tier that an older
        // instance would read as the back office's three hours. The tier says how long, never what for;
        // the principal is not a support view and must never be made into one.
        RestrictedPrincipalRegistry.registerRestrictedUserPredicate(userId ->
            userId instanceof ModalityUserPrincipal mup && (mup.isSupportView() || mup.isDeviceLogin()));
        // Tells the SQL submit provider what a transaction preamble says, so that a client asking for
        // one no longer gets to write it. Sending the SQL was how a caller chose the privileges its own
        // transaction ran under: set_transaction_parameters(true) is what makes the document triggers
        // skip EVENT_ON_HOLD, EVENT_CLOSED and DOUBLEBOOKING, and makes the allocator ignore capacity
        // and room eligibility. Now the client only says THAT it needs a preamble; this says what it is.
        //
        // The VERIFIED audience, since 2026-12-08. This read isBackoffice() — the flag the client sets on its own
        // messages — and kept saying it would switch "once identity binding lands". It has landed (tokens are
        // required on staging and production), so a front-office caller sending `backoffice: true` no longer gets
        // the back-office preamble, which skips EVENT_ON_HOLD, EVENT_CLOSED, DOUBLEBOOKING and the allocator's
        // capacity rules. Null (no token, a server job) reads as the front office, as the claim did for them.
        //
        // Here rather than in the datasource plugin, whose module does not (yet) require
        // webfx.stack.session.state and whose module-info is WebFX-generated. The cost of sharing this
        // gateway's boot is that a deployment without it registers nothing — which fails loudly and
        // closed at the submit provider, never silently open, so it is a visible misconfiguration
        // rather than a hole.
        TransactionPreambleRegistry.registerResolver(() ->
            Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()))
                ? BACK_OFFICE_TRANSACTION_SQL : FRONT_OFFICE_TRANSACTION_SQL);
        // Starts the back-office second-factor policy listening for its configuration. It lives in
        // gateway-shared, which provides no ApplicationModuleBooter of its own; this gateway owns the
        // mint site the policy guards, so wherever the policy can matter this boot() has run. Idempotent,
        // and a deployment without this gateway reads no configuration and stays off — what it was before.
        SecondFactorPolicy.boot();
    }

    // The canonical home of these two statements now that the server, not the caller, decides which one
    // runs. Triggers.frontOfficeTransaction/backOfficeTransaction still carry copies for the callers that
    // pass a preamble explicitly; those go away as each migrates to the marker.
    private static final String FRONT_OFFICE_TRANSACTION_SQL = "select set_transaction_parameters(false)";
    private static final String BACK_OFFICE_TRANSACTION_SQL = "select set_transaction_parameters(true)";

    /** Guesses allowed at the second factor on one runId, advertised to the client in the marker. */
    private static final int MAX_SECOND_FACTOR_ATTEMPTS = 5;

    /** Shared by every second-factor line this gateway logs, so one grep finds the whole step-up. */
    private static final String LOG_PREFIX = "[2fa] ";

    private static final String CREATE_ACCOUNT_ACTIVITY_PATH_PREFIX = "/create-account";
    private static final String CREATE_ACCOUNT_ACTIVITY_PATH_FULL = CREATE_ACCOUNT_ACTIVITY_PATH_PREFIX + "/:token";

    // Temporarily hardcoded (to replace with database letters)
    private static final String CREATE_ACCOUNT_MAIL_FROM = "kbs@kadampa.net";
    // Display name shown next to the sender address in the recipient's inbox.
    // Kept alongside the flow-specific `from` constants because the brand is
    // context-sensitive (other email flows may send as a different persona).
    private static final String MAIL_FROM_NAME = "Kadampa Booking System";

    // Account-creation emails — dictionary-driven localization. Each template pairs a
    // per-language HTML body (baseName.html + baseName_<lang>.html) with a .properties
    // file holding the translated subject. See LocalizedMailTemplate for the wiring details.
    private static final LocalizedMailTemplate CREATE_ACCOUNT_MAIL = LocalizedMailTemplate.load(
        "AccountCreationMailBody", "AccountCreationMailMessages", ModalityPasswordAuthenticationGateway.class);
    private static final LocalizedMailTemplate CREATE_ACCOUNT_WITH_VERIFICATION_CODE_MAIL = LocalizedMailTemplate.load(
        "AccountCreationWithVerificationCodeMailBody", "AccountCreationWithVerificationCodeMailMessages", ModalityPasswordAuthenticationGateway.class);
    private static final LocalizedMailTemplate CREATE_ACCOUNT_ALREADY_EXISTS_MAIL = LocalizedMailTemplate.load(
        "AccountCreationAlreadyExistsMailBody", "AccountCreationAlreadyExistsMailMessages", ModalityPasswordAuthenticationGateway.class);

    private static final String CREATE_ACCOUNT_ALREADY_EXISTS_MAIL_FROM = "kbs@kadampa.net";

    private static final String UPDATE_EMAIL_ACTIVITY_PATH_PREFIX = "/user-profile/email-update";
    private static final String UPDATE_EMAIL_ACTIVITY_PATH_FULL = UPDATE_EMAIL_ACTIVITY_PATH_PREFIX + "/:token";

    private static final String UPDATE_EMAIL_MAIL_FROM = "kbs@kadampa.net";
    private static final LocalizedMailTemplate UPDATE_EMAIL_MAIL = LocalizedMailTemplate.load(
        "AccountEmailUpdateMailBody", "AccountEmailUpdateMailMessages", ModalityPasswordAuthenticationGateway.class);

    private final DataSourceModel dataSourceModel;

    public ModalityPasswordAuthenticationGateway() {
        this(DataSourceModelService.getDefaultDataSourceModel());
    }

    public ModalityPasswordAuthenticationGateway(DataSourceModel dataSourceModel) {
        this.dataSourceModel = dataSourceModel;
    }

    @Override
    public DataSourceModel getDataSourceModel() {
        return dataSourceModel;
    }

    @Override
    public boolean acceptsUserCredentials(Object userCredentials) {
        return userCredentials instanceof AuthenticateWithUsernamePasswordCredentials
               || userCredentials instanceof InitiateAccountCreationCredentials
               || userCredentials instanceof ContinueAccountCreationCredentials
               || userCredentials instanceof FinaliseAccountCreationCredentials
               || userCredentials instanceof InitiateEmailUpdateCredentials
               || userCredentials instanceof FinaliseEmailUpdateCredentials
            ;
    }

    /**
     * Credentials a support view is allowed to send: none of them.
     *
     * <p>Everything this gateway accepts either signs someone in or changes an account — creating it,
     * moving its email, setting its password. A member of staff looking at a customer's front office
     * has no business doing any of that, and the danger is not hypothetical: the front-office profile
     * page offers "change email" as a button, so without this guard one click from inside a support
     * view would send a confirmation link to an address of the agent's choosing and, once clicked,
     * reassign the customer's login. That last step runs in a fresh token-only session where no
     * support-view restriction could apply, so refusing to MINT the link is the only point where it
     * can be stopped.
     *
     * <p>A blanket refusal rather than a list of the dangerous ones: the next credential added here
     * should have to argue its way in, not be permitted by omission.
     */
    private Future<?> refuseIfSupportView() {
        if (ThreadLocalStateHolder.getUserId() instanceof ModalityUserPrincipal mup && mup.isSupportView())
            return Future.failedFuture("[%s] A support view cannot change this account".formatted(ModalityAuthenticationI18nKeys.SupportViewLinkInvalidError));
        return null;
    }

    @Override
    public Future<?> authenticate(Object credentials) {
        Future<?> refusal = refuseIfSupportView();
        if (refusal != null)
            return refusal;
        if (credentials instanceof AuthenticateWithUsernamePasswordCredentials cred) {
            return authenticateWithUsernamePassword(cred);
        }
        if (credentials instanceof InitiateAccountCreationCredentials cred) {
            return sendAccountCreationLink(cred);
        }
        if (credentials instanceof ContinueAccountCreationCredentials cred) {
            return continueAccountCreation(cred);
        }
        if (credentials instanceof FinaliseAccountCreationCredentials cred) {
            return finaliseAccountCreation(cred);
        }
        if (credentials instanceof InitiateEmailUpdateCredentials cred) {
            return sendEmailUpdateLink(cred);
        }
        if (credentials instanceof FinaliseEmailUpdateCredentials cred) {
            return finaliseEmailUpdate(cred);
        }
        return Future.failedFuture("[%s] requires a %s argument".formatted(getClass().getSimpleName(), AuthenticateWithUsernamePasswordCredentials.class.getSimpleName()));
    }

    private Future<?> authenticateWithUsernamePassword(AuthenticateWithUsernamePasswordCredentials credentials) {
        // Capturing the required client state info from thread local (before it will be wiped out by the async call)
        String runId = ThreadLocalStateHolder.getRunId();
        boolean isBackofficeAuthentication = ThreadLocalStateHolder.isBackoffice();
        // Capturing the parameters from the credentials
        String username = credentials.username();
        String password = credentials.password();
        if (Strings.isEmpty(username) || Strings.isEmpty(password))
            return Future.failedFuture("[%s] Username and password must not be empty".formatted(ModalityAuthenticationI18nKeys.AuthnUserOrPasswordEmptyError));
        // Trimmed; and when it is an address, lower-cased with @googlemail.com folded into @gmail.com — the
        // spelling every login is stored under (see EmailAddresses). A name without @ is only trimmed.
        username = EmailAddresses.canonical(username);
        // A back-office login (tsalden@manjushri, V0187) opens the back office only. Refused before any lookup and
        // with the same error as a wrong password, so the front office cannot be used to learn which logins exist.
        if (BackofficeLogins.isLogin(username) && !isBackofficeAuthentication)
            return Future.failedFuture("[%s] Wrong user or password".formatted(ModalityAuthenticationI18nKeys.AuthnWrongUserOrPasswordError));
        final String normalizedUsername = username; // effectively-final copy for lambda capture
        return EntityStore.create(dataSourceModel)
            // Note: accounts are created from the front-office and can first be used only to log in in the front-office,
            // but an admin or superadmin can mark them as back-office and can then be used to log in in the back-office as well.
            //
            // $3 here is the CLAIMED flag, and deliberately so — unlike the same condition in
            // queryModalityUserPerson, which reads the token's audience instead. There is no token yet at
            // this point: this IS the login, and the flag is the only thing that exists to go on. It is
            // also the moment the audience is frozen FROM that flag, which is what makes the asymmetry
            // sound rather than an oversight: the flag decides once, here, where it costs the caller the
            // back-office account check and the second factor; the token enforces that decision on every
            // message afterwards, where the flag can no longer be changed to escape it.
            .<Person>executeQuery("select id,frontendAccount.(password, salt) from Person where frontendAccount.(corporation=$1 and lower(username)=lower($2) and !removed and !disabled and ($3=false or backoffice)) order by owner desc, id limit 1", 1, username, isBackofficeAuthentication)
            .compose(persons -> {
                if (persons.size() != 1)
                    return Future.failedFuture("[%s] Wrong user or password".formatted(ModalityAuthenticationI18nKeys.AuthnWrongUserOrPasswordError));
                Person userPerson = persons.get(0);
                FrontendAccount fa = userPerson.getFrontendAccount();
                Object accountId = Entities.getPrimaryKey(userPerson.getForeignEntityId("frontendAccount"));
                // "Stop my password working" (V0096). Asked BEFORE the password is checked, and answered
                // with the SAME error as a wrong one, which is the whole of the design here: a distinct
                // message after a successful check would tell whoever typed it that the password is
                // CORRECT — and a password that is right here is very often the same password somewhere
                // else, so confirming it hands an attacker the one thing this control was supposed to take
                // away. The owner's confusion is handled where it belongs, on the login page and on the
                // Security page that shows them what they turned on; it is not worth an oracle.
                //
                // It does widen an existing timing difference, and that is accepted rather than unnoticed:
                // an unknown username already returned above without so much as an MD5, and a known one now
                // costs a database round trip before anything else, which is easier to measure than the
                // hash was. Equalising it would mean running this query for every unknown username too —
                // one database call per attempt in a credential-stuffing flood, to hide a distinction the
                // recovery flow does not hide either. The cheaper leak is the one we keep.
                return AccountSignInRestrictionStore.isPasswordClosed(accountId)
                    .compose(passwordClosed -> {
                        if (passwordClosed) {
                            // Logged without the username: this is a refusal an operator may want to see,
                            // and naming the person would put an account under a security restriction into
                            // logs/server.log, which travels further than the table it came from.
                            Console.log("🛡 Password sign-in refused — the account's owner has closed it");
                            return Future.failedFuture("[%s] Wrong user or password".formatted(ModalityAuthenticationI18nKeys.AuthnWrongUserOrPasswordError));
                        }
                        return continueAfterPasswordRestrictionCheck(userPerson, fa, accountId, password, normalizedUsername, runId, isBackofficeAuthentication);
                    });
            });
    }

    /** The rest of the password login, once the account is known not to have closed this way in. */
    private Future<?> continueAfterPasswordRestrictionCheck(Person userPerson, FrontendAccount fa, Object accountId,
                                                            String password, String normalizedUsername, String runId,
                                                            boolean isBackofficeAuthentication) {
        if (!StoredPasswords.matches(password, fa.getPassword(), fa.getSalt())) {
            // Deliberately not logging what was typed. A failed attempt is very often a real
            // password — the one for another account, or the right one with a typo — and
            // logging it wrote live credentials into logs/server.log in clear, where they
            // outlive the session, get shipped to log aggregation, and sit in backups.
            return Future.failedFuture("[%s] Wrong user or password".formatted(ModalityAuthenticationI18nKeys.AuthnWrongUserOrPasswordError));
        }
        // This tab has just proved the password: for a few minutes it may add a passkey or change the email
        // without typing it again — what lets the back office offer a passkey straight after this sign-in.
        // Usable only once a session for this account exists in this tab. See CredentialChangeProof.
        CredentialChangeProof.notePasswordProved(runId, accountId);
        Object personId = userPerson.getPrimaryKey();
        ModalityUserPrincipal modalityUserPrincipal = new ModalityUserPrincipal(personId, accountId);
        // A back-office login is not an address: no guest record or booking was ever made under it, so there is
        // nothing to link — and passing it to the linkers below would treat it as one.
        if (BackofficeLogins.isLogin(normalizedUsername))
            return mintOrAskForSecondFactor(modalityUserPrincipal, personId, accountId, isBackofficeAuthentication, runId);
        // Both linker calls below stay on this side of the second-factor step: they are a data
        // fix-up keyed on a password that has just been proven, not a session — they push nothing
        // and grant nothing, and a login that then stops at the step-up leaves them correctly done.
        // Link any guest Person records with the same email, in case the user booked
        // as a guest before logging in. Fire-and-forget.
        GuestPersonLinker.linkGuestPersonsToAccount(normalizedUsername, accountId, dataSourceModel)
            .onFailure(err -> Console.log("GuestPersonLinker failed on login for " + normalizedUsername + ": " + err));
        // Attach the person-less guest bookings the React front office makes under this
        // address to the owner Person — only if THIS session verified the address by
        // redeeming a link or code for it (a password proves the account, not the
        // address; see the linker). Awaited before the login push so the first /orders
        // load already sees them, but a failure must never keep anyone from signing in.
        return GuestPersonLinker.linkGuestDocumentsToPerson(normalizedUsername, personId, false, runId, dataSourceModel)
            .otherwise(err -> {
                Console.log("GuestPersonLinker (documents) failed on login for " + normalizedUsername + ": " + err);
                return null;
            })
            // isBackofficeAuthentication was captured at the top of authenticateWithUsernamePassword,
            // before any async hop, which is the only place it can be read — see AuthenticatedState.createFor,
            // and why it is threaded through here rather than re-read.
            .compose(ignored -> mintOrAskForSecondFactor(modalityUserPrincipal, personId, accountId, isBackofficeAuthentication, runId));
    }

    /**
     * The password was right. Either this signs the user in, or it stops one step short and asks for a
     * second factor.
     *
     * <p>Everything before this point is unchanged, and everything after it is the login that always
     * existed. What sits between is the whole step-up: under a policy that asks for a factor on a
     * back-office login, an account that HOLDS one gets the pending marker instead of a session —
     * nothing is minted, nothing is pushed, no {@code auth_session} family is opened, and the client
     * stays logged out until it answers on the same runId. A session for someone who has proved one
     * factor would be a session; a "restricted" principal would be one too, and the client renders the
     * app for any principal at all.
     *
     * <p>The four answers, in the order they are decided:
     * <ul>
     * <li>policy off, or not a back-office login — mint exactly as before. The requirement attaches to
     *     back-office authentication, not to the account.</li>
     * <li>a verifier could not answer — refused, with an honest "temporarily unavailable". An
     *     unapplied migration, a rotated-away key or a pool timeout must not become a silent,
     *     organisation-wide downgrade to password-only; see {@link SecondFactorVerifiers}.</li>
     * <li>a confirmed factor — hold the proven login in {@link PendingSecondFactorStore} and return the
     *     marker. If the store is full the login fails with the ordinary credentials error rather than
     *     minting: refusing a login is recoverable, minting a one-factor back-office session is not.</li>
     * <li>no confirmed factor — a setup-only session under {@code required} (never refused, 2026-11-07), minted
     *     otherwise.</li>
     * </ul>
     */
    private Future<Object> mintOrAskForSecondFactor(ModalityUserPrincipal principal, Object personId, Object accountId,
                                                    boolean isBackofficeAuthentication, String runId) {
        if (!SecondFactorPolicy.get().asksForFactor(isBackofficeAuthentication))
            return mintAndPush(principal, isBackofficeAuthentication, runId);
        return SecondFactorVerifiers.enrolmentOf(accountId)
            .compose(enrolment -> {
                if (enrolment.unavailable()) {
                    // FAIL CLOSED. The account may well hold a factor; nothing here can tell, and
                    // "cannot tell" minted is a one-factor back-office session. The account id and
                    // the failing method code go to the log — the operator needs both to find the
                    // cause — while the caller is told the truth and nothing more.
                    Console.log(LOG_PREFIX + "🛑 Back-office login REFUSED for account " + accountId
                                + ": second-factor verifier(s) " + enrolment.unavailableMethodsText()
                                + " could not answer (see the verifier's own line above for why)");
                    return Future.failedFuture("[%s] Second-factor verification is temporarily unavailable".formatted(ModalityAuthenticationI18nKeys.AuthnSecondFactorUnavailableError));
                }
                List<String> methods = enrolment.methods();
                if (methods.isEmpty()) {
                    // `required`: a GRACE PERIOD, then setup first (David, 2026-11-30). Before the account's deadline
                    // (the set-up-by date, or its creation plus the grace days) the back office opens as before and
                    // reminds its owner to add a device. From the deadline, no approved factor means a SETUP-ONLY
                    // session — front-office audience, so the back office refuses it everywhere while its owner adds a
                    // device (SecondFactorAccess). Never a refusal (David, 2026-11-07): refusing left a super
                    // administrator with no device locked out. What keeps a password alone from being enough is that
                    // the first device waits for a super administrator (SecondFactorPolicy.isFactorApprovalRequired).
                    if (!SecondFactorPolicy.get().isRequiredConfigured())
                        return mintAndPush(principal, isBackofficeAuthentication, runId);
                    return SecondFactorAccess.isSetupFirstFor(accountId).compose(setupFirst -> {
                        if (Boolean.TRUE.equals(setupFirst)) {
                            Console.log(LOG_PREFIX + "Setup-only session for account " + accountId + " (no approved second factor, deadline passed)");
                            return mintSetupOnly(principal, runId);
                        }
                        return mintAndPush(principal, isBackofficeAuthentication, runId);
                    });
                }
                return holdForSecondFactor(personId, accountId, isBackofficeAuthentication, runId, methods);
            });
    }

    /** The login as it has always been: mint the session from the captured back-office flag, then push it. */
    private Future<Object> mintAndPush(ModalityUserPrincipal principal, boolean isBackofficeAuthentication, String runId) {
        // `pwd` alone, and reaching here means alone: a login that needed a second factor returned above
        // and is minted by whichever gateway completes it, naming both.
        return AuthenticatedState.createFor(principal, isBackofficeAuthentication,
                SessionAudience.ofBackofficeFlag(isBackofficeAuthentication),
                SessionMethod.of(SessionMethod.PASSWORD))
            .compose(authenticatedState -> PushServerService.pushState(authenticatedState, runId))
            .map(ignored -> null);
    }

    /**
     * A back-office password login of an account that must still set up its first factor: the BACK-OFFICE tier (the
     * brisk lifetime) but the FRONT-OFFICE audience, so every back-office guard refuses it and the only things it can
     * do there are the caller's own setup calls. See {@link SecondFactorAccess}.
     */
    private Future<Object> mintSetupOnly(ModalityUserPrincipal principal, String runId) {
        return AuthenticatedState.createFor(principal, true,
                SessionAudience.FRONT_OFFICE,
                SessionMethod.of(SessionMethod.PASSWORD))
            .compose(authenticatedState -> PushServerService.pushState(authenticatedState, runId))
            .map(ignored -> null);
    }

    /** Parks the proven login against its runId and tells the client what it may answer with. */
    private Future<Object> holdForSecondFactor(Object personId, Object accountId, boolean isBackofficeAuthentication,
                                               String runId, List<String> methods) {
        PendingSecondFactor pending = new PendingSecondFactor(personId, accountId, isBackofficeAuthentication, methods,
            System.currentTimeMillis() + PendingSecondFactorStore.TTL_MILLIS, MAX_SECOND_FACTOR_ATTEMPTS);
        if (!PendingSecondFactorStore.getInstance().put(runId, pending))
            // Store full (or no runId to key on): the same answer as a wrong password, because the
            // alternative — minting anyway — is a back-office session on one factor.
            return Future.failedFuture("[%s] Wrong user or password".formatted(ModalityAuthenticationI18nKeys.AuthnWrongUserOrPasswordError));
        // The person id and the factor kinds, never the username and never a code: this line says
        // "somebody's back-office login is waiting", not who typed what.
        Console.log(LOG_PREFIX + "Second factor required for person " + personId + " (" + String.join(",", methods) + ")");
        return Future.succeededFuture(SecondFactorMarker.json(methods,
            PendingSecondFactorStore.TTL_MILLIS / 1000, MAX_SECOND_FACTOR_ATTEMPTS));
    }

    private Future<Void> sendAccountCreationLink(InitiateAccountCreationCredentials credentials) {
        // We check that the requested account doesn't exist in the database. If it doesn't exist, we send an
        // "Account creation" email as requested. But if it exists, we send an "Account already exists" email instead.
        // For this later case, we still create a login link that will actually act as a magic link.
        String loginRunId = ThreadLocalStateHolder.getRunId(); // Capturing the loginRunId before async operation
        boolean verificationCodeOnly = credentials.isVerificationCodeOnly();
        // The user's chosen UI language flows in via InitiateAccountCreationCredentials so the
        // email matches what they saw on the sign-up page.
        String lang = Strings.toSafeString(credentials.getLanguage());
        // Asked by the stored spelling: x@googlemail.com must find the account x@gmail.com already has, and be
        // told so, rather than be offered a second account for the same inbox.
        String email = EmailAddresses.canonical(credentials.getEmail());
        // An address with no dot after the @ is the shape of a back-office login (V0187), and no inbox: it can neither
        // receive the creation mail nor become an account's username without being taken for a login
        if (BackofficeLogins.isLogin(email))
            return Future.failedFuture("[%s] Invalid email address".formatted(ModalityAuthenticationI18nKeys.AuthnNoSuchUserAccountError));
        return EntityStore.create(dataSourceModel)
            .<FrontendAccount>executeQuery("select FrontendAccount where corporation=$1 and lower(username)=lower($2) limit 1", 1, email)
            .compose(accounts -> {
                    boolean doesntExists = accounts.isEmpty();
                    // The "already exists" mail carries a sign-in link, so an account whose password is closed gets the
                    // passkey notice instead (V0096). Read fail-open: the link's redeem path reads it again, fail-closed.
                    if (!doesntExists)
                        return AccountSignInRestrictionStore.isPasswordClosedForEmail(email)
                            .compose(closed -> Boolean.TRUE.equals(closed)
                                ? PasswordClosedNotice.send(email, lang)
                                : sendAccountCreationMail(credentials, false, verificationCodeOnly, loginRunId, lang));
                    return sendAccountCreationMail(credentials, true, verificationCodeOnly, loginRunId, lang);
                }
            );
    }

    private Future<Void> sendAccountCreationMail(InitiateAccountCreationCredentials credentials, boolean doesntExists,
                                                 boolean verificationCodeOnly, String loginRunId, String lang) {
        // Pick the right template for the branch, then render body + subject in the user's language.
        LocalizedMailTemplate template = doesntExists
            ? (verificationCodeOnly ? CREATE_ACCOUNT_WITH_VERIFICATION_CODE_MAIL : CREATE_ACCOUNT_MAIL)
            : CREATE_ACCOUNT_ALREADY_EXISTS_MAIL;
        return MagicLinkService.createAndSendMagicLink(
            loginRunId,
            credentials,
            null,
            doesntExists ? CREATE_ACCOUNT_ACTIVITY_PATH_FULL : ModalityMagicLinkAuthenticationGateway.MAGIC_LINK_ACTIVITY_PATH_FULL,
            MAIL_FROM_NAME,
            doesntExists ? CREATE_ACCOUNT_MAIL_FROM : CREATE_ACCOUNT_ALREADY_EXISTS_MAIL_FROM,
            template.renderSubject(lang),
            template.renderBody(lang),
            dataSourceModel
        );
    }

    private Future<String> continueAccountCreation(ContinueAccountCreationCredentials credentials) {
        // Marks the token as used by THIS session; finaliseAccountCreation() below then accepts it
        // from the same session only (see MagicLinkService.loadMagicLinkForAccountCreation).
        return MagicLinkService.loadMagicLinkFromTokenAndMarkAsUsed(credentials.magicLinkTokenOrVerificationCode(), dataSourceModel)
            .compose(magicLink -> magicLink.getLinkType() == MagicLinkType.LOGIN
                ? Future.succeededFuture(magicLink)
                // Only account-creation / login links may open the sign-up form. Reported as
                // unrecognised: to whoever pasted a booking-access token here, that is the truth.
                : Future.<MagicLink>failedFuture("[%s] Magic link not found".formatted(ModalityAuthenticationI18nKeys.LoginLinkUnrecognisedError)))
            .compose(magicLink -> MagicLinkService.loadUserPersonFromMagicLink(magicLink)
                .compose(userPerson -> {
                    String email = magicLink.getEmail();
                    if (userPerson != null)
                        return Future.succeededFuture("[%s] There is already an account associated with %s".formatted(ModalityAuthenticationI18nKeys.CreateAccountAlreadyExistsError, email));
                    return Future.succeededFuture(email);
                })
            );
    }

    private Future<Object> finaliseAccountCreation(FinaliseAccountCreationCredentials credentials) {
        // Captured before the async chain: identifies the tab that typed the code / clicked the link.
        String runId = ThreadLocalStateHolder.getRunId();
        // The credential must be a LOGIN-type link that is unexpired and unused — or the token this
        // same session already claimed through ContinueAccountCreation. Until 2026-09 this loaded the
        // row with every check off: an unscoped, year-long BOOKING_ACCESS code (one per guest booking)
        // was accepted, and nothing was ever consumed, so guessing 6 digits could mint a password
        // account for somebody else's email.
        return MagicLinkService.loadMagicLinkForAccountCreation(credentials.magicLinkTokenOrVerificationCode(), runId, dataSourceModel)
            .compose(magicLink -> {
                // Above the link's store so the usage mark below can be staged next to the account insert.
                UpdateStore updateStore = UpdateStore.createAbove(magicLink.getStore());
                FrontendAccount fa = updateStore.insertEntity(FrontendAccount.class);
                // Canonical even for a link issued before EmailAddresses existed (V0173's trigger would fold it
                // anyway); the salt follows, so it is the address the account was created under.
                String email = EmailAddresses.canonical(magicLink.getEmail());
                String salt = email; // like KBS2 for now
                fa.setUsername(email);
                fa.setSalt(salt);
                fa.setPassword(StoredPasswords.encrypt(credentials.password(), salt));
                fa.setCorporation(1);
                // Consume the credential in the same transaction as the account it creates: a code is
                // single-use from here on, and neither write can land without the other.
                if (magicLink.getUsageDate() == null)
                    MagicLinkService.stageMagicLinkUsage(updateStore, magicLink, runId);
                return updateStore.submitChanges()
                    .compose(ignored -> {
                        // Link any guest Person records (created during guest bookings) that share
                        // this email to the new account. Fire-and-forget: failures are logged but
                        // don't block the response.
                        GuestPersonLinker.linkGuestPersonsToAccount(email, fa.getPrimaryKey(), dataSourceModel)
                            .onFailure(err -> Console.log("GuestPersonLinker failed on account creation for " + email + ": " + err));
                        return Future.succeededFuture(fa.getPrimaryKey());
                    });
            });
    }

    /**
     * Refuses an email change onto an address another account already signs in with.
     *
     * <p>Without it the change went all the way to its confirmation, and only there met the unique constraint on
     * (corporation, username): the member saw a database error, the link was spent, and every retry did the same
     * (production, 25 Nov 2026: four in 19 minutes). Matched as sign-in matches — case-insensitively, on the stored
     * (canonical) spelling — so neither an exact duplicate nor a case variant that sign-in could not tell apart
     * from the other account gets through. Every account counts, disabled ones included: the constraint does not
     * exempt them either. The requester's own row is the one whose username is exactly {@code ownUsername}.
     *
     * <p>Says whether an address has an account, which the public {@code checkEmailExists} already does; both
     * callers ask only once the change is proved (password, recovery window, or the link itself), and the sending
     * one on that endpoint's rate limit. Not asked for a back-office login account, whose username does not move.
     */
    private Future<Void> refuseAddressOfAnotherAccount(String newEmail, String ownUsername) {
        return EntityStore.create(dataSourceModel)
            .<FrontendAccount>executeQuery("select id from FrontendAccount where corporation=$1 and lower(username)=lower($2) and username!=$3 limit 1",
                1, EmailAddresses.canonical(newEmail), Strings.toSafeString(ownUsername))
            .compose(accounts -> accounts.isEmpty() ? Future.succeededFuture()
                // The key the sign-up refusal already uses; no address in the message, which reaches the logs
                : Future.failedFuture("[%s] There is already an account associated with this address".formatted(ModalityAuthenticationI18nKeys.CreateAccountAlreadyExistsError)));
    }

    private Future<Void> sendEmailUpdateLink(InitiateEmailUpdateCredentials credentials) {
        // Capturing the required client state info from thread local (before it will be wiped out by the async call)
        String runId = ThreadLocalStateHolder.getRunId();
        // Render the email in the user's current language — mirrors what they saw in the profile page.
        String lang = Strings.toSafeString(credentials.getLanguage());
        // Nothing is sent until the change is proved: the current password, or a recovery minutes old.
        // Changing the sign-in email changes who can recover the account — whoever holds the new address can
        // then use "forgot password" — so a session alone must not be able to do it. See CredentialChangeProof.
        // Both futures are started here, on the caller's thread, because both read the caller from it.
        // The new address must be one (see sendAccountCreationLink): a login-shaped value would turn the account into a login
        if (BackofficeLogins.isLogin(EmailAddresses.canonical(credentials.getEmail())))
            return Future.failedFuture("[%s] Invalid email address".formatted(ModalityAuthenticationI18nKeys.AuthnNoSuchUserAccountError));
        // Metered on the public lookup's budget (emailHasAccount): the refusal below says whether an address has an
        // account, and a member holding their own password must not get an unmetered way to ask that of any address.
        // On the caller's thread: the client address is the bridge's stamp, gone after the first async step.
        if (!CallerRateLimit.EMAIL_LOOKUP.tryAcquire(ThreadLocalStateHolder.getClientAddress()))
            return Future.failedFuture("[%s] Too many email changes, please try again later".formatted(ModalityAuthenticationI18nKeys.AuthnMagicLinkRateLimitedError));
        Future<Void> proved = CredentialChangeProof.require(credentials.getCurrentPassword(), dataSourceModel);
        Future<UserClaims> claims = getUserClaims(); // to get the account's current sign-in name (the credential holds the new email)
        return proved
            .compose(ignored -> claims)
            // Before any mail: a link to an address that is taken could only fail when clicked. Not for a back-office
            // login, whose username stays and whose new mailbox may be shared (V0187) — as finaliseEmailUpdate skips it
            .compose(userClaims -> (BackofficeLogins.isLogin(userClaims.username()) ? Future.<Void>succeededFuture()
                    : refuseAddressOfAnotherAccount(credentials.getEmail(), userClaims.username()))
                .map(ignored -> userClaims))
            .compose(userClaims -> MagicLinkService.createAndSendMagicLink(
                    runId,
                    credentials, // contains the new email (the one to send the link to)
                    // The account's USERNAME, not the person's email: confirming the link finds the account by this
                    // value, so it must name the requester's own account. A person's email is a field a client can
                    // write and may differ from the login — set to somebody else's sign-in address, it made the
                    // confirmed change land on THEIR account. The username is only written by the server.
                    userClaims.username(),
                    UPDATE_EMAIL_ACTIVITY_PATH_FULL,
                MAIL_FROM_NAME,
                UPDATE_EMAIL_MAIL_FROM,
                UPDATE_EMAIL_MAIL.renderSubject(lang),
                UPDATE_EMAIL_MAIL.renderBody(lang),
                    dataSourceModel
                )
            );
    }

    /**
     * The person whose account asked for this change: the one whose username is EXACTLY the link's oldEmail, which
     * sendEmailUpdateLink copied from the requesting account itself.
     *
     * <p>Exact, not the case-insensitive match sign-in links use: the unique constraint on (corporation, username) is
     * case-sensitive, so {@code lower()} could name ANOTHER account whose username differs only in case — and the
     * confirmed change would then rewrite that account's login. A link with no oldEmail is not an email change at
     * all, and changes nothing.
     */
    private static Future<Person> loadRequesterOfEmailChange(MagicLink magicLink) {
        String requesterUsername = magicLink.getOldEmail();
        if (requesterUsername == null)
            return Future.succeededFuture(null);
        return magicLink.getStore()
            .<Person>executeQuery("select email,frontendAccount.id from Person where frontendAccount.(corporation=$1 and username=$2 and !disabled) order by removed, owner desc, id limit 1", 1, requesterUsername)
            .map(persons -> persons.isEmpty() ? null : persons.get(0));
    }

    private Future<Void> finaliseEmailUpdate(FinaliseEmailUpdateCredentials credentials) {
        // We check the validity of the token, and if valid, we load the user person. Its own loader: the general one
        // refuses a link into an account whose password is closed, and this one only changes an address (see there)
        return MagicLinkService.loadEmailChangeLinkAndMarkAsUsed(credentials.magicLinkTokenOrVerificationCode(), dataSourceModel)
            .compose(magicLink -> loadRequesterOfEmailChange(magicLink)
                .compose(userPerson -> {
                    // No account at the link's old address any more — a second pending change clicked after
                    // the first took effect. A refusal, not an exception: an exception here leaves the bus
                    // call with no reply at all, and the person watching a spinner until it times out.
                    if (userPerson == null)
                        return Future.failedFuture("[%s] No such user account".formatted(ModalityAuthenticationI18nKeys.AuthnNoSuchUserAccountError));
                    // We change the email in both the account, and the user person — except on a back-office login
                    // account (V0187), where the email is only the mailbox and the login stays as it is. The
                    // previous-address notice then goes to the previous MAILBOX, which is the person's old email.
                    boolean loginAccount = BackofficeLogins.isLogin(magicLink.getOldEmail());
                    // Asked again here, not only when the link was sent: another account may have taken the address
                    // since, and links sent before the check existed are still out there. Only when the username
                    // moves: a login account's username stays, so its new mailbox may be shared (V0187).
                    Future<Void> addressFree = loginAccount ? Future.succeededFuture()
                        : refuseAddressOfAnotherAccount(magicLink.getEmail(), magicLink.getOldEmail());
                    return addressFree.compose(free -> {
                        UpdateStore updateStore = UpdateStore.create(dataSourceModel);
                        String previousAddress = loginAccount ? userPerson.getEmail() : magicLink.getOldEmail();
                        if (!loginAccount)
                            updateStore.updateEntity(userPerson.getFrontendAccount()).setUsername(magicLink.getEmail());
                        updateStore.updateEntity(userPerson).setEmail(magicLink.getEmail());
                        // Once committed, the previous address is told: the confirmation link went to the NEW one,
                        // so otherwise the address the owner still reads hears nothing. Not awaited — the change is
                        // done whether or not the mail goes, and the notice logs its own failure (EmailChangeNotice).
                        return updateStore.submitChanges()
                            .onSuccess(ignored -> EmailChangeNotice.send(previousAddress, magicLink.getEmail(), magicLink.getLang()))
                            .<Void>map(ignored -> null);
                    });
                }));
    }

    @Override
    public boolean acceptsUserId() {
        Object userId = ThreadLocalStateHolder.getUserId();
        return userId instanceof ModalityUserPrincipal;
    }

    @Override
    public Future<?> verifyAuthenticated() {
        Object userId = ThreadLocalStateHolder.getUserId();
        Console.log("👮 Checking userId=[%s]".formatted(userId));
        return queryModalityUserPerson("id")
            .map(ignoredQueryResult -> userId);
    }

    @Override
    public Future<UserClaims> getUserClaims() {
        return queryModalityUserPerson("frontendAccount.username,email,phone")
            .map(userPerson -> {
                String username = userPerson.evaluate("frontendAccount.username");
                String email = userPerson.getEmail();
                String phone = userPerson.getPhone();
                return new UserClaims(username, email, phone, null);
            });
    }

    private Future<Person> queryModalityUserPerson(String fields) {
        // Capturing the required client state info from thread local (before it will be wiped out by the async call)
        Object userId = ThreadLocalStateHolder.getUserId();
        // The back-office account check below is driven by the token's audience, NOT by the `backoffice`
        // flag this message carries. Same condition, different source, and the change is only visible to
        // one caller: the flag could say `fo` to have the check skipped and `bo` afterwards to use what
        // passing it grants, which is the hole the audience closes. The audience was settled when a
        // credential was checked and signed in, so it cannot be moved by asking.
        //
        // NOT a stricter check. The check stays CONDITIONAL, because making it unconditional would refuse
        // every member in the front office — their accounts are not `backoffice`, and nor should they be.
        // A front-office session skips it exactly as before; a back-office one must pass it, as it already
        // did. Only the lie stops working.
        //
        // Null (nothing verified on this message) reads as front office, which keeps an untokened caller
        // behaving as it does today rather than failing a check it has never been asked. That is safe here
        // because the audience only ever RELAXES this query: it cannot grant anything, and what a
        // back-office session may then DO is fenced by RouteAccessGuard, which refuses a null outright.
        boolean isBackofficeAuthentication =
            Boolean.TRUE.equals(StateAccessor.getVerifiedBackoffice(ThreadLocalStateHolder.getThreadLocalState()));
        // Which flavour of view-as pass must be live (see checkSupportViewStillLive below), read from the
        // EFFECTIVE audience: the verified one when this message proved one, the session's flag otherwise.
        // The verified value alone is not enough here. The authorization push that follows a redeem runs on a
        // state rebuilt from the session, before the new token has come back, so it carries no verified
        // audience: a back-office view then read as a front-office one, found no live SUPPORT_VIEW row, and
        // the push failed - the borrowed back office opened with no rights at all, for every target.
        // Whenever a token is presented the verified audience still decides, so a caller cannot move this by
        // claiming; the account filter above keeps the verified audience alone.
        boolean isBackofficeView = ThreadLocalStateHolder.isEffectivelyBackoffice();
        if (!(userId instanceof ModalityUserPrincipal modalityUserPrincipal))
            return Future.failedFuture("[%s] This userId object is not recognized by Modality".formatted(ModalityAuthenticationI18nKeys.AuthnUnrecognizedUserIdError));
        return EntityStore.create(dataSourceModel)
            .<Person>executeQuery("select " + fields + " from Person where id=$1 and frontendAccount.(id=$2 and !disabled and ($3=false or backoffice))", modalityUserPrincipal.getUserPersonId(), modalityUserPrincipal.getUserAccountId(), isBackofficeAuthentication)
            .compose(persons -> {
                if (persons.size() != 1)
                    return Future.failedFuture("[%s] No such user account".formatted(ModalityAuthenticationI18nKeys.AuthnNoSuchUserAccountError));
                Person userPerson = persons.get(0);
                if (!modalityUserPrincipal.isSupportView())
                    return Future.succeededFuture(userPerson);
                // Support views end on their own. This runs on the verification and claims round
                // trips — i.e. on reconnection and on every authorization refresh — so an agent who
                // simply leaves the tab open does not keep the borrowed account open indefinitely.
                //
                // The principal cannot say WHICH flavour of view it is — front-office SUPPORT_VIEW
                // or back-office BACKOFFICE_VIEW carry the same (target, account, agent) shape. The
                // live magic_link row's type is the only separator, so the context the session
                // presents under picks the type the row must have. That yields mutual exclusion in
                // both directions: a front-office pass presented under the back-office flag finds
                // no live BACKOFFICE_VIEW row and dies here, and a back-office pass presented
                // without the flag finds no live SUPPORT_VIEW row.
                // This replaced the earlier flat refusal of support views in the back office, which
                // predated the BACKOFFICE_VIEW flavour: a support view is no longer only a
                // front-office affordance, but each pass still opens exactly the door it was
                // minted for.
                //
                // The row type is now the ONLY separator, where it used to have the backoffice
                // column behind it: this comment said a front-office pass under the back-office
                // flag "also fails the backoffice filter in the person query above, since
                // front-office targets never hold the flag". They can hold it now — a super admin
                // may open a staff account's front office (loadSupportViewTarget in the magic-link
                // gateway), so that second line of defence is gone and only the type check stands.
                //
                // Known residual, accepted, and wider than it was: the old refusal was
                // unconditional, this one depends on DB state. If the SAME (target, agent) pair
                // holds live rows of BOTH flavours in one 30-minute window — previously that
                // needed the target's backoffice flag granted mid-window, now it needs only the
                // same super admin to mint both passes — a tampered front-office session claiming
                // the backoffice flag could ride the BO row's liveness. Still no privilege gained,
                // and for a sharper reason than before: the only caller who can reach this is a
                // super admin, who can mint a back-office view openly anyway (and writes stay
                // blocked either way). Closing it would need the principal to carry its flavour,
                // which the identity-binding token will eventually provide — milestone M1 of
                // docs/security/backoffice-second-factor-totp-design.md.
                return checkSupportViewStillLive(modalityUserPrincipal,
                        isBackofficeView ? MagicLinkType.BACKOFFICE_VIEW : MagicLinkType.SUPPORT_VIEW)
                    .map(ignored -> userPerson);
            });
    }

    /** How long a support member may keep a borrowed account open before the pass has to be re-issued. Shared by both flavours. */
    private static final Duration SUPPORT_VIEW_SESSION_DURATION = Duration.ofMinutes(30);

    /**
     * Fails when the grant behind a support-view session has run out.
     *
     * <p>Resolves both usernames rather than trusting the principal alone: the grant is recorded
     * against the pair (account viewed, member of staff viewing), and matching on both is what
     * stops one agent's fresh pass from silently extending another's expired session.
     *
     * @param linkType the flavour the session's context calls for — see the caller for how the
     *                 claimed {@code backoffice} flag maps to it and why that is safe
     */
    private Future<Void> checkSupportViewStillLive(ModalityUserPrincipal principal, MagicLinkType linkType) {
        EntityStore entityStore = EntityStore.create(dataSourceModel);
        return Future.all(
            entityStore.<Person>executeQuery("select frontendAccount.username from Person where id=$1 limit 1", principal.getUserPersonId()),
            entityStore.<Person>executeQuery("select frontendAccount.username from Person where id=$1 limit 1", principal.getSupportAgentPersonId())
        ).compose(compositeFuture -> {
            EntityList<Person> targets = compositeFuture.resultAt(0);
            EntityList<Person> agents = compositeFuture.resultAt(1);
            Person targetPerson = Collections.first(targets);
            Person agentPerson = Collections.first(agents);
            if (targetPerson == null || agentPerson == null)
                return Future.failedFuture("[%s] Support view session has ended".formatted(ModalityAuthenticationI18nKeys.SupportViewLinkInvalidError));
            return MagicLinkService.loadLiveSupportViewLink(
                    targetPerson.evaluate("frontendAccount.username"),
                    agentPerson.evaluate("frontendAccount.username"),
                    SUPPORT_VIEW_SESSION_DURATION,
                    linkType,
                    dataSourceModel)
                .mapEmpty();
        });
    }

    @Override
    public boolean acceptsUpdateCredentialsArgument(Object updateCredentialsArgument) {
        // The second type has no serial codec, so only server code — the magic-link gateway, after a
        // redeemed recovery link — can hand one over. See SetPasswordAfterRecoveryCredentials.
        return updateCredentialsArgument instanceof UpdatePasswordCredentials
               || updateCredentialsArgument instanceof SetPasswordAfterRecoveryCredentials;
    }

    @Override
    public Future<?> updateCredentials(Object updateCredentialsArgument) {
        if (!acceptsUpdateCredentialsArgument(updateCredentialsArgument))
            return Future.failedFuture(getClass().getSimpleName() + ".updateCredentials() requires a " + UpdatePasswordCredentials.class.getSimpleName() + " argument");
        // Which proof of identity came with this change. A recovery flow has already matched a redeemed
        // link to this runId; a session has proved only that it was opened by the owner, at some point.
        boolean afterRecovery = updateCredentialsArgument instanceof SetPasswordAfterRecoveryCredentials;
        String oldPassword = afterRecovery ? null : ((UpdatePasswordCredentials) updateCredentialsArgument).oldPassword();
        String newPassword = afterRecovery
            ? ((SetPasswordAfterRecoveryCredentials) updateCredentialsArgument).newPassword()
            : ((UpdatePasswordCredentials) updateCredentialsArgument).newPassword();
        // A support view may look, not change. Checked here, synchronously, while the calling
        // principal is still on the thread — see refuseIfSupportView().
        Future<?> refusal = refuseIfSupportView();
        if (refusal != null)
            return refusal;
        // A floor on the new password here, not only in the browser: the browser's rules are UX, and the
        // recovery route reaches this line with nothing else checked. An empty one would be stored — and then
        // accepted by every password sign-in — and a null would throw inside the hash. Only the length:
        // the fuller rules (a capital, a digit, a symbol) belong to the forms that can explain them.
        if (newPassword == null || newPassword.length() < MIN_NEW_PASSWORD_LENGTH)
            return Future.failedFuture("[%s] The new password is too short".formatted(ModalityAuthenticationI18nKeys.AuthnNewPasswordTooShortError));
        // A change from a SESSION must name the current password, and there is no exception for an
        // account that has none.
        //
        // The reason is the stolen laptop. A session is bounded — hours idle, a day at most, and ended by
        // "sign out my other devices" — while a password is not. Letting a session set one turns a taken
        // session into an account, which outlives every control on the Security page. That is equally true
        // of an account with no password yet: a thief holding its session could create one. So a session
        // proves the old password or changes nothing; somebody who has none sets their first through the
        // emailed link, where the mailbox is the proof. Refused here rather than handed to the hash, which
        // would throw on a null (Md5 calls getBytes on it) instead of refusing.
        if (!afterRecovery && Strings.isEmpty(oldPassword))
            return Future.failedFuture("[%s] The old password is not matching".formatted(ModalityAuthenticationI18nKeys.AuthnOldPasswordNotMatchingError));
        return queryModalityUserPerson("frontendAccount.(username, password, salt)")
            .compose(userPerson -> {
                FrontendAccount fa = userPerson.getFrontendAccount();
                Object accountId = Entities.getPrimaryKey(userPerson.getForeignEntityId("frontendAccount"));
                // Read with the FAIL-CLOSED variant, unlike the sign-in path: if the restriction cannot be
                // read, refuse. A person retries in a minute; a restricted account that got a password
                // back because the database was slow is the control quietly failing when it matters.
                return AccountSignInRestrictionStore.readPasswordClosed(accountId)
                    .compose(passwordClosed -> {
                        // "Stop my password working" (V0096) closes this too, from EITHER route. From a
                        // session that is the point of refusing; from recovery it is what closing recovery
                        // means in practice — the link can still be redeemed, but it cannot put a password
                        // back. The owner lifts it deliberately, on the Security page.
                        if (passwordClosed)
                            return Future.failedFuture("[%s] Password sign-in is closed on this account".formatted(ModalityAuthenticationI18nKeys.AuthnPasswordSignInClosedError));
                        if (!afterRecovery && !StoredPasswords.matches(oldPassword, fa.getPassword(), fa.getSalt()))
                            return Future.failedFuture("[%s] The old password is not matching".formatted(ModalityAuthenticationI18nKeys.AuthnOldPasswordNotMatchingError));
                        String storedEncryptedPassword = StoredPasswords.encrypt(newPassword, fa.getSalt());
                        UpdateStore updateStore = UpdateStore.createAbove(fa.getStore());
                        FrontendAccount ufa = updateStore.updateEntity(fa);
                        ufa.setPassword(storedEncryptedPassword);
                        // Map the SubmitChangesResult to null — the client only needs success/failure,
                        // and SubmitChangesResult has no registered SerialCodec so returning it would
                        // cause the bus-call reply to throw IllegalArgumentException during encode,
                        // leaving the client's Promise un-resolved until its 30 s timeout.
                        return updateStore.submitChanges().map(ignored -> null);
                    });
            });
    }

    @Override
    public Future<Void> logout() {
        return LogoutPush.pushLogoutMessageToClient();
    }

}
