package one.modality.ecommerce.payment.server.gateway.impl.square;

import com.squareup.square.utilities.WebhooksHelper;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.util.vertx.VertxInstance;
import dev.webfx.stack.orm.entity.EntityStore;
import one.modality.base.shared.entities.GatewayParameter;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookSecretSnapshot;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookVerificationOutcome;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Checks that a Square webhook delivery really came from Square.
 *
 * <h3>The scheme</h3>
 *
 * <p>Square sends a base64 HMAC-SHA256 in {@code x-square-hmacsha256-signature}, keyed by the
 * subscription's signature key, over <b>the notification URL followed by the raw request body</b>.
 * Two consequences drive the whole design:
 *
 * <ul>
 *   <li><b>The body must be the bytes that arrived.</b> {@code asJsonObject().encode()} reorders keys
 *       and reformats numbers, so an HMAC over a re-encode never matches. The caller reads
 *       {@code ctx.body().asString()} before anything parses.</li>
 *   <li><b>The notification URL must not come from the request.</b> Deriving it from {@code Host} or
 *       {@code absoluteURI()} would let the sender choose half the signed string, which makes the
 *       check verify itself. It comes from configuration only.</li>
 * </ul>
 *
 * <h3>Why it tries every key instead of looking one up</h3>
 *
 * <p>The signature key belongs to a webhook <em>subscription</em>, which belongs to a Square
 * <em>application</em> — not to a money account. Production has 40 Square money accounts and
 * <b>5 live applications</b> (measured 2026-12-10), so the real population is about five keys.
 *
 * <p>There is also no way to look one up. The delivery names a Square <em>merchant</em>
 * ({@code merchant_id}) and sometimes a {@code location_id}, and neither resolves to one of our
 * accounts: {@code merchant_id} is recorded as a gateway parameter for 2 of the 40 accounts, and
 * {@code order.order.location_id} has 3 distinct values across all 40. The money account is reached
 * only through the payment row, which is after the point where a signature has to be checked.
 *
 * <p>So the lookup is replaced by a handful of HMACs — microseconds — which additionally means no
 * attacker-controlled field ever selects which secret we test. A forged {@code merchant_id} would
 * have chosen the key under the alternative design; here it chooses nothing.
 *
 * <p>Keys and URLs are tried as a cartesian product rather than as pairs, so the configuration needs
 * no index-matching convention between two parameter names. With five keys and one URL that is five
 * HMACs.
 *
 * <h3>Configuration</h3>
 *
 * <p>Rows in {@code gateway_parameter} for the Square company, in the {@code live} or {@code test}
 * mode, with no filter on the account (a key is not per account, but an account-level row is
 * accepted and simply joins the pool):
 *
 * <ul>
 *   <li>{@code webhook_signature_key} — one per application, {@code secret = true}</li>
 *   <li>{@code webhook_notification_url} — the subscription's own {@code notification_url}, read back
 *       from Square's retrieve response rather than transcribed from a dashboard</li>
 * </ul>
 *
 * @author Claude Code
 */
final class SquareWebhookVerifier {

    static final String SIGNATURE_HEADER = "x-square-hmacsha256-signature";

    private static final String SIGNATURE_KEY_PARAMETER = "webhook_signature_key";
    private static final String NOTIFICATION_URL_PARAMETER = "webhook_notification_url";

    // Not at boot: the datasource is not necessarily up when ApplicationJob.onInit() runs, and a
    // failed first load would log an alarming line for a condition that heals itself seconds later.
    private static final long FIRST_REFRESH_DELAY_MS = 15_000;
    private static final long REFRESH_PERIOD_MS = 10 * 60_000;

    private static final WebhookSecretSnapshot<Config> LIVE = new WebhookSecretSnapshot<>("Square live");
    private static final WebhookSecretSnapshot<Config> SANDBOX = new WebhookSecretSnapshot<>("Square sandbox");

