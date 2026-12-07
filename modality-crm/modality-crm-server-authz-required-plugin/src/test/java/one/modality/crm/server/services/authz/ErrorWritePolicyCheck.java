package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Check for {@link ErrorWritePolicy}: the one statement both error reporters send passes for every kind of caller,
 * naming themselves or nobody, and changing, deleting or filing under somebody else is refused.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following SupportReportWritePolicyCheck. The
 * legitimate shape is use-error-reporter.ts's REPORT_ERROR_STATEMENT, which ErrorReporter.java also writes.
 */
public class ErrorWritePolicyCheck {

    static int pass = 0, fail = 0;

    static final int ME = 100, THEM = 200, A_ROW = 51;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    static Map<String, Object> values(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2)
            map.put((String) pairs[i], pairs[i + 1]);
        return map;
    }

    static WriteRequest insert(Map<String, Object> values) {
        return new WriteRequest("Error", WriteVerb.INSERT, values.keySet().toArray(String[]::new), values, null, false, null);
    }

    /** use-error-reporter.ts: insert Error set message=$1, userPerson=$2, userAgent=$3, route=$4. */
    static WriteRequest reported(Object person) {
        return insert(values("message", "[EmbeddedPaymentForm] failed", "userPerson", person,
            "userAgent", "Mozilla/5.0", "route", "/booking"));
    }

    static void passes(String what, WriteRequest write, Object person, boolean backoffice) {
        String reason = ErrorWritePolicy.judge(write, person, backoffice);
        check(what + (reason == null ? "" : " — refused: " + reason), reason == null);
    }

    static void refused(String what, WriteRequest write, Object person, boolean backoffice) {
        check(what, ErrorWritePolicy.judge(write, person, backoffice) != null);
    }

    static String readJob() {
        String path = "modality-crm/modality-crm-server-authz-required-plugin/src/main/java/"
                      + "one/modality/crm/server/services/authz/ProtectedEntityWritesJob.java";
        for (String root : new String[] { "", "modality-fork/", "../../" }) {
            try {
                return java.nio.file.Files.readString(java.nio.file.Path.of(root + path));
            } catch (java.io.IOException ignored) {
            }
        }
        return null;
    }

    public static void main(String[] args) {
        System.out.println("the switch:");
        check("is ENFORCING from the start (2026-12-07: one statement, copied below)", ErrorWritePolicy.ENFORCING);
        String job = readJob();
        check("is registered among the row rules", job == null || job.contains("new ErrorWritePolicy()"));
        check("says its state on the boot line", job == null || job.contains("ErrorWritePolicy.ENFORCING ?"));
        if (job == null)
            System.out.println("  (registration not checked: run from the aggregate root or modality-fork)");

        System.out.println("every caller reporting an error, as the reporters do:");
        passes("a member, naming themselves", reported(ME), ME, false);
        passes("a member, ids as strings", reported(String.valueOf(ME)), String.valueOf(ME), false);
        passes("a member, naming nobody", reported(null), ME, false);
        passes("signed out / anonymous / a guest, naming nobody", reported(null), null, false);
        // The support view's principal carries the viewed member's person, and so does its client.
        Object supportView = ModalityUserPrincipal.getUserPersonId(new ModalityUserPrincipal(ME, 1000, 300));
        passes("the support view, naming the member it views", reported(ME), supportView, false);

        System.out.println("filing an error under somebody else:");
        refused("a member naming them", reported(THEM), ME, false);
        check("and the census line says why",
            "reports as somebody else".equals(ErrorWritePolicy.judge(reported(THEM), ME, false)));
        refused("anonymous naming somebody", reported(ME), null, false);
        check("which a lapsed tab also sends, and the census reads as nobody",
            "the caller has no person to report as".equals(ErrorWritePolicy.judge(reported(ME), null, false)));
        refused("a person written as an expression", reported(ProtectedEntityWriteRegistry.UNRESOLVED_VALUE), ME, false);
        refused("a person pointing into the batch", reported(new GeneratedKeyReference(0)), ME, false);

        System.out.println("what the reporters never write:");
        refused("a row with a backdated time", insert(values("message", "m", "created", "t")), ME, false);
        refused("rewriting a row's message",
            new WriteRequest("Error", WriteVerb.UPDATE, new String[] { "message" }, values("message", "x"), A_ROW, false, null), ME, false);
        refused("moving a row to my person",
            new WriteRequest("Error", WriteVerb.UPDATE, new String[] { "userPerson" }, values("userPerson", ME), A_ROW, false, null), ME, false);
        refused("deleting a row",
            new WriteRequest("Error", WriteVerb.DELETE, new String[0], new HashMap<>(), A_ROW, false, null), ME, false);
        refused("anonymous deleting a row",
            new WriteRequest("Error", WriteVerb.DELETE, new String[0], new HashMap<>(), A_ROW, false, null), null, false);

        System.out.println("the back office:");
        passes("deletes a row",
            new WriteRequest("Error", WriteVerb.DELETE, new String[0], new HashMap<>(), A_ROW, false, null), 300, true);
        refused("but not a back-office token without a person",
            new WriteRequest("Error", WriteVerb.DELETE, new String[0], new HashMap<>(), A_ROW, false, null), null, true);

        System.out.println("what the parser could not read:");
        refused("an unreadable write", null, ME, false);
        check("other tables are not this rule's",
            ErrorWritePolicy.judge(new WriteRequest("Event", WriteVerb.INSERT, new String[] { "name" }, values("name", "x"), null, false, null),
                null, false) == null);

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
