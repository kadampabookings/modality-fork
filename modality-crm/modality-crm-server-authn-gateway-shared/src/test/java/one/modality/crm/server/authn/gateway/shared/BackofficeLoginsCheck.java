package one.modality.crm.server.authn.gateway.shared;

/**
 * {@link BackofficeLogins}: which usernames are back-office logins (the shape V0187's is_backoffice_login() also
 * reads), and which spellings may be given to a new one (2026-11-30).
 *
 * <p>No test framework; main() exits non-zero on failure, like the checks next door.
 */
public class BackofficeLoginsCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    public static void main(String[] args) {
        System.out.println("BackofficeLoginsCheck");
        // ── Recognising a login ──
        check("tsalden@manjushri is a login", BackofficeLogins.isLogin("tsalden@manjushri"));
        check("whatever its case", BackofficeLogins.isLogin("TSalden@Manjushri"));
        check("an address is not (a dot after the @)", !BackofficeLogins.isLogin("tsalden@manjushri.org"));
        check("nor a subdomain address", !BackofficeLogins.isLogin("jo@mail.example.org"));
        check("a name without @ is not (a legacy shiro name)", !BackofficeLogins.isLogin("admin"));
        check("two @ are not", !BackofficeLogins.isLogin("a@b@c"));
        check("an empty local part is not", !BackofficeLogins.isLogin("@manjushri"));
        check("an empty suffix is not", !BackofficeLogins.isLogin("tsalden@"));
        check("null is not", !BackofficeLogins.isLogin(null));
        // ── Spelling ──
        check("canonical trims and lower-cases", "tsalden@manjushri".equals(BackofficeLogins.canonical("  TSalden@Manjushri ")));
        check("canonical keeps null", BackofficeLogins.canonical(null) == null);
        // ── What a new login may be ──
        check("a plain login is valid", BackofficeLogins.isValidNewLogin("tsalden@manjushri"));
        check("dots, dashes and underscores in the name", BackofficeLogins.isValidNewLogin("t.sal-den_2@kmc-paris"));
        check("upper case is not (store the canonical spelling)", !BackofficeLogins.isValidNewLogin("TSalden@manjushri"));
        check("a space is not", !BackofficeLogins.isValidNewLogin("t salden@manjushri"));
        check("a dot in the suffix is not (that is an address)", !BackofficeLogins.isValidNewLogin("tsalden@manjushri.org"));
        check("a leading dot is not", !BackofficeLogins.isValidNewLogin(".tsalden@manjushri"));
        check("an accented letter is not", !BackofficeLogins.isValidNewLogin("tsaldén@manjushri"));
        check("64 characters is valid", BackofficeLogins.isValidNewLogin("a".repeat(54) + "@manjushri"));
        check("65 is not (magic_link.email is varchar(64))", !BackofficeLogins.isValidNewLogin("a".repeat(55) + "@manjushri"));
        check("every valid new login is recognised as a login",
            BackofficeLogins.isLogin("t.sal-den_2@kmc-paris") && BackofficeLogins.isLogin("a".repeat(54) + "@manjushri"));
        // ── EmailAddresses leaves a login readable ──
        check("EmailAddresses.canonical only lower-cases a login", "tsalden@manjushri".equals(EmailAddresses.canonical(" TSalden@Manjushri ")));
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
