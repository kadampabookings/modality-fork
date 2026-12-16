package one.modality.crm.server.person;

import java.util.ArrayList;
import java.util.List;

/**
 * Check for {@link PushDeviceRules}: what a device may send, what is refused before any SQL, and that no statement
 * can name a device other than by its endpoint. The statements themselves are run by
 * scripts/checks/push-device-db/run.sh, against a throwaway PostgreSQL.
 *
 * <p>No test framework: runs from main() and exits non-zero on failure, following the other checks here.
 */
public class PushDeviceCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    static final String URL = "https://push.example/abc";

    /** The four required keys, then these. */
    static PushDeviceRules.Subscription parse(Object... more) {
        List<Object> all = new ArrayList<>(List.of("endpoint", URL, "p256dhKey", "P", "authKey", "A", "context", "booking"));
        for (Object o : more)
            all.add(o);
        return PushDeviceRules.subscriptionOf(all.toArray());
    }

    public static void main(String[] args) {
        System.out.println("PushDeviceCheck");
        System.out.println("what the front office sends:");
        PushDeviceRules.Subscription full = parse("lang", "en", "timezone", "Europe/London", "displayMode", "browser",
            "appTimestamp", "1", "userAgent", "ua", "vapidPublicKey", "V", "email", "me@x", "document", 9, "event", 7.0, "organization", null);
        check("everything", full != null && URL.equals(full.endpoint()) && "me@x".equals(full.email()));
        check("a whole number however the bus decodes it, and null as absent",
            full != null && full.documentId() == 9L && full.eventId() == 7L && full.organizationId() == null);
        check("only what is required", parse() != null);
        PushDeviceRules.Subscription longAgent = parse("userAgent", "u".repeat(5000));
        check("a long user agent is cut", longAgent != null && longAgent.userAgent().length() == PushDeviceRules.MAX_USER_AGENT_LENGTH);

        System.out.println("what is refused:");
        check("nothing, an empty list, an odd list", PushDeviceRules.subscriptionOf(null) == null
            && PushDeviceRules.subscriptionOf(new Object[0]) == null && PushDeviceRules.subscriptionOf(new Object[] { "endpoint" }) == null);
        check("no endpoint", PushDeviceRules.subscriptionOf(new Object[] { "p256dhKey", "P", "authKey", "A", "context", "booking" }) == null);
        check("a null endpoint", PushDeviceRules.subscriptionOf(new Object[] { "endpoint", null, "p256dhKey", "P", "authKey", "A", "context", "booking" }) == null);
        check("an endpoint that is not https", PushDeviceRules.subscriptionOf(new Object[] { "endpoint", "http://x", "p256dhKey", "P", "authKey", "A", "context", "booking" }) == null);
        check("a row id", parse("id", 9) == null && parse("subscription", 9) == null);
        check("a person (it is the session's)", parse("person", 200) == null);
        check("a repeated key", parse("endpoint", "https://push.example/other") == null);
        check("an unknown context", PushDeviceRules.subscriptionOf(new Object[] { "endpoint", URL, "p256dhKey", "P", "authKey", "A", "context", "x" }) == null);
        check("a text too long for its column", parse("lang", "123456789") == null);
        check("an id that is text, negative, fractional or too big", parse("document", "9") == null && parse("document", -1) == null
            && parse("document", 1.5) == null && parse("document", 3_000_000_000L) == null);

        System.out.println("what is bound:");
        Object[] bound = PushDeviceRules.subscribeParameters(full, 100);
        check("one value per placeholder", bound.length == 15 && PushDeviceRules.SUBSCRIBE_SQL.contains("$15") && !PushDeviceRules.SUBSCRIBE_SQL.contains("$16"));
        check("the session's person", Long.valueOf(100).equals(bound[10]));
        check("devices are found by endpoint only", PushDeviceRules.SUBSCRIBE_SQL.contains("on conflict (endpoint)")
            && PushDeviceRules.REMOVE_SQL.endsWith("where endpoint = $1"));

        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
