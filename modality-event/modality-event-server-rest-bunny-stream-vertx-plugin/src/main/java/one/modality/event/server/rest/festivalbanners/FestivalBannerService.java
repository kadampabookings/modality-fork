package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.console.Console;
import one.modality.event.server.rest.festivalbanners.FestivalBannerFeed.Source;
import one.modality.event.server.rest.festivalbanners.FestivalBannerStorage.BannerFiles;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The festival banners of the front-office home page: what the designers' feed offers, publishing a copy of it to our
 * own storage, and what the home page shows.
 *
 * <p>The home page never depends on the feed's site: it is read only when a platform administrator opens the import
 * page or publishes. The images are copied, and {@code showFrom} — not the feed — decides when a year replaces the
 * one before it.
 *
 * <p>Failures leave this server as a key in square brackets that the back office translates; the detail is logged.
 */
final class FestivalBannerService {

    static final String LOG_PREFIX = "[FESTIVAL-BANNERS] ";

    static final String INVALID = "[FestivalBannersInvalidError] The request is not a list of festivals with valid dates";
    static final String NOT_OFFERED = "[FestivalBannersNotOfferedError] A festival is neither in the feed nor published";
    static final String BUSY = "[FestivalBannersBusyError] An import is already running";
    static final String FEED_UNAVAILABLE = "[FestivalBannersFeedError] The banner feed could not be read";
    static final String STORAGE_UNAVAILABLE = "[FestivalBannersStorageError] The banner storage could not be reached";
    static final String NOT_CONFIGURED = "[FestivalBannersNotConfiguredError] No image storage is configured on this server";

    /** Three festivals, three years; what it bounds is the work one request can ask for. */
    private static final int MAX_FESTIVALS = 9;
    private static final int MAX_REQUEST_LENGTH = 4_000;
    /** How long the home page's answer is kept: also how long another server takes to see a publish. */
    private static final long CACHE_MILLIS = 60_000;

    private static final String EMPTY = "{\"banners\":[]}"; // a literal, so a check needs no JSON provider for it

    private static final AtomicBoolean PUBLISHING = new AtomicBoolean();

    private static volatile String cachedJson;
    private static volatile long cachedAtMillis;
    private static Future<String> loading; // guarded by the class
    private static int publishCount; // guarded by the class: a read started before a publish must not be kept after it

    private FestivalBannerService() {
    }

    // --- The home page ---

    /**
     * What is published, as JSON text. Never fails: the home page then falls back to the festival events alone, and
     * a storage fault answers what was last read. Kept a minute, and read once however many visitors ask at once.
     */
    static Future<String> load() {
        return load(FestivalBannerStorage.zoneFiles(), FestivalBannerStorage.folder(), System.currentTimeMillis());
    }

    static synchronized Future<String> load(BannerFiles files, String folder, long nowMillis) {
        if (cachedJson != null && nowMillis - cachedAtMillis < CACHE_MILLIS)
            return Future.succeededFuture(cachedJson);
        if (files == null)
            return Future.succeededFuture(EMPTY);
        if (loading != null)
            return loading;
        int publishCountBefore = publishCount;
        Future<String> read = FestivalBannerStorage.readManifest(files, folder)
            .map(FestivalBannerStorage::manifestJson)
            .recover(err -> {
                Console.log(LOG_PREFIX + "the published banners could not be read: " + err.getMessage());
                return Future.succeededFuture(cachedJson != null ? cachedJson : EMPTY);
            })
            .map(json -> cacheRead(json, nowMillis, publishCountBefore));
        if (!read.isComplete())
            loading = read;
        return read;
    }

    /** Keeps what was read, unless a publish has replaced it meanwhile, and answers what is now kept. */
    private static synchronized String cacheRead(String json, long nowMillis, int publishCountBefore) {
        loading = null;
        if (publishCount == publishCountBefore) {
            cachedJson = json;
            cachedAtMillis = nowMillis;
        }
        return cachedJson;
    }

    private static synchronized void cachePublished(String json) {
        publishCount++;
        cachedJson = json;
        cachedAtMillis = System.currentTimeMillis();
    }

    static synchronized void forgetCache() {
        cachedJson = null;
        loading = null;
    }

    // --- The import page ---

    /** {@code {"feed":[…],"published":[…]}}: what the feed offers now, and what is published. */
    static Future<String> preview() {
        return preview(FestivalBannerFeed.SITE_SOURCE, FestivalBannerStorage.zoneFiles(), FestivalBannerStorage.folder());
    }

    static Future<String> preview(Source source, BannerFiles files, String folder) {
        if (files == null)
            return Future.failedFuture(NOT_CONFIGURED);
        return readPublished(files, folder).compose(published -> readFeed(source).map(feed ->
            AST.formatObject(AST.createObject()
                .set("feed", FestivalBanner.toAst(feed))
                .set("published", FestivalBanner.toAst(published)), "json")));
    }

    /**
     * Publishes the festivals of {@code argument}, a JSON text {@code {"festivals":[{season, year, startDate, endDate,
     * showFrom}]}}, and answers what is published after it. The request names no image: those are the feed's own at
     * this moment, or the ones already published for a festival the feed no longer has.
     *
     * <p>The manifest is written last, so a failure on the way leaves the home page as it was.
     */
    static Future<String> publish(Object argument) {
        return publish(argument, FestivalBannerFeed.SITE_SOURCE, FestivalBannerStorage.zoneFiles(), FestivalBannerStorage.folder());
    }

