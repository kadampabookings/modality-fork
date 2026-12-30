package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.stack.com.bus.call.spi.BusCallEndpoint;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Check for the festival banners: who may import, what is read from the feed and what is refused, and that a failed
 * import leaves the home page as it was. The feed and the storage are maps here; {@code --live} instead reads the
 * real feed and copies its images into a map, storing nothing anywhere.
 *
 * <p>No test framework, as {@code AudioStorageNamesCheck} explains. Run by {@code scripts/checks/festival-banners/run.sh}.
 */
public class FestivalBannersCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    static final String FOLDER = "festival-banners/check";
    static final String MANIFEST = FOLDER + "/banners.json";

    static class Storage implements FestivalBannerStorage.BannerFiles {
        final Map<String, byte[]> files = new TreeMap<>();
        final List<String> writes = new ArrayList<>();
        int reads;
        boolean readsFail, imagesFail;

        @Override public synchronized Future<String> read(String key) {
            reads++;
            return readsFail ? Future.failedFuture("secret detail") : Future.succeededFuture(
                files.containsKey(key) ? new String(files.get(key), StandardCharsets.UTF_8) : null);
        }
        @Override public synchronized Future<Void> write(String key, byte[] content) {
            if (imagesFail && !key.endsWith(".json")) return Future.failedFuture("secret detail");
            writes.add(key);
            files.put(key, content);
            return Future.succeededFuture();
        }
        String manifest() { return files.containsKey(MANIFEST) ? new String(files.get(MANIFEST), StandardCharsets.UTF_8) : ""; }
        long imageWrites() { return writes.stream().filter(k -> !k.endsWith(".json")).count(); }
    }

    static class Feed implements FestivalBannerFeed.Source {
        final Map<String, byte[]> pages = new HashMap<>();
        final List<String> asked = new ArrayList<>();
        String failing;

        void list(String language, String shape, String... idsAndImages) {
            StringBuilder sb = new StringBuilder("{\"banners\":[");
            for (int i = 0; i < idsAndImages.length; i += 2)
                sb.append(i == 0 ? "" : ",").append("{\"id\":\"").append(idsAndImages[i]).append("\",\"image\":\"").append(idsAndImages[i + 1]).append("\"}");
            pages.put(FestivalBannerFeed.feedPath(language, shape), sb.append("]}").toString().getBytes(StandardCharsets.UTF_8));
        }
        void image(String path, String content) {
            byte[] bytes = ("....." + content).getBytes(StandardCharsets.UTF_8);
            bytes[0] = (byte) 0xFF; bytes[1] = (byte) 0xD8; bytes[2] = (byte) 0xFF;
            pages.put(path, bytes);
        }
        @Override public synchronized Future<byte[]> get(String path, int maxBytes) {
            asked.add(path);
            return path.equals(failing) ? Future.failedFuture("secret detail") : Future.succeededFuture(pages.get(path));
        }
    }

    static Feed feed() {
        Feed feed = new Feed();
        feed.list("en", "wide", "spring-2027", "/uploads/s-wide.jpg", "fall-2027", "/uploads/f-wide.jpg");
        feed.list("en", "square", "spring-2027", "/uploads/s-square.jpg", "fall-2027", "/uploads/f-square.jpg");
        feed.list("fr", "wide", "spring-2027", "/uploads/s-wide-fr.jpg");
        for (String image : List.of("s-wide", "f-wide", "s-square", "f-square", "s-wide-fr"))
            feed.image("/uploads/" + image + ".jpg", image);
        return feed;
    }

    static String festival(String season, int year, String start, String end, String from) {
        return "{\"season\":\"%s\",\"year\":%d,\"startDate\":\"%s\",\"endDate\":\"%s\",\"showFrom\":\"%s\"}".formatted(season, year, start, end, from);
    }
    static String request(String... festivals) { return "{\"festivals\":[" + String.join(",", festivals) + "]}"; }

    static final String SPRING = festival("spring", 2027, "2027-05-28", "2027-06-02", "2027-01-01");
    static final String FALL = festival("fall", 2027, "2027-10-08", "2027-10-14", "2027-01-01");

    static String failure(Future<?> future) {
        return future.failed() ? String.valueOf(future.cause().getMessage()) : future.succeeded() ? "(did not fail)" : "(did not complete)";
    }
    static String publish(String request, Feed feed, Storage storage) {
        Future<String> future = FestivalBannerService.publish(request, feed, storage, FOLDER);
        return future.succeeded() ? future.result() : failure(future);
    }

    @SuppressWarnings("unchecked")
    static String call(Object endpoint) {
        try {
            return failure(((BusCallEndpoint<Object, String>) endpoint).toAsyncFunction().apply(request(SPRING)));
        } catch (Throwable e) {
            return "(got past the guard: " + e + ")";
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--live")) {
            live();
            return;
        }
        String refusal = String.valueOf(one.modality.crm.server.authn.gateway.shared.RouteAccessGuard.refused().cause().getMessage());
        Object nobody = StateAccessor.createEmptyState();
        for (Object endpoint : List.of(new PreviewFestivalBannersEndpoint(), new PublishFestivalBannersEndpoint())) {
            String name = endpoint.getClass().getSimpleName();
            check(name + " refuses a call with no caller", refusal.equals(call(endpoint)));
            check(name + " refuses a caller who is not back office",
                refusal.equals(ThreadLocalStateHolder.runWithState(nobody, () -> call(endpoint))));
        }

        RestrictedPrincipalRegistry.registerRestrictedUserPredicate(p -> true);
        check("a read-only session may not publish", refusal.equals(ThreadLocalStateHolder.runWithState(
            StateAccessor.createUserIdState("device"), () -> call(new PublishFestivalBannersEndpoint()))));

        check("Portuguese is read from the feed's Brazilian files", FestivalBannerFeed.feedPath("pt", "square").equals("/api/festivals-br-square.json")
            && FestivalBannerFeed.feedPath("es", "square").equals("/api/festivals-es-square.json"));

        // What a request may be
        for (String bad : new String[] { "", "[]", "{}", request(), "not json", request("null"), request("{\"season\":\"spring\"}"),
            request(festival("winter", 2027, "2027-01-02", "2027-01-05", "2027-01-01")),
            request(festival("../spring", 2027, "2027-05-28", "2027-06-02", "2027-01-01")),
            request(festival("spring", 2028, "2027-05-28", "2027-06-02", "2027-01-01")),
            request(festival("spring", 2027, "2027-05-28", "2027-05-27", "2027-01-01")),
            request(festival("spring", 2027, "2027-05-28", "2027-09-02", "2027-01-01")),
            request(festival("spring", 2027, "2027-02-30", "2027-06-02", "2027-01-01")),
            request(festival("spring", 2027, "2027-05-28", "2027-06-02", "soon")),
            request(SPRING, SPRING), request(SPRING, "7"), " ".repeat(5000) + request(SPRING) })
            check("refused as invalid: " + (bad.length() > 90 ? bad.strip().substring(0, 90) : bad), FestivalBannerService.request(bad) == null);
        check("an argument that is no text is refused", FestivalBannerService.request(42) == null);
        check("a proper request is read", FestivalBannerService.request(request(SPRING, FALL)).size() == 2);
        check("images named by a request are ignored", FestivalBannerService.request(request(
            SPRING.replace("}", ",\"images\":{\"en\":{\"wide\":\"https://elsewhere.example/x.png\"}}}"))).get(0).images().isEmpty());

        // The feed
        Feed odd = feed();
        odd.list("en", "wide", "spring-2027", "/uploads/s-wide.jpg", "tharpa-books", "/uploads/t.jpg", "summer-2027", "https://elsewhere.example/x.jpg",
            "fall-2027", "/uploads/../secret.jpg");
        List<FestivalBanner> offered = FestivalBannerFeed.read(odd).result();
        check("only festivals whose images are uploads of the feed are offered", offered.size() == 1 && offered.get(0).season().equals("spring"));
        check("a language the feed lacks is left out", offered.get(0).images().keySet().equals(java.util.Set.of("en", "fr")));
        Feed broken = feed();
        broken.failing = FestivalBannerFeed.feedPath("de", "wide");
        Storage untouched = new Storage();
        check("a language that cannot be read fails the import, in public words",
            publish(request(SPRING), broken, untouched).equals(FestivalBannerService.FEED_UNAVAILABLE) && untouched.writes.isEmpty());
        for (String address : new String[] { "http://api.kadampa.org/uploads/a.jpg", "https://api.kadampa.org.evil.example/uploads/a.jpg",
            "https://api.kadampa.org/uploads/../a.jpg", "https://api.kadampa.org/uploads/a.jpg?x=1", "https://api.kadampa.org@evil.example/uploads/a.jpg" }) {
            Feed probe = feed();
            check("never fetched: " + address, FestivalBannerFeed.image(probe, address).failed() && probe.asked.isEmpty());
        }
        Feed html = feed();
        html.pages.put("/uploads/s-wide.jpg", "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8));
        check("a file that is not an image is not stored", publish(request(SPRING), html, untouched).equals(FestivalBannerService.FEED_UNAVAILABLE)
            && !untouched.files.containsKey(MANIFEST));

        // Publishing
        FestivalBannerService.forgetCache();
        Storage storage = new Storage();
        String published = publish(request(SPRING, FALL), feed(), storage);
        check("publishing stores each image once and the list last", storage.imageWrites() == 5 && storage.writes.get(5).equals(MANIFEST));
        check("… and answers what is published", published.equals(storage.manifest()) && published.contains("\"showFrom\":\"2027-01-01\""));
        check("the home page is answered from memory straight after", FestivalBannerService.load(storage, FOLDER, System.currentTimeMillis()).result().equals(published));
        publish(request(SPRING.replace("2027-01-01", "2027-02-01")), feed(), storage);
        check("changing a day stores no image again", storage.imageWrites() == 5 && storage.manifest().contains("2027-02-01"));
        check("… and keeps the other festivals", storage.manifest().contains("\"fall\""));
        Feed corrected = feed();
        corrected.image("/uploads/s-wide.jpg", "corrected");
        String before = storage.manifest();
        publish(request(SPRING), corrected, storage);
        check("a corrected image under the same feed name gets a new name", storage.imageWrites() == 6 && !storage.manifest().equals(before));
        Feed gone = new Feed();
        check("a published festival the feed dropped keeps its images", publish(request(SPRING), gone, storage).contains("spring-2027-en-wide"));
        check("a festival nobody offers is refused", publish(request(festival("summer", 2027, "2027-07-23", "2027-08-07", "2027-01-01")), gone, storage)
            .equals(FestivalBannerService.NOT_OFFERED));

        // Failures leave the home page as it was
        before = storage.manifest();
        storage.imagesFail = true;
        Feed another = feed();
        another.image("/uploads/f-wide.jpg", "another");
        check("an image that cannot be stored fails the import, in public words", publish(request(FALL), another, storage).equals(FestivalBannerService.STORAGE_UNAVAILABLE));
        check("… and the published list is unchanged", storage.manifest().equals(before));
        storage.imagesFail = false;
        storage.files.put(MANIFEST, "<html>".getBytes(StandardCharsets.UTF_8));
        check("a list that cannot be understood is not overwritten", publish(request(FALL), feed(), storage).equals(FestivalBannerService.STORAGE_UNAVAILABLE)
            && storage.manifest().equals("<html>"));

        // One import at a time, and never locked out by a failure
        Promise<byte[]> pending = Promise.promise();
        Future<String> first = FestivalBannerService.publish(request(FALL), (path, max) -> pending.future(), new Storage(), FOLDER);
        check("a second import is refused while one runs", publish(request(FALL), feed(), new Storage()).equals(FestivalBannerService.BUSY));
        pending.fail("gone");
        check("… and allowed once it has failed", first.failed() && publish(request(FALL), feed(), new Storage()).contains("fall"));

        // The home page's read
        FestivalBannerService.forgetCache();
        Storage home = new Storage();
        long now = 1_000_000;
        check("nothing published is an empty list", FestivalBannerService.load(home, FOLDER, now).result().equals("{\"banners\":[]}"));
        FestivalBannerService.load(home, FOLDER, now + 59_000);
        check("… read once a minute at most", home.reads == 1);
        publish(request(SPRING), feed(), home);
        String shown = home.manifest();
        home.readsFail = true;
        check("a storage fault answers what was last read", FestivalBannerService.load(home, FOLDER, System.currentTimeMillis() + 120_000).result().equals(shown));
        FestivalBannerService.forgetCache();
        check("… or an empty list, never a failure", FestivalBannerService.load(home, FOLDER, now).result().equals("{\"banners\":[]}"));
        check("no storage configured: an empty list", FestivalBannerService.load(null, FOLDER, now + 120_000).succeeded());
        check("no storage configured: importing says so", failure(FestivalBannerService.publish(request(SPRING), feed(), null, FOLDER)).equals(FestivalBannerService.NOT_CONFIGURED));

        Storage elsewhere = new Storage();
        elsewhere.files.put(MANIFEST, shown.replace("festival-banners/check/", "https://elsewhere.example/").getBytes(StandardCharsets.UTF_8));
        FestivalBannerService.forgetCache();
        check("a list naming images outside our folder is not served", !shown.isEmpty()
            && FestivalBannerService.load(elsewhere, FOLDER, now).result().equals("{\"banners\":[]}"));

        // The one shown and two to come, no more
        List<FestivalBanner> years = new ArrayList<>();
        for (int year = 2027; year <= 2030; year++)
            years = FestivalBanner.merge(years, List.of(new FestivalBanner("spring", year, null, null, null, Map.of())));
        check("the three latest years are kept", years.stream().map(FestivalBanner::year).toList().equals(List.of(2028, 2029, 2030)));

        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    /** Reads the real feed and imports all it offers into memory. */
    static void live() throws Exception {
        Storage storage = new Storage();
        CountDownLatch done = new CountDownLatch(1);
        long start = System.currentTimeMillis();
        FestivalBannerFeed.read(FestivalBannerFeed.SITE_SOURCE).compose(offered -> {
            offered.forEach(b -> System.out.println("  " + b.season() + " " + b.year() + " " + b.startDate() + " " + b.images().entrySet().stream()
                .map(e -> e.getKey() + e.getValue().keySet()).toList()));
            String[] festivals = offered.stream().map(b -> festival(b.season(), b.year(), b.year() + "-06-01", b.year() + "-06-05", "2027-01-01")).toArray(String[]::new);
            return FestivalBannerService.publish(request(festivals), FestivalBannerFeed.SITE_SOURCE, storage, FOLDER);
        }).onComplete(ar -> {
            if (ar.failed()) System.out.println("FAILED " + ar.cause().getMessage());
            done.countDown();
        });
        boolean finished = done.await(60, TimeUnit.SECONDS);
        storage.files.forEach((key, content) -> System.out.println("  " + key + " " + content.length));
        System.out.println(finished ? "done in " + (System.currentTimeMillis() - start) + " ms" : "TIMED OUT");
        System.exit(finished && storage.files.containsKey(MANIFEST) ? 0 : 1);
    }
}
