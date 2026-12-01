package one.modality.ecommerce.payment.buscall;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.query.QueryResult;
import one.modality.ecommerce.payment.LoadCartBookingsArgument;
import one.modality.ecommerce.payment.PaymentService;

/**
 * The pay-a-balance page's one read, as an ENDPOINT rather than as client DQL — the sibling of
 * {@link ResumePaymentMethodEndpoint}, for the same reason and with a different credential.
 *
 * <p>The client names a cart and the server decides the columns. That is the whole of it: a conjunct in
 * the client's own statement was never the boundary, because the client chooses whether to include it,
 * and a scope condition could not be the boundary either, because it is keyed on the CALLER and this
 * page's authorization is a bearer token. Here neither is needed — the read is server-origin, so it takes
 * no read scope at all, and the statement is this file's, not the caller's.
 *
 * <p>Unauthenticated by design: the page exists to be forwarded to somebody who has no account. The
 * authorization is the cart uuid — see {@link LoadCartBookingsArgument}, which records why that satisfies
 * the ownership rule rather than ducking it.
 *
 * <p><b>Returns a {@code QueryResult} rather than a DTO</b>, following
 * {@code LoadAvailabilitiesMethodEndpoint}. The page renders these rows through the same {@code mapOrder}
 * the /orders cards use, so handing back the query result lets the client rebuild entities exactly as
 * {@code executeQuery} would and leaves that mapping untouched. A DTO would have meant restating thirty
 * display fields in a record, a codec and a mapper, and keeping all three in step with a page that is
 * expected to keep changing.
 *
 * @author Claude Code
 */
public final class LoadCartBookingsMethodEndpoint extends AsyncFunctionBusCallEndpoint<LoadCartBookingsArgument, QueryResult> {

    public LoadCartBookingsMethodEndpoint() {
        super(PaymentServiceBusAddress.LOAD_CART_BOOKINGS_METHOD_ADDRESS, PaymentService::loadCartBookings);
    }

}
