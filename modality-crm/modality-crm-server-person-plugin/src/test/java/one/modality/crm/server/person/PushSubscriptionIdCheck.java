package one.modality.crm.server.person;

import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.stack.db.query.QueryResult;

/**
 * Check for {@link PushSubscriptionIdEndpoint}: what it accepts, what its statement can return, and the shape of
 * its reply. The query itself needs a database and is exercised on staging.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following the other checks here.
 */
public class PushSubscriptionIdCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    public static void main(String[] args) {
        System.out.println("PushSubscriptionIdCheck");
        String url = "https://fcm.googleapis.com/fcm/send/abc:def";

        System.out.println("what the front office sends:");
        check("[endpoint]", url.equals(PushSubscriptionIdEndpoint.endpoint(new Object[] { url })));
        check("a bare endpoint", url.equals(PushSubscriptionIdEndpoint.endpoint(url)));
        String longest = "https://" + "a".repeat(PushSubscriptionIdEndpoint.MAX_ENDPOINT_LENGTH - 8);
        check("an endpoint at the length limit", longest.equals(PushSubscriptionIdEndpoint.endpoint(new Object[] { longest })));

        System.out.println("what it refuses:");
        check("nothing", PushSubscriptionIdEndpoint.endpoint(null) == null);
        check("an empty array", PushSubscriptionIdEndpoint.endpoint(new Object[0]) == null);
        check("a second argument", PushSubscriptionIdEndpoint.endpoint(new Object[] { url, "x" }) == null);
        check("a number", PushSubscriptionIdEndpoint.endpoint(new Object[] { 42 }) == null);
        check("an empty string", PushSubscriptionIdEndpoint.endpoint(new Object[] { "" }) == null);
        check("plain http", PushSubscriptionIdEndpoint.endpoint(new Object[] { "http://push.example/a" }) == null);
        check("a non-URL", PushSubscriptionIdEndpoint.endpoint(new Object[] { "' or 1=1 --" }) == null);
        check("one character over the limit", PushSubscriptionIdEndpoint.endpoint(new Object[] { longest + "a" }) == null);

        System.out.println("what the statement can return:");
        String sql = PushSubscriptionIdEndpoint.ID_SQL;
        check("only the id", sql.startsWith("select id from push_subscription "));
        check("an exact match on one parameter", sql.endsWith("where endpoint = $1"));
        check("no pattern match (no like, no prefix oracle)", !sql.contains("like") && !sql.contains("~"));

        System.out.println("the reply:");
        Object none = PushSubscriptionIdEndpoint.toReply(null);
        check("no result is {id: null}", none instanceof ReadOnlyAstObject o && o.get("id") == null);
        Object empty = PushSubscriptionIdEndpoint.toReply(new QueryResult(0, 1, new Object[0], new String[] { "id" }));
        check("no row is {id: null}", empty instanceof ReadOnlyAstObject o && o.get("id") == null);
        Object found = PushSubscriptionIdEndpoint.toReply(new QueryResult(1, 1, new Object[] { 42 }, new String[] { "id" }));
        check("a row is {id: n}", found instanceof ReadOnlyAstObject o && Integer.valueOf(42).equals(o.get("id"))
           );

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
