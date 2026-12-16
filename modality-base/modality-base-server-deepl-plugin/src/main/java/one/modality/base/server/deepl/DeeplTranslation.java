package one.modality.base.server.deepl;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.conf.ConfigLoader;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.fetch.Fetch;
import dev.webfx.platform.fetch.FetchOptions;
import dev.webfx.platform.fetch.Headers;
import dev.webfx.stack.db.query.QueryArgumentBuilder;
import dev.webfx.stack.db.query.QueryService;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.server.authn.gateway.shared.RouteAccessGuard;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Machine translation through DeepL, asked for on the bus by a caller the server knows.
 *
 * <p>It replaces {@code /rest/deepl/translate*} and {@code /rest/deepl/usage*} (webfx-stack), which forward
 * whatever body they are sent to DeepL with our key attached and check nobody: an HTTP route has no session to
 * check. Anyone could spend the account's monthly quota, and with it the back office's ability to translate.
 *
 * <p>WHO MAY TRANSLATE: a back-office session, or a front-office member whose account is a tester's (the
 * booking form's in-place label editor is offered to testers). Nobody else, and never a support view or a
 * device login. WHAT IS SENT: the server builds the request to DeepL itself from four validated values, so a
 * caller cannot add a parameter of DeepL's API that this class does not name.
 *
 * <p>The bus addresses say "translation", not "deepl": they are what clients depend on and would survive a
 * change of provider. This module is the DeepL-specific part and is what such a change would replace.
 *
 * @author Claude Code
 */
final class DeeplTranslation {

    /** The same configuration the open routes read, so nothing is configured twice. */
    private static final String CONFIG_PATH = "webfx.stack.cloud.deepl.server";

    /**
     * The longest text one call may carry. The client splits at 50 000 characters; this leaves room for a
     * block with no sentence boundary to split at, and stays under what DeepL accepts in one request.
     */
    static final int MAX_TEXT_CHARS = 100_000;

    static final String REFUSED = RouteAccessGuard.refused().cause().getMessage();
    static final String BAD_REQUEST = "translation.badRequest";
    static final String TOO_LONG = "translation.tooLong";
    static final String UNAVAILABLE = "translation.unavailable";
    static final String QUOTA = "translation.quota";
    static final String FAILED = "translation.failed";

    private static volatile String apiKey;
    private static volatile String apiUrl;
    private static boolean configRequested;

    private DeeplTranslation() {
    }

    // ---- who is asking ------------------------------------------------------------------------------------

    /** Who is asking, read ONCE on the caller's thread. */
    record Caller(Object backOfficePersonId, Object memberAccountId) {

        static Caller current() {
            Object state = ThreadLocalStateHolder.getThreadLocalState();
            Object userId = StateAccessor.getUserId(state);
            if (!asksAsItself(userId) || StateAccessor.getSessionFamilyId(state) == null)
                return new Caller(null, null);
            return new Caller(RouteAccessGuard.backOfficeCallerPersonId(state),
                ((ModalityUserPrincipal) userId).getUserAccountId());
        }

        /** A support view is somebody else looking; a device login is a tool. Neither is offered translation. */
        static boolean asksAsItself(Object userId) {
            return userId instanceof ModalityUserPrincipal principal && !principal.isSupportView()
                && !principal.isDeviceLogin();
        }
    }

    /** Whether an account is a tester's. */
    interface Accounts {
        Future<Boolean> isTester(Object accountId);
    }

    static final Accounts SERVER_SQL = accountId ->
        ThreadLocalStateHolder.runWithState(StateAccessor.createEmptyState(), () ->
            QueryService.executeQuery(new QueryArgumentBuilder()
                .setDataSourceId(DataSourceModelService.getDefaultDataSourceId())
                .setStatement("select tester from frontend_account where id = $1")
                .setParameters(accountId)
                .build())
        ).map(result -> result.getRowCount() == 1 && Boolean.TRUE.equals(result.getValue(0, 0)));

    /** Back-office staff, or a member whose account is a tester's. A lookup that fails allows nobody. */
    static Future<Boolean> allows(Caller caller, Accounts accounts) {
        if (caller.backOfficePersonId() != null)
            return Future.succeededFuture(true);
        if (caller.memberAccountId() == null)
            return Future.succeededFuture(false);
        return accounts.isTester(caller.memberAccountId())
            .map(Boolean.TRUE::equals)
            .recover(error -> {
                log("[Deepl] tester lookup failed: " + error.getMessage());
                return Future.succeededFuture(false);
            });
    }

    // ---- what is asked ------------------------------------------------------------------------------------

