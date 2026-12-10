package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Check for {@link RecordKeepingWritePolicy}: adding a history entry (what the legacy back office does) passes, and
 * changing or deleting one, or deleting an account, is refused.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following ErrorWritePolicyCheck.
 */
public class RecordKeepingWritePolicyCheck {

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

    static WriteRequest write(String entity, WriteVerb verb, Map<String, Object> values, Object targetId) {
        return new WriteRequest(entity, verb, values.keySet().toArray(String[]::new), values, targetId, false, null);
    }

    static void passes(String what, WriteRequest write) {
        String reason = RecordKeepingWritePolicy.judge(write);
        check(what + (reason == null ? "" : " — refused: " + reason), reason == null);
    }

    static void refused(String what, WriteRequest write) {
        check(what, RecordKeepingWritePolicy.judge(write) != null);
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
        check("is ENFORCING from the start (2026-12-10: no client code sends these statements)", RecordKeepingWritePolicy.ENFORCING);
        String job = readJob();
        check("is registered among the row rules", job == null || job.contains("new RecordKeepingWritePolicy()"));
        check("says its state on the boot line", job == null || job.contains("RecordKeepingWritePolicy.ENFORCING ?"));
        if (job == null)
            System.out.println("  (registration not checked: run from the aggregate root or modality-fork)");

        System.out.println("what the clients do:");
        // BookingTab / PaymentsTab / CommunicationsTab: insert History set document, comment, ...
        passes("adding a history entry, as the legacy back office does",
            write("History", WriteVerb.INSERT, values("document", 7, "comment", "Booking confirmed"), null));
        passes("updating an account (other rules judge its columns)",
            write("FrontendAccount", WriteVerb.UPDATE, values("lang", "fr"), 42));
        passes("creating an account (other rules judge it)",
            write("FrontendAccount", WriteVerb.INSERT, values("username", "x"), null));

        System.out.println("what none does:");
        refused("rewriting a history entry's comment",
            write("History", WriteVerb.UPDATE, values("comment", "nothing happened"), 51));
        refused("moving a history entry to another booking",
            write("History", WriteVerb.UPDATE, values("document", 8), 51));
        refused("deleting a history entry", write("History", WriteVerb.DELETE, new HashMap<>(), 51));
        refused("deleting a history entry whose id could not be read", write("History", WriteVerb.DELETE, new HashMap<>(), null));
        refused("deleting an account", write("FrontendAccount", WriteVerb.DELETE, new HashMap<>(), 42));
        check("and the census line says why",
            "deletes an account".equals(RecordKeepingWritePolicy.judge(write("FrontendAccount", WriteVerb.DELETE, new HashMap<>(), 42))));

        System.out.println("other tables:");
        passes("deleting a document line is not this rule's", write("DocumentLine", WriteVerb.DELETE, new HashMap<>(), 3));
        passes("an unreadable write is left to the rules that refuse it", null);

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
