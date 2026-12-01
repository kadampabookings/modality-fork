package one.modality.crm.server.person;

import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.SubmitArgument;

import java.util.List;

/**
 * {@link BackofficeLoginRules}: what createBackofficeLogin accepts, and the statements it writes (2026-11-30).
 *
 * <p>No test framework; main() exits non-zero on failure, like the checks next door. The statements themselves were
 * run against Postgres 17 with V0187 applied; this pins their shape and order.
 */
public class BackofficeLoginCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    static Object parse(Object... arguments) {
        return BackofficeLoginRules.parse(arguments);
    }

    static boolean refusedWith(String key, Object... arguments) {
        return key.equals(parse(arguments));
    }

    public static void main(String[] args) {
        System.out.println("BackofficeLoginCheck");
        // ── Parsing ──
        Object ok = parse(" TSalden@Manjushri ", " Tenzin ", "Salden", "Office@Manjushri.org", 151, null);
        check("a good request parses", ok instanceof BackofficeLoginRules.Request);
        BackofficeLoginRules.Request r = (BackofficeLoginRules.Request) ok;
        check("...with the login canonical", "tsalden@manjushri".equals(r.login()));
        check("...names trimmed", "Tenzin".equals(r.firstName()) && "Salden".equals(r.lastName()));
        check("...the email canonical", "office@manjushri.org".equals(r.email()));
        check("...the organization acted in a number, no source", r.actingOrganizationId() == 151L && r.sourcePersonId() == null);
        Object moving = parse("tsalden@manjushri", "T", "S", "t@example.org", "151", 42);
        check("a source person is read as a number",
            moving instanceof BackofficeLoginRules.Request m && m.sourcePersonId() == 42L && m.actingOrganizationId() == 151L);

        check("no arguments: refused", refusedWith(BackofficeLoginRules.LOGIN_INVALID_KEY, (Object[]) null));
        check("five arguments: refused", refusedWith(BackofficeLoginRules.LOGIN_INVALID_KEY, "a@b", "T", "S", "t@example.org", 1));
        check("an address as the login: refused", refusedWith(BackofficeLoginRules.LOGIN_INVALID_KEY, "t@manjushri.org", "T", "S", "t@example.org", 1, null));
        check("a login with a space: refused", refusedWith(BackofficeLoginRules.LOGIN_INVALID_KEY, "t s@manjushri", "T", "S", "t@example.org", 1, null));
        check("a login that is not a string: refused", refusedWith(BackofficeLoginRules.LOGIN_INVALID_KEY, 5, "T", "S", "t@example.org", 1, null));
        check("a blank first name: refused", refusedWith(BackofficeLoginRules.NAME_INVALID_KEY, "t@m", "  ", "S", "t@example.org", 1, null));
        check("a 46-character last name: refused", refusedWith(BackofficeLoginRules.NAME_INVALID_KEY, "t@m", "T", "x".repeat(46), "t@example.org", 1, null));
        check("no email: refused", refusedWith(BackofficeLoginRules.EMAIL_INVALID_KEY, "t@m", "T", "S", null, 1, null));
        check("an email without a dot (a login's shape): refused", refusedWith(BackofficeLoginRules.EMAIL_INVALID_KEY, "t@m", "T", "S", "office@manjushri", 1, null));
        check("an email with a space: refused", refusedWith(BackofficeLoginRules.EMAIL_INVALID_KEY, "t@m", "T", "S", "of fice@kmc.org", 1, null));
        check("no organization acted in: refused", refusedWith(BackofficeLoginRules.ORGANIZATION_INVALID_KEY, "t@m", "T", "S", "t@example.org", null, null));
        check("a source that is not a number: refused", refusedWith(BackofficeLoginRules.SOURCE_INVALID_KEY, "t@m", "T", "S", "t@example.org", 1, "x"));

        // ── The statements ──
        List<SubmitArgument> create = BackofficeLoginRules.statements(r, true);
        check("a new login is two statements", create.size() == 2);
        check("first the account, as a back-office login with its login as salt",
            create.get(0).getStatement().equals(BackofficeLoginRules.INSERT_ACCOUNT_SQL)
            && "tsalden@manjushri".equals(create.get(0).getParameters()[0]));
        String placeholder = (String) create.get(0).getParameters()[1];
        check("...and an unusable password the shape of a stored hash", placeholder.matches("[0-9a-f]{32}"));
        check("...different every time", !placeholder.equals(BackofficeLoginRules.unusablePassword()));
        check("...recording that a platform super administrator created it", Boolean.TRUE.equals(create.get(0).getParameters()[2]));
        check("...or that one did not", Boolean.FALSE.equals(BackofficeLoginRules.statements(r, false).get(0).getParameters()[2]));
        check("then the owner person, under the account just inserted",
            create.get(1).getStatement().equals(BackofficeLoginRules.INSERT_PERSON_SQL)
            && create.get(1).getParameters()[0] instanceof GeneratedKeyReference g && g.getStatementBatchIndex() == 0
            && "office@manjushri.org".equals(create.get(1).getParameters()[3]));
        check("...with no organization: the organization acted in is never written",
            !BackofficeLoginRules.INSERT_PERSON_SQL.contains("organization") && create.get(1).getParameters().length == 4);

        List<SubmitArgument> move = BackofficeLoginRules.statements((BackofficeLoginRules.Request) moving, false);
        check("moving a member of staff adds the grant moves, the close and the revocation",
            move.size() == 2 + BackofficeLoginRules.MOVE_GRANTS_SQL.length + 2);
        boolean grantsToNewPerson = true;
        for (int i = 0; i < BackofficeLoginRules.MOVE_GRANTS_SQL.length; i++) {
            Object[] p = move.get(2 + i).getParameters();
            grantsToNewPerson &= p[0] instanceof GeneratedKeyReference g && g.getStatementBatchIndex() == 1 && Long.valueOf(42).equals(p[1]);
        }
        check("...every grant moves from the source to the new PERSON (statement 1)", grantsToNewPerson);
        check("...every grant table is covered", String.join(" ", BackofficeLoginRules.MOVE_GRANTS_SQL).contains("authorization_organization_user_access")
            && String.join(" ", BackofficeLoginRules.MOVE_GRANTS_SQL).contains("authorization_organization_admin")
            && String.join(" ", BackofficeLoginRules.MOVE_GRANTS_SQL).contains("authorization_super_admin")
            && String.join(" ", BackofficeLoginRules.MOVE_GRANTS_SQL).contains("manager_id")
            && String.join(" ", BackofficeLoginRules.MOVE_GRANTS_SQL).contains("set user_id = $1 where user_id = $2"));
        check("...then the source account loses back-office access", move.get(move.size() - 2).getStatement().equals(BackofficeLoginRules.CLOSE_SOURCE_ACCOUNT_SQL));
        check("...and its back-office sessions end", move.get(move.size() - 1).getStatement().equals(BackofficeLoginRules.REVOKE_SOURCE_SESSIONS_SQL));

        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
