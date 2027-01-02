package one.modality.ecommerce.document.service.spi.impl.remote;

import dev.webfx.platform.util.Arrays;
import dev.webfx.stack.com.bus.call.BusCallService;
import one.modality.ecommerce.document.service.*;
import one.modality.ecommerce.document.service.buscall.DocumentServiceBusAddresses;
import one.modality.ecommerce.document.service.spi.DocumentServiceProvider;

import dev.webfx.platform.async.Future;
/**
 * @author Bruno Salmon
 */
public class RemoteDocumentServiceProvider implements DocumentServiceProvider {

    @Override
    public Future<DocumentAggregate> loadDocument(LoadDocumentArgument argument) {
        return BusCallService.call(DocumentServiceBusAddresses.LOAD_DOCUMENT_METHOD_ADDRESS, argument);
    }

    @Override
    public Future<DocumentAggregate[]> loadDocuments(LoadDocumentArgument argument) {
        return BusCallService.call(DocumentServiceBusAddresses.LOAD_DOCUMENTS_METHOD_ADDRESS, argument)
            // The serialization will return an Object[] instead of a DocumentAggregate[], so we map it to a DocumentAggregate[]
            .map(objects -> Arrays.map((Object[]) objects, o -> (DocumentAggregate) o, DocumentAggregate[]::new));
    }

    @Override
    public Future<SubmitDocumentChangesResult> submitDocumentChanges(SubmitDocumentChangesArgument argument) {
        return BusCallService.call(DocumentServiceBusAddresses.SUBMIT_DOCUMENT_CHANGES_METHOD_ADDRESS, argument);
    }

    @Override
    public Future<Boolean> leaveEventQueue(Object queueToken) {
        return BusCallService.call(DocumentServiceBusAddresses.LEAVE_EVENT_QUEUE_ADDRESS, queueToken);
    }

    @Override
    public Future<SubmitDocumentChangesResult> fetchEventQueueResult(Object queueToken) {
        return BusCallService.call(DocumentServiceBusAddresses.FETCH_EVENT_QUEUE_RESULT_ADDRESS, queueToken);
    }

    @Override
    public Future<String> mintMateInviteToken(Object documentId) {
        return BusCallService.call(DocumentServiceBusAddresses.MINT_MATE_INVITE_TOKEN_ADDRESS, documentId);
    }

    @Override
    public Future<Integer> revokeMateInvitations(Object documentId, int mateSlot) {
        return BusCallService.call(DocumentServiceBusAddresses.REVOKE_MATE_INVITATIONS_ADDRESS,
            new Object[] { documentId, mateSlot });
    }

    @Override
    public Future<String> listMateInvitations(Object documentId) {
        return BusCallService.call(DocumentServiceBusAddresses.LIST_MATE_INVITATIONS_ADDRESS, documentId);
    }

    @Override
    public Future<Void> sendMateInvitation(Object documentId, int mateSlot, String email, String lang) {
        // Four values across the one argument a bus call carries; the endpoint unpacks them.
        return BusCallService.call(DocumentServiceBusAddresses.SEND_MATE_INVITATION_ADDRESS,
            new Object[] { documentId, mateSlot, email, lang });
    }

    @Override
    public Future<String> resolveMateInvite(String token, Object eventId) {
        // Two arguments over a single-argument bus call: sent as an array, unpacked by the endpoint.
        return BusCallService.call(DocumentServiceBusAddresses.RESOLVE_MATE_INVITE_ADDRESS,
            new Object[] { token, eventId });
    }

    @Override
    public Future<String> describeMateInviteRoom(String token, Object eventId) {
        // Same argument shape as resolveMateInvite.
        return BusCallService.call(DocumentServiceBusAddresses.DESCRIBE_MATE_INVITE_ROOM_ADDRESS,
            new Object[] { token, eventId });
    }

    @Override
    public Future<String> verifyMoneyTransfers(Object organizationId, Object[] transferIds, boolean verified) {
        // Three values over a single-argument bus call, in the shape the React client sends too:
        // [organizationId, [transferId, …], verified]. The endpoint unpacks and checks them.
        return BusCallService.call(DocumentServiceBusAddresses.VERIFY_MONEY_TRANSFERS_ADDRESS,
            new Object[] { organizationId, transferIds, verified });
    }

    // The payment calls: one array argument each, in the order the endpoint reads it (and the React client sends).

    @Override
    public Future<Object> recordPayment(Object documentId, Object methodId, Object amount, Object wireless,
                                        Object transactionRef, Object comment, Object markArrived) {
        return BusCallService.call(DocumentServiceBusAddresses.RECORD_PAYMENT_ADDRESS,
            new Object[] { documentId, methodId, amount, wireless, transactionRef, comment, markArrived });
    }

    @Override
    public Future<Object> transferPayment(Object fromDocumentId, Object toDocumentId, Object amount, Object comment) {
        return BusCallService.call(DocumentServiceBusAddresses.TRANSFER_PAYMENT_ADDRESS,
            new Object[] { fromDocumentId, toDocumentId, amount, comment });
    }

    @Override
    public Future<Object> editPayment(Object documentId, Object moneyTransferId, Object methodId, Object amount,
                                      Object wireless, Object transactionRef, Object comment) {
        return BusCallService.call(DocumentServiceBusAddresses.EDIT_PAYMENT_ADDRESS,
            new Object[] { documentId, moneyTransferId, methodId, amount, wireless, transactionRef, comment });
    }

    @Override
    public Future<Object> deletePayment(Object documentId, Object moneyTransferId, Object comment) {
        return BusCallService.call(DocumentServiceBusAddresses.DELETE_PAYMENT_ADDRESS,
            new Object[] { documentId, moneyTransferId, comment });
    }

    @Override
    public Future<Object> loadBookingReplay(Object documentId) {
        return BusCallService.call(DocumentServiceBusAddresses.LOAD_BOOKING_REPLAY_ADDRESS, new Object[] { documentId });
    }
}
