package one.modality.event.server.rest.bunnystream;

import dev.webfx.platform.async.Future;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

/**
 * Check for the guard on the video endpoints: that a call with no back-office caller is refused, that it
 * is refused before any database work, and that nothing a failure says reaches the caller.
 *
 * <p>The second of those is the one worth a check rather than a reading. The endpoint resolves the
 * event's organisation under an empty state and asks the guard afterwards, so the order could be written
 * either way round and still compile; written the other way round, an unauthenticated call would reach
 * the query. Nothing here configures a database, so a call that got that far would fail with something
 * other than the refusal — which is what these first two probes look for.
 *
 * <p>No test framework, as {@code AudioStorageNamesCheck} explains. Run by
 * {@code scripts/checks/bunny-video/run.sh}.
 */
public class BunnyVideoBusCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    /** The message a future failed with, or "(did not fail)" — never blocks: every path here is immediate. */
    static String failure(Future<?> future) {
        if (future == null) return "(no future)";
        if (future.failed()) return String.valueOf(future.cause().getMessage());
        return future.succeeded() ? "(did not fail)" : "(did not complete)";
    }

    /** Every video endpoint, with an argument shaped the way the back office sends it. */
    static Object[][] endpoints() {
        return new Object[][] {
            { new LoadVideoLibraryEndpoint(),        new Object[] { 4242 } },
            { new InitVideoUploadEndpoint(),         new Object[] { 4242, "A talk" } },
            { new LoadVideoUploadStatusEndpoint(),   new Object[] { 4242, "a-guid" } },
            { new AbortVideoUploadEndpoint(),        new Object[] { 4242, "a-guid" } },
            { new LoadVideoLibraryInfoEndpoint(),    new Object[] { 1857 } },
            { new LoadVideoLibraryVideosEndpoint(),  new Object[] { 1857, 1, 100 } },
            { new LoadVideoLibraryVideoEndpoint(),   new Object[] { 1857, "a-guid" } },
            { new DeleteVideoLibraryVideoEndpoint(), new Object[] { 1857, "a-guid" } },
            { new LoadVideoDownloadUrlEndpoint(),    new Object[] { 1857, "a-guid" } },
            { new LoadVideoLibraryBillingEndpoint(), new Object[] { 1857 } },
        };
    }

    @SuppressWarnings("unchecked")
    static String call(Object endpoint, Object argument) {
        try {
            return failure(((dev.webfx.stack.com.bus.call.spi.BusCallEndpoint<Object, String>) endpoint)
                .toAsyncFunction().apply(argument));
        } catch (Throwable e) {
            return "(reached the query: " + e.getClass().getSimpleName() + ")";
        }
    }

    static String callBilling(Object argument) {
        // A call that gets past the guard reaches the domain model and the database, neither of which is
        // configured here: it throws rather than failing its future. Caught, so that reads as one failed
        // probe and the rest still run — the first draft of this check aborted on the stack trace instead.
        try {
            return failure(new LoadVideoLibraryBillingEndpoint().toAsyncFunction().apply(argument));
        } catch (Throwable e) {
            return "(reached the query: " + e.getClass().getSimpleName() + ")";
        }
    }

    public static void main(String[] args) {
        String refusal = RefusalText.VALUE;

        // 1. No caller at all — the state an HTTP request would have arrived with, which is the whole
        //    reason these ten operations are moving off /rest/videos/*. This thread has never been given
        //    a state, and runWithState(null, …) would leave whatever is there rather than clear it, so
        //    the call is made plainly.
        check("no caller is refused", refusal.equals(callBilling(new Object[] { 1857 })));

        // 2. A state with no back-office person: a front-office member, or the server itself.
        Object empty = StateAccessor.createEmptyState();
        check("a caller who is not back office is refused",
            refusal.equals(ThreadLocalStateHolder.runWithState(empty, () -> callBilling(new Object[] { 1857 }))));
        check("… and a lone scalar argument is refused the same way",
            refusal.equals(ThreadLocalStateHolder.runWithState(empty, () -> callBilling(1857))));
        check("… and so is a missing event id, before it is read",
            refusal.equals(ThreadLocalStateHolder.runWithState(empty, () -> callBilling(new Object[0]))));

        // 3. All ten, not just the one this check was first written for: nine of them were written by
        //    copying the first, and a guard left out of one of nine is invisible from a reading.
        Object[][] all = endpoints();
        check("ten endpoints are covered here", all.length == 10);
        for (Object[] e : all) {
            String name = e[0].getClass().getSimpleName();
            check(name + " refuses a call with no caller", refusal.equals(call(e[0], e[1])));
            check(name + " refuses a caller who is not back office",
                refusal.equals(ThreadLocalStateHolder.runWithState(empty, () -> call(e[0], e[1]))));
        }

        // 4. Arguments. An id that is not one is BAD_ARGUMENT, and the code never quotes what was sent.
        check("a lone scalar is read as the first argument",
            Long.valueOf(1857).equals(BunnyVideoBus.longArg(BunnyVideoBus.array(1857), 0)));
        check("an array is read positionally",
            Long.valueOf(42).equals(BunnyVideoBus.longArg(new Object[] { 42, "x" }, 0)));
        check("a numeric string is an id", Long.valueOf(7).equals(BunnyVideoBus.longArg(new Object[] { "7" }, 0)));
        check("a missing argument is no id", BunnyVideoBus.longArg(new Object[0], 0) == null);
        check("a garbage argument is no id", BunnyVideoBus.longArg(new Object[] { "../../etc" }, 0) == null);
        // A guid is pasted into a path — Bunny's API path and the CDN URL — so it may be only the
        // things a UUID is made of. Added after the 14 December security review observed that nothing
        // checked its shape.
        String uuid = "7f3a1c2e-9b4d-4e5f-8a0b-1c2d3e4f5a6b";
        check("a real guid passes", uuid.equals(BunnyVideoBus.guidArg(new Object[] { 1, uuid }, 1)));
        check("an underscore passes", "a_b".equals(BunnyVideoBus.guidArg(new Object[] { 1, "a_b" }, 1)));
        for (String bad : new String[] { "../../library/999/videos/x", "a/b", "a\\b", "a.b", "a%2fb",
                                         "a b", "a\nb", "<script>", "" })
            check("a guid shaped like a path is no guid: " + bad.replace("\n", "\\n"),
                BunnyVideoBus.guidArg(new Object[] { 1, bad }, 1) == null);
        check("a missing guid is no guid", BunnyVideoBus.guidArg(new Object[] { 1 }, 1) == null);
        check("a title is not held to the guid's shape, since it never reaches a path",
            "My talk: part 2/3".equals(BunnyVideoBus.stringArg(new Object[] { 1, "My talk: part 2/3" }, 1)));

        check("the bad-argument code quotes nothing",
            !BunnyVideoCodes.BAD_ARGUMENT.contains("etc") && BunnyVideoCodes.BAD_ARGUMENT.startsWith("bunny."));

        // 5. What a failure is allowed to say. The tag is ours and the banner reads it; the detail after
        //    it is Bunny's, a database's or an exception's, and goes no further than the log.
        String bunnySaid = "[getVideoLibrary|401] {\"Message\":\"Unauthorized\"} library 486392 key 9f3c-SECRET";
        check("a tagged failure keeps its tag",
            "[getVideoLibrary|401]".equals(BunnyVideoCodes.publicCode(new RuntimeException(bunnySaid))));
        check("… and loses everything after it",
            !BunnyVideoCodes.publicCode(new RuntimeException(bunnySaid)).contains("486392")
            && !BunnyVideoCodes.publicCode(new RuntimeException(bunnySaid)).contains("SECRET"));
        check("a tag without a status is kept too",
            "[resolveLibrary]".equals(BunnyVideoCodes.publicCode(
                new RuntimeException("[resolveLibrary] no such library 486392"))));
        check("an untagged upstream message never leaves the server",
            BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(
                new RuntimeException("401 Unauthorized for library 486392 (AccessKey 9f3c-SECRET)"))));
        check("… nor does a database error",
            BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(
                new IllegalStateException("ERROR: relation \"event\" does not exist"))));
        check("… nor an exception with no message",
            BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(new RuntimeException())));
        check("a connection failure is named, so the banner can say so",
            BunnyVideoCodes.NETWORK.equals(BunnyVideoCodes.publicCode(
                new RuntimeException("Failed to resolve api.bunny.net"))));
        check("missing credentials are named",
            BunnyVideoCodes.NOT_CONFIGURED.equals(BunnyVideoCodes.publicCode(new RuntimeException(
                "Bunny API key missing on the organization (set Organization.bunnyApiKey)."))));
        check("something that only looks like a tag is not one",
            BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(
                new RuntimeException("not a tag [getVideo|404] library 486392"))));
        check("a tag the caller invented in a title is still only a tag",
            "[getVideo|404]".equals(BunnyVideoCodes.publicCode(
                new RuntimeException("[getVideo|404] <script>alert(1)</script>"))));
        check("a long message is not scanned to its end",
            BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(
                new RuntimeException("x".repeat(100000) + " failed to resolve"))));
        check("a code of ours is kept",
            "bunny.notConfigured".equals(BunnyVideoCodes.publicCode(new RuntimeException("bunny.notConfigured"))));
        check("the refusal is kept, so the client can tell it apart",
            refusal.equals(BunnyVideoCodes.publicCode(new RuntimeException(refusal))));
        check("a null failure is still a code", BunnyVideoCodes.UNEXPECTED.equals(BunnyVideoCodes.publicCode(null)));

        check("withPublicErrors replaces the message with the code",
            "[getVideoLibrary|401]".equals(failure(
                BunnyVideoBus.withPublicErrors(Future.failedFuture(new RuntimeException(bunnySaid))))));
        check("withPublicErrors leaves a success alone",
            "{\"ok\":true}".equals(BunnyVideoBus.withPublicErrors(Future.succeededFuture("{\"ok\":true}")).result()));

        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }

    /** The refusal, taken from the guard rather than spelled here, so a change to its wording is not a failure. */
    static final class RefusalText {
        static final String VALUE =
            one.modality.crm.server.authn.gateway.shared.RouteAccessGuard.refused().cause().getMessage();
    }
}
