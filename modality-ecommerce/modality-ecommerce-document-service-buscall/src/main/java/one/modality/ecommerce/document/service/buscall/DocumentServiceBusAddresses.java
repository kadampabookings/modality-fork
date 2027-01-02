package one.modality.ecommerce.document.service.buscall;

/**
 * @author Bruno Salmon
 */
public interface DocumentServiceBusAddresses {

    String LOAD_DOCUMENT_METHOD_ADDRESS = "modality/service/document/loadDocument";

    String LOAD_DOCUMENTS_METHOD_ADDRESS = "modality/service/document/loadDocuments";

    String SUBMIT_DOCUMENT_CHANGES_METHOD_ADDRESS = "modality/service/document/submitDocumentChanges";

    String SUBMIT_DOCUMENT_CHANGES_FINAL_CLIENT_PUSH_ADDRESS = "modality/service/document/push";

    String QUEUE_PROGRESS_CLIENT_PUSH_ADDRESS = "modality/service/document/queueProgress";

    String LEAVE_EVENT_QUEUE_ADDRESS = "modality/service/document/leaveEventQueue";

    String FETCH_EVENT_QUEUE_RESULT_ADDRESS = "modality/service/document/fetchEventQueueResult";

    String MINT_MATE_INVITE_TOKEN_ADDRESS = "modality/service/document/mintMateInviteToken";

    String SEND_MATE_INVITATION_ADDRESS = "modality/service/document/sendMateInvitation";

    String LIST_MATE_INVITATIONS_ADDRESS = "modality/service/document/listMateInvitations";

    String REVOKE_MATE_INVITATIONS_ADDRESS = "modality/service/document/revokeMateInvitations";

    String RESOLVE_MATE_INVITE_ADDRESS = "modality/service/document/resolveMateInvite";

    String DESCRIBE_MATE_INVITE_ROOM_ADDRESS = "modality/service/document/describeMateInviteRoom";

    /** Mirrored in the React client's BUS_ADDRESSES.VERIFY_MONEY_TRANSFERS. */
    String VERIFY_MONEY_TRANSFERS_ADDRESS = "modality/service/document/verifyMoneyTransfers";

    /** Mirrored in the React client's BUS_ADDRESSES.RECORD_PAYMENT. */
    String RECORD_PAYMENT_ADDRESS = "modality/service/document/recordPayment";

    /** Mirrored in the React client's BUS_ADDRESSES.TRANSFER_PAYMENT. */
    String TRANSFER_PAYMENT_ADDRESS = "modality/service/document/transferPayment";

    /** Mirrored in the React client's BUS_ADDRESSES.EDIT_PAYMENT. */
    String EDIT_PAYMENT_ADDRESS = "modality/service/document/editPayment";

    /** Mirrored in the React client's BUS_ADDRESSES.DELETE_PAYMENT. */
    String DELETE_PAYMENT_ADDRESS = "modality/service/document/deletePayment";

    String LOAD_BOOKING_REPLAY_ADDRESS = "modality/service/document/loadBookingReplay";
}
