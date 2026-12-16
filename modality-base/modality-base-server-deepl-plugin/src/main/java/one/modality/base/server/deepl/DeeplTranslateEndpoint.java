package one.modality.base.server.deepl;

import dev.webfx.stack.com.bus.call.spi.AsyncFunctionBusCallEndpoint;

/**
 * Translates one text through DeepL, for back-office staff and front-office testers ({@link DeeplTranslation}).
 *
 * <p>Argument {@code [text, targetLang, format, sourceLang?]}; reply, as JSON text, DeepL's
 * {@code {"translations":[{"text":…}]}}. Replaces the open {@code /rest/deepl/translate*}.
 *
 * @author Claude Code
 */
public final class DeeplTranslateEndpoint extends AsyncFunctionBusCallEndpoint<Object, String> {

    /** Mirrored in the React client's {@code TRANSLATION_ADDRESSES.TRANSLATE}. */
    public static final String ADDRESS = "modality/service/translation/translate";

    public DeeplTranslateEndpoint() {
        super(ADDRESS, argument ->
            DeeplTranslation.translate(argument, DeeplTranslation.Caller.current(), DeeplTranslation.SERVER_SQL, DeeplTranslation.DEEPL));
        DeeplTranslation.loadConfigOnce();
    }
}
