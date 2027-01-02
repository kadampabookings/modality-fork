package one.modality.ecommerce.document.service.buscall;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import one.modality.ecommerce.document.service.DocumentService;

/**
 * Bus endpoint for {@link DocumentService#loadBookingReplay(Object)} — what a booking's history recorded, change by change.
 *
 * <p>Argument: {@code [documentId]}, exactly.
 *
 * <p><b>Authentication decision</b> (docs/security/README.md): this checks the shape only. Who may call is the server
 * provider's (BookingReplay), before it reads anything: a verified back-office session of a person of their own, who may
 * reach /registration in the organisation and event that own the booking.
 *
 * @author Claude Code
 */
public class LoadBookingReplayDocumentMethodEndpoint extends AsyncFunctionBusCallEndpoint<Object, Object> {

    static final String MALFORMED = "Malformed request";

    public LoadBookingReplayDocumentMethodEndpoint() {
        super(DocumentServiceBusAddresses.LOAD_BOOKING_REPLAY_ADDRESS, LoadBookingReplayDocumentMethodEndpoint::call);
    }

    static Future<Object> call(Object argument) {
        return argument instanceof Object[] values && values.length == 1
            ? DocumentService.loadBookingReplay(values[0])
            : Future.failedFuture(MALFORMED);
    }
}
