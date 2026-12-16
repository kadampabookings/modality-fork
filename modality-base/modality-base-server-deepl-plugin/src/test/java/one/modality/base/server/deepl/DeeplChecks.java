package one.modality.base.server.deepl;

import dev.webfx.platform.async.Future;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;
import one.modality.base.server.deepl.DeeplTranslation.Caller;

import java.util.ArrayList;
import java.util.List;

/**
 * Who may translate, and what reaches DeepL. Run by scripts/checks/deepl/run.sh.
 */
public final class DeeplChecks {

    private static int pass, fail;

    private static void check(String what, boolean ok) {
        if (ok) pass++; else { fail++; System.out.println("  FAIL " + what); }
    }

    static final Caller STAFF = new Caller(700, 950);
    static final Caller TESTER = new Caller(null, 900);
    static final Caller MEMBER = new Caller(null, 901);
    static final Caller NOBODY = new Caller(null, null);

    /** Account 900 is a tester's; 999 makes the lookup fail. */
    static final DeeplTranslation.Accounts ACCOUNTS = id ->
        Integer.valueOf(999).equals(id) ? Future.failedFuture("database down") : Future.succeededFuture(Integer.valueOf(900).equals(id));

    static final List<String> SENT = new ArrayList<>();
    static final DeeplTranslation.Deepl DEEPL = (command, body) -> {
        SENT.add(command + "|" + body);
        return Future.succeededFuture("{\"ok\":true}");
    };

    private static String failure(Future<?> f) {
        return f.failed() ? f.cause().getMessage() : null;
    }

    public static void main(String[] args) {
        String refused = DeeplTranslation.REFUSED;

        check("staff translate", DeeplTranslation.translate(new Object[] { "Hello", "FR", "text" }, STAFF, ACCOUNTS, DEEPL).succeeded());
        check("and what DeepL is sent is built here", SENT.equals(List.of("translate|text=Hello&target_lang=FR")));
        SENT.clear();
        check("a front-office tester translates", DeeplTranslation.translate(List.of("<p>a & b</p>", "PT-BR", "html", "EN"), TESTER, ACCOUNTS, DEEPL).succeeded());
        check("html, a source language and an encoded text",
            SENT.equals(List.of("translate|text=%3Cp%3Ea+%26+b%3C%2Fp%3E&target_lang=PT-BR&source_lang=EN&tag_handling=html")));
        SENT.clear();

        for (Caller c : new Caller[] { MEMBER, NOBODY, new Caller(null, 999) }) {
            check("refused: " + c, refused.equals(failure(DeeplTranslation.translate(new Object[] { "Hello", "FR", "text" }, c, ACCOUNTS, DEEPL))));
            check("usage refused: " + c, refused.equals(failure(DeeplTranslation.usage(c, ACCOUNTS, DEEPL))));
        }
        check("a refused caller with a malformed request is told only that it is refused",
            refused.equals(failure(DeeplTranslation.translate("x", MEMBER, ACCOUNTS, DEEPL))));
        check("nothing was sent for any of them", SENT.isEmpty());

        check("staff and testers read the usage", DeeplTranslation.usage(STAFF, ACCOUNTS, DEEPL).succeeded()
            && DeeplTranslation.usage(TESTER, ACCOUNTS, DEEPL).succeeded() && SENT.equals(List.of("usage|null", "usage|null")));
        SENT.clear();

        for (Object bad : new Object[] {
            null, "Hello", new Object[] {}, new Object[] { "Hello", "FR" }, new Object[] { "", "FR", "text" },
            new Object[] { 5, "FR", "text" }, new Object[] { "Hello", "FR&auth_key=x", "text" },
            new Object[] { "Hello", "FR", "xml" }, new Object[] { "Hello", "FR", "text", "EN&formality=more" },
            new Object[] { "Hello", "FR", "text", "EN", "extra" }, new Object[] { "Hello", "F", "text" },
            new Object[] { "Hello", null, "text" } })
            check("a malformed request is not sent: " + java.util.Arrays.deepToString(new Object[] { bad }),
                DeeplTranslation.BAD_REQUEST.equals(failure(DeeplTranslation.translate(bad, STAFF, ACCOUNTS, DEEPL))));
        check("too long a text is not sent",
            DeeplTranslation.TOO_LONG.equals(failure(DeeplTranslation.translate(new Object[] { "a".repeat(DeeplTranslation.MAX_TEXT_CHARS + 1), "FR", "text" }, STAFF, ACCOUNTS, DEEPL)))
                && DeeplTranslation.translate(new Object[] { "a".repeat(DeeplTranslation.MAX_TEXT_CHARS), "FR", "text" }, STAFF, ACCOUNTS, DEEPL).succeeded());
        check("and only the one that fitted went out", SENT.size() == 1);

        check("language codes: letters and one hyphen",
            DeeplTranslation.isLanguage("FR") && DeeplTranslation.isLanguage("en-GB") && DeeplTranslation.isLanguage("ZH-HANS")
                && !DeeplTranslation.isLanguage("FR ") && !DeeplTranslation.isLanguage("FR\n") && !DeeplTranslation.isLanguage("EN-GB-x")
                && !DeeplTranslation.isLanguage("") && !DeeplTranslation.isLanguage(5));

        check("a support view and a device login are not offered translation",
            Caller.asksAsItself(new ModalityUserPrincipal(500, 900, null, false))
                && !Caller.asksAsItself(new ModalityUserPrincipal(500, 900, 700, false))
                && !Caller.asksAsItself(ModalityUserPrincipal.forDeviceLogin(700, 950))
                && !Caller.asksAsItself(null));

        check("with no key configured the real client answers unavailable, and calls nobody",
            DeeplTranslation.UNAVAILABLE.equals(failure(DeeplTranslation.DEEPL.post("usage", null))));

        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail > 0 ? 1 : 0);
    }
}
