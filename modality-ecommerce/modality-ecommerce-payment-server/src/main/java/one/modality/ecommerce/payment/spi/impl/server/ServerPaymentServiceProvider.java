package one.modality.ecommerce.payment.spi.impl.server;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.service.MultipleServiceProviders;
import dev.webfx.platform.util.Arrays;
import dev.webfx.platform.util.Booleans;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.Strings;
import dev.webfx.platform.util.collection.Collections;
import dev.webfx.stack.db.query.ClientQueryGuard;
import dev.webfx.stack.db.query.ClientScopeToken;
import dev.webfx.stack.db.query.QueryArgument;
import dev.webfx.stack.db.query.QueryResult;
import dev.webfx.stack.db.query.ServerCallerParameters;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.orm.entity.*;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import dev.webfx.stack.session.state.SystemUserId;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.entities.*;
import one.modality.base.shared.entities.db.DatabasePayment;
import one.modality.base.shared.entities.triggers.Triggers;
import one.modality.ecommerce.document.service.DocumentAggregate;
import one.modality.ecommerce.document.service.DocumentService;
import one.modality.ecommerce.document.service.SubmitDocumentChangesArgument;
import one.modality.ecommerce.document.service.events.AbstractDocumentEvent;
import one.modality.ecommerce.document.service.events.AbstractExistingMoneyTransferEvent;
import one.modality.ecommerce.document.service.events.book.*;
import one.modality.ecommerce.document.service.events.gateway.UpdateMoneyTransferEvent;
import one.modality.ecommerce.document.service.events.registration.documentline.RemoveDocumentLineEvent;
import one.modality.ecommerce.history.server.HistoryRecorder;
import one.modality.ecommerce.payment.*;
import one.modality.ecommerce.payment.server.gateway.*;
import one.modality.ecommerce.payment.server.gateway.PaymentGateway; // for CLI
import one.modality.ecommerce.payment.spi.PaymentServiceProvider;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * @author Bruno Salmon
 */
public final class ServerPaymentServiceProvider implements PaymentServiceProvider {

    private static List<PaymentGateway> getProvidedPaymentGateways() {
        return MultipleServiceProviders.getProviders(PaymentGateway.class, () -> ServiceLoader.load(PaymentGateway.class));
    }

    private static PaymentGateway findMatchingPaymentGatewayProvider(String gatewayCompanyName) {
        return getProvidedPaymentGateways().stream()
            .filter(pg -> pg.getName().trim().equalsIgnoreCase(gatewayCompanyName.trim()))
            .findFirst()
            .orElse(null);
    }

    private static <T> Future<T> gatewayNotFoundFailedFuture(String gatewayName) {
        return Future.failedFuture("'" + gatewayName + "' payment gateway not found! (none of the registered payment gateways matches this name)");
    }

    /**
     * Determines whether a payment should use the gateway's live environment (vs sandbox).
     *
     * <p>Three rules combine with OR:
     * <ol>
     *   <li><b>KBS3 way</b> — the event has reached {@link EventState#OPEN} or later.</li>
     *   <li><b>KBS2 fallback</b> — when the event has no state, the explicit {@code event.live} flag.</li>
     *   <li><b>Per-booking override</b> — {@code document.forceLivePayment=true} forces live mode
     *       regardless of event state, so staff can test real payments on an event that is still
     *       in DRAFT / PREPARATION before opening it to the public.</li>
     * </ol>
     */
    private static boolean isLivePayment(Document document) {
        Event event = document.getEvent();
        EventState state = event.getState();
        return (state != null && state.compareTo(EventState.OPEN) >= 0)  /* KBS3 way */
               || (state == null && event.isLive())                       /* KBS2 fallback */
               || Boolean.TRUE.equals(document.isForceLivePayment());     /* per-booking override */
    }

    @Override
    public Future<GetPaymentMethodsResult> getPaymentMethods(GetPaymentMethodsArgument argument) {
        // When an eventPrimaryKey is provided directly (e.g. public-talk pre-booking flow),
        // skip the document lookup and resolve the event's org/live status in one query.
        if (argument.eventPrimaryKey() != null) {
            return getPaymentMethodsForEvent(argument.eventPrimaryKey());
        }
        // Step 1: Load event state, live flag, and the event primary key from the document.
        // The event state determines live vs test mode (KBS3 way); event.live is the KBS2 fallback;
        // document.forceLivePayment is a per-booking override for testing live payments before opening.
        // document.inPerson is the booking channel, which decides the money account (see step 2).
        return EntityStore.create()
            .<Document>executeQuery(
                "select forceLivePayment, inPerson, event.(state, live, organization) from Document where id=$1",
                argument.documentPrimaryKey())
            .compose(documents -> {
                if (documents.isEmpty())
                    return Future.failedFuture("Document not found: " + argument.documentPrimaryKey());
                Document document = documents.get(0);
                Event event = document.getEvent();
                return loadPaymentMethods(event.getOrganizationId(), event.getPrimaryKey(),
                    !Boolean.FALSE.equals(document.isInPerson()), isLivePayment(document));
            });
    }

    private Future<GetPaymentMethodsResult> getPaymentMethodsForEvent(Object eventPk) {
        return EntityStore.create()
            .<Event>executeQuery(
                "select state, live, organization, kbs3, inPersonAllowed from Event where id=$1",
                eventPk)
            .compose(events -> {
                if (events.isEmpty())
                    return Future.failedFuture("Event not found: " + eventPk);
                Event event = events.get(0);
                EventState state = event.getState();
                boolean live = state != null && state.compareTo(EventState.OPEN) >= 0
                               || state == null && event.isLive();
                // No booking yet, so no document.inPerson: predict the one it will get. Bookings created
                // without a document (public talks) are sent in-person, and the database's document insert
                // trigger turns that to online only for a KBS2 event that does not allow in-person.
                boolean inPerson = !(Boolean.FALSE.equals(event.isKbs3()) && Boolean.FALSE.equals(event.isInPersonAllowed()));
                return loadPaymentMethods(event.getOrganizationId(), eventPk, inPerson, live);
            });
    }

    // Step 2: Find the destination MoneyAccount for an online payment from this event's organization.
    // This mirrors the autoset_money_transfer_to_account trigger logic, which is what actually picks it:
    // - type.internal=true and type.customer=false → destination account (not a customer account)
    // - gatewayCompany!=null                       → only gateway-linked accounts
    // - !closed                                    → account must be active
    // - order by preferredForOnline                → online bookings prefer accounts preferred for online,
    //                                                in-person bookings prefer the others (V0116)
    // - order by event=$eventPk desc               → prefer event-specific accounts over org-level ones
    private Future<GetPaymentMethodsResult> loadPaymentMethods(EntityId organizationId, Object eventPk, boolean inPerson, boolean live) {
        Object organizationPk = Numbers.toShortestNumber(Entities.getPrimaryKey(organizationId));
        Object normalizedEventPk = Numbers.toShortestNumber(eventPk);
        return EntityStore.create()
            .<MoneyAccount>executeQuery(
                "select gatewayCompany.name,googlePayEnabled,applePayEnabled from MoneyAccount" +
                " where organization=$1 and !closed and gatewayCompany!=null" +
                " and type.internal and !type.customer" +
                " order by " + MoneyAccount.preferredForOnline + (inPerson ? "" : " desc") + ", event=$2 desc, id",
                organizationPk, normalizedEventPk)
            .map(accounts -> {
                if (accounts.isEmpty())
                    return new GetPaymentMethodsResult("Unknown", live, new GatewayPaymentMethodInfo[0]);
                MoneyAccount moneyAccount = accounts.get(0);
                String gatewayName = moneyAccount.getGatewayCompany().getName();
                PaymentGateway gateway = findMatchingPaymentGatewayProvider(gatewayName);
                if (gateway == null)
                    return new GetPaymentMethodsResult(gatewayName, live, new GatewayPaymentMethodInfo[0]);
                List<GatewayPaymentMethodInfo> supportedPaymentMethods = Collections.filter(
                    gateway.getSupportedPaymentMethods(),
                    methodInfo ->
                        methodInfo.method() == PaymentMethod.GOOGLE_PAY ? moneyAccount.isGooglePayEnabled() :
                        methodInfo.method() == PaymentMethod.APPLE_PAY ? moneyAccount.isApplePayEnabled() :
                        true
                );
                return new GetPaymentMethodsResult(
                    gateway.getName(),
                    live,
                    supportedPaymentMethods.toArray(GatewayPaymentMethodInfo[]::new)
                );
            });
    }

    @Override
    public Future<InitiatePaymentResult> initiatePayment(InitiatePaymentArgument argument) {
        // A read-only session (a support member borrowing someone's view) must not start a payment
        // on that person's behalf. Same reasoning as ServerDocumentServiceProvider.submitDocumentChanges:
        // this flow's writes happen after async hops where the SQL layer's thread-local read-only
        // check sees no principal, so the refusal has to live here at the synchronous entry, while
        // the thread-local still holds the caller. (Gateway/system callers carry no such principal
        // and are unaffected.)
        Future<InitiatePaymentResult> refusal = refuseIfReadOnlySession("initiate a payment");
        if (refusal != null)
            return refusal;
        // Asked here, synchronously, while the caller is still on the thread (see checkCallerMayPayBookings).
        Future<Void> mayPay = checkCallerMayPayBookings(argument.paymentAllocations(), argument.cartUuid());
        if (PAYMENT_START_SCOPE_ENFORCING) {
            Object callerUserId = ThreadLocalStateHolder.getUserId();
            return mayPay.compose(v -> ThreadLocalStateHolder.runWithState(
                StateAccessor.setUserId(StateAccessor.createEmptyState(), callerUserId),
                () -> initiateAllowedPayment(argument)));
        }
        return initiateAllowedPayment(argument); // watching: the check only logs, and the payer never waits for it
    }

