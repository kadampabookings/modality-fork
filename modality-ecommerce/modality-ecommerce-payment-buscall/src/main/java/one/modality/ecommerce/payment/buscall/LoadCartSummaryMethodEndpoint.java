package one.modality.ecommerce.payment.buscall;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;
import dev.webfx.stack.db.query.QueryResult;
import one.modality.ecommerce.payment.LoadCartBookingsArgument;
import one.modality.ecommerce.payment.PaymentService;

/**
 * How many bookings a cart holds, and how many are not cancelled — the existence question
 * {@code /cart/:cartUuid} used to answer with an unfiltered client probe.
 *
 * <p>The sibling of {@link LoadCartBookingsMethodEndpoint}, for the same reason and a different page.
 * That one moved the pay-a-balance page's read to the server; this one moves the cart page's probe, which
 * broke the same way and one day later.
 *
 * <h3>What the probe was, and why it stopped working</h3>
 *
 * <p>The page composed {@code select id, cancelled from Document where cart.uuid=$1} and derived three of
 * its six screens from the answer — telling "no such link" from "exists but not yours" from "exists but
 * cancelled". Its own header stated the ground it stood on: <i>"generic DQL reads are not row-level
 * filtered, so the probe truthfully reveals whether the cart exists at all"</i>. {@code Document} became a
 * scoped read root on 2026-11-30 and that stopped being true the same day: the server ANDs the CALLER's
 * rule into a client statement rooted there, so the probe answers zero for a real cart, a cancelled one
 * and an imaginary one alike.
 *
 * <p>The logged-out case was repaired without an endpoint, by keying on {@code GuestLinkRefusal} — which
 * is computed server-side and so takes no scope. Two cases could not be: a visitor signed in on ANOTHER
 * account has no refusal to key on, because {@code authenticateWithCart} is only attempted once the state
 * is already {@code wrong-account}, which is the state that can no longer be reached; and the
 * {@code cancelled} screen needs counts rather than existence. This endpoint is for those two.
 *
 * <h3>Unauthenticated by design, and what that is worth here</h3>
 *
 * <p>The authorization is the cart uuid — see {@link LoadCartBookingsArgument}, which records why
 * possession of an unguessable value naming exactly one cart satisfies the per-target ownership rule
 * rather than ducking it. The same reasoning, the same credential, the same page family.
 *
 * <h3>It discloses less than what it replaces, and less than its sibling</h3>
 *
 * <p>Two integers — how many bookings, how many of them cancelled. The probe it replaces returned a row
 * per booking carrying the document ids; {@code loadCartBookings} returns thirty display columns
 * including booker names to the very same credential. So nothing is opened here that the uuid did not
 * already open, and the smallest answer that still drives the three screens is the one that is sent.
 *
 * <p><b>It is an existence oracle, and on this page that is a decision already taken rather than one made
 * here.</b> {@code /pay-cart} deliberately has none — unknown cart, all-cancelled cart and finished event
 * are one answer there, so it cannot be asked whether a uuid exists. {@code /cart} deliberately does:
 * {@code GuestLinkRefusal} already separates {@code UNKNOWN_CART} from {@code NO_BOOKINGS} from
 * {@code ACCOUNT_REQUIRED} and sends that distinction to the client, having been reviewed on the ground
 * that it discloses <i>"never a value: no address, no name, and nothing about any OTHER cart"</i>. This
 * endpoint says no more than that refusal already says. The two pages differ on purpose; do not copy one
 * page's rule onto the other.
 *
 * @author Claude Code
 */
public final class LoadCartSummaryMethodEndpoint extends AsyncFunctionBusCallEndpoint<LoadCartBookingsArgument, QueryResult> {

    public LoadCartSummaryMethodEndpoint() {
        super(PaymentServiceBusAddress.LOAD_CART_SUMMARY_METHOD_ADDRESS, PaymentService::loadCartSummary);
    }

}
