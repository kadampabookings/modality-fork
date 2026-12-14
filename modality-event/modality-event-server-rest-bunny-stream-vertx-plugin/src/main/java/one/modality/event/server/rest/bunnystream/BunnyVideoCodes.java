package one.modality.event.server.rest.bunnystream;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;

/**
 * What a video endpoint's failure may say on the bus, which carries only a message.
 *
 * <p>The HTTP routes these endpoints replace returned the upstream failure verbatim — a Bunny message,
 * a database error, a stack trace's first line — because an operator's screen needed something to show,
 * and the back office reads the {@code [endpoint|status]} tag the API client attaches to decide which
 * banner to raise: a bad API key, a library that is not there, a video that is not there, a pull zone
 * that is not there.
 *
 * <p>Keeping that diagnosis and dropping what sits behind it are not in conflict, because they are
 * different parts of the same string. <b>The tag is ours</b> — an endpoint name and an HTTP status,
 * both server-authored — and it is what the banner reads. The detail after it is Bunny's own text, or
 * a database's, or an exception's, and the caller gets none of it. So a tagged failure travels as its
 * tag alone, a failure we recognise travels as a {@code bunny.*} code, and everything else is
 * {@code bunny.unexpected}. The whole message, detail included, goes to the log
 * ({@link BunnyVideoBus#logged}).
 *
 * <p><b>One path this does not reach.</b> {@code library()} and {@code libraryInfo()} answer a
 * <i>successful</i> future carrying {@code jsonLibraryError(...)}, Bunny's own text inside it, so that
 * the tab can render a panel where the others raise a banner. This class rewrites failures, so that
 * text is not rewritten — it is that organisation's own Bunny diagnostics, reaching a caller who has
 * passed the guard, and it carries no key: a credential-load failure is a failed future and does get
 * collapsed. Said here because "the caller gets none of it" above is true of failures, not of that one.
 *
 * @author Claude Code
 */
final class BunnyVideoCodes {

    /** An id was missing, unparseable, or named nothing — never says which, see BunnyVideoBus. */
    static final String BAD_ARGUMENT = "bunny.badArgument";
    /** Anything we do not recognise: the screen says something went wrong, and the log says what. */
    static final String UNEXPECTED = "bunny.unexpected";
    /** The event or its organisation has no Bunny library, pull zone or API key configured. */
    static final String NOT_CONFIGURED = "bunny.notConfigured";
    /** The server could not reach Bunny at all. The back office buckets this one by name. */
    static final String NETWORK = "bunny.network";

    /** RouteAccessGuard's refusal, word for word: the client recognises it. */
    private static final String REFUSAL = RouteAccessGuard.refused().cause().getMessage();
    /** A code of ours. */
    private static final Pattern CODE = Pattern.compile("bunny\\.[A-Za-z]+");
    /** The API client's tag: {@code [endpoint]} or {@code [endpoint|404]}, and nothing after it. */
    private static final Pattern TAG = Pattern.compile("\\s*\\[([A-Za-z][A-Za-z0-9]{0,63})(?:\\|(\\d{3}))?\\].*",
        Pattern.DOTALL);
    /** How far into a message the checks below look: a message has no length limit, these do. */
    private static final int SCANNED = 200;
    /** What a connection failure says, in the words the back office already keys on. */
    private static final String[] NETWORK_WORDS = {
        "failed to resolve", "connect timed out", "connection refused",
        "econnrefused", "enotfound", "unreachable", "transport error",
    };

    private BunnyVideoCodes() {
    }

    /** Whether this failure is already something the caller may read, and so needs no log line. */
    static boolean isPublic(Throwable err) {
        String message = err == null ? null : err.getMessage();
        return message != null && (CODE.matcher(message).matches() || message.equals(REFUSAL));
    }

    /**
     * What the caller is told a failure was.
     *
     * @return a {@code bunny.*} code, the API client's tag with its detail removed, or the refusal.
     */
    static String publicCode(Throwable err) {
        String message = err == null ? null : err.getMessage();
        if (message == null)
            return UNEXPECTED;
        if (CODE.matcher(message).matches() || message.equals(REFUSAL))
            return message;
        String head = message.length() > SCANNED ? message.substring(0, SCANNED) : message;
        Matcher tagged = TAG.matcher(head);
        if (tagged.lookingAt())
            return tagged.group(2) == null
                ? "[" + tagged.group(1) + "]"
                : "[" + tagged.group(1) + "|" + tagged.group(2) + "]";
        String lower = head.toLowerCase();
        for (String word : NETWORK_WORDS)
            if (lower.contains(word))
                return NETWORK;
        if (lower.startsWith("bunny ") && lower.contains("missing"))
            return NOT_CONFIGURED;
        if (lower.startsWith("bunny credentials are not configured"))
            return NOT_CONFIGURED;
        return UNEXPECTED;
    }
}