    private Future<InitiatePaymentResult> initiateAllowedPayment(InitiatePaymentArgument argument) {
        // Step 1: Inserting the payment in the database with its payment allocations — as the SERVER acting for the
        // caller. These rows are composed here (pending/successful are values no client picks), but on the caller's
        // state they carried the bridge's clientOrigin stamp, so the write census listed them as client
        // MoneyTransfer/History inserts — a client write money_transfer's deny forbids — with no refusal, because
        // the deny guards only the generic submit endpoint (2026-10-22). The caller's identity is kept: the history
        // rows name who paid (HistoryRecorder reads it from this state).
        return ThreadLocalStateHolder.runWithState(
                StateAccessor.setUserId(StateAccessor.createEmptyState(), ThreadLocalStateHolder.getUserId()),
                () -> insertPayment(argument.amount(), argument.paymentAllocations(), argument.preferredFormType(), argument.paymentMethod()))
            .compose(databasePayment -> {
                MoneyTransfer totalTransfer = databasePayment.totalTransfer();
                // Step 2: Loading the primary document for the database payment
                return loadDatabasePaymentDocuments(databasePayment)
                    .compose(v -> {
                        // Step 3: Finding a Gateway provider registered in the software that matches the money account of the payment
                        String gatewayName = totalTransfer.getToMoneyAccount().getGatewayCompany().getName();
                        PaymentGateway paymentGateway = findMatchingPaymentGatewayProvider(gatewayName);
                        if (paymentGateway == null)
                            return gatewayNotFoundFailedFuture(gatewayName);
                        // Step 4: Loading the relevant payment gateway parameters (depending on the event state)
                        Document primaryDoc = getDatabasePaymentPrimaryDocument(databasePayment);
                        boolean live = isLivePayment(primaryDoc);
                        String moneyTransferId = totalTransfer.getPrimaryKey().toString();
                        String returnUrl = Strings.replaceAll(argument.returnUrl(), ":moneyTransferId", moneyTransferId);
                        String cancelUrl = Strings.replaceAll(argument.cancelUrl(), ":moneyTransferId", moneyTransferId);
                        return loadPaymentGatewayParameters(totalTransfer, live)
                            .compose(parameters -> {
                                // Step 5: Calling the payment gateway with all the data collected
                                String currencyCode = totalTransfer.getToMoneyAccount().getCurrency().getCode();
                                String merchantCountryCode = primaryDoc.evaluate("event.organization.country.iso_alpha2");
                                return paymentGateway.initiatePayment(new GatewayInitiatePaymentArgument(
                                    moneyTransferId,
                                    createGatewayOrder(databasePayment),
                                    currencyCode,
                                    live,
                                    argument.paymentMethod(),
                                    argument.preferredFormType(),
                                    argument.favorSeamless(),
                                    argument.isOriginOnHttps(),
                                    returnUrl,
                                    cancelUrl,
                                    parameters,
                                    createGatewayCustomer(databasePayment),
                                    merchantCountryCode
                                )).map(gatewayResult -> new InitiatePaymentResult( // Step 5: Returning an InitiatePaymentResult
                                    paymentGateway.getName(),
                                    totalTransfer.getPrimaryKey(),
                                    argument.amount(),
                                    gatewayResult.isLive(),
                                    gatewayResult.url(),
                                    gatewayResult.formType(),
                                    gatewayResult.htmlContent(),
                                    gatewayResult.isSeamless(),
                                    gatewayResult.hasHtmlPayButton(),
                                    gatewayResult.sandboxCards(),
                                    gatewayResult.fallbackRedirectUrl(),
                                    gatewayResult.paypalInAppOrderId(),
                                    gatewayResult.paypalInAppClientId(),
                                    gatewayResult.paypalInAppCurrency(),
                                    // Minted here and nowhere else: this is the first moment the payment has
                                    // an id, and the only moment the caller is known to be the one making it.
                                    ResumePaymentToken.mint(totalTransfer.getPrimaryKey())
                                ));
                            });
                    });
            });
    }

    private Future<Void> loadDatabasePaymentDocuments(DatabasePayment databasePayment) {
        return databasePayment.totalTransfer().getStore()
            .executeQuery("select toMoneyAccount.(currency.code, gatewayCompany.name), document.(ref,person_name,person_firstName,person_lastName,person_email,person_phone,person_street,person_postCode,person_cityName,person_admin1Name,person_country.(name,iso_alpha2),person_countryName,forceLivePayment,event.(name,state,live,organization.country.iso_alpha2)) from MoneyTransfer where id=$1 or parent=$1", databasePayment.totalTransfer())
            .mapEmpty();
    }

    private static GatewayCustomer createGatewayCustomer(DatabasePayment databasePayment) {
        Document document = databasePayment.totalTransfer().getDocument();
        if (document == null && databasePayment.allocatedTransfers() != null && databasePayment.allocatedTransfers().length > 0)
            document = databasePayment.allocatedTransfers()[0].getDocument();
        if (document == null)
            return null;
        return new GatewayCustomer(
            Strings.toString(Entities.getPrimaryKey(document.getPersonId())),
            document.getFirstName(),
            document.getLastName(),
            document.getEmail(),
            document.getPhone(),
            document.getStreet(),
            document.getCityName(),
            document.getPostCode(),
            document.getAdmin1Name(),
            document.evaluate("coalesce(person_country.name,person_countryName)"),
            document.evaluate("person_country.iso_alpha2")
        );
    }

    private static Document getDatabasePaymentPrimaryDocument(DatabasePayment databasePayment) {
        Document primaryDocument = databasePayment.totalTransfer().getDocument();
        if (primaryDocument == null) {
            primaryDocument = databasePayment.allocatedTransfers()[0].getDocument();
        }
        return primaryDocument;
    }

