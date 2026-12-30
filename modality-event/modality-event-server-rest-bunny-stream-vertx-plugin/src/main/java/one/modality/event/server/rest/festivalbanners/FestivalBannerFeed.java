package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.platform.util.vertx.VertxInstance;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The festival banners the NKT designers publish at {@code api.kadampa.org}: one JSON file per language and size.
 *
 * <p><b>This server only ever fetches from that one host.</b> The host is a constant, the feed's own image paths are
 * held to {@link #IMAGE_PATH}, redirects are not followed, and nothing a caller sends becomes part of an address.
 * What comes back is bounded in size and time, and an image is judged by its bytes ({@link #imageExtension}).
 */
final class FestivalBannerFeed {

    static final String SITE = "https://api.kadampa.org";

    /** The feed's name for each of our shapes: 1473×675 and 1024×1024. */
    /** The feed's own code of a language, where it is not ours: its Portuguese banners are the Brazilian ones. */
    private static final Map<String, String> FEED_LANGUAGES = Map.of("pt", "br");
    private static final Map<String, String> FEED_SIZES =
        Map.of(FestivalBanner.WIDE, "largerectangle", FestivalBanner.SQUARE, "square");

    /** {@code spring-2027}. */
    private static final Pattern BANNER_ID = Pattern.compile("(spring|summer|fall)-(20\\d\\d)");
    private static final Pattern IMAGE_PATH = Pattern.compile("/uploads/[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}");

    private static final int MAX_FEED_BYTES = 256 * 1024;
    /** The largest banner seen is half a megabyte. */
    static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
    private static final long TIMEOUT_MILLIS = 30_000;
    /** Says who is asking: the site's bot protection refuses unknown servers, and its webmaster can allow this name. */
    private static final String USER_AGENT = "KBS3-FestivalBanners/1.0";

    private static volatile HttpClient httpClient;

    private FestivalBannerFeed() {
    }

    /** What the feed answers at a path: its body, or null when there is nothing there (404). */
    interface Source {
        Future<byte[]> get(String path, int maxBytes);
    }

    static final Source SITE_SOURCE = FestivalBannerFeed::fetch;

    /**
     * Every festival the feed offers, with the languages it has. A language the feed does not have (404) is left
     * out; one that could not be read fails the whole read, or a passing fault would drop a language unnoticed.
     */
    static Future<List<FestivalBanner>> read(Source source) {
        List<Future<Void>> reads = new ArrayList<>();
        Map<String, Map<String, ReadOnlyAstArray>> files = new LinkedHashMap<>();
        for (String language : FestivalBanner.LANGUAGES) {
            Map<String, ReadOnlyAstArray> byShape = new LinkedHashMap<>();
            files.put(language, byShape);
            for (String shape : FestivalBanner.SHAPES)
                reads.add(source.get(feedPath(language, shape), MAX_FEED_BYTES).compose(body -> {
                    if (body == null)
                        return Future.succeededFuture();
                    ReadOnlyAstObject json = AST.parseObjectSilently(new String(body, StandardCharsets.UTF_8), "json");
                    if (json == null || !(json.get("banners") instanceof ReadOnlyAstArray banners))
                        return Future.failedFuture("the feed " + feedPath(language, shape) + " is not a banner list");
                    synchronized (files) {
                        byShape.put(shape, banners);
                    }
                    return Future.succeededFuture();
                }));
        }
        return Future.all(reads).map(done -> {
            synchronized (files) {
                return collect(files);
            }
        });
    }

    static String feedPath(String language, String shape) {
        return "/api/festivals-" + FEED_LANGUAGES.getOrDefault(language, language) + "-" + FEED_SIZES.get(shape) + ".json";
    }

    /** The festivals of the feed's files, leaving out any entry that is not one or has no English images. */
    static List<FestivalBanner> collect(Map<String, Map<String, ReadOnlyAstArray>> files) {
        Map<String, FestivalBanner> byId = new LinkedHashMap<>();
        for (String language : FestivalBanner.LANGUAGES) {
            Map<String, ReadOnlyAstArray> byShape = files.getOrDefault(language, Map.of());
            for (String shape : FestivalBanner.SHAPES) {
                ReadOnlyAstArray entries = byShape.get(shape);
                for (int i = 0; entries != null && i < entries.size(); i++) {
                    if (!(entries.getElement(i) instanceof ReadOnlyAstObject entry))
                        continue;
                    String id = FestivalBanner.string(entry, "id"), image = FestivalBanner.string(entry, "image");
                    Matcher matcher = BANNER_ID.matcher(id == null ? "" : id);
                    if (!matcher.matches() || image == null || !IMAGE_PATH.matcher(image).matches())
                        continue;
                    FestivalBanner banner = byId.computeIfAbsent(id, i2 -> new FestivalBanner(matcher.group(1),
                        Integer.parseInt(matcher.group(2)), isoDay(entry, "startDate"), isoDay(entry, "endDate"), null,
                        new LinkedHashMap<>()));
                    banner.images().computeIfAbsent(language, l -> new LinkedHashMap<>()).put(shape, SITE + image);
                }
            }
        }
        return byId.values().stream().filter(FestivalBanner::hasFallbackImages).toList();
    }

    private static String isoDay(ReadOnlyAstObject entry, String key) {
        String day = FestivalBanner.string(entry, key);
        return FestivalBanner.day(day) == null ? null : day;
    }

    /** The bytes of an image {@link #read} returned the address of. */
    static Future<byte[]> image(Source source, String address) {
        String path = address != null && address.startsWith(SITE) ? address.substring(SITE.length()) : "";
        if (!IMAGE_PATH.matcher(path).matches())
            return Future.failedFuture("not an image address of the feed");
        return source.get(path, MAX_IMAGE_BYTES).compose(bytes ->
            bytes == null ? Future.failedFuture("the feed names an image that is not there: " + path)
                : imageExtension(bytes) == null ? Future.failedFuture("not a PNG, JPEG or WebP image: " + path)
                : Future.succeededFuture(bytes));
    }

    /** {@code png}, {@code jpg} or {@code webp} from the first bytes — never from the name; null for anything else. */
    static String imageExtension(byte[] bytes) {
        if (startsWith(bytes, 0, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A))
            return "png";
        if (startsWith(bytes, 0, 0xFF, 0xD8, 0xFF))
            return "jpg";
        if (startsWith(bytes, 0, 'R', 'I', 'F', 'F') && startsWith(bytes, 8, 'W', 'E', 'B', 'P'))
            return "webp";
        return null;
    }

    private static boolean startsWith(byte[] bytes, int offset, int... signature) {
        if (bytes.length < offset + signature.length)
            return false;
        for (int i = 0; i < signature.length; i++)
            if ((bytes[offset + i] & 0xFF) != signature[i])
                return false;
        return true;
    }

    // --- HTTP ---

    /** Not {@code Fetch}: a bound on the size and time of the answer is needed, and it offers neither. */
    private static Future<byte[]> fetch(String path, int maxBytes) {
        Promise<byte[]> promise = Promise.promise();
        RequestOptions request = new RequestOptions().setMethod(HttpMethod.GET).setAbsoluteURI(SITE + path)
            .setFollowRedirects(false).putHeader("User-Agent", USER_AGENT);
        // Bounds the whole exchange: a body sent a byte at a time never goes idle
        long timer = VertxInstance.getVertx().setTimer(TIMEOUT_MILLIS, id -> promise.tryFail("timed out reading " + path));
        promise.future().onComplete(ar -> VertxInstance.getVertx().cancelTimer(timer));
        client().request(request).compose(io.vertx.core.http.HttpClientRequest::send)
            .onFailure(promise::tryFail)
            .onSuccess(response -> {
                int status = response.statusCode();
                if (status != 200) {
                    // Cut off, not drained: nothing would bound the size of a body nobody reads
                    response.exceptionHandler(ignored -> { });
                    response.request().reset();
                    if (status == 404)
                        promise.tryComplete(null);
                    else
                        promise.tryFail(path + " answered " + status + refusalReference(response.getHeader("cf-ray")));
                    return;
                }
                Buffer body = Buffer.buffer();
                response.exceptionHandler(promise::tryFail);
                response.handler(chunk -> {
                    if (promise.future().isComplete() || body.length() + chunk.length() > maxBytes) {
                        promise.tryFail(path + " is over " + maxBytes + " bytes");
                        response.request().reset();
                    } else
                        body.appendBuffer(chunk);
                });
                response.endHandler(end -> promise.tryComplete(body.getBytes()));
            });
        return promise.future();
    }

    /** Cloudflare's reference of the answer, by which the site's webmaster finds why it was refused; empty without one. */
    private static String refusalReference(String cloudflareRay) {
        return cloudflareRay != null && cloudflareRay.matches("[A-Za-z0-9-]{1,40}") ? " (Cloudflare ray " + cloudflareRay + ")" : "";
    }

    private static HttpClient client() {
        if (httpClient == null) {
            synchronized (FestivalBannerFeed.class) {
                if (httpClient == null)
                    httpClient = VertxInstance.getVertx().createHttpClient(new HttpClientOptions()
                        .setConnectTimeout(CONNECT_TIMEOUT_MILLIS).setIdleTimeout(30));
            }
        }
        return httpClient;
    }
}
