package one.modality.ecommerce.payment.server.gateway.impl.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * What a webhook body is allowed to say in a log line.
 *
 * <h3>Why the body cannot be logged</h3>
 *
 * <p>All three gateway handlers used to open with
 * {@code Console.log(logPrefix + "Called with payload = " + textPayload)}. A webhook body is the
 * gateway's own record of a card payment, so that line wrote the payer's <b>name, email address,
 * billing address and card brand and last four digits</b> into CloudWatch on every delivery —
 * including every redelivery of a retry loop.
 *
 * <p>CloudWatch is reached by none of this system's erasure routines. {@code erase_past_event},
 * {@code archive_event_bookings} and {@code anonymise_person} all operate on the database; a log
 * group is outside every one of them. Personal data written there survives the erasure of the
 * booking it came from, and survives a subject's own erasure request, until the retention period
 * expires on its own. That is the whole reason this class exists: the cheapest personal data to
 * protect is the personal data never collected.
 *
 * <h3>What is logged instead, and why it is enough</h3>
 *
 * <p>The identifying fields were always duplicated elsewhere. Square and PayPal already log
 * {@code event=<id> type=<type>} on their verification line, and Stripe now does too, so the body
 * line was adding the payer's details to identifiers already recorded a few microseconds later.
 *
 * <p>What it replaces them with is a length and a truncated SHA-256 of the body. That is not
 * decoration: it is exactly what was missing while diagnosing the Square redelivery loop of
 * 2026-12-11, where the question "is the gateway resending the same body, or a changed one?" could
 * not be answered from the logs at all. Two deliveries carrying one digest are one body retried.
 *
 * <p>The digest is over a document whose identifiers are high-entropy (a Stripe {@code pi_…}, a
 * Square {@code event_id}), so it is not a route back to the contents.
 *
 * @author Claude Code
 */
public final class WebhookPayloadLog {

    /**
     * Logs the raw body alongside the digest. <b>Leave this false.</b> It is here so a developer
     * chasing a malformed payload on a test server can see one, and it is a deliberate edit rather
     * than a configuration flag so that turning it on cannot happen by accident, cannot be done
     * without a deploy, and shows up in a diff.
     *
     * <p>Never true on a server that receives live deliveries: live bodies carry live people.
     */
    public static final boolean LOG_RAW_BODY = false;

    /** Hex characters of the digest kept. 48 bits — ample to tell redeliveries apart in one log window. */
    private static final int DIGEST_CHARS = 12;

    /**
     * A body rendered for a log line: {@code "2314 bytes, sha256:a3f1c20e91b4"}, and the body itself
     * only when {@link #LOG_RAW_BODY} has been deliberately turned on.
     */
    public static String describe(String rawBody) {
        if (rawBody == null)
            return "no body";
        String summary = rawBody.getBytes(StandardCharsets.UTF_8).length + " bytes, sha256:" + digest(rawBody);
        return LOG_RAW_BODY ? summary + " = " + rawBody : summary;
    }

    private static String digest(String rawBody) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(rawBody.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(DIGEST_CHARS);
            for (int i = 0; hex.length() < DIGEST_CHARS && i < hash.length; i++)
                hex.append(String.format("%02x", hash[i]));
            return hex.substring(0, DIGEST_CHARS);
        } catch (NoSuchAlgorithmException e) {
            return "unavailable"; // SHA-256 is mandated by the platform; this cannot happen.
        }
    }

    private WebhookPayloadLog() {
    }
}
