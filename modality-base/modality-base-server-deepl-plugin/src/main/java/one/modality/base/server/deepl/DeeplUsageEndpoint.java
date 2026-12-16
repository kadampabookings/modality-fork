package one.modality.base.server.deepl;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * How much of the DeepL account's monthly quota is used, for the callers who may translate ({@link DeeplTranslation}).
 *
 * <p>No argument; reply, as JSON text, DeepL's {@code {"character_count":…,"character_limit":…}}. Replaces the
 * open {@code /rest/deepl/usage*}.
 *
 * @author Claude Code
 */
public final class DeeplUsageEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code TRANSLATION_ADDRESSES.USAGE}. */
    public static final String ADDRESS = "modality/service/translation/usage";

    public DeeplUsageEndpoint() {
        super(ADDRESS, argument ->
            DeeplTranslation.usage(DeeplTranslation.Caller.current(), DeeplTranslation.SERVER_SQL, DeeplTranslation.DEEPL));
        DeeplTranslation.loadConfigOnce();
    }
}