    @Override
    public Future<CompletePaymentResult> completePayment(CompletePaymentArgument argument) {
        // Same synchronous read-only refusal as initiatePayment — a borrowed view must not charge.
        Future<CompletePaymentResult> refusal = refuseIfReadOnlySession("complete a payment");
        if (refusal == null)
            refusal = refuseIfNotThePayer("complete", argument.paymentPrimaryKey(), argument.paymentToken());
        if (refusal != null)
            return refusal;
        String gatewayName = argument.gatewayName();
        Object paymentPrimaryKey = argument.paymentPrimaryKey();
        boolean live = argument.isLive();
        PaymentGateway paymentGateway = findMatchingPaymentGatewayProvider(gatewayName);
        if (paymentGateway == null)
            return gatewayNotFoundFailedFuture(gatewayName);
        SystemUserId gatewayUserId = new SystemUserId(gatewayName);
        // Capture before the async Future.all() below — ThreadLocal is gone inside compose callbacks.
        Object userId = ThreadLocalStateHolder.getUserId();

        UpdateStore updateStore = UpdateStore.create(DataSourceModelService.getDefaultDataSourceModel());
        MoneyTransfer moneyTransfer = updateStore.updateEntity(MoneyTransfer.class, paymentPrimaryKey);

        // Extract wallet payment method from the payload if present (GOOGLE_PAY, APPLE_PAY, etc.)
        PaymentMethod paymentMethod = extractPaymentMethodFromPayload(argument.gatewayCompletePaymentPayload());

        String moneyTransferFieldsToLoad = "amount,spread,pending,successful,transactionRef,status,gatewayResponse,date,document.(ref,person,person_firstName,person_lastName,person_email,person_phone,person_street,person_postCode,person_cityName,person_admin1Name,person_country.name,person_countryName,event.name)";
        return Future.all(
            loadPaymentGatewayParameters(paymentPrimaryKey, live),
            // We also load the amount and customer info to pass it to gateways like Authorize.net that set the amount on completion
            // TODO: Should we skip this unnecessary loading for other gateways like Square?
            moneyTransfer.onExpressionLoaded(moneyTransferFieldsToLoad),
            updateStore.executeQuery("select " + moneyTransferFieldsToLoad + " from MoneyTransfer where parent=$1 order by id", moneyTransfer)
        ).compose(cf -> {
            Map<String, String> parameters = (Map<String, String>) cf.list().get(0); // result of loadPaymentGatewayParameters(paymentPrimaryKey, live)
            EntityList<MoneyTransfer> allocatedTransfers = (EntityList<MoneyTransfer>) cf.list().get(2);
            String accessToken = parameters.get("access_token");
            int amount = moneyTransfer.getAmount();
            Document billingDocument = moneyTransfer.getDocument();
            if (billingDocument == null) {
                MoneyTransfer firstChild = Collections.first(allocatedTransfers);
                if (firstChild != null) {
                    billingDocument = firstChild.getDocument();
                }
            }
            GatewayCustomer billingCustomer = billingDocument == null ? null : new GatewayCustomer(
                Strings.toString(Entities.getPrimaryKey(billingDocument.getPersonId())),
                billingDocument.getFirstName(),
                billingDocument.getLastName(),
                billingDocument.getEmail(),
                billingDocument.getPhone(),
                billingDocument.getStreet(),
                billingDocument.getCityName(),
                billingDocument.getPostCode(),
                billingDocument.getAdmin1Name(),
                billingDocument.evaluate("coalesce(person_country.name,person_countryName)"),
                billingDocument.evaluate("person_country.iso_alpha2")
            );
            DatabasePayment databasePayment = new DatabasePayment(moneyTransfer, allocatedTransfers.toArray(MoneyTransfer[]::new));

            // Idempotency guard: never charge the gateway twice for the same MoneyTransfer. A second
            // completion attempt happens when the first attempt's outcome never reached the client
            // (gateway response lost, bus reply timeout, socket drop) and the user or client retries —
            // that's how booking E1901-REF14-MT101001 got charged twice. If the transfer is already
            // successful, return the recorded outcome instead of creating a second gateway transaction.
            if (Booleans.isTrue(moneyTransfer.isSuccessful())) {
                boolean stillPending = Booleans.isTrue(moneyTransfer.isPending()); // authorised but not yet captured
                Console.log("completePayment() called for MoneyTransfer " + paymentPrimaryKey + " which is already " + (stillPending ? "authorised" : "completed") + " - skipping gateway charge");
                HistoryRecorder.preparePaymentHistoriesBeforeSubmit("Ignored duplicate completion attempt for already-successful payment [amount]", databasePayment, userId)
                    .onFailure(Console::error)
                    .onSuccess(x -> updateStore.submitChanges());
                return Future.succeededFuture(new CompletePaymentResult(stillPending ? PaymentStatus.APPROVED : PaymentStatus.COMPLETED, null));
            }
            // A pending transfer whose previous charge attempt had an unknown outcome (no answer from the gateway, or
            // the gateway reporting a duplicate): the card may already have been charged, so it must not be charged
            // again. Ask the gateway what happened instead; until it knows, the payment stays pending.
            if (Booleans.isTrue(moneyTransfer.isPending()) && GatewayCompletePaymentResult.isUnknownOutcomeStatus(moneyTransfer.getStatus())) {
                Console.log("completePayment() called for MoneyTransfer " + paymentPrimaryKey + " whose previous charge attempt has an unknown outcome - resolving it instead of charging again");
                HistoryRecorder.preparePaymentHistoriesBeforeSubmit("Ignored completion attempt for payment [amount] with an unknown outcome", databasePayment, userId)
                    .onFailure(Console::error)
                    .onSuccess(x -> updateStore.submitChanges());
                return resolveUnknownOutcome(paymentGateway, moneyTransfer)
                    .map(result -> result == null
                        ? new CompletePaymentResult(PaymentStatus.PENDING, null)
                        : new CompletePaymentResult(result.paymentStatus(), result.failureReason()));
            }
            // Same guard for a pending transfer that already has a gateway transaction recorded (e.g.
            // held for fraud review): a replayed completion (stale tab, back button) must not charge
            // again while the first transaction's outcome is still undecided. A failed attempt
            // (!pending && !successful) also stores a transactionRef, but that one must stay
            // retryable — a declined card is a definitive "no charge", so paying again is legitimate.
            if (Booleans.isTrue(moneyTransfer.isPending()) && moneyTransfer.getTransactionRef() != null) {
                Console.log("completePayment() called for MoneyTransfer " + paymentPrimaryKey + " which is still pending on gateway transaction " + moneyTransfer.getTransactionRef() + " - skipping gateway charge");
                HistoryRecorder.preparePaymentHistoriesBeforeSubmit("Ignored duplicate completion attempt for still-pending payment [amount]", databasePayment, userId)
                    .onFailure(Console::error)
                    .onSuccess(x -> updateStore.submitChanges());
                return Future.succeededFuture(new CompletePaymentResult(PaymentStatus.PENDING, null));
            }

            GatewayOrder order = createGatewayOrder(databasePayment);

            // The following code is executed just after the call to the Payment Gateway (which will take a bit of time to
            // finalize the payment and return the status). However, we add a record in the history to indicate that the
            // booker submitted valid cc details.
            HistoryRecorder.preparePaymentHistoriesBeforeSubmit("Submitted card details to " + gatewayName + " for payment [amount]" + paymentLabel(PaymentFormType.EMBEDDED, paymentMethod), databasePayment, userId)
                    .onFailure(Console::error)
                    .onSuccess(x -> updateStore.submitChanges());

            // TODO check accessToken is set, otherwise return an error
            return paymentGateway.completePayment(new GatewayCompletePaymentArgument(live, accessToken, argument.gatewayCompletePaymentPayload(), parameters, amount, billingCustomer, order))
                .onFailure(e -> {
                    Console.log("An error occurred while completing payment: " + e.getMessage());
                    // We finally update the payment status through the payment service (this will also create a history entry)
                    gatewayUserId.callAndReturn(() ->
                        updatePaymentStatus(UpdatePaymentStatusArgument.createExceptionStatusArgument(
                            paymentPrimaryKey, null, e.getMessage()))  // formType not added to exception arguments
                            .onFailure(ex -> Console.log("An error occurred while completing payment: " + ex.getMessage()))
                    );
                })
                .compose(result -> {
                    String gatewayResponse = result.gatewayResponse();
                    String gatewayTransactionRef = result.gatewayTransactionRef();
                    String gatewayStatus = result.gatewayStatus();
                    PaymentStatus paymentStatus = result.paymentStatus();
                    boolean pending = paymentStatus.isPending();
                    boolean successful = paymentStatus.isSuccessful();
                    PaymentFailureReason failureReason = result.failureReason();
                    // We finally update the payment status through the payment service (this will also create a history entry)
                    return gatewayUserId.callAndReturn(() ->
                        updatePaymentStatus(UpdatePaymentStatusArgument.createCapturedStatusArgument(
                            paymentPrimaryKey,
                            gatewayResponse,
                            gatewayTransactionRef,
                            gatewayStatus,
                            pending,
                            successful,
                            PaymentFormType.EMBEDDED,
                            paymentMethod))
                            .map(ignoredVoid -> new CompletePaymentResult(paymentStatus, failureReason))
                            .onFailure(Console::error)
                    );
                });
        });
    }

    private static GatewayOrder createGatewayOrder(DatabasePayment databasePayment) {
        MoneyTransfer moneyTransfer = databasePayment.totalTransfer();
        Document primaryDocument = getDatabasePaymentPrimaryDocument(databasePayment);
        Event primaryEvent = primaryDocument.getEvent();
        // Format used by gateway dashboards as the payment description / note:
        //   "KBS - #<eventId> <eventName> - #<bookingRef>"               (single booking)
        //   "KBS - #<eventId> <eventName> - #<ref1> #<ref2> #<ref3>"     (spread payment)
        // The "KBS -" prefix lets staff filter payments coming from this booking
        // system when the gateway account is also used for other things (e.g. a
        // till or a separate webshop). Stored in `longName`; gateways pass it
        // through to their own dashboards (Square `note`, PayPal order
        // description, Authorize.net line item) so the org can identify which
        // event/bookings each payment relates to.
        String eventLabel = "KBS - #" + primaryEvent.getPrimaryKey() + " " + primaryEvent.getName();

        // Case of a simple payment made on a single booking
        if (Booleans.isNotTrue(moneyTransfer.isSpread())) {
            String paymentDescription = eventLabel + " - #" + primaryDocument.getRef();
            return new GatewayOrder(
                // Node: Some payment gateways like Square don't allow spaces and # in identifiers
                "E" + primaryEvent.getPrimaryKey() + "-REF" + primaryDocument.getRef() + "-MT" + moneyTransfer.getPrimaryKey(),
                primaryEvent.getName() + " #" + primaryDocument.getRef(),
                paymentDescription,
                moneyTransfer.getAmount(),
                new GatewayItem[]{
                    new GatewayItem(
                        "E" + primaryEvent.getPrimaryKey() + "-REF" + primaryDocument.getRef() + "-MT" + moneyTransfer.getPrimaryKey(),
                        "Booking #" + primaryDocument.getRef(),
                        "Booking #" + primaryDocument.getRef() + " - " + primaryDocument.getFullName(),
                        1,
                        moneyTransfer.getAmount()
                    )
                }
            );
        }

        // Case of a multiple payment spread over several bookings
        StringBuilder bookingRefs = new StringBuilder();
        for (MoneyTransfer allocatedTransfer : databasePayment.allocatedTransfers()) {
            if (!bookingRefs.isEmpty()) bookingRefs.append(' ');
            bookingRefs.append('#').append(allocatedTransfer.getDocument().getRef());
        }
        String paymentDescription = eventLabel + " - " + bookingRefs;
        return new GatewayOrder(
            // Node: Some payment gateways like Square don't allow spaces and # in identifiers
            "E" + primaryEvent.getPrimaryKey() + "-MT" + moneyTransfer.getPrimaryKey(),
            primaryEvent.getName(),
            paymentDescription,
            moneyTransfer.getAmount(),
            Arrays.map(databasePayment.allocatedTransfers(), allocatedTransfer -> {
                Document document = allocatedTransfer.getDocument();
                return new GatewayItem(
                    "E" + document.getEvent().getPrimaryKey() + "-REF" + document.getRef() + "-MT" + allocatedTransfer.getPrimaryKey(),
                    "Booking #" + document.getRef(),
                    "Booking #" + document.getRef() + " - " + document.getFullName(),
                    1,
                    allocatedTransfer.getAmount()
                );
            }, GatewayItem[]::new)
        );
    }

    /**
     * A failed future when the caller on this thread is a read-only session (a support view of
     * either flavour), otherwise null. Must be called in the synchronous part of a bus call —
     * past the first async hop the thread-local no longer holds the principal and the answer
     * would silently become "not restricted", which is the failure mode this guard exists to
     * avoid. Gateway/system principals and anonymous callers are not restricted.
     */
    private static <T> Future<T> refuseIfReadOnlySession(String action) {
        if (RestrictedPrincipalRegistry.isCurrentUserRestricted())
            return Future.failedFuture("[ReadOnlySessionError] This session is not allowed to " + action);
        return null;
    }

    /**
     * Whether a caller naming a payment to complete or cancel must prove it started it. True: a caller without a
     * valid token is refused; false only logs "WOULD REFUSE" and serves it.
     *
     * <p>Why it exists (2026-12-13): completePayment and cancelPayment took a MoneyTransfer id from the client and
     * checked only that the session was not a read-only support view — a caller with NO session passed. The id is
     * sequential and about half the id space is live, so anyone could cancel anyone's payment, and an explicit
     * cancel un-books, as SYSTEM, what the booking added since its last successful payment (the whole booking when
     * it has no deposit). The token is the one {@link ResumePaymentToken} initiatePayment already returns: minted
     * where the caller is known to be the one paying, per payment, signed, expiring in a day, nothing stored. It
     * covers members, guests and the public resume-payment page alike, which an account-ownership check would not.
     *
     * <p>Watched in production from 2026-12-14 to 2026-12-29 without one refusal, then switched on. Every current
     * client sends the token (the React front office, the Java WebPaymentForm); an older cached front office does
     * not, until it reloads. A NO_KEY reason means the server cannot sign at all, and every payer is refused: switch
     * back to false. PayPal's hosted page was not in use during the watch.
     */
    static final boolean PAYMENT_TOKEN_ENFORCING = true;