    /** Never logged, never stringified: {@link WebhookSecretSnapshot} takes a describe function instead. */
    record Config(List<String> signatureKeys, List<String> notificationUrls) {
    }

    private SquareWebhookVerifier() {
    }

    static void startPeriodicRefresh() {
        VertxInstance.getVertx().setTimer(FIRST_REFRESH_DELAY_MS, id -> refreshAll());
        VertxInstance.getVertx().setPeriodic(REFRESH_PERIOD_MS, id -> refreshAll());
    }

    private static void refreshAll() {
        LIVE.refresh(() -> load(true), SquareWebhookVerifier::describe);
        SANDBOX.refresh(() -> load(false), SquareWebhookVerifier::describe);
    }

    private static Future<Config> load(boolean live) {
        return EntityStore.create()
            .<GatewayParameter>executeQuery(
                "select name,value from GatewayParameter where company.name='Square' and name in ('"
                    + SIGNATURE_KEY_PARAMETER + "','" + NOTIFICATION_URL_PARAMETER + "') and ($1 ? live : test)", live)
            .map(parameters -> {
                // LinkedHashSet: the same key may legitimately appear on several accounts of one
                // application, and trying it five times would be five identical HMACs.
                Set<String> keys = new LinkedHashSet<>();
                Set<String> urls = new LinkedHashSet<>();
                for (GatewayParameter parameter : parameters) {
                    String value = parameter.getValue();
                    if (value == null || value.isBlank())
                        continue;
                    (SIGNATURE_KEY_PARAMETER.equals(parameter.getName()) ? keys : urls).add(value.trim());
                }
                return new Config(List.copyOf(keys), List.copyOf(urls));
            });
    }

    /** Counts, never contents — this string reaches the log. */
    private static String describe(Config config) {
        return config == null ? "none"
            : config.signatureKeys().size() + " key(s), " + config.notificationUrls().size() + " url(s)";
    }

    static String configurationDescription(boolean live) {
        return (live ? LIVE : SANDBOX).description();
    }

    /**
     * Verifies one delivery. Synchronous and I/O-free by construction: everything it reads is already
     * in memory, because this runs on an unauthenticated path (see {@link WebhookSecretSnapshot}).
     *
     * @param rawBody         the body exactly as received — NOT a re-encode
     * @param signatureHeader the {@code x-square-hmacsha256-signature} header, or null
     */
    static WebhookVerificationOutcome verify(String rawBody, String signatureHeader, boolean live) {
        return verify(rawBody, signatureHeader, (live ? LIVE : SANDBOX).value());
    }

    /**
     * The whole decision, over a configuration passed in rather than read from the snapshot.
     *
     * <p>Split out so the checks suite can exercise real keys and real signatures without a database
     * and, more to the point, without a setter that writes into the snapshot the live path reads.
     * A test seam that can install a signature key is a way to install a signature key.
     */
    static WebhookVerificationOutcome verify(String rawBody, String signatureHeader, Config config) {
        if (rawBody == null)
            return WebhookVerificationOutcome.ERROR;
        if (signatureHeader == null || signatureHeader.isBlank())
            return WebhookVerificationOutcome.NO_SIGNATURE;
        if (config == null || config.signatureKeys().isEmpty() || config.notificationUrls().isEmpty())
            return WebhookVerificationOutcome.NOT_CONFIGURED;
        for (String notificationUrl : config.notificationUrls())
            for (String signatureKey : config.signatureKeys()) {
                try {
                    if (WebhooksHelper.verifySignature(rawBody, signatureHeader, signatureKey, notificationUrl))
                        return WebhookVerificationOutcome.VERIFIED;
                } catch (Exception e) {
                    // A key or URL this helper cannot use is a verdict on our configuration, not on
                    // the delivery: keep trying the others. If none works the answer is MISMATCH,
                    // which is what a wrong key is supposed to look like.
                }
            }
        return WebhookVerificationOutcome.MISMATCH;
    }
}
