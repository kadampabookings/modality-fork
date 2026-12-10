package one.modality.ecommerce.payment.server.gateway.impl.util;

import java.util.List;

/**
 * Where a webhook delivery came from, for the verification log line.
 *
 * <p>The source address is one of the two things that separate a forgery from a misconfigured secret
 * (the other being the per-account failure ratio): a wrong key fails for deliveries arriving from the
 * provider's own ranges, alongside nothing else, while a forgery arrives from somewhere that has
 * never delivered a verified webhook.
 *
 * <p>The rule is the same one {@code VertxBus.clientAddressOf} applies to bus sockets, and it is
 * reimplemented here rather than shared because this module does not depend on the bus — eight lines
 * of duplication against a module edge is the cheaper of the two. Both must stay in step, so the
 * reasoning is repeated rather than cross-referenced:
 *
 * <p><b>The LAST entry, never the first.</b> The AWS ALB <em>appends</em> the address it saw to
 * whatever the client sent, so every earlier entry is the caller's to choose. Taking the first would
 * let anyone reset a per-address count by sending a fresh header each time — which, on a forgery
 * channel, is precisely what somebody would do. The last header line for the same reason: should a
 * client send its own {@code X-Forwarded-For} and the balancer add a separate line rather than
 * append, the first line would be the client's.
 *
 * <p>Off a proxy (a developer's machine) the header is the client's own and the last entry is as
 * forgeable as the rest. Production always sits behind the ALB.
 *
 * @author Claude Code
 */
public final class WebhookRequestOrigin {

    private WebhookRequestOrigin() {
    }

    /**
     * @param forwardedForLines every {@code X-Forwarded-For} header line, in order, or null
     * @param peerAddress       the socket's own peer address, used when there is no usable header
     */
    public static String of(List<String> forwardedForLines, String peerAddress) {
        String lastLine = forwardedForLines == null || forwardedForLines.isEmpty() ? null
            : forwardedForLines.get(forwardedForLines.size() - 1);
        return of(lastLine, peerAddress);
    }

    /** The same rule over a single header line, split out so a check can exercise it directly. */
    public static String of(String forwardedForLine, String peerAddress) {
        if (forwardedForLine != null) {
            String last = forwardedForLine.substring(forwardedForLine.lastIndexOf(',') + 1).trim();
            if (!last.isEmpty())
                return last;
        }
        return peerAddress == null || peerAddress.isEmpty() ? "unknown" : peerAddress;
    }
}