    /**
     * Whether a payment may only be started on bookings the caller can read. True: the payment waits for the check and
     * is refused; false runs the check beside the payment and only logs "WOULD REFUSE a payment start".
     *
     * <p>Why (2026-12-13): the token above proves the caller STARTED a payment, not that the booking is theirs, and
     * initiatePayment took any booking id. So a stranger could start a payment on anyone's booking, and with the
     * token it returns read the booker's name, reference and prices on the public resume page, and cancel it
     * explicitly — un-booking that booking's unpaid options, or the whole booking when it has no deposit.
     *
     * <p>A caller may instead present the bookings' cart (InitiatePaymentArgument.cartUuid): every booking named being in
     * that cart is proof enough. That is how a guest checking out pays — with NO session, traced 2026-12-13 — and a
     * caller with no session and no such cart is refused by name, since its sessionless read of a booking by id would
     * be admitted (bounded reads are, for Document) and a scope test would prove nothing.
     *
     * <p>"Can read" is decided exactly as a client's own read of that booking would be — the client query guard, the
     * caller's read scope and caller parameters, as ExecuteQueryMethodEndpoint applies them — so it covers a member's
     * own account, a guest's cart session (the pay-a-balance page), and staff on the events they are granted, and
     * cannot drift from what those callers may see. Switched on 2026-12-29: from 16 December, when every guest form
     * sent its cart, 12 guest and 157 signed-in bookings started a payment in production with no "WOULD REFUSE".
     */
    static final boolean PAYMENT_START_SCOPE_ENFORCING = true;

