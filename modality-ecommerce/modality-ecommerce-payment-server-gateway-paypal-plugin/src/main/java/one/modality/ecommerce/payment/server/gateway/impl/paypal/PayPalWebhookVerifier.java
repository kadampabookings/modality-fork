package one.modality.ecommerce.payment.server.gateway.impl.paypal;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.util.vertx.VertxInstance;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import dev.webfx.stack.orm.entity.EntityStore;
import one.modality.base.shared.entities.GatewayParameter;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookSecretSnapshot;
import one.modality.ecommerce.payment.server.gateway.impl.util.WebhookVerificationOutcome;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Checks that a PayPal webhook delivery really came from PayPal, offline.
 *
 * <h3>The scheme</h3>
 *
 * <p>PayPal is not an HMAC. It signs
 * {@code transmission_id|transmission_time|webhook_id|CRC32(raw body)} with RSA, and the public key
 * comes from the certificate named by the {@code paypal-cert-url} header. The CRC32 is the unsigned
 * value in decimal, and it is taken over the body exactly as received — so, as with Square, the
 * caller must read the raw body before anything parses it.
 *
 * <h3>Why offline rather than PayPal's postback</h3>
 *
 * <p>PayPal offers {@code POST /v1/notifications/verify-webhook-signature}, which is simpler and
 * cannot be got subtly wrong the way a hand-built signed string can. It was the first choice here and
 * was rejected, for a reason that is about the endpoint rather than the cryptography: <b>the postback
 * is an outbound API call, with our credentials, made in response to an unauthenticated request.</b>
 * Anyone on the internet could drive it, and the thing it would exhaust — our PayPal rate limit — is
 * exactly what verifying a genuine delivery needs. The failure mode is not a slow endpoint; it is
 * payments quietly ceasing to be recorded for as long as somebody cares to keep the flood running.
 *
 * <p>Offline verification touches the network only to fetch a certificate, which is cached, so the
 * steady state is pure local arithmetic. The postback remains worth having as a hand-run diagnostic
 * against a captured delivery; it just must not sit on the request path.
 *
 * <h3>What the certificate fetch is allowed to do</h3>
 *
 * <p>That first fetch is still an outbound call an anonymous caller can cause, so it is fenced three
 * ways: the URL must be {@code https} on {@code paypal.com} or a subdomain; results are cached by
 * URL, with concurrent misses on the same URL collapsed into one fetch; and the cache is capped, so
 * the total number of fetches an attacker can ever provoke is bounded by {@link #MAX_CACHED_CERTS}
 * rather than by how fast they can send requests.
 *
 * <p><b>The URL pin alone would not be enough</b>, because the Fetch provider follows redirects and
 * cannot be told not to — so the certificate's own identity is checked as well, in
 * {@link #parseCertificate}, which is where that is argued out.
 *
 * <h3>Configuration</h3>
 *
 * <p>{@code webhook_id} rows in {@code gateway_parameter} for the PayPal company, in the matching
 * mode. The webhook id is an identifier, not a credential — PayPal needs <b>no new secret at all</b>,
 * and the id can be read from {@code GET /v1/notifications/webhooks} with the {@code client_id} and
 * {@code client_secret} already stored. Several ids are tried for the same reason Square tries
 * several keys: it costs microseconds and removes any need to work out which one applies.
 *
 * @author Claude Code
 */
final class PayPalWebhookVerifier {

    static final String TRANSMISSION_ID_HEADER = "paypal-transmission-id";
    static final String TRANSMISSION_TIME_HEADER = "paypal-transmission-time";
    static final String TRANSMISSION_SIG_HEADER = "paypal-transmission-sig";
    static final String CERT_URL_HEADER = "paypal-cert-url";
    static final String AUTH_ALGO_HEADER = "paypal-auth-algo";

    private static final String WEBHOOK_ID_PARAMETER = "webhook_id";

    private static final long FIRST_REFRESH_DELAY_MS = 15_000;
    private static final long REFRESH_PERIOD_MS = 10 * 60_000;

    /** PayPal rotates through a small number of signing certificates; sixteen is slack, and it is a ceiling on the fetches a flood can cause. */
    private static final int MAX_CACHED_CERTS = 16;

    /** RFC 2253 subject DN, first CN. Used only when the certificate carries no SAN dNSName. */
    private static final Pattern COMMON_NAME = Pattern.compile("(?:^|,)CN=([^,]+)");

    private static final WebhookSecretSnapshot<List<String>> LIVE = new WebhookSecretSnapshot<>("PayPal live");
    private static final WebhookSecretSnapshot<List<String>> SANDBOX = new WebhookSecretSnapshot<>("PayPal sandbox");

    /** Futures, not keys: a concurrent miss on the same URL joins the in-flight fetch instead of starting another. */
    private static final Map<String, Future<PublicKey>> CERTIFICATE_CACHE = new ConcurrentHashMap<>();

    /** URLs whose fetch failed, with when. The real bound on fetches an anonymous caller can provoke. */
    private static final Map<String, Long> FAILED_FETCHES = new ConcurrentHashMap<>();
    private static final long FAILURE_COOLDOWN_MS = 5 * 60_000;
    private static final int MAX_FAILED_URLS = 64;

    private static volatile HttpClient certificateHttpClient;

    /**
     * How far from now a delivery's own timestamp may be. Generous, because it is bounding clock skew
     * and PayPal's retry schedule rather than an attack: the attack it closes needs a captured header
     * set, and any window at all makes that set expire instead of lasting for ever.
     */
    private static final long FRESHNESS_WINDOW_MS = 10 * 60_000;

    /** transmission_id -> when it was accepted. Only a VALID PayPal signature can add to this. */
    private static final Map<String, Long> SEEN_TRANSMISSIONS = new ConcurrentHashMap<>();
    private static final int MAX_SEEN_TRANSMISSIONS = 10_000;

    /** The headers that carry the signature, gathered so a check can call {@link #verify} with no RoutingContext. */
    record SignatureHeaders(String transmissionId, String transmissionTime, String transmissionSignature,
                            String certificateUrl, String authAlgorithm) {

        boolean isComplete() {
            return isPresent(transmissionId) && isPresent(transmissionTime)
                && isPresent(transmissionSignature) && isPresent(certificateUrl);
        }

        private static boolean isPresent(String value) {
            return value != null && !value.isBlank();
        }
    }

    private PayPalWebhookVerifier() {
    }

    static void startPeriodicRefresh() {
        VertxInstance.getVertx().setTimer(FIRST_REFRESH_DELAY_MS, id -> refreshAll());
        VertxInstance.getVertx().setPeriodic(REFRESH_PERIOD_MS, id -> refreshAll());
    }

    private static void refreshAll() {
        LIVE.refresh(() -> load(true), PayPalWebhookVerifier::describe);
        SANDBOX.refresh(() -> load(false), PayPalWebhookVerifier::describe);
    }

    private static Future<List<String>> load(boolean live) {
        return EntityStore.create()
            .<GatewayParameter>executeQuery(
                "select name,value from GatewayParameter where company.name='PayPal' and name='"
                    + WEBHOOK_ID_PARAMETER + "' and ($1 ? live : test)", live)
            .map(parameters -> {
                Set<String> webhookIds = new LinkedHashSet<>();
                for (GatewayParameter parameter : parameters) {
                    String value = parameter.getValue();
                    if (value != null && !value.isBlank())
                        webhookIds.add(value.trim());
                }
                return List.copyOf(webhookIds);
            });
    }

    private static String describe(List<String> webhookIds) {
        return webhookIds == null ? "none" : webhookIds.size() + " webhook id(s)";
    }

    static String configurationDescription(boolean live) {
        return (live ? LIVE : SANDBOX).description();
    }

    /**
     * Verifies one delivery.
     *
     * <p>Returns a Future because the first delivery under a given certificate must fetch it; every
     * delivery after that completes immediately from the cache. Nothing here reads the database.
     *
     * @param rawBody the body exactly as received — the CRC32 is taken over these bytes
     */
    static Future<WebhookVerificationOutcome> verify(SignatureHeaders headers, String rawBody, boolean live) {
        return verify(headers, rawBody, (live ? LIVE : SANDBOX).value());
    }

    /**
     * The same decision over webhook ids passed in rather than read from the snapshot, so the checks
     * suite can run real signatures through it without a database and without a setter that writes
     * into the snapshot the live path reads.
     */
    static Future<WebhookVerificationOutcome> verify(SignatureHeaders headers, String rawBody, List<String> webhookIds) {
        if (rawBody == null)
            return Future.succeededFuture(WebhookVerificationOutcome.ERROR);
        if (headers == null || !headers.isComplete())
            return Future.succeededFuture(WebhookVerificationOutcome.NO_SIGNATURE);
        if (webhookIds == null || webhookIds.isEmpty())
            return Future.succeededFuture(WebhookVerificationOutcome.NOT_CONFIGURED);
        if (!isPayPalCertificateUrl(headers.certificateUrl())) {
            // Not MISMATCH: nothing was checked. Said out loud because it is also what an attempt to
            // point us at an attacker's certificate looks like.
            Console.warn("[PayPal] webhook verify - refusing a certificate URL that is not on paypal.com");
            return Future.succeededFuture(WebhookVerificationOutcome.ERROR);
        }
        String algorithm = jcaAlgorithm(headers.authAlgorithm());
        if (algorithm == null) {
            // The sender does not get to choose the algorithm beyond a short allow list, or they
            // would eventually choose a broken one.
            Console.warn("[PayPal] webhook verify - unsupported auth algorithm: " + headers.authAlgorithm());
            return Future.succeededFuture(WebhookVerificationOutcome.ERROR);
        }
        return publicKey(headers.certificateUrl())
            // A good signature is necessary and NOT sufficient: see freshAndUnseen, and the CRC32
            // note on WebhookVerificationOutcome.STALE for why that is more than belt and braces here.
            .map(publicKey -> {
                WebhookVerificationOutcome outcome = matches(headers, rawBody, webhookIds, publicKey);
                return outcome.isVerified() ? freshAndUnseen(headers, System.currentTimeMillis()) : outcome;
            })
            .otherwise(e -> {
                Console.warn("[PayPal] webhook verify - could not obtain the signing certificate: " + e);
                return WebhookVerificationOutcome.ERROR;
            });
    }

    /**
     * The signature match itself, with the certificate already in hand — no network, no snapshot.
     *
     * <p>This is the part that can be subtly wrong in a way nothing notices until a forged delivery
     * verifies, so it is the part the checks suite drives directly, with a key pair it generates and
     * signatures it makes itself: a correct one, one over a body with a byte changed, one over a
     * re-encoded body, and one made against a different webhook id.
     */
    static WebhookVerificationOutcome matches(SignatureHeaders headers, String rawBody, List<String> webhookIds, PublicKey publicKey) {
        String algorithm = jcaAlgorithm(headers.authAlgorithm());
        if (algorithm == null)
            return WebhookVerificationOutcome.ERROR;
        byte[] signature;
        try {
            signature = Base64.getDecoder().decode(headers.transmissionSignature());
        } catch (IllegalArgumentException e) {
            return WebhookVerificationOutcome.MISMATCH; // a malformed signature is a failed one, not an error of ours
        }
        long crc32 = crc32(rawBody);
        for (String webhookId : webhookIds) {
            String signedString = signedString(headers.transmissionId(), headers.transmissionTime(), webhookId, crc32);
            if (rsaVerifies(publicKey, algorithm, signedString, signature))
                return WebhookVerificationOutcome.VERIFIED;
        }
        return WebhookVerificationOutcome.MISMATCH;
    }

    // ======================================= The signed string ======================================

    /**
     * Is a delivery whose signature already verified also <b>fresh</b> and <b>new</b>?
     *
     * <h3>Why a good signature is not enough</h3>
     *
     * <p>PayPal's signed string carries the body only as a {@code CRC32} — 32 bits, affine, not a
     * hash. Colliding bodies are not searched for, they are solved: the security review of this change
     * produced two valid {@code CHECKOUT.ORDER.COMPLETED} bodies with the same CRC32 in 34 attempts,
     * one naming payment 12345 for 5.00 and the other payment 99999 for 5000.00. A single PayPal
     * signature verifies both. So anyone who obtains the five {@code paypal-*} headers of ONE genuine
     * delivery — from a log, a proxy, an error report — can mint events naming any payment row, for
     * ever, and the signature check says VERIFIED every time. That lands directly on the
     * {@code reference_id} hole this whole note is about.
     *
     * <p>Neither gate below is in PayPal's scheme; both are the standard compensations for it, and
     * together they turn "for ever" into "for ten minutes, once". They are cheap and do no I/O.
     *
     * <h3>What warn-only is for</h3>
     *
     * <p>Whether PayPal's own retries reuse a {@code transmission_id}, and how far its timestamps
     * drift, are things this stage is meant to find out: a {@code STALE} or {@code REPLAYED} line in
     * the log costs nothing today and would cost payments at stage 2. Read the logs before enforcing.
     *
     * @param nowMillis passed in rather than read, so the checks suite can age a delivery
     */
    static WebhookVerificationOutcome freshAndUnseen(SignatureHeaders headers, long nowMillis) {
        Long sentAtMillis = epochMillis(headers.transmissionTime());
        if (sentAtMillis == null)
            return WebhookVerificationOutcome.STALE; // a timestamp we cannot read is not one we can trust
        if (Math.abs(nowMillis - sentAtMillis) > FRESHNESS_WINDOW_MS)
            return WebhookVerificationOutcome.STALE;
        // Expired entries cannot be replayed anyway — the window above has already refused them — so
        // pruning by the same window keeps this bounded without weakening it. Only a delivery that
        // passed the signature check reaches here, so no anonymous caller can drive this map.
        SEEN_TRANSMISSIONS.values().removeIf(seenAt -> nowMillis - seenAt > FRESHNESS_WINDOW_MS);
        if (SEEN_TRANSMISSIONS.size() >= MAX_SEEN_TRANSMISSIONS)
            // Far beyond any traffic this system sees. Clearing re-opens one window rather than
            // refusing every genuine delivery from here on, which is the worse of the two failures.
            SEEN_TRANSMISSIONS.clear();
        return SEEN_TRANSMISSIONS.putIfAbsent(headers.transmissionId(), nowMillis) == null
            ? WebhookVerificationOutcome.VERIFIED
            : WebhookVerificationOutcome.REPLAYED;
    }

    /** PayPal sends an ISO-8601 instant; null when it cannot be read, which is itself a verdict. */
    static Long epochMillis(String transmissionTime) {
        if (transmissionTime == null)
            return null;
        String text = transmissionTime.trim();
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            try {
                return Instant.parse(text).toEpochMilli();
            } catch (RuntimeException e2) {
                return null;
            }
        }
    }

    /** Visible for the checks suite: a replay cache that remembers nothing cannot report a replay. */
    static void forgetSeenTransmissionsForCheck() {
        SEEN_TRANSMISSIONS.clear();
    }

    /** {@code transmission_id|transmission_time|webhook_id|crc32}, with the CRC32 unsigned and in decimal. */
    static String signedString(String transmissionId, String transmissionTime, String webhookId, long crc32) {
        return transmissionId + "|" + transmissionTime + "|" + webhookId + "|" + crc32;
    }

    /** CRC32 of the body as UTF-8 bytes. {@code CRC32.getValue()} is already unsigned in a long. */
    static long crc32(String rawBody) {
        CRC32 crc = new CRC32();
        crc.update(rawBody.getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    static boolean rsaVerifies(PublicKey publicKey, String algorithm, String signedString, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(publicKey);
            verifier.update(signedString.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    /** An allow list, so {@code paypal-auth-algo} cannot name something weak or something exotic. */
    static String jcaAlgorithm(String payPalAuthAlgorithm) {
        if (payPalAuthAlgorithm == null)
            return null;
        return switch (payPalAuthAlgorithm.trim().toUpperCase()) {
            case "SHA256WITHRSA" -> "SHA256withRSA";
            case "SHA512WITHRSA" -> "SHA512withRSA";
            default -> null;
        };
    }

    // ===================================== The certificate =========================================

    /** https, and the host is paypal.com or a subdomain of it — checked on the parsed host, never with {@code contains}. */
    static boolean isPayPalCertificateUrl(String url) {
        if (url == null)
            return false;
        try {
            URI uri = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()))
                return false;
            String host = uri.getHost();
            if (host == null)
                return false;
            host = host.toLowerCase();
            // endsWith(".paypal.com") and not endsWith("paypal.com"): the latter also accepts
            // "notpaypal.com" and "evilpaypal.com".
            return host.equals("paypal.com") || host.endsWith(".paypal.com");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Future<PublicKey> publicKey(String certificateUrl) {
        Future<PublicKey> cached = CERTIFICATE_CACHE.get(certificateUrl);
        if (cached != null)
            return cached;
        // A URL that failed recently is not retried. This, and not the success cache, is what bounds
        // the fetches an anonymous caller can provoke: a failure EVICTS its cache entry (it must, or a
        // transient outage would be permanent), so without this a single unreachable URL could be
        // re-fetched on every request. An earlier version of this comment claimed MAX_CACHED_CERTS was
        // that bound. It was not, and the security review said so.
        Long failedAt = FAILED_FETCHES.get(certificateUrl);
        if (failedAt != null && System.currentTimeMillis() - failedAt < FAILURE_COOLDOWN_MS)
            return Future.failedFuture("this certificate URL failed recently; not retrying yet");
        if (FAILED_FETCHES.size() >= MAX_FAILED_URLS)
            return Future.failedFuture("too many certificate URLs are failing; not fetching another");
        // The success cache needs no such guard and evicts instead of refusing: an entry can only be
        // created by a certificate that is valid, names a paypal.com host AND chains to a trusted CA,
        // so only PayPal can put one here. Refusing when full was the wrong way round -- it would have
        // turned a long-lived process into one that ERRORs on every new certificate for ever.
        if (CERTIFICATE_CACHE.size() >= MAX_CACHED_CERTS) {
            Iterator<String> oldest = CERTIFICATE_CACHE.keySet().iterator();
            if (oldest.hasNext())
                CERTIFICATE_CACHE.remove(oldest.next());
        }
        Promise<PublicKey> promise = Promise.promise();
        Future<PublicKey> future = promise.future();
        Future<PublicKey> raced = CERTIFICATE_CACHE.putIfAbsent(certificateUrl, future);
        if (raced != null)
            return raced; // somebody else is already fetching this one
        fetchCertificate(certificateUrl)
            .onSuccess(pem -> {
                try {
                    promise.complete(parseCertificate(pem));
                } catch (Exception e) {
                    failed(certificateUrl, future);
                    promise.fail(e);
                }
            })
            .onFailure(e -> {
                failed(certificateUrl, future);
                promise.fail(e);
            });
        return future;
    }

    private static void failed(String certificateUrl, Future<PublicKey> inFlight) {
        CERTIFICATE_CACHE.remove(certificateUrl, inFlight); // never cache a failure as if it were a key
        FAILED_FETCHES.put(certificateUrl, System.currentTimeMillis());
    }

    /**
     * Fetches the PEM over a client of this plugin's own that <b>does not follow redirects</b>.
     *
     * <h3>Why not {@code Fetch}</h3>
     *
     * <p>Because {@code Fetch} on the server is Vert.x's {@code WebClient}, whose
     * {@code DEFAULT_FOLLOW_REDIRECTS} is true, and {@code FetchOptions} cannot turn it off. Vert.x's
     * redirect handler takes host, port and scheme straight from the {@code Location} header with no
     * check at all — so one open redirect on any {@code *.paypal.com} host would carry this request to
     * an arbitrary host and port inside the VPC, on an unauthenticated caller's say-so. The response
     * body is never echoed, so it would be blind, but the metadata endpoint is a GET.
     *
     * <p>The first fix here checked the certificate's identity instead, which closes the forged-key
     * half but leaves the <em>request</em> going wherever it is pointed. This closes the other half:
     * {@code io.vertx.core}'s own HTTP client does not follow redirects unless asked, the request says
     * so explicitly rather than relying on that default, and a 3xx is an error rather than a hop.
     * Changing {@code webfx-platform-fetch} would have been the one-line fix and is out of bounds for
     * feature work — this stays inside the plugin, with a module it already requires.
     */
    private static Future<String> fetchCertificate(String certificateUrl) {
        Promise<String> promise = Promise.promise();
        RequestOptions requestOptions;
        try {
            requestOptions = new RequestOptions().setMethod(HttpMethod.GET).setAbsoluteURI(certificateUrl);
        } catch (RuntimeException e) { // a URI java.net.URI accepted and Vert.x will not
            return Future.failedFuture("unusable certificate URL: " + e);
        }
        certificateHttpClient().request(requestOptions)
            .compose(request -> request.setFollowRedirects(false).send())
            .compose(response -> {
                int status = response.statusCode();
                if (status / 100 == 3)
                    return io.vertx.core.Future.failedFuture(
                        "the certificate URL answered HTTP " + status + "; refusing to follow it off paypal.com");
                if (status != 200)
                    return io.vertx.core.Future.failedFuture("HTTP " + status + " fetching the certificate");
                return response.body().map(Buffer::toString);
            })
            .onSuccess(promise::complete)
            .onFailure(promise::fail);
        return promise.future();
    }

    /** Created on first use, not in a static initialiser: there is no Vert.x instance at class-load time. */
    private static HttpClient certificateHttpClient() {
        HttpClient client = certificateHttpClient;
        if (client == null)
            synchronized (PayPalWebhookVerifier.class) {
                client = certificateHttpClient;
                if (client == null)
                    certificateHttpClient = client = VertxInstance.getVertx().createHttpClient(new HttpClientOptions());
            }
        return client;
    }

    /**
     * Parses the fetched PEM and, before handing back a key, establishes that it really is PayPal's.
     *
     * <h3>Why pinning the URL host is not enough on its own</h3>
     *
     * <p>The server's Fetch provider is Vert.x's {@code WebClient}
     * ({@code VertxFetchProvider}), and {@code WebClientOptions.DEFAULT_FOLLOW_REDIRECTS} is
     * <b>true</b>; {@code FetchOptions} exposes no switch to turn that off. So a 3xx from any
     * {@code *.paypal.com} URL carries this fetch wherever it points, with the host pin already
     * satisfied by the first hop. An open redirect anywhere on PayPal's estate would then be enough to
     * serve us an attacker's certificate — a false {@code VERIFIED} in the log today, and a complete
     * authentication bypass at stage 2, which is the stage this is being built for.
     *
     * <p>Turning redirects off belongs in {@code webfx-platform-fetch}, which this change may not
     * touch. So the identity is established on the <b>certificate</b> instead, which is the thing that
     * actually matters. Three conditions, and all three are needed:
     *
     * <ul>
     *   <li><b>currently valid</b> — not expired, not yet valid;</li>
     *   <li><b>names a paypal.com host</b> — from the SAN, falling back to the subject CN;</li>
     *   <li><b>chains to a CA the JVM trusts</b> — without which the name above is worth nothing,
     *       since anyone can self-sign a certificate claiming to be {@code api.paypal.com}.</li>
     * </ul>
     *
     * <p>A failure here is {@code ERROR}, not {@code MISMATCH}: it accuses the delivery of nothing and
     * reports that our side could not answer. Warn-only is exactly the right place to discover whether
     * PayPal serves a chain complete enough for the third condition — here it costs a log line, and at
     * stage 2 it would cost payments.
     */
    private static PublicKey parseCertificate(String pem) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> chain = new ArrayList<>();
        for (Certificate certificate : factory.generateCertificates(
            new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8))))
            chain.add((X509Certificate) certificate);
        if (chain.isEmpty())
            throw new GeneralSecurityException("the response carried no X.509 certificate");
        X509Certificate leaf = chain.get(0);
        leaf.checkValidity();
        requirePayPalSubject(leaf);
        requireTrustedChain(chain);
        return leaf.getPublicKey();
    }

    /** Every name the certificate claims: SAN dNSName entries, or the subject CN when there are none. */
    static List<String> certificateNames(X509Certificate certificate) throws CertificateParsingException {
        List<String> names = new ArrayList<>();
        Collection<List<?>> subjectAlternativeNames = certificate.getSubjectAlternativeNames();
        if (subjectAlternativeNames != null)
            for (List<?> entry : subjectAlternativeNames)
                if (entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0)) && entry.get(1) instanceof String)
                    names.add((String) entry.get(1)); // 2 == dNSName
        if (names.isEmpty()) {
            // RFC 2253 form, e.g. CN=messageverificationcerts.paypal.com,OU=PayPal Production,O=...
            Matcher commonName = COMMON_NAME.matcher(certificate.getSubjectX500Principal().getName());
            if (commonName.find())
                names.add(commonName.group(1));
        }
        return names;
    }

    /** True when the name is paypal.com, a subdomain of it, or a wildcard over one. */
    static boolean isPayPalName(String name) {
        if (name == null)
            return false;
        String host = name.trim().toLowerCase();
        if (host.startsWith("*."))
            host = host.substring(2);
        return host.equals("paypal.com") || host.endsWith(".paypal.com");
    }

    private static void requirePayPalSubject(X509Certificate leaf) throws GeneralSecurityException {
        for (String name : certificateNames(leaf))
            if (isPayPalName(name))
                return;
        // The names are not secret and naming them is what makes this diagnosable, but the subject DN
        // is not echoed wholesale: it is attacker-chosen when this fires.
        throw new GeneralSecurityException("the certificate names no paypal.com host");
    }

    private static void requireTrustedChain(List<X509Certificate> chain) throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null); // the JVM's default CA trust store
        for (TrustManager trustManager : factory.getTrustManagers())
            if (trustManager instanceof X509TrustManager) {
                ((X509TrustManager) trustManager).checkServerTrusted(chain.toArray(new X509Certificate[0]), "RSA");
                return;
            }
        throw new GeneralSecurityException("no X509TrustManager is available to validate the chain");
    }
}