    /** Sends one form-encoded request to DeepL and answers its body. */
    interface Deepl {
        Future<String> post(String command, String formBody);
    }

    /**
     * {@code [text, targetLang, format, sourceLang?]} — {@code format} is {@code "html"} or {@code "text"},
     * {@code sourceLang} is left out for DeepL to detect. The reply is DeepL's own JSON text,
     * {@code {"translations":[{"text":…}]}}.
     */
    static Future<String> translate(Object argument, Caller caller, Accounts accounts, Deepl deepl) {
        return allows(caller, accounts).compose(allowed -> {
            if (!Boolean.TRUE.equals(allowed))
                return Future.failedFuture(REFUSED);
            Object[] a = array(argument);
            if (a.length < 3 || a.length > 4 || !(a[0] instanceof String text) || text.isEmpty()
                || !isLanguage(a[1]) || !("html".equals(a[2]) || "text".equals(a[2]))
                || (a.length == 4 && !isLanguage(a[3])))
                return Future.failedFuture(BAD_REQUEST);
            if (text.length() > MAX_TEXT_CHARS)
                return Future.failedFuture(TOO_LONG);
            StringBuilder form = new StringBuilder("text=").append(encode(text))
                .append("&target_lang=").append(encode((String) a[1]));
            if (a.length == 4)
                form.append("&source_lang=").append(encode((String) a[3]));
            if ("html".equals(a[2]))
                form.append("&tag_handling=html");
            return deepl.post("translate", form.toString());
        });
    }

    /** No argument. The reply is DeepL's own JSON text, {@code {"character_count":…,"character_limit":…}}. */
    static Future<String> usage(Caller caller, Accounts accounts, Deepl deepl) {
        return allows(caller, accounts).compose(allowed -> Boolean.TRUE.equals(allowed)
            ? deepl.post("usage", null) : Future.failedFuture(REFUSED));
    }

    /** A DeepL language code: FR, EN-GB, PT-BR, ZH-HANS. Letters and one hyphen, so nothing rides along in it. */
    static boolean isLanguage(Object value) {
        return value instanceof String s && s.matches("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?");
    }

    /** A Java client sends {@code Object[]}; a browser's array arrives as an {@code Iterable}. */
    static Object[] array(Object argument) {
        if (argument instanceof Object[] array)
            return array;
        if (argument instanceof Iterable<?> elements) {
            List<Object> read = new ArrayList<>(4);
            for (Object element : elements) {
                if (read.size() == 5)
                    break;
                read.add(element);
            }
            return read.toArray();
        }
        return new Object[] { argument };
    }

    /** A log line must never decide an answer: with no console provider (the checks) it goes to stderr. */
    private static void log(String message) {
        try {
            Console.log(message);
        } catch (RuntimeException | Error e) {
            System.err.println(message);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // ---- DeepL --------------------------------------------------------------------------------------------

    /** Asks for the configuration once; called when the endpoints are created, at boot. */
    static synchronized void loadConfigOnce() {
        if (configRequested)
            return;
        configRequested = true;
        ConfigLoader.onConfigLoaded(CONFIG_PATH, config -> {
            String key = config.getString("deeplApiKey");
            String url = config.getString("deeplApiUrl");
            if (url == null && key != null)
                url = "https://api" + (key.endsWith(":fx") ? "-free" : "") + ".deepl.com/v2/";
            apiKey = key;
            apiUrl = url;
        });
    }

    /** The real thing. DeepL's error body and our key never reach the caller: a failure is one of three codes. */
    static final Deepl DEEPL = (command, formBody) -> {
        String key = apiKey, url = apiUrl;
        if (key == null || key.isEmpty() || url == null)
            return Future.failedFuture(UNAVAILABLE);
        FetchOptions options = new FetchOptions()
            .setMethod("POST")
            .setHeaders(Headers.create()
                .append("Authorization", "DeepL-Auth-Key " + key)
                .append("Content-Type", "application/x-www-form-urlencoded"));
        if (formBody != null)
            options.setBody(formBody);
        return Fetch.fetch(url + command, options)
            .compose(response -> {
                if (response.ok())
                    return response.text();
                log("[Deepl] DeepL answered " + response.status() + " to " + command);
                return Future.<String>failedFuture(response.status() == 456 ? QUOTA : FAILED);
            })
            .recover(error -> {
                String message = error.getMessage();
                if (QUOTA.equals(message) || FAILED.equals(message))
                    return Future.failedFuture(message);
                log("[Deepl] DeepL call failed: " + message);
                return Future.failedFuture(FAILED);
            });
    };
}
