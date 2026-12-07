package one.modality.crm.server.person;

import dev.webfx.platform.ast.ReadOnlyAstObject;

/**
 * Check for {@link LivestreamSupportCountsEndpoint}: what it accepts, what its statement can return, and the
 * shape of its reply. The query itself needs a database and is exercised on staging.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following the other checks here.
 */
public class LivestreamSupportCountsCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    public static void main(String[] args) {
        System.out.println("LivestreamSupportCountsCheck");

        System.out.println("what the front office sends:");
        check("[scheduledItemId]", Long.valueOf(27_001).equals(LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { 27_001 })));
        check("a bare id", Long.valueOf(27_001).equals(LivestreamSupportCountsEndpoint.scheduledItemId(27_001)));
        check("a whole number sent as a double (JSON)", Long.valueOf(5).equals(LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { 5.0 })));

        System.out.println("what it refuses:");
        check("nothing", LivestreamSupportCountsEndpoint.scheduledItemId(null) == null);
        check("an empty array", LivestreamSupportCountsEndpoint.scheduledItemId(new Object[0]) == null);
        check("a second argument (the module is the server's, not the caller's)",
            LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { 5, "chat" }) == null);
        check("text", LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { "5 or 1=1" }) == null);
        check("zero", LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { 0 }) == null);
        check("a negative id", LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { -3 }) == null);
        check("a fraction", LivestreamSupportCountsEndpoint.scheduledItemId(new Object[] { 2.5 }) == null);

        System.out.println("what the statement can return:");
        String sql = LivestreamSupportCountsEndpoint.COUNTS_SQL;
        String selected = sql.substring(0, sql.indexOf(" from "));
        check("only the issue code and a count", "select i.code, count(*)".equals(selected));
        check("no person anywhere in it", !sql.contains("person"));
        check("grouped by issue, so one row per code", sql.trim().endsWith("group by i.code"));
        check("only active reports (not undone)", sql.contains("r.undone_at is null"));
        check("only reports, not self-resolved log rows", sql.contains("r.self_resolved = false"));
        check("one session, one module, both parameters",
            sql.contains("r.scheduled_item_id = $1") && sql.contains("i.module = $2"));
        check("the module is fixed to livestream", "livestream".equals(LivestreamSupportCountsEndpoint.MODULE));

        System.out.println("the reply:");
        Object empty = LivestreamSupportCountsEndpoint.toReply(null);
        check("no result is an empty counts object",
            empty instanceof ReadOnlyAstObject o && o.getObject("counts") != null && o.getObject("counts").isEmpty());

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
