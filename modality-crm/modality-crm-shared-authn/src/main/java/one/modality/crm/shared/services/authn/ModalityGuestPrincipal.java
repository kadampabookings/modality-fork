package one.modality.crm.shared.services.authn;

/**
 * Represents a guest (or unregistered user) who successfully logged in but doesn't have an account in Modality.
 * In that case the userId will be an instance of this class instead of ModalityUserPrincipal.
 *
 * @author Bruno Salmon
 */

public class ModalityGuestPrincipal {

    private final String email;
    private final String cartUuid;

    public ModalityGuestPrincipal(String email) {
        this(email, null);
    }

    /**
     * @param cartUuid the booking cart this guest was admitted for, or null when they were admitted
     *                 without one (a LOGIN link to an address that has no account). It is the guest's
     *                 READ SCOPE — see {@code DocumentReadScope} — so it must only ever be set from a
     *                 cart the server itself resolved, never from anything a caller supplied.
     */
    public ModalityGuestPrincipal(String email, String cartUuid) {
        this.email = email;
        this.cartUuid = cartUuid;
    }

    public String getEmail() {
        return email;
    }

    /**
     * The cart this guest may read, or null for none.
     *
     * <p>Safe to carry on the principal only because the principal travels inside the HMAC-signed
     * identity token: {@code PrincipalToken.mint} serialises the whole principal through its codec into
     * the signed payload, and {@code verify} decodes it from the payload it just verified. So this is a
     * value the server wrote, not one a caller claimed — <b>while identity tokens are required</b>. Where
     * they are not, a caller can assert any principal at all and this field is as forgeable as the rest of
     * it; it narrows reads rather than widening them, so it cannot be worse than no rule, but it is not a
     * control on its own.
     */
    public String getCartUuid() {
        return cartUuid;
    }

    /**
     * Two guest principals for the same address are the same guest.
     *
     * <p>Without this the class inherited identity comparison, so a guest decoded from one message never
     * equalled the guest decoded from the next — even though both named the same person. The principal is
     * the authorization cache key and the value the session syncer compares to detect a login transition,
     * so that meant every guest request missed the cache and re-ran the whole login path: re-check the
     * identity, recompute the grants, push them again. It never failed, so nothing ever reported it.
     *
     * <p>Email was the whole identity of a guest when this was written, so it was the whole of the
     * comparison.
     *
     * <p><b>The cart had to join it once the cart became a read scope.</b> This is the authorization cache
     * key, so two principals that compare equal share one cached scope. An address is whatever the booker
     * typed and is verified by nothing: leaving the cart out would let a guest admitted for their own cart
     * be served the cached scope of a different guest who had typed the same address — which is exactly the
     * cross-booking read that scoping by cart rather than by email exists to prevent. The cart is part of
     * the identity because it is part of what the caller may read.
     *
     * <p>This keeps the property the email-only version was added for: a guest decoded from one message
     * still equals the same guest decoded from the next, so the cache is still hit and the login path is
     * not re-run per request. Only a guest on a DIFFERENT cart is now a different key, which is correct.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ModalityGuestPrincipal that = (ModalityGuestPrincipal) o;
        return java.util.Objects.equals(email, that.email)
               && java.util.Objects.equals(cartUuid, that.cartUuid);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(email, cartUuid);
    }

    /**
     * Named in the audit trail the same way a registered principal is, rather than as an object address.
     *
     * <p><b>The cart uuid is deliberately not printed.</b> It is the capability that opens a booking
     * without signing in, and this string reaches logs that ship to aggregation. Whether a guest holds one
     * is said; which one is not.
     */
    @Override
    public String toString() {
        return "guest=" + email + (cartUuid == null ? "" : " (with cart)");
    }
}
