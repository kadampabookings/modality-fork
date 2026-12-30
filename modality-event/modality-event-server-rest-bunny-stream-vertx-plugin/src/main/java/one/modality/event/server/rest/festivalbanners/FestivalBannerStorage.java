package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.async.Future;
import dev.webfx.platform.async.Promise;
import dev.webfx.platform.conf.Config;
import dev.webfx.platform.conf.ConfigLoader;
import dev.webfx.platform.meta.Meta;
import dev.webfx.platform.util.vertx.VertxInstance;
import one.modality.event.server.rest.bunnyaudio.BunnyStorageClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Where the published banners live: a folder of the images storage zone holding the images and one
 * {@code banners.json} that says which are shown and from when.
 *
 * <p><b>One folder per environment</b>, because staging and production are given the SAME zone: without it, a trial
 * import on staging would change the home page the public sees.
 */
final class FestivalBannerStorage {

    /** The images provider's own settings ({@code BunnyImageProvider}): the banners go to the zone it writes to. */
    private static final String CONFIG_PATH = "webfx.stack.cloud.image.bunny";
    private static final String MANIFEST = "banners.json";
    private static final int HASH_LENGTH = 16;
    private static final Pattern IMAGE_NAME = Pattern.compile("[a-z0-9-]+\\.(png|jpg|webp)");
    private static final long READ_TIMEOUT_MILLIS = 5_000;

    private FestivalBannerStorage() {
    }

    /** The files of the banners' folder; {@code read} answers null for a file that is not there. */
    interface BannerFiles {
        Future<String> read(String key);
        Future<Void> write(String key, byte[] content);
    }

    /** The storage zone, or null when this server is not configured with one (a developer's machine). */
    static BannerFiles zoneFiles() {
        BunnyStorageClient.Zone zone = zone();
        return zone == null ? null : new BannerFiles() {
            @Override
            public Future<String> read(String key) {
                return withinReadTimeout(BunnyStorageClient.readText(zone, key));
            }

            @Override
            public Future<Void> write(String key, byte[] content) {
                return upload(zone, key, content);
            }
        };
    }

    /** The future, failed if it takes too long: the home page waits for this read, and the client sets no limit. */
    static <T> Future<T> withinReadTimeout(Future<T> future) {
        Promise<T> promise = Promise.promise();
        long timer = VertxInstance.getVertx().setTimer(READ_TIMEOUT_MILLIS, id -> promise.tryFail("the storage did not answer"));
        future.onComplete(ar -> {
            VertxInstance.getVertx().cancelTimer(timer);
            if (ar.succeeded())
                promise.tryComplete(ar.result());
            else
                promise.tryFail(ar.cause());
        });
        return promise.future();
    }

    /** {@code festival-banners/production}, {@code …/staging} or {@code …/development}. */
    static String folder() {
        String environment = "development"; // what claims nothing about a real deployment
        try {
            environment = Meta.isProduction() ? "production" : Meta.isStaging() ? "staging" : environment;
        } catch (RuntimeException e) {
            // No meta information, as in the checks
        }
        return "festival-banners/" + environment;
    }

    static String manifestKey(String folder) {
        return folder + "/" + MANIFEST;
    }

    /**
     * The key of an image, chosen here and named after its content: a corrected image gets a new name, so no
     * browser or CDN copy of the old one can be shown for it, and an unchanged one keeps its own.
     */
    static String imageKey(String folder, FestivalBanner banner, String language, String shape, byte[] image) {
        return folder + "/" + banner.season() + "-" + banner.year() + "-" + language + "-" + shape + "-"
            + sha256(image).substring(0, HASH_LENGTH) + "." + FestivalBannerFeed.imageExtension(image);
    }

    /**
     * What is published: empty when nothing ever was. A manifest that cannot be read or understood FAILS rather
     * than passing for an empty one — a publish starting from "nothing" would drop every other festival.
     */
    static Future<List<FestivalBanner>> readManifest(BannerFiles files, String folder) {
        return files.read(manifestKey(folder)).compose(text -> {
            if (text == null)
                return Future.succeededFuture(List.of());
            ReadOnlyAstObject json = AST.parseObjectSilently(text, "json");
            List<FestivalBanner> banners = json != null && json.get("banners") instanceof ReadOnlyAstArray array
                ? FestivalBanner.fromAst(array) : null;
            return banners == null || !namesOnlyImagesOf(folder, banners) ? Future.failedFuture(MANIFEST + " could not be understood")
                : Future.succeededFuture(banners);
        });
    }

    /** Whether every image is one {@link #imageKey} could have named: the home page is sent nowhere else. */
    private static boolean namesOnlyImagesOf(String folder, List<FestivalBanner> banners) {
        return banners.stream().flatMap(banner -> banner.images().values().stream()).flatMap(byShape -> byShape.values().stream())
            .allMatch(key -> key.startsWith(folder + "/") && IMAGE_NAME.matcher(key.substring(folder.length() + 1)).matches());
    }

    static Future<Void> writeManifest(BannerFiles files, String folder, List<FestivalBanner> banners) {
        return files.write(manifestKey(folder), manifestJson(banners).getBytes(StandardCharsets.UTF_8));
    }

    static String manifestJson(List<FestivalBanner> banners) {
        return AST.formatObject(AST.createObject().set("banners", FestivalBanner.toAst(banners)), "json");
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // mandated by the JDK; unreachable
        }
    }

    /** Through a temporary file, which is what the storage client sends. */
    private static Future<Void> upload(BunnyStorageClient.Zone zone, String key, byte[] content) {
        Promise<Void> promise = Promise.promise();
        VertxInstance.getVertx().executeBlocking(() -> {
            Path file = Files.createTempFile("kbs-festival-banner", null);
            Files.write(file, content);
            return file;
        }, false).onFailure(promise::fail).onSuccess(file -> {
            Future<Void> upload;
            try {
                upload = BunnyStorageClient.upload(zone, key, file.toFile(), sha256(content).toUpperCase(Locale.ROOT));
            } catch (RuntimeException e) {
                upload = Future.failedFuture(e); // or the import would never end, and no other could start
            }
            upload.onComplete(ar -> {
                VertxInstance.getVertx().fileSystem().delete(file.toString());
                if (ar.succeeded())
                    promise.complete();
                else
                    promise.fail(ar.cause());
            });
        });
        return promise.future();
    }

    private static BunnyStorageClient.Zone zone() {
        Config config = null;
        try {
            config = ConfigLoader.getRootConfig().childConfigAt(CONFIG_PATH);
        } catch (RuntimeException e) {
            // No configuration at all: the same as none for this zone
        }
        String name = setting(config, "storageZoneName"), password = setting(config, "storagePassword"),
            pullZone = setting(config, "pullZoneName"), region = setting(config, "storageRegion");
        if (name == null || password == null || pullZone == null)
            return null;
        // Frankfurt, the default region, has no prefix (BunnyImageProvider.getStorageApiEndpoint)
        String host = region == null || "de".equalsIgnoreCase(region) ? "storage.bunnycdn.com"
            : region.toLowerCase(Locale.ROOT) + ".storage.bunnycdn.com";
        String cdnHost = pullZone + ".b-cdn.net";
        return new BunnyStorageClient.Zone(name, password, host, cdnHost, List.of(cdnHost));
    }

    /** A setting, or null when it is blank or a placeholder nothing filled in ({@code ${{ … }}}). */
    private static String setting(Config config, String key) {
        String value = config == null ? null : config.getString(key);
        return value == null || value.isBlank() || value.contains("${{") ? null : value.trim();
    }
}