    static Future<String> publish(Object argument, Source source, BannerFiles files, String folder) {
        List<FestivalBanner> requested = request(argument);
        if (requested == null)
            return Future.failedFuture(INVALID);
        if (files == null)
            return Future.failedFuture(NOT_CONFIGURED);
        if (!PUBLISHING.compareAndSet(false, true))
            return Future.failedFuture(BUSY);
        Future<String> publishing;
        try {
            publishing = readPublished(files, folder).compose(published -> readFeed(source).compose(feed ->
                importAll(requested, feed, published, source, files, folder).compose(imported -> {
                    List<FestivalBanner> merged = FestivalBanner.merge(published, imported);
                    return storage(FestivalBannerStorage.writeManifest(files, folder, merged)).map(written -> {
                        String json = FestivalBannerStorage.manifestJson(merged);
                        cachePublished(json);
                        return json;
                    });
                })));
        } catch (RuntimeException e) {
            PUBLISHING.set(false);
            throw e;
        }
        return publishing.onComplete(ar -> PUBLISHING.set(false));
    }

    /** The festivals asked for, or null when the request is not one: unreadable, empty, too many, repeated, bad dates. */
    static List<FestivalBanner> request(Object argument) {
        if (!(argument instanceof String text) || text.length() > MAX_REQUEST_LENGTH)
            return null;
        ReadOnlyAstObject json = AST.parseObjectSilently(text, "json");
        List<FestivalBanner> festivals = json != null && json.get("festivals") instanceof ReadOnlyAstArray array
            ? FestivalBanner.fromAst(array) : null;
        if (festivals == null || festivals.isEmpty() || festivals.size() > MAX_FESTIVALS)
            return null;
        for (int i = 0; i < festivals.size(); i++) {
            FestivalBanner festival = festivals.get(i);
            if (!festival.isPublishable() || festivals.subList(0, i).stream().anyMatch(festival::sameFestival))
                return null;
        }
        return festivals.stream().map(f -> f.withImages(Map.of())).toList(); // whatever images it named are not read
    }

    /**
     * Imports the festivals one after the other, and their images too: one image is held at a time, and nothing is
     * still being written once a failure has let the next import start.
     */
    private static Future<List<FestivalBanner>> importAll(List<FestivalBanner> requested, List<FestivalBanner> feed,
                                                          List<FestivalBanner> published, Source source, BannerFiles files, String folder) {
        List<FestivalBanner> imported = new ArrayList<>();
        Future<Void> chain = Future.succeededFuture();
        for (FestivalBanner festival : requested) {
            FestivalBanner offer = feed.stream().filter(festival::sameFestival).findFirst().orElse(null);
            FestivalBanner current = published.stream().filter(festival::sameFestival).findFirst().orElse(null);
            if (offer == null && current == null)
                return Future.failedFuture(NOT_OFFERED);
            Map<String, Map<String, String>> keys = new LinkedHashMap<>();
            if (offer == null)
                keys.putAll(current.images());
            else
                for (var language : offer.images().entrySet())
                    for (var shape : language.getValue().entrySet())
                        chain = chain.compose(done -> copyImage(festival, current, language.getKey(), shape.getKey(),
                            shape.getValue(), keys, source, files, folder));
            imported.add(festival.withImages(keys));
        }
        return chain.map(done -> imported);
    }

    /** Copies one image unless it is already stored, and records its key in {@code keys}. */
    private static Future<Void> copyImage(FestivalBanner festival, FestivalBanner current, String language, String shape,
                                          String address, Map<String, Map<String, String>> keys,
                                          Source source, BannerFiles files, String folder) {
        return feed(FestivalBannerFeed.image(source, address)).compose(image -> {
            String key = FestivalBannerStorage.imageKey(folder, festival, language, shape, image);
            keys.computeIfAbsent(language, l -> new LinkedHashMap<>()).put(shape, key);
            boolean stored = current != null && key.equals(current.images().getOrDefault(language, Map.of()).get(shape));
            return stored ? Future.succeededFuture() : storage(files.write(key, image));
        });
    }

    private static Future<List<FestivalBanner>> readFeed(Source source) {
        return feed(FestivalBannerFeed.read(source));
    }

    private static Future<List<FestivalBanner>> readPublished(BannerFiles files, String folder) {
        return storage(FestivalBannerStorage.readManifest(files, folder));
    }

    private static <T> Future<T> feed(Future<T> future) {
        return named(future, FEED_UNAVAILABLE);
    }

    private static <T> Future<T> storage(Future<T> future) {
        return named(future, STORAGE_UNAVAILABLE);
    }

    /** The failure as the back office may be told it; what it really was goes to the log. */
    private static <T> Future<T> named(Future<T> future, String publicFailure) {
        return future.recover(err -> {
            Console.log(LOG_PREFIX + publicFailure + ": " + err.getMessage());
            return Future.failedFuture(publicFailure);
        });
    }
}
