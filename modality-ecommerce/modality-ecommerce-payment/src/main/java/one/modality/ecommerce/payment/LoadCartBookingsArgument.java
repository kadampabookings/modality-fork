package one.modality.ecommerce.payment;

/**
 * Which cart's payable bookings to read, for the public pay-a-balance page.
 *
 * <h3>The cart uuid IS the authorization, by design and not by omission</h3>
 *
 * <p>{@code /pay-cart/:cartUuid} prints its own model on the page, under the heading: <i>"You can share
 * this link to ask someone else to pay (no login required)."</i> So there is no session to verify and no
 * owner to compare the caller against — the caller is whoever the booker forwarded the link to, and
 * serving them is the entire purpose. {@code GuestLinkRefusal} states the same assumption from the server
 * side when it reasons about what a refusal may disclose: <i>"whoever has it can already list the cart's
 * bookings ... and pay them at /pay-cart"</i>.
 *
 * <p>This is the project rule "a new endpoint requires authentication, and an ownership check against the
 * SPECIFIC target" met in the only way this page can meet it: the uuid is unguessable and names exactly
 * one cart, so possession is itself a per-target capability rather than a blanket one. Recorded here
 * rather than left to be noticed, because an endpoint that takes no session is the shape that rule exists
 * to catch, and the next reader deserves the reason rather than a surprise.
 *
 * <h3>Why this exists at all</h3>
 *
 * <p>The page used to compose its own DQL — {@code from Document where cart.uuid=$1 and !cancelled and
 * event.state in (payable)} — rooted at {@code Document}. When {@code Document} became a scoped root on
 * 2026-11-30 the server began ANDing the CALLER's rule into that statement, and a bearer token has no
 * caller: a visitor with no session read zero rows, and so did a signed-in member following a link for a
 * cart on somebody else's account. Both were told "This link is not valid", on a live payment page. See
 * {@code DocumentReadScope.ENFORCED_ROOTS} for the incident.
 *
 * <p>A scope condition is keyed on the caller, so no value of that set could ever express "whoever holds
 * the link". The answer is to stop the client composing this read at all: here the client names a cart
 * and the server decides the columns, so the read is server-origin, takes no scope, and {@code Document}
 * can go back to being enforced for the client statements that should be narrowed by their caller.
 *
 * <h3>It now serves two endpoints, and the name is the older of the two</h3>
 *
 * <p>{@link one.modality.ecommerce.payment.buscall.LoadCartSummaryMethodEndpoint} takes this same record:
 * the cart page's existence probe broke the same way one day later, and its argument is the same single
 * cart uuid carrying the same authorization reasoning. It is reused rather than copied because a second
 * record would need a second codec saying the identical thing — and NOT renamed to something neutral,
 * because {@code CODEC_ID} is the wire contract ({@code "LoadCartBookingsArgument"}), the apps and the
 * server deploy separately, and a rename would be read by neither side during the window in between.
 *
 * <h3>The uuid is a capability — treat it as one</h3>
 *
 * <p>It must not reach a log, a metric label or an error message. It is the same value a cart's magic
 * link carries, so writing it down anywhere durable hands over the bookings it names.
 *
 * @author Claude Code
 */
public record LoadCartBookingsArgument(
    String cartUuid
) { }
