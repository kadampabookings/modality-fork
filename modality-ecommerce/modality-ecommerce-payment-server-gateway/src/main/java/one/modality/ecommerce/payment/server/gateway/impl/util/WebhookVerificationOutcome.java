package one.modality.ecommerce.payment.server.gateway.impl.util;

/**
 * What a webhook signature check concluded about one inbound delivery.
 *
 * <p>Deliberately five values rather than a boolean, because the five are acted on differently and —
 * more to the point — they are what tells a misconfiguration from a forgery while the check is still
 * in warn-only mode. A wrong secret produces {@link #MISMATCH} on <em>every</em> delivery of an
 * account from a sharp start; a forgery produces a handful against a background of {@link #VERIFIED}.
 * Collapsing them to "not verified" would throw away the only signal that distinguishes the two.
 *
 * <p>There is deliberately no {@code isRejection()} helper. Enforcement is written as
 * {@code if (!outcome.isVerified()) refuse}, so every value other than {@link #VERIFIED} fails
 * closed by construction and a value added later cannot accidentally be let through.
 *
 * @author Claude Code
 */
public enum WebhookVerificationOutcome {

    /** A configured secret verified the body exactly as it arrived. The only value that may be processed once enforcing. */
    VERIFIED,

    /** A signature was present and no configured secret verified it. The forgery signal — and also what a wrong secret looks like. */
    MISMATCH,

    /** No signature header at all. Every genuine delivery from all three providers carries one, so this is either a forgery or a probe. */
    NO_SIGNATURE,

    /**
     * Nothing to check against: no secret is configured for this gateway and mode. Expected until the
     * rows are populated, and the reason the warn-only stage is useful before any secret exists — it
     * says out loud that the refresh has not run.
     */
    NOT_CONFIGURED,

    /**
     * The signature was good but the delivery is too old (or its timestamp unreadable).
     *
     * <p>Not pedantry. PayPal's signature covers the body <b>only as a CRC32</b> — 32 bits, affine,
     * non-cryptographic — so colliding bodies are not searched for but solved: a security review of
     * this change produced, in 34 attempts, two valid {@code CHECKOUT.ORDER.COMPLETED} bodies with the
     * same CRC32, one naming payment 12345 for 5.00 and the other payment 99999 for 5000.00. One
     * genuine PayPal signature verifies both. What stops a captured header set being reusable forever
     * is therefore not the signature; it is this window and {@link #REPLAYED} together.
     */
    STALE,

    /** The signature was good and fresh, but this {@code transmission_id} has already been accepted. */
    REPLAYED,

    /**
     * The check could not be completed: an unusable certificate, an algorithm we refuse, a body that
     * could not be read. Distinct from {@link #MISMATCH} because it accuses the delivery of nothing;
     * it reports that our own side could not answer.
     */
    ERROR;

    public boolean isVerified() {
        return this == VERIFIED;
    }
}
