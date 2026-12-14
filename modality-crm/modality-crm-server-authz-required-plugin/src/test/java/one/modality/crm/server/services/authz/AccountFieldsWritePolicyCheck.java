package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Check for {@link AccountFieldsWritePolicy}: the two account writes clients send pass, and any other field — one
 * denied by name today, or one a future model regeneration adds — is refused.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following RecordKeepingWritePolicyCheck.
 */
public class AccountFieldsWritePolicyCheck {

    static int pass = 0, fail = 0;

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

    static WriteRequest write(String entity, WriteVerb verb, Map<String, Object> values) {
        return new WriteRequest(entity, verb, values.keySet().toArray(String[]::new), values,
            verb == WriteVerb.INSERT ? null : 42, false, null);
    }

    static void passes(String what, WriteRequest write) {
        String reason = AccountFieldsWritePolicy.judge(write);
        check(what + (reason == null ? "" : " — refused: " + reason), reason == null);
    }

    static void refused(String what, WriteRequest write) {
        check(what, AccountFieldsWritePolicy.judge(write) != null);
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
        check("is ENFORCING from the start (2026-12-12: nothing writes any other field)", AccountFieldsWritePolicy.ENFORCING);
        String job = readJob();
        check("is registered among the row rules", job == null || job.contains("new AccountFieldsWritePolicy()"));
        check("says its state on the boot line", job == null || job.contains("AccountFieldsWritePolicy.ENFORCING ?"));
        if (job == null)
            System.out.println("  (registration not checked: run from the aggregate root or modality-fork)");

        System.out.println("what the clients write:");
        // use-backoffice-toggle.ts: changeSet.updateEntity('FrontendAccount', { id }, { backoffice: newValue })
        passes("the customers page's back-office toggle", write("FrontendAccount", WriteVerb.UPDATE, values("backoffice", true)));
        // DefaultYourInformationSection (legacy JavaFX front office): fa.setLang(...)
        passes("the legacy front office's language", write("FrontendAccount", WriteVerb.UPDATE, values("lang", "fr")));
        passes("both at once", write("FrontendAccount", WriteVerb.UPDATE, values("backoffice", false, "lang", "en")));

        System.out.println("what none writes:");
        refused("the password", write("FrontendAccount", WriteVerb.UPDATE, values("password", "x")));
        refused("the toggle with the admin flag riding along",
            write("FrontendAccount", WriteVerb.UPDATE, values("backoffice", true, "admin", true)));
        refused("disabling an account", write("FrontendAccount", WriteVerb.UPDATE, values("disabled", true)));
        refused("a field the model does not name yet (device_login, should a regeneration add it)",
            write("FrontendAccount", WriteVerb.UPDATE, values("deviceLogin", true)));
        refused("an insert, which needs a username", write("FrontendAccount", WriteVerb.INSERT, values("username", "x", "lang", "en")));
        check("and the census line names the field, never its value",
            "writes password, which no client writes".equals(AccountFieldsWritePolicy.judge(
                write("FrontendAccount", WriteVerb.UPDATE, values("password", "secret")))));
        refused("fields that could not be read",
            new WriteRequest("FrontendAccount", WriteVerb.UPDATE, null, new HashMap<>(), 42, false, null));

        System.out.println("not this rule's:");
        passes("a delete (RecordKeepingWritePolicy refuses it)",
            new WriteRequest("FrontendAccount", WriteVerb.DELETE, new String[0], new HashMap<>(), 42, false, null));
        passes("another table's lang", write("PushSubscription", WriteVerb.UPDATE, values("lang", "fr")));
        passes("an unreadable write is left to the rules that refuse it", null);

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
