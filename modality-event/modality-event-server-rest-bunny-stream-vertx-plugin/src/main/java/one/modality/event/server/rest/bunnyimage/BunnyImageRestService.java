package one.modality.event.server.rest.bunnyimage;

import dev.webfx.platform.async.Future;
import dev.webfx.platform.boot.spi.ApplicationModuleBooter;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.file.spi.impl.jre.JreFile;
import dev.webfx.platform.util.Numbers;
import dev.webfx.platform.util.vertx.VertxInstance;
import dev.webfx.stack.cloud.image.CloudImageService;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.FileUpload;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * {@code POST /rest/cloud-image/upload}: one image, to the key its ticket names.
 *
 * <p>A multipart form with one file, and the {@value #TICKET_HEADER} header. The ticket is the whole of the
 * authorisation: {@link PrepareImageUploadEndpoint} issued it, on the bus, to a caller who may write THAT row's
 * image, and it names the storage key. The request has no parameter that could change where the bytes land, and
 * none that says whether to overwrite: a ticket for a row's image replaces that image, and a ticket for a pass
 * or chat picture names a key nothing else has.
 *
 * <p>Turned away before the body is read when the declared length is over {@link #MAX_BYTES} or the ticket is
 * not live — and the ticket is spent right there, so one ticket admits one body. Then the bytes must BE the
 * format the key ends in ({@link ImageFileSniffer}). Replies are JSON: {@code 200 {"key": …}}, or an error status
 * with {@code {"error": "<code>"}}.
 *
 * <p>It replaces {@code /rest/images/upload} (webfx-stack's {@code ServerRestCloudImageService}), which asked
 * for no caller, let the request name the key, and inspected nothing. That route and {@code /rest/images/delete}
 * are still registered, for clients loaded before this one shipped; they are to be removed once production no
 * longer serves any.
 *
 * @author Claude Code
 */
public final class BunnyImageRestService implements ApplicationModuleBooter {

    static final String UPLOAD_PATH = "/rest/cloud-image/upload";
    /** The same header the audio upload reads. Mirrored in the React client's {@code UPLOAD_TICKET_HEADER}. */
    static final String TICKET_HEADER = "X-KBS-Upload-Ticket";
    /** What the old route allowed through Vert.x's default body limit; clients resize well under it. */
    static final long MAX_BYTES = 10L * 1024 * 1024;
    private static final long FORM_OVERHEAD_BYTES = 16 * 1024;
    private static final String TICKET_KEY = "kbs.image.ticket";

    static final String BAD_TICKET = "image.ticket";
    static final String TOO_LARGE = "image.tooLarge";
    static final String NO_FILE = "image.noFile";
    static final String UNSUPPORTED_TYPE = "image.unsupportedType";
    static final String FAILED = "image.failed";

    @Override
    public String getModuleName() {
        return "kbs-server-bunnyimage-plugin";
    }

    @Override
    public int getBootLevel() {
        return COMMUNICATION_REGISTER_BOOT_LEVEL;
    }

    @Override
    public void bootModule() {
        // Permanent try/catch, for the reason BunnyAudioRestService gives: a throw here would fail the verticle
        // silently and leave the server without its HTTP port.
        try {
            Path uploads = Path.of(System.getProperty("java.io.tmpdir"), "kbs-image-uploads");
            Files.createDirectories(uploads);
            registerRoutes(VertxInstance.getHttpRouter(), uploads, BunnyImageRestService::storeInCloud);
            Console.log("[BUNNY-IMAGE] REST route registered: " + UPLOAD_PATH + " (uploads in " + uploads + ")");
        } catch (Throwable t) {
            System.err.println("[BUNNY-IMAGE] bootModule FAILED: " + t);
            t.printStackTrace(System.err);
            Console.error("[BUNNY-IMAGE] bootModule FAILED", t);
            throw new RuntimeException(t);
        }
    }

    /** Sends a checked file to its key; behind a seam so the route can be checked without a storage zone. */
    interface Store {
        Future<Void> store(ImageUploadTickets.Ticket ticket, Path file, String format);
    }

    /**
     * Two routes, in this order: Vert.x refuses a BodyHandler placed after an ordinary handler on ONE route, at
     * boot, so the admission check is a route of its own ahead of the one that reads the body.
     */
    static void registerRoutes(Router router, Path uploads, Store store) {
        router.post(UPLOAD_PATH).handler(BunnyImageRestService::admit);
        router.post(UPLOAD_PATH)
            .handler(BodyHandler.create()
                .setBodyLimit(MAX_BYTES + FORM_OVERHEAD_BYTES)
                .setHandleFileUploads(true)
                .setUploadsDirectory(uploads.toString())
                .setDeleteUploadedFilesOnEnd(true))
            .handler(ctx -> handleUpload(ctx, store));
    }

    /** Before the body: a plausible length and a live ticket, spent here, or the request goes no further. */
    private static void admit(RoutingContext ctx) {
        Long declared = Numbers.toLong(ctx.request().getHeader("Content-Length"));
        if (declared != null && declared > MAX_BYTES + FORM_OVERHEAD_BYTES) {
            sendError(ctx, 413, TOO_LARGE);
            return;
        }
        ImageUploadTickets.Ticket ticket = ImageUploadTickets.consume(ctx.request().getHeader(TICKET_HEADER));
        if (ticket == null) {
            sendError(ctx, 401, BAD_TICKET);
            return;
        }
        ctx.put(TICKET_KEY, ticket);
        ctx.next();
    }

    private static void handleUpload(RoutingContext ctx, Store store) {
        ImageUploadTickets.Ticket ticket = ctx.get(TICKET_KEY);
        if (ticket == null) {
            sendError(ctx, 401, BAD_TICKET);
            return;
        }
        List<FileUpload> files = ctx.fileUploads();
        if (files == null || files.size() != 1 || files.get(0).size() <= 0) {
            sendError(ctx, 400, NO_FILE);
            return;
        }
        FileUpload upload = files.get(0);
        if (upload.size() > MAX_BYTES) {
            sendError(ctx, 413, TOO_LARGE);
            return;
        }
        Path file = Path.of(upload.uploadedFileName());
        VertxInstance.getVertx().executeBlocking(() -> ImageFileSniffer.detect(file), false).onComplete(ar -> {
            if (ar.failed()) {
                Console.error("[BUNNY-IMAGE] could not read the uploaded file", ar.cause());
                sendError(ctx, 500, FAILED);
            } else if (!ticket.purpose().format.equals(ar.result())) {
                sendError(ctx, 415, UNSUPPORTED_TYPE);
            } else {
                store.store(ticket, file, ar.result())
                    .onSuccess(done -> sendJson(ctx, 200, "{\"key\":\"" + ticket.key() + "\"}"))
                    .onFailure(err -> {
                        Console.error("[BUNNY-IMAGE] upload to " + ticket.key() + " failed", err);
                        sendError(ctx, 502, FAILED);
                    });
            }
        });
    }

    /**
     * To the storage zone, at the ticket's key. An event's cover is then the only one: covers stored under
     * another extension before uploads were always PNG would otherwise still be found first by a reader
     * probing the extensions, or linger after the event's cover is removed.
     */
    private static Future<Void> storeInCloud(ImageUploadTickets.Ticket ticket, Path file, String format) {
        String mimeType = "jpg".equals(format) ? "image/jpeg" : "image/png";
        Future<Void> stored = CloudImageService.upload(new JreFile(file.toFile(), mimeType), ticket.key(), true);
        if (ticket.purpose() != ImagePurpose.EVENT_IMAGE)
            return stored;
        List<String> others = ImagePurpose.EVENT_IMAGE.removableKeys(ticket.targetId(), null).stream()
            .filter(key -> !key.equals(ticket.key())).toList();
        return stored.compose(done -> ImageBus.deleteAll(others, 0, false, ImageBus.CLOUD_IMAGES)
            .recover(err -> {
                Console.error("[BUNNY-IMAGE] could not remove the older covers of " + ticket.key(), err);
                return Future.succeededFuture(false); // the new cover is stored; say so
            }).mapEmpty());
    }

    private static void sendJson(RoutingContext ctx, int status, String body) {
        HttpServerResponse response = ctx.response();
        if (response.ended())
            return;
        response.putHeader("Content-Type", "application/json; charset=utf-8");
        response.putHeader("Cache-Control", "no-store");
        response.setStatusCode(status).end(body);
    }

    private static void sendError(RoutingContext ctx, int status, String code) {
        sendJson(ctx, status, "{\"error\":\"" + code + "\"}"); // codes are constants: nothing to escape
    }
}