    /**
     * Succeeds when the caller can read every booking it is paying for; otherwise logs and — only when enforcing —
     * fails. Must be CALLED synchronously at the endpoint's entry: the caller's scope is resolved from the thread.
     * The log names booking ids and whether there was a session, never a person.
     */
    private static Future<Void> checkCallerMayPayBookings(PaymentAllocation[] allocations, String cartUuid) {
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId instanceof SystemUserId) // the server's own callers are not naming someone else's booking
            return Future.succeededFuture();
        String session = userId == null ? " — no session" : " — with a session";
        java.util.LinkedHashSet<Object> documentIds = new java.util.LinkedHashSet<>();
        if (allocations != null)
            for (PaymentAllocation allocation : allocations)
                if (allocation != null && allocation.documentPrimaryKey() != null)
                    documentIds.add(Entities.getPrimaryKey(allocation.documentPrimaryKey()));
        if (documentIds.isEmpty())
            return paymentStartRefused("it names no booking" + session);
        // The scope check is STARTED now, on this thread, whether or not the cart proof below settles it: after the
        // cart query's async hop the caller is no longer on the thread. It answers a reason (null = readable) and logs
        // nothing, so a payment the cart proves is never logged as a refusal.
        Future<String> scopeRefusal = scopeRefusalFor(documentIds, userId, session);
        if (cartUuid == null || cartUuid.isEmpty())
            return scopeRefusal.compose(reason -> reason == null ? Future.succeededFuture() : paymentStartRefused(reason));
        // A cart the caller holds proves the bookings are its own when every one of them is in it: how a guest
        // checking out with no session pays (the React checkout keeps the cart its submission created), and how a
        // cart link opened while signed in as somebody else pays. The uuid is unguessable and is the credential the
        // pay-a-balance page already rests on. Asked as the SERVER: a cart is not a client read.
        Object[] parameters = new Object[documentIds.size() + 1];
        parameters[0] = cartUuid;
        int p = 1;
        for (Object id : documentIds)
            parameters[p++] = id;
        return QueryService.executeQuery(DqlQueries.newQueryArgumentForDefaultDataSource(cartBookingsDql(documentIds.size()), parameters))
            .recover(e -> Future.succeededFuture(null)) // a malformed uuid fails its cast: no proof, not an error
            .compose(result -> result != null && result.getRowCount() == documentIds.size()
                ? Future.succeededFuture()
                : scopeRefusal.compose(reason -> reason == null ? Future.succeededFuture()
                    : paymentStartRefused(reason + "; the cart presented does not hold them all")));
    }

    /**
     * Null when the caller can read every booking, as a client read would decide; otherwise why not. Logs nothing.
     * Must be called on the caller's thread (it resolves the caller's scope synchronously).
     */
    private static Future<String> scopeRefusalFor(java.util.Set<Object> documentIds, Object userId, String session) {
        // No session at all: no read proves anything. A sessionless read of Document is admitted whenever it binds its
        // rows (NoPrincipalReadPolicy's bounded-only arm), and naming bookings by id is exactly that, so a scope test
        // would pass any id. Such a caller proves its bookings with their cart instead (guest checkout, traced
        // 2026-12-13: it reaches here with no principal, holding the cart its submission created).
        if (userId == null)
            return Future.succeededFuture("bookings " + documentIds + session);
        QueryArgument scoped;
        try {
            QueryArgument argument = DqlQueries.newQueryArgumentForDefaultDataSource(payableBookingsDql(documentIds.size()), documentIds.toArray());
            String guardRefusal = ClientQueryGuard.refusalReason(argument);
            if (guardRefusal != null)
                return Future.succeededFuture("the caller may not read bookings (" + guardRefusal + ")" + session);
            Object scopeToken = ClientScopeToken.forCaller();
            scoped = ServerCallerParameters.attach(scopeToken == null ? argument
                : QueryArgument.builder().copy(argument).setScopeToken(scopeToken).build(), scopeToken);
        } catch (RuntimeException e) { // scope or caller value unavailable: what a client read would be refused for
            return Future.succeededFuture("the caller's read scope could not be resolved (" + e.getMessage() + ")" + session);
        }
        return QueryService.executeQuery(scoped)
            .recover(e -> Future.succeededFuture(null))
            .compose(result -> {
                int readable = result == null ? -1 : result.getRowCount();
                if (readable == documentIds.size())
                    return Future.succeededFuture((String) null);
                return Future.succeededFuture((readable < 0 ? "the caller's read of bookings " + documentIds + " failed"
                    : (documentIds.size() - readable) + " of bookings " + documentIds + " are outside the caller's read scope") + session);
            });
    }

    /** The cart proof: the bookings named that are in the cart presented ($1), one parameter per booking after it. */
    static String cartBookingsDql(int bookingCount) {
        StringBuilder dql = new StringBuilder("select id from Document where cart.uuid=$1 and id in (");
        for (int i = 2; i <= bookingCount + 1; i++)
            dql.append(i == 2 ? "$" : ",$").append(i);
        return dql.append(')').toString();
    }

    /** The read that decides it: one parameter per booking. Package-private so ResumePaymentQueriesCheck compiles it. */
    static String payableBookingsDql(int bookingCount) {
        StringBuilder dql = new StringBuilder("select id from Document where id in (");
        for (int i = 1; i <= bookingCount; i++)
            dql.append(i == 1 ? "$" : ",$").append(i);
        return dql.append(')').toString();
    }

    private static Future<Void> paymentStartRefused(String reason) {
        Console.log("🛡 " + (PAYMENT_START_SCOPE_ENFORCING ? "REFUSED" : "WOULD REFUSE") + " a payment start: " + reason);
        return PAYMENT_START_SCOPE_ENFORCING
            ? Future.failedFuture("[NotAuthorizedError] This booking cannot be paid from here")
            : Future.succeededFuture();
    }

    /**
     * A failed future when the caller has not shown this payment's token and the rule is enforcing; otherwise null.
     * Synchronous, so the caller's label is still on the thread. The log names the payment id, the reason and
     * whether there was a session — never the token (a logged token is a bearer credential) or who the person is.
     */
    static <T> Future<T> refuseIfNotThePayer(String action, Object paymentPrimaryKey, String paymentToken) {
        ResumePaymentToken.Refusal reason = ResumePaymentToken.refusalFor(paymentToken, paymentPrimaryKey, System.currentTimeMillis());
        if (reason == null)
            return null;
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId instanceof SystemUserId) // the server's own jobs and gateways are not callers naming an id
            return null;
        Console.log("🛡 " + (PAYMENT_TOKEN_ENFORCING ? "REFUSED" : "WOULD REFUSE") + " a payment " + action
                    + " without its token: payment " + paymentPrimaryKey + " — " + reason
                    + (userId == null ? " — no session" : " — with a session"));
        return PAYMENT_TOKEN_ENFORCING
            ? Future.failedFuture("[NotAuthorizedError] This payment cannot be changed from here")
            : null;
    }

    @Override
    public Future<CancelPaymentResult> cancelPayment(CancelPaymentArgument argument) {
        // Same synchronous read-only refusal as initiatePayment: cancellation mutates the payment
        // row and can un-book options, neither of which a borrowed view may do.
        Future<CancelPaymentResult> refusal = refuseIfReadOnlySession("cancel a payment");
        if (refusal == null)
            refusal = refuseIfNotThePayer("cancel", argument.paymentPrimaryKey(), argument.paymentToken());
        if (refusal != null)
            return refusal;
        boolean explicit = argument.isExplicitUserCancellation();
        Future<MoneyTransfer> updated = updatePaymentStatusImpl(
                UpdatePaymentStatusArgument.createCancelStatusArgument(
                        argument.paymentPrimaryKey(), explicit, argument.formType(), argument.paymentMethod()),
                true);
        // Only un-book unpaid options on EXPLICIT cancellation. An abandonment
        // (explicit=false: popup dismissed, window closed, wallet sheet swiped
        // away) leaves the document changes intact, so if the user retries and
        // succeeds the same MoneyTransfer can be flipped to successful without
        // anything to restore.
        Future<CancelPaymentResult> result = explicit
                ? updated.compose(this::unbookUnpaidOptionsIfRecurringEvent)
                : updated.map(mt -> new CancelPaymentResult(false));
        return result.onFailure(Console::error);
    }

    private Future<CancelPaymentResult> unbookUnpaidOptionsIfRecurringEvent(MoneyTransfer moneyTransfer) {
        return moneyTransfer.onExpressionLoaded("document.(event.type.recurringItem,price_deposit)")
            .compose(x -> {
                EntityId recurringItemId = moneyTransfer.evaluate("document.event.type.recurringItem");
                // We check it's a recurring event, otherwise we skip that feature
                if (recurringItemId == null)
                    return Future.succeededFuture(new CancelPaymentResult(false));
                Document document = moneyTransfer.getDocument();
                // If there was no deposit on the booking, we cancel that booking
                if (document.getPriceDeposit() == 0) {
                    return SystemUserId.SYSTEM.callAndReturn(() -> DocumentService.submitDocumentChanges(SubmitDocumentChangesArgument.of(
                        "Cancelled booking",
                        new CancelDocumentEvent(document, true))
                    ).map(ignored -> new CancelPaymentResult(true)));
                }
                // If there is a deposit, we remove all options added after the last successful payment (that is
                // meant to pay all previous options).
                // The SYSTEM reads this history, not a user: it runs after several async hops, so there is
                // no principal left on the thread, and the document service refuses a reader it cannot
                // identify. Same marker the two submitDocumentChanges calls in this method already use;
                // the wrapper covers the read because Future.all evaluates loadDocument synchronously.
                return SystemUserId.SYSTEM.callAndReturn(() ->
                    DocumentService.loadDocumentWithPolicyAndWholeHistory(document))
                    .compose(policyAndDocumentAggregates -> {
                        DocumentAggregate documentAggregate = policyAndDocumentAggregates.documentAggregate();
                        // Searching for the last successful payment (shouldn't be null as there is a price deposit)
                        MoneyTransfer lastSuccessfulPayment = documentAggregate.getSuccessfulMoneyTransfersStream().reduce((first, second) -> second).orElse(null);
                        // Searching for the event marking this payment as successful
                        List<AbstractDocumentEvent> documentEvents = documentAggregate.getNewDocumentEvents();
                        List<AbstractDocumentEvent> removeEvents = new ArrayList<>();
                        documentEvents.stream().dropWhile(e -> {
                            if (!(e instanceof AbstractExistingMoneyTransferEvent aemte))
                                return true;
                            if (aemte.getMoneyTransfer() != lastSuccessfulPayment)
                                return true;
                            return aemte.isPending() || !aemte.isSuccessful();
                        }).forEach(e -> {
                            if (e instanceof AddAttendancesEvent aae) {
                                removeEvents.add(new RemoveAttendancesEvent(aae.getAttendances()));
                            } else if (e instanceof AddDocumentLineEvent aee) {
                                removeEvents.add(new RemoveDocumentLineEvent(aee.getDocumentLine()));
                            }
                        });
                        if (removeEvents.isEmpty())
                            return Future.succeededFuture(new CancelPaymentResult(false));
                        return SystemUserId.SYSTEM.callAndReturn(() -> DocumentService.submitDocumentChanges(
                                SubmitDocumentChangesArgument.of("Unbooked unpaid options",
                                    removeEvents.toArray(new AbstractDocumentEvent[0])))
                            .map(ignoredResult -> new CancelPaymentResult(false)));
                    });
            });
    }

    private Future<DatabasePayment> insertPayment(int amount, PaymentAllocation[] paymentAllocations, PaymentFormType preferredFormType, PaymentMethod paymentMethod) {
        UpdateStore updateStore = UpdateStore.create(DataSourceModelService.getDefaultDataSourceModel());
        MoneyTransfer moneyTransfer = updateStore.insertEntity(MoneyTransfer.class);
        moneyTransfer.setAmount(amount);
        moneyTransfer.setPending(true);
        moneyTransfer.setSuccessful(false);
        moneyTransfer.setMethod(Method.ONLINE_METHOD_ID);

        DatabasePayment databasePayment;
        if (paymentAllocations.length == 1) {
            moneyTransfer.setDocument(paymentAllocations[0].documentPrimaryKey());
            databasePayment = new DatabasePayment(moneyTransfer, null);
        } else {
            moneyTransfer.setSpread(true);
            MoneyTransfer[] paymentChildren = Arrays.map(paymentAllocations, paymentAllocation -> {
                MoneyTransfer allocatedTransfer = updateStore.insertEntity(MoneyTransfer.class);
                allocatedTransfer.setParent(moneyTransfer);
                allocatedTransfer.setDocument(paymentAllocation.documentPrimaryKey());
                allocatedTransfer.setAmount(paymentAllocation.amount());
                allocatedTransfer.setPending(true);
                allocatedTransfer.setSuccessful(false);
                allocatedTransfer.setMethod(Method.ONLINE_METHOD_ID);
                return allocatedTransfer;
            }, MoneyTransfer[]::new);
            databasePayment = new DatabasePayment(moneyTransfer, paymentChildren);
        }

        return HistoryRecorder.preparePaymentHistoriesBeforeSubmit("Initiated payment [amount]" + paymentLabel(preferredFormType, paymentMethod), databasePayment)
            .compose(histories ->
                updateStore.submitChanges()
                    // On success, we load the necessary data associated with this moneyTransfer for the payment gateway
                    .compose(batch ->
                        HistoryRecorder.completeDocumentHistoriesAfterSubmit(histories, new AddMoneyTransferEvent(moneyTransfer))
                            .map(ignoredVoid -> databasePayment)
                    )
            );
    }

    // Internal server-side method only (no serialization support)

    public Future<Map<String, String>> loadPaymentGatewayParameters(Object paymentId, boolean live) {
        paymentId = Numbers.toShortestNumber(Entities.getPrimaryKey(paymentId));
        return EntityStore.create()
            .<GatewayParameter>executeQuery("select name,value from GatewayParameter where (account=(select toMoneyAccount from MoneyTransfer where id=$1) or account==null and lower(company.name)=lower((select lower(toMoneyAccount.gatewayCompany.name) from MoneyTransfer where id=$1))) and ($2 ? live : test) order by account nulls first", paymentId, live)
            .onFailure(e -> Console.error("An error occurred while loading paymentGatewayParameters", e))
            .map(gpList -> {
                Map<String, String> parameters = new HashMap<>();
                gpList.forEach(gp -> parameters.put(gp.getName(), gp.getValue()));
                return parameters;
            });
    }

    @Override
    public Future<Void> updatePaymentStatus(UpdatePaymentStatusArgument argument) {
        return updatePaymentStatusImpl(argument, false).mapEmpty();
    }

    /**
     * @param clientCancellation true when a CLIENT cancels through {@link #cancelPayment}: a successful payment is then
     *                           refused rather than overwritten. Gateways and the server's own jobs pass false — a
     *                           gateway reporting a reversal is entitled to change a recorded outcome; a client is not.
     */
    private Future<MoneyTransfer> updatePaymentStatusImpl(UpdatePaymentStatusArgument argument, boolean clientCancellation) {
        UpdateStore updateStore = UpdateStore.create(DataSourceModelService.getDefaultDataSourceModel());
        MoneyTransfer moneyTransfer = updateStore.updateEntity(MoneyTransfer.class, argument.paymentPrimaryKey());
        String gatewayResponse = argument.gatewayResponse();
        String gatewayTransactionRef = argument.gatewayTransactionRef();
        String gatewayStatus = argument.gatewayStatus();
        boolean pending = argument.isPendingStatus();
        boolean successful = argument.isSuccessfulStatus();
        boolean isExplicitUserCancellation = argument.isExplicitUserCancellation();
        String errorMessage = argument.errorMessage();
        Object userId = ThreadLocalStateHolder.getUserId(); // Capturing userId because we may have an async call
        boolean isGatewayUser = userId instanceof SystemUserId;
        String fieldsToLoad = "amount,spread"; // As it will be required for history anyway
        if (!pending && successful) { // If the payment is successful, we check if it was pending before (to adjust the history comment)
            fieldsToLoad += ",pending";
        }
        boolean unknownOutcome = GatewayCompletePaymentResult.isUnknownOutcomeStatus(gatewayStatus);
        if (unknownOutcome || clientCancellation) // Neither may overwrite a recorded success (see below)
            fieldsToLoad += ",successful";
        return moneyTransfer.<MoneyTransfer>onExpressionLoaded(fieldsToLoad).compose(x -> {
            // A client never cancels a payment that succeeded (authorised included). Before 2026-12-13 a cancel set
            // pending=false, successful=false whatever the row held, so any caller naming a paid transfer's id
            // flipped it to unpaid — and an explicit cancel then un-booked the options it had paid for, or the
            // whole booking when it had no deposit, as SYSTEM. It also happened innocently: a payer closing the
            // window after a webhook had recorded the success overwrote that success with "Abandoned". A declined
            // (failed) payment stays cancellable: that is the payer giving up after a refusal.
            if (clientCancellation && Booleans.isTrue(x.isSuccessful())) {
                Console.log("🛡 REFUSED a payment cancel: payment " + argument.paymentPrimaryKey() + " is already successful");
                return Future.failedFuture("[PaymentAlreadySuccessfulError] This payment has already succeeded and cannot be cancelled");
            }
            // Two completion attempts for the same transfer can overlap (a client retry while the first is still in
            // flight). The second then gets a duplicate answer, i.e. an unknown outcome, which may arrive after the
            // first one recorded the payment as successful: keep the success.
            if (unknownOutcome && Booleans.isTrue(x.isSuccessful())) {
                Console.log("Not recording an unknown outcome over MoneyTransfer " + argument.paymentPrimaryKey() + ", which is already successful");
                return Future.succeededFuture(moneyTransfer);
            }
            Boolean wasPending = x.isPending();
            moneyTransfer.setPending(pending);
            moneyTransfer.setSuccessful(successful);
            if (gatewayTransactionRef != null)
                moneyTransfer.setTransactionRef(gatewayTransactionRef);
            if (gatewayStatus != null)
                moneyTransfer.setStatus(gatewayStatus);
            if (gatewayResponse != null)
                moneyTransfer.setGatewayResponse(gatewayResponse);
            if (errorMessage != null)
                moneyTransfer.setComment(errorMessage);

            String ftLabel = paymentLabel(argument.formType(), argument.paymentMethod());
            String historyComment =
                errorMessage != null ? "Raised an error while processing payment [amount]" :
                    !pending && successful ? (wasPending ? "Processed payment [amount] successfully" : "Reported payment [amount] is successful") + ftLabel :
                        !pending && !successful ? (isGatewayUser ? "Reported payment [amount] is failed" : isExplicitUserCancellation ? "Cancelled payment [amount]" : "Abandoned payment [amount]" /* typically closed window */) + ftLabel :
                            pending && successful ? "Reported payment [amount] is authorised (not yet completed)" + ftLabel :
                                /*pending && !successful?*/ "Reported payment [amount] is pending" + ftLabel;

            return loadDatabasePayment(moneyTransfer)
                .compose(databasePayment ->
                    HistoryRecorder.preparePaymentHistoriesBeforeSubmit(historyComment, databasePayment, userId)
                        .compose(histories ->
                            updateStore.submitChanges(Triggers.frontOfficeTransaction(updateStore))
                                .compose(result -> { // Checking that something happened in the database
                                    int rowCount = result.getRowCount();
                                    if (rowCount == 0)
                                        // Everything a reader needs on the ONE occasion this fires, and
                                        // nothing more: the payment's primary key, never the amount, the
                                        // person or the gateway payload. This text reaches the server log
                                        // on a webhook path, and a log nobody erases is the wrong place to
                                        // widen.
                                        //
                                        // It names the batch position on purpose. getRowCount() is
                                        // SubmitChangesResult's, which reads batch.getArray()[0] -- the
                                        // FIRST statement of the submit batch, not necessarily the
                                        // money_transfer update, since the payment histories are submitted
                                        // in the same batch. A reader who assumes otherwise goes looking
                                        // for a deleted payment row that is sitting there.
                                        //
                                        // Until the 2026-12-09 VertxSqlUtil fix this branch was
                                        // unreachable: the row count was the length of the RowSet chain,
                                        // so it was never 0. Nobody knows yet how often the condition
                                        // happens, which is the argument for saying this much.
                                        return Future.failedFuture(PaymentService.PAYMENT_ROW_NOT_UPDATED
                                            + " for payment " + argument.paymentPrimaryKey()
                                            + ": the first of " + Arrays.length(result.batch().getArray())
                                            + " statement(s) in the submit batch changed no rows."
                                            + " That statement is the batch's first, which is not"
                                            + " necessarily the money_transfer update -- check which"
                                            + " statement leads the batch before concluding the payment"
                                            + " row is gone.");
                                    // Completing the histories recording (changes column with resolved primary keys)
                                    return HistoryRecorder.completeDocumentHistoriesAfterSubmit(histories, new UpdateMoneyTransferEvent(moneyTransfer))
                                        .map(ignoredVoid -> moneyTransfer);
                                })
                        )
                );
        });
    }

    // ============================================ Unknown outcomes ==================================================

    /** A payment with an unknown outcome older than this is left to staff (it stays pending, visible in the back-office). */
    static final Duration UNKNOWN_OUTCOME_MAX_AGE = Duration.ofDays(3);

    /**
     * Asks the gateways what happened to the recent payments recorded with an unknown outcome
     * ({@link GatewayCompletePaymentResult#UNKNOWN_OUTCOME_STATUS}), one after the other, and records what they say.
     * Called periodically by {@link UnknownPaymentOutcomeJob}; a server-internal call with no user.
     *
     * <p>Several servers may run it at once (blue/green deploys): the update it makes is the same whoever makes it,
     * at worst recorded twice in the history.
     */
    public Future<Integer> resolveUnknownPaymentOutcomes() {
        return EntityStore.create()
            .<MoneyTransfer>executeQuery("select amount,pending,status,gatewayResponse,date,toMoneyAccount.gatewayCompany.name from MoneyTransfer where pending and status in ($1,$2) order by id",
                GatewayCompletePaymentResult.unknownOutcomeStatus(true), GatewayCompletePaymentResult.unknownOutcomeStatus(false))
            .compose(transfers -> {
                LocalDateTime oldest = LocalDateTime.now().minus(UNKNOWN_OUTCOME_MAX_AGE);
                List<MoneyTransfer> recent = new ArrayList<>();
                for (MoneyTransfer mt : transfers)
                    if (mt.getDate() == null || mt.getDate().isAfter(oldest))
                        recent.add(mt);
                return resolveUnknownOutcomesInSequence(recent, 0, 0);
            });
    }

    private Future<Integer> resolveUnknownOutcomesInSequence(List<MoneyTransfer> transfers, int index, int resolvedCount) {
        if (index >= transfers.size())
            return Future.succeededFuture(resolvedCount);
        MoneyTransfer mt = transfers.get(index);
        String gatewayName = mt.evaluate("toMoneyAccount.gatewayCompany.name");
        PaymentGateway gateway = gatewayName == null ? null : findMatchingPaymentGatewayProvider(gatewayName);
        if (gateway == null) {
            Console.log("No payment gateway to resolve the unknown outcome of MoneyTransfer " + mt.getPrimaryKey() + " ('" + gatewayName + "')");
            return resolveUnknownOutcomesInSequence(transfers, index + 1, resolvedCount);
        }
        return resolveUnknownOutcome(gateway, mt)
            .map(result -> result != null)
            .recover(e -> {
                Console.log("Resolving the unknown outcome of MoneyTransfer " + mt.getPrimaryKey() + " failed: " + e.getMessage());
                return Future.succeededFuture(false);
            })
            .compose(resolved -> resolveUnknownOutcomesInSequence(transfers, index + 1, resolvedCount + (resolved ? 1 : 0)));
    }

    /**
     * Asks the gateway what happened to one payment with an unknown outcome and, if it knows, records it (as the
     * gateway's system user, like any gateway answer). The money transfer must have amount, status, gatewayResponse
     * and date loaded. Returns null while the outcome is still unknown.
     */
    private Future<GatewayCompletePaymentResult> resolveUnknownOutcome(PaymentGateway gateway, MoneyTransfer mt) {
        Object paymentPrimaryKey = mt.getPrimaryKey();
        // The environment the charge was sent to is part of the status, so the lookup goes to the same one
        boolean live = GatewayCompletePaymentResult.isLiveUnknownOutcomeStatus(mt.getStatus());
        LocalDateTime date = mt.getDate();
        Integer amount = mt.getAmount();
        return loadPaymentGatewayParameters(paymentPrimaryKey, live)
            .compose(parameters -> gateway.resolveUnknownOutcome(new GatewayResolvePaymentArgument(
                live, parameters, amount == null ? 0 : amount, mt.getGatewayResponse(),
                date == null ? null : date.atZone(ZoneId.systemDefault()).toInstant())))
            .compose(result -> {
                if (result == null || GatewayCompletePaymentResult.isUnknownOutcomeStatus(result.gatewayStatus()))
                    return Future.succeededFuture(null);
                PaymentStatus paymentStatus = result.paymentStatus();
                Console.log("Resolved the unknown outcome of MoneyTransfer " + paymentPrimaryKey + ": " + paymentStatus);
                return new SystemUserId(gateway.getName()).callAndReturn(() ->
                    updatePaymentStatus(UpdatePaymentStatusArgument.createCapturedStatusArgument(
                        paymentPrimaryKey,
                        result.gatewayResponse(),
                        result.gatewayTransactionRef(),
                        result.gatewayStatus(),
                        paymentStatus.isPending(),
                        paymentStatus.isSuccessful(),
                        PaymentFormType.EMBEDDED,
                        null))
                ).map(ignoredVoid -> result);
            });
    }

    /** Parses the wallet payment method from a gateway payload JSON string, or returns null for standard card payments. */
    private static PaymentMethod extractPaymentMethodFromPayload(String payload) {
        if (payload == null) return null;
        String key = "\"modality_paymentMethodId\"";
        int keyIdx = payload.indexOf(key);
        if (keyIdx < 0) return null;
        int colonIdx = payload.indexOf(':', keyIdx + key.length());
        if (colonIdx < 0) return null;
        int quoteStart = payload.indexOf('"', colonIdx + 1);
        if (quoteStart < 0) return null;
        int quoteEnd = payload.indexOf('"', quoteStart + 1);
        if (quoteEnd < 0) return null;
        try {
            return PaymentMethod.valueOf(payload.substring(quoteStart + 1, quoteEnd));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Returns " (PayPal)", " (Google Pay)", " (Apple Pay)", " (embedded form)", " (redirected page)", or "" for history comments. */
    private static String paymentLabel(PaymentFormType formType, PaymentMethod paymentMethod) {
        if (paymentMethod == PaymentMethod.PAYPAL)     return " (PayPal)";
        if (paymentMethod == PaymentMethod.GOOGLE_PAY) return " (Google Pay)";
        if (paymentMethod == PaymentMethod.APPLE_PAY)  return " (Apple Pay)";
        if (formType == null) return "";
        return formType == PaymentFormType.EMBEDDED ? " (embedded form)" : " (redirected page)";
    }

    private Future<DatabasePayment> loadDatabasePayment(MoneyTransfer moneyTransfer) {
        if (!moneyTransfer.isSpread())
            return Future.succeededFuture(new DatabasePayment(moneyTransfer, null));
        return moneyTransfer.getStore()
            .executeQuery("select amount,document.id from MoneyTransfer where parent=$1", moneyTransfer)
            .map(allocatedTransfers -> new DatabasePayment(moneyTransfer, allocatedTransfers.toArray(new MoneyTransfer[0])));
    }


    /**
     * What happened to one payment, for whoever made it.
     *
     * <p>This replaces two client DQL reads on a PUBLIC page that returned booker names, e-mail addresses and
     * amounts keyed by a sequential MoneyTransfer id. A conjunct in the client's own statement could never be
     * the boundary — the client decides whether to include it — so the query moved here, where the client
     * names a payment and presents a token and chooses nothing else.
     *
     * <p>The token is the whole of the authorization and it is checked FIRST, before anything is read: a
     * caller who fails it learns nothing, not even whether the payment exists. Same reply for a bad token, an
     * expired one and an id that was never a payment.
     *
     * <p>A payment SPREAD over several bookings is a tree: the parent carries the status and the total and no
     * document at all ({@code check_document} nulls it when {@code spread} is true), while one child per
     * booking carries the allocation. Hence {@code id=$1 or parent=$1} throughout, and hence the status and
     * amount come from the parent while the bookings come from the children.
     */
    @Override
    public Future<ResumePaymentResult> resumePayment(ResumePaymentArgument argument) {
        // Normalised as loadPaymentMethods does, so an id that arrives as the string "123" reaches the
        // query as a number. The token check accepts it either way, and without this the uniform-refusal
        // property stopped being literally true for that one case: it failed at the driver instead.
        Object paymentPk = argument == null ? null : Numbers.toShortestNumber(argument.paymentPrimaryKey());
        ResumePaymentToken.Refusal tokenRefusal = ResumePaymentToken.refusalFor(
            argument == null ? null : argument.resumeToken(), paymentPk, System.currentTimeMillis());
        if (tokenRefusal != null)
            return refuseResumePayment(paymentPk, tokenRefusal.name());
        EntityStore entityStore = EntityStore.create(DataSourceModelService.getDefaultDataSourceModel());
        return entityStore.<MoneyTransfer>executeQuery(
                RESUME_TRANSFERS_DQL, paymentPk)
            .compose(transfers -> {
                if (transfers.isEmpty()) // the token verified, so this is a payment that has since gone
                    return refuseResumePayment(paymentPk, "PAYMENT_GONE");
                // Found by MATCHING the id, not by trusting a row order. For a spread payment this is the
                // parent, the only row carrying the real status and the total the payer was charged; picking
                // a child instead would report one allocation as the amount paid, and an `order by` that
                // stopped being honoured would do it silently.
                MoneyTransfer asked = null;
                for (MoneyTransfer transfer : transfers)
                    if (Numbers.identicalObjectsOrNumberValues(transfer.getPrimaryKey(), paymentPk))
                        asked = transfer;
                // Rows came back, so a row matched `id=$1`, yet none compared equal to the id: OUR bug (an id
                // comparison across Java number types), never the caller's. Named so it cannot hide among the
                // refusals that are working as designed.
                if (asked == null)
                    return refuseResumePayment(paymentPk, "ID_MISMATCH");
                Object documentPk = null, eventPk = null;
                for (MoneyTransfer transfer : transfers) {
                    Document document = transfer.getDocument();
                    if (document != null) { // a spread parent has none; its children do
                        documentPk = document.getPrimaryKey();
                        Event event = document.getEvent();
                        eventPk = event == null ? null : event.getPrimaryKey();
                        break;
                    }
                }
                boolean pending = Booleans.isTrue(asked.isPending());
                boolean successful = Booleans.isTrue(asked.isSuccessful());
                int amount = Numbers.intValue(asked.getAmount());
                final Object finalDocumentPk = documentPk, finalEventPk = eventPk;
                return loadResumePaymentBookings(entityStore, paymentPk)
                    .map(bookings -> new ResumePaymentResult(pending, successful, amount,
                        finalDocumentPk, finalEventPk, bookings));
            });
    }

    /**
     * The bookings a payment covers, as the confirmation lists them.
     *
     * <p>Two queries rather than one: the attendance count per booking is a count over another table, and
     * counting it in the same select would multiply the booking rows by their attendances. Read as the SERVER
     * — the caller proved possession of this payment's token, not membership of these bookings' account, and
     * a payer who owns neither is an ordinary case rather than a suspicious one (the pay-cart link exists to
     * be shared).
     */
    private static Future<ResumePaymentBooking[]> loadResumePaymentBookings(EntityStore entityStore, Object paymentPk) {
        return Future.all(
                entityStore.<Document>executeQuery(
                    RESUME_BOOKINGS_DQL, paymentPk),
                // BEST EFFORT, like the client code this replaced (which had .catch(() => [])): an
                // attendance count is a line of detail, and failing the whole call for it would tell a
                // payer their payment cannot be confirmed because a secondary read was shed under load.
                // PARENTHESISED, and it has to be: `documentLine.!cancelled` does not parse — a negation
                // inside a dot path is written `documentLine.(!cancelled ...)`. Removing the parentheses
                // while tidying a duplicated conjunct inside them turned this into a parse error that
                // failed the whole endpoint, on staging, for every payer (2026-10-20).
                //
                // Wrapped so that a SYNCHRONOUS throw becomes a failed future: executeQuery parses
                // eagerly, so a malformed statement never reaches the `.otherwise` below — which is why
                // the best-effort intent above did not save it either.
                Future.succeededFuture()
                    .compose(ignored -> entityStore.<Attendance>executeQuery(
                        RESUME_ATTENDANCES_DQL, paymentPk))
                    .otherwise(EntityList.create("empty-attendances", entityStore))
            ).map(composite -> {
                EntityList<Document> documents = composite.resultAt(0);
                EntityList<Attendance> attendances = composite.resultAt(1);
                // Keyed by the id NORMALISED to a Long, on both sides. The two sides come from different
                // result sets now — one is an entity's primary key, the other a raw aliased column — and
                // nothing guarantees the wire hands both back as the same Java type. An Integer key and a
                // Long lookup miss silently, and the page would show "0 classes" for a booking with seven.
                Map<Long, Integer> attendanceCounts = new HashMap<>();
                for (Attendance attendance : attendances) {
                    // From the ALIAS, not from attendance.getDocumentLine(): the aliased select emits the
                    // foreign-key column and no entity graph, which is precisely what keeps the query from
                    // loading Document's display fields. See RESUME_ATTENDANCES_DQL.
                    Long key = Numbers.toLong(attendance.getFieldValue(ATTENDANCE_DOCUMENT_ALIAS));
                    if (key != null)
                        attendanceCounts.merge(key, 1, Integer::sum);
                }
                return Arrays.map(documents.toArray(new Document[0]), document -> {
                    Person person = document.getPerson();
                    // The booking's own person_* columns are what the booker typed AT THE TIME, and the
                    // person row is what it is now. The page has always preferred the live row and fallen
                    // back, so that is preserved rather than quietly changed by moving the read here.
                    // Read through getStringFieldValue: Document has no accessor for its denormalised
                    // person_* columns, and this is the seam that reads them by name. NOT String.valueOf on
                    // a generic getValue — that infers char[] and throws, which cost five days once.
                    String firstName = person != null && person.getFirstName() != null
                            ? person.getFirstName() : document.getStringFieldValue("person_firstName");
                    String lastName = person != null && person.getLastName() != null
                            ? person.getLastName() : document.getStringFieldValue("person_lastName");
                    String name = Strings.toSafeString(firstName) + " " + Strings.toSafeString(lastName);
                    return new ResumePaymentBooking(
                        document.getPrimaryKey(),
                        person == null ? null : person.getPrimaryKey(),
                        name.trim(),
                        // NOT toSafeString: the page treats a missing ref as absent, and "" renders as an
                        // empty ref instead. The client it replaced produced null here.
                        document.getRef() == null ? null : String.valueOf(document.getRef()),
                        Numbers.intValue(document.getPriceNet()),
                        Numbers.intValue(document.getPriceDeposit()),
                        attendanceCounts.getOrDefault(Numbers.toLong(document.getPrimaryKey()), 0),
                        document.isInPerson());
                }, ResumePaymentBooking[]::new);
            });
    }

    /**
     * One reply for every way the check can fail, so the page cannot be used to learn which.
     *
     * <p>Not "payment not found" and not "invalid token": those two answers together are an oracle for which
     * sequential ids are payments.
     */
    private static final String RESUME_PAYMENT_REFUSED = "Cannot resume this payment";

    /**
     * Refuses uniformly, and says in the SERVER LOG which check failed.
     *
     * <p>The reply stays {@link #RESUME_PAYMENT_REFUSED} whatever the reason. The log line is what lets a refusal
     * census tell a payer turned away from a stale tab or a probe — every branch used to look identical there.
     *
     * <p>Only the payment id and the reason are logged, never the token: a logged token would be a bearer
     * credential sitting in CloudWatch for its lifetime. The id is logged NORMALISED to a number, because it
     * arrives from the caller and a raw string could carry a newline that forges further log lines.
     */
    private static <T> Future<T> refuseResumePayment(Object paymentPk, String reason) {
        Long id = Numbers.toLong(paymentPk);
        Console.log("[resume-payment] refused payment=" + (id == null ? "?" : id) + " reason=" + reason);
        return Future.failedFuture(RESUME_PAYMENT_REFUSED);
    }

    /*
     * The three statements the resume-payment endpoint runs, named so that ResumePaymentQueriesCheck can
     * PARSE them against the real domain model. They were inline string literals, and nothing parsed them
     * until a request arrived: `documentLine.!cancelled` reached staging and failed every payer with
     * "Couldn't repair and continue parse" at column 68. A statement no test parses is a statement whose
     * first parse is a user's.
     */

    /** The payment and its children. The parent carries the status; `check_document` leaves it no document. */
    static final String RESUME_TRANSFERS_DQL =
        "select pending,successful,amount,document.(id,event.id) from MoneyTransfer"
        + " where id=$1 or parent=$1";

    /**
     * The states whose bookings a balance may still be paid against, as a DQL literal list.
     *
     * <p><b>This list has a twin: {@code PAYABLE_STATES} in the React client's
     * {@code shared/src/domain/event-state.ts}.</b> Since the read moved here on 2026-12-01 THIS one is
     * the load-bearing copy — it is the filter; the client's no longer filters anything and survives for
     * the order cards' display logic. Keeping them equal is still worth asserting, because a page that
     * shows a balance the server then declines to take is the visible half of a drift, and that half is
     * the client's. They are restated rather than shared because the wire has no way to share a constant;
     * {@code scripts/checks/pay-cart/run.sh} asserts this one.
     *
     * <p>The preparation states are IN deliberately: payments there route to the gateway's sandbox, which
     * the payment form says on screen, and excluding them would make the page untestable — moving an
     * event to {@code TESTING} is how a test environment gets sandbox payments. What is OUT is the three
     * terminal states, where money is no longer taken, and — because this is a positive list rather than
     * a negation — every KBS2-era event, whose {@code state} is null.
     */
    static final String PAYABLE_EVENT_STATES_DQL =
        "'DRAFT','ADVERTISABLE','TESTABLE','TESTING','OPENABLE','OPEN','ON_HOLD','RESTRICTED','CLOSED'";

    /**
     * The bookings of one cart that still accept payment, with what the page renders for each.
     *
     * <p><b>Moved here from the client on 2026-12-01, which is the whole point of the endpoint.</b> The
     * page composed this itself until {@code Document} became a scoped root and the server began ANDing
     * the caller's own rule into it — fatal for a read whose authorization is a bearer token and whose
     * caller is meant to be a stranger. Here the statement is the server's: the client names a cart and
     * chooses nothing else, so it can neither widen the columns nor drop a conjunct.
     *
     * <p><b>No {@code person} join, deliberately, and it is not merely caution.</b> Everything selected
     * here is disclosed to whoever the booker forwarded the link to, so the booker's name comes from the
     * as-booked copies on {@code document} rather than from the person row, which carries passport,
     * nationality, birthdate, phone and address. It also names MORE bookings, not fewer: measured on
     * staging, 65,091 of 234,601 active documents have no linked person at all while 65,084 of those do
     * carry an as-booked name, and the reverse case — a blank copy rescued by a named person — occurs in
     * 0 of 234,601.
     *
     * <p><b>{@code (event.state::text)} keeps its cast.</b> Without it the comparison is
     * {@code event_state = text}, an operator PostgreSQL does not have, and the query fails at runtime
     * with SQLSTATE 42883. Written without the cast this shipped to production on 2026-11-02 and broke
     * every pay-cart load. The parentheses say which reading is meant, since {@code ::} binds looser than
     * {@code IN} in the DQL grammar.
     *
     * <p>The state filter is a conjunct rather than a check on the result, so that a refused cart and a
     * non-existent one come back identically empty: the page must not become a way to ask whether a given
     * cart uuid exists.
     */
    static final String CART_BOOKINGS_DQL =
        "select id,ref,cancelled,confirmed,arrived,price_net,price_deposit,price_minDeposit,"
        + "person_firstName,person_lastName,"
        + "event.(id,name,label.(de,el,en,es,fr,it,pt,vi,zhs,zht),state,startDate,endDate,"
        + "theme.code,type.bookingForm.code,currency.symbol,"
        + "venue.(name,label.(de,el,en,es,fr,it,pt,vi,zhs,zht),country.name),"
        + "organization.(id,name,currency.symbol,country.(name,currency.symbol)))"
        + " from Document where cart.uuid=$1 and !cancelled"
        + " and (event.state::text) in (" + PAYABLE_EVENT_STATES_DQL + ")"
        + " order by id";

    /** The bookings the payment covers. No e-mail column: the page does not show one. */
    static final String RESUME_BOOKINGS_DQL =
        "select ref,price_net,price_deposit,inPerson,person.(id,firstName,lastName),"
        + "person_firstName,person_lastName from Document d"
        + " where exists(select MoneyTransfer mt where mt.document=d and (mt.id=$1 or mt.parent=$1))"
        + " and !cancelled order by ref";

    /**
     * The payable bookings of one cart, for the public pay-a-balance page.
     *
     * <p>Read as the SERVER, which is the reason this method exists rather than the page asking for
     * itself: a server-origin read takes no client read scope, so {@code Document} stays enforced for the
     * client statements that SHOULD be narrowed by their caller while this one is narrowed by the cart
     * the caller named. The authorization is possession of the uuid — see {@link LoadCartBookingsArgument}
     * for why that is the ownership check and not the absence of one.
     *
     * <p>A null or blank uuid is not refused with a message of its own: it runs and matches nothing, the
     * same empty answer an unknown uuid gets. Telling the two apart is exactly the oracle the state
     * filter above is a conjunct to avoid.
     *
     * <p>WITH METADATA, because the client rebuilds entities from this result and feeds them to the same
     * mapper the /orders cards use; without the column names and the entity mapping it would get rows it
     * could not name.
     *
     * <p>The uuid is a capability: it is not logged here, and must not be added to any line that is.
     */
    @Override
    public Future<QueryResult> loadCartBookings(LoadCartBookingsArgument argument) {
        String cartUuid = argument == null ? null : argument.cartUuid();
        return QueryService.executeQuery(
            DqlQueries.newQueryArgumentForDefaultDataSourceWithMetadata(CART_BOOKINGS_DQL, cartUuid));
    }

    /**
     * How many bookings the cart holds, split by whether they are cancelled.
     *
     * <p>UNFILTERED ON PURPOSE, and this is the one query here that must stay that way. It is the cart
     * page's existence question, which has to separate "no cart carries that uuid" from "a cart whose
     * bookings are all cancelled" — so neither {@code !cancelled} nor an event-state conjunct belongs in
     * it. {@link #CART_BOOKINGS_DQL} carries both, which is exactly why that one cannot answer this.
     *
     * <p>Two rows at most, by {@code cancelled}. Counting in the database rather than returning rows is
     * what keeps the disclosure to two integers: the client probe this replaces returned a row per
     * booking, carrying document ids.
     *
     * <p>No {@code limit}: an aggregate with a {@code group by} returns one row per distinct value and
     * {@code cancelled} is a boolean, so the result is bounded by the column's own domain regardless of
     * how large the cart is.
     */
    static final String CART_SUMMARY_DQL =
        "select cancelled, count(1) as n from Document where cart.uuid=$1 group by cancelled";

    @Override
    public Future<QueryResult> loadCartSummary(LoadCartBookingsArgument argument) {
        String cartUuid = argument == null ? null : argument.cartUuid();
        // WITHOUT metadata, unlike loadCartBookings above. That one sends the entity mapping because its
        // caller rebuilds Documents from the rows; this returns two aggregate columns that belong to no
        // entity, so the mapping would be weight on the wire for a reply of at most two rows.
        return QueryService.executeQuery(
                DqlQueries.newQueryArgumentForDefaultDataSource(CART_SUMMARY_DQL, cartUuid))
            // AND THE MAPPING IS CLEARED HERE, because asking for no metadata does not remove it.
            // DqlQueryInterceptorInitializer attaches the entity mapping to the in-memory QueryResult
            // ALWAYS and says so: the wire-level "ship it or strip it" decision is taken downstream, in
            // ExecuteQueryMethodEndpoint for one-shot client queries and in the push provider for
            // subscriptions. A bus endpoint that returns the QueryResult itself, as this one and
            // loadCartBookings do, passes neither of those, so the mapping would ship.
            //
            // It matters because of which side wins on the client: queryResultToRows derives its column
            // names from the entity mapping FIRST and falls back to the SQL names only for the gaps. So
            // with a mapping attached, `cancelled` could arrive named after a field path, or as "id" if
            // the mapping claims that column as the primary key, and readCartSummary would read
            // undefined for a column that is present. That is this page's original fault in a new
            // costume -- counts that are there, read as absent, and a live booking link reported dead.
            //
            // Cleared rather than worked around on the client, so the reply means exactly one thing:
            // two columns named by the statement, `cancelled` and `n`.
            .map(result -> {
                if (result != null)
                    result.setEntityMapping(null);
                return result;
            });
    }

    /** The alias the document id arrives under, named once because the query and the reader must agree. */
    static final String ATTENDANCE_DOCUMENT_ALIAS = "documentId";

    /**
     * Attendances per booking, as a bare id per row.
     *
     * <p>Two things here are load-bearing and neither is obvious.
     *
     * <p>The dot path in the WHERE is PARENTHESISED, because `documentLine.!cancelled` does not parse — a
     * negation inside a dot path needs them, and removing them broke the endpoint for every payer.
     *
     * <p>The selected column is ALIASED, and that is what keeps this query small. Unaliased,
     * `documentLine.document.id` compiles — on the server, which has the DQL runtime and so compiles with
     * expressions off — into seventeen columns: the compiler treats the second hop as "load that entity" and
     * adds Document's display fields, among them special_needs, comment and request. This endpoint is PUBLIC
     * and needs one id per row, so it was reading members' accessibility and health notes out of the
     * database to count them. With the alias the compiler prunes to the foreign-key column: two columns, and
     * neither the document nor the multiple_booking join is emitted at all.
     *
     * <p>The cost of the alias is the entity graph: nothing populates `attendance.documentLine` any more, so
     * the id is read from the alias (see {@link #ATTENDANCE_DOCUMENT_ALIAS}).
     */
    static final String RESUME_ATTENDANCES_DQL =
        "select documentLine.document.id as " + ATTENDANCE_DOCUMENT_ALIAS + " from Attendance"
        + " where documentLine.(!cancelled"
        + " and document.id in (select mt.document from MoneyTransfer mt"
        + " where mt.id=$1 or mt.parent=$1))";


}
