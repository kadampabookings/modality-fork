package one.modality.crm.server.services.authz;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.db.submit.GeneratedKeyReference;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteRequest;
import dev.webfx.stack.db.submit.ProtectedEntityWriteRegistry.WriteVerb;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Check for {@link SupportReportWritePolicy}: every write the livestream support wizard sends passes for the person
 * reporting, and the same writes reaching somebody else's report — above all the takeover, {@code update SupportReport
 * set person=<mine> where id=<theirs>} — are refused.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following MediaConsumptionWritePolicyCheck.
 * The legitimate shapes are copied from use-livestream-support.ts (insertReport, insertSelfResolved, markUndone), so a
 * change there that this rule would refuse shows up here first.
 */
public class SupportReportWritePolicyCheck {

    static int pass = 0, fail = 0;

    static final int ME = 100, THEM = 200, MY_REPORT = 51, THEIR_REPORT = 61;

    /** A small database: my report and theirs. */
    static final SupportReportWritePolicy.ReportLookup LOOKUP = reportId -> {
        int id = Integer.parseInt(String.valueOf(reportId));
        return Future.succeededFuture(id == MY_REPORT ? (Object) ME : id == THEIR_REPORT ? (Object) THEM : null);
    };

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
        return new WriteRequest("SupportReport", WriteVerb.INSERT, values.keySet().toArray(String[]::new), values, null, false, null);
    }

    static WriteRequest update(Object targetId, Map<String, Object> values) {
        return new WriteRequest("SupportReport", WriteVerb.UPDATE, values.keySet().toArray(String[]::new), values, targetId, false, null);
    }

    static WriteRequest delete(Object targetId) {
        return new WriteRequest("SupportReport", WriteVerb.DELETE, new String[0], new HashMap<>(), targetId, false, null);
    }

    static String judge(WriteRequest write, Object person, boolean backoffice) {
        return SupportReportWritePolicy.judge(write, person, backoffice, LOOKUP).result();
    }

    static void passes(String what, WriteRequest write, Object person, boolean backoffice) {
        String reason = judge(write, person, backoffice);
        check(what + (reason == null ? "" : " — refused: " + reason), reason == null);
    }

    static void refused(String what, WriteRequest write, Object person, boolean backoffice) {
        check(what, judge(write, person, backoffice) != null);
    }

    /** The wizard's report (insertReport), as the given person. */
    static WriteRequest reported(Object person) {
        return insert(values("person", person, "event", 7, "scheduledItem", 8, "issue", 9));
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
        check("is ENFORCING from the start (2026-12-07: one writer, its statements copied below)", SupportReportWritePolicy.ENFORCING);
        // A rule nobody registers refuses nothing and logs nothing, which a census reads as "all clean".
        String job = readJob();
        check("is registered among the row rules", job == null || job.contains("new SupportReportWritePolicy()"));
        check("says its state on the boot line", job == null || job.contains("SupportReportWritePolicy.ENFORCING ?"));
        if (job == null)
            System.out.println("  (registration not checked: run from the aggregate root or modality-fork)");

        System.out.println("a member reporting as themselves, as the wizard does:");
        passes("a report", reported(ME), ME, false);
        passes("a report, ids as strings", reported(String.valueOf(ME)), String.valueOf(ME), false);
        passes("a self-resolved report",
            insert(values("person", ME, "event", 7, "scheduledItem", 8, "issue", 9, "selfResolved", true)), ME, false);
        passes("undoing their report", update(MY_REPORT, values("undoneAt", "2026-12-07T10:00:00Z")), ME, false);
        passes("undoing it, id as a string", update(String.valueOf(MY_REPORT), values("undoneAt", "t")), ME, false);

        System.out.println("a member reaching somebody else's report:");
        refused("THE TAKEOVER: their report, moved to my person", update(THEIR_REPORT, values("person", ME)), ME, false);
        refused("the takeover with an undo riding along", update(THEIR_REPORT, values("undoneAt", "t", "person", ME)), ME, false);
        refused("undoing their report", update(THEIR_REPORT, values("undoneAt", "t")), ME, false);
        refused("undoing a report that does not exist", update(999, values("undoneAt", "t")), ME, false);
        refused("reporting as them", reported(THEM), ME, false);
        check("and the census line says why",
            "reports as somebody else".equals(judge(reported(THEM), ME, false)));

        System.out.println("a member writing what the wizard never writes:");
        refused("giving their own report away", update(MY_REPORT, values("person", THEM)), ME, false);
        refused("marking their report self-resolved afterwards", update(MY_REPORT, values("selfResolved", true)), ME, false);
        refused("moving their report to another session", update(MY_REPORT, values("scheduledItem", 99)), ME, false);
        refused("a report with a backdated time", insert(values("person", ME, "issue", 9, "reportedAt", "t")), ME, false);
        refused("deleting their own report", delete(MY_REPORT), ME, false);

        System.out.println("no person to report as (signed out, anonymous, the support view):");
        refused("signed out: undoing", update(MY_REPORT, values("undoneAt", "t")), null, false);
        check("and the census line says it was nobody",
            "the caller has no person to report as".equals(judge(update(MY_REPORT, values("undoneAt", "t")), null, false)));
        refused("anonymous: a report naming somebody", reported(ME), null, false);

        System.out.println("the back office:");
        passes("changes any report", update(THEIR_REPORT, values("undoneAt", "t", "selfResolved", true)), 300, true);
        passes("deletes one", delete(THEIR_REPORT), 300, true);
        refused("but not a back-office token without a person", delete(THEIR_REPORT), null, true);

        System.out.println("what the parser could not read:");
        refused("an update whose target is unknown", update(null, values("undoneAt", "t")), ME, false);
        refused("a person written as an expression", reported(ProtectedEntityWriteRegistry.UNRESOLVED_VALUE), ME, false);
        refused("a person pointing into the batch", reported(new GeneratedKeyReference(0)), ME, false);
        refused("an insert naming no person", insert(values("event", 7, "issue", 9)), ME, false);
        refused("an unreadable write", null, ME, false);
        check("other tables are not this rule's",
            judge(new WriteRequest("Event", WriteVerb.INSERT, new String[] { "name" }, values("name", "x"), null, false, null),
                null, false) == null);

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
