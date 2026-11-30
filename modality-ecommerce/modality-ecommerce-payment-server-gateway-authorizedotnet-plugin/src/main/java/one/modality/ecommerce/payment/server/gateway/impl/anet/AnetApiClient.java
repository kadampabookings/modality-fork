package one.modality.ecommerce.payment.server.gateway.impl.anet;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.platform.util.vertx.VertxInstance;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;

import javax.net.ssl.SSLHandshakeException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeUnit;

/**
 * Sends one Authorize.net JSON API request, without blocking a thread, with Vert.x's {@link WebClient} (already on the
 * server's classpath; this replaces the abandoned anet-java-sdk, whose blocking call had an effective 8-hour timeout).
 *
 * <ul>
 *   <li><b>Hosts</b>: only the two constant URLs of {@link AnetJson}, never a URL from configuration or a client.
 *       Redirects are not followed. TLS with the JVM's default trust and host-name verification.</li>
 *   <li><b>Time</b>: a connect timeout, an idle timeout, and a deadline for the whole call.</li>
 *   <li><b>Failures</b> say whether the request can have reached Authorize.net: {@link NotSentException} when it
 *       certainly did not (the connection or the TLS handshake failed), {@link UnknownOutcomeException} otherwise. For
 *       a charge, the second means the card may have been charged.</li>
 *   <li><b>Nothing is logged here</b>: the request holds the transaction key and, for a charge, the payer's billing
 *       details.</li>
 * </ul>
 *
 * @author Claude Code
 */
final class AnetApiClient {

    static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    static final int IDLE_TIMEOUT_SECONDS = 30;
    static final long CALL_TIMEOUT_MILLIS = 45_000;

    private static volatile WebClient webClient;

    private AnetApiClient() { }

    private static WebClient webClient() {
        WebClient c = webClient;
        if (c == null) {
            synchronized (AnetApiClient.class) {
                if (webClient == null)
                    webClient = WebClient.create(VertxInstance.getVertx(), new WebClientOptions()
                        .setConnectTimeout(CONNECT_TIMEOUT_MILLIS)
                        .setIdleTimeout(IDLE_TIMEOUT_SECONDS)
                        .setIdleTimeoutUnit(TimeUnit.SECONDS)
                        .setFollowRedirects(false)
                        .setUserAgent("modality-anet"));
                c = webClient;
            }
        }
        return c;
    }

    /** Posts the request to the sandbox or the live API and returns its parsed JSON response. */
    static Future<JsonObject> post(boolean live, JsonObject request) {
        return post(AnetJson.apiUrl(live), request);
    }

    /** Package-private with an explicit URL for a local test harness only; production code goes through {@link #post(boolean, JsonObject)}. */
    static Future<JsonObject> post(String url, JsonObject request) {
        Promise<JsonObject> promise = Promise.promise();
        webClient().postAbs(url)
            .timeout(CALL_TIMEOUT_MILLIS)
            .putHeader("Content-Type", "application/json")
            .putHeader("Accept", "application/json")
            .sendBuffer(Buffer.buffer(request.encode()))
            .onFailure(e -> promise.fail(isCertainlyNotSent(e)
                ? new NotSentException(e.getClass().getSimpleName())
                : new UnknownOutcomeException(e.getClass().getSimpleName())))
            .onSuccess(response -> {
                if (response.statusCode() != 200) {
                    promise.fail(new UnknownOutcomeException("HTTP " + response.statusCode()));
                    return;
                }
                try {
                    promise.complete(AnetJson.parseResponse(response.bodyAsString("UTF-8")));
                } catch (Exception e) {
                    promise.fail(new UnknownOutcomeException("unreadable response (" + e.getClass().getSimpleName() + ")"));
                }
            });
        return promise.future();
    }

    /**
     * True only when the request cannot have reached Authorize.net: no connection (refused, unreachable, connect
     * timeout - Netty's ConnectTimeoutException is a ConnectException), unknown host, or a failed TLS handshake. A
     * timeout after that point is not one of them: the request may have been received.
     */
    static boolean isCertainlyNotSent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException || t instanceof SSLHandshakeException)
                return true;
            if (t.getCause() == t)
                break;
        }
        return false;
    }

    /** The request certainly did not reach Authorize.net. The message holds no request data. */
    static final class NotSentException extends RuntimeException {
        NotSentException(String message) {
            super(message, null, false, false);
        }
    }

    /** The request may have reached Authorize.net but no usable answer came back. The message holds no request data. */
    static final class UnknownOutcomeException extends RuntimeException {
        UnknownOutcomeException(String message) {
            super(message, null, false, false);
        }
    }
}
