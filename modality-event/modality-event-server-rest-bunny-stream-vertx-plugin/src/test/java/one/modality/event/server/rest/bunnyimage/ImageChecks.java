package one.modality.event.server.rest.bunnyimage;

import dev.webfx.platform.async.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.Router;
import one.modality.event.server.rest.bunnyimage.ImageAuthority.Caller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Checks for the image endpoints: where each purpose writes, who may write or remove what, how a ticket is spent,
 * which bytes count as an image, and the upload route on a real Vert.x router.
 *
 * <p>No test framework, as the audio checks beside this explain. Run by {@code scripts/checks/bunny-audio/run.sh}.
 */
public class ImageChecks {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    // ---- fakes -------------------------------------------------------------------------------------------

    /** Event 10 and series 20 and building 30 belong to organisation 1; event 11 to organisation 2. */
    static final ImageAuthority.Rows ROWS = new ImageAuthority.Rows() {
        public Future<Object> eventOrganization(long id) { return owner(Map.of(10L, 1, 11L, 2), id); }
        public Future<Object> seriesOrganization(long id) { return owner(Map.of(20L, 1), id); }
        public Future<Object> buildingOrganization(long id) { return owner(Map.of(30L, 1), id); }
        public Future<Object> conversationMember(long id) { return owner(Map.of(40L, 500, 41L, 501), id); }
        public Future<Object> personAccount(long id) { return owner(Map.of(500L, 900, 502L, 900, 501L, 901), id); }
    };

    static Future<Object> owner(Map<Long, Integer> owners, long id) {
        return Future.succeededFuture(owners.get(id));
    }

    /** Grants as "route@organisation" or "route@organisation/event"; "route@*" is a grant held somewhere. */
    static ImageAuthority.Doors doors(String... grants) {
        Set<String> held = new HashSet<>(List.of(grants));
        return new ImageAuthority.Doors() {
            public Future<Boolean> mayReach(Caller caller, String route, Object organizationId, Object eventId) {
                return Future.succeededFuture(held.contains(route + "@" + organizationId)
                    || eventId != null && held.contains(route + "@" + organizationId + "/" + eventId));
            }
            public Future<Boolean> mayReachAnywhere(Caller caller, String route) {
                return Future.succeededFuture(held.stream().anyMatch(grant -> grant.startsWith(route + "@")));
            }
        };
    }

    static final Caller STAFF = new Caller(null, 700, 700, 950);
    static final Caller MEMBER = new Caller(null, null, 500, 900);
    static final Caller NOBODY = new Caller(null, null, null, null);

    static boolean allows(ImagePurpose purpose, long target, Long event, boolean upload, Caller caller, String... grants) {
        return Boolean.TRUE.equals(ImageAuthority.allows(purpose, target, event, upload, caller, ROWS, doors(grants)).result());
    }

    static String failure(Future<String> future) {
        return future.failed() ? future.cause().getMessage() : null;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("ImageChecks");
        keys();
        sniffer();
        tickets();
        authority();
        bus();
        route();
        System.out.println(pass + " passed, " + fail + " failed");
        // Always: a succeeded future of the WebFX kind leaves a non-daemon scheduler thread behind, and the
        // run would otherwise print its result and never end.
        System.exit(fail > 0 ? 1 : 0);
    }

    static void keys() {
        check("each purpose writes where its images already are",
            ImagePurpose.EVENT_IMAGE.newKey(42).equals("events/event-42.png")
                && ImagePurpose.EVENT_AV_COVER.newKey(42).equals("events/audio-video-covers/event-42-cover.png")
                && ImagePurpose.EVENT_POSTER.newKey(42).equals("events/player-posters/event-42.jpg")
                && ImagePurpose.SERIES_IMAGE.newKey(7).equals("series/series-7.png")
                && ImagePurpose.BUILDING_IMAGE.newKey(3).equals("buildings/building-3.png"));
        String pass1 = ImagePurpose.PASS_IMAGE.newKey(5), pass2 = ImagePurpose.PASS_IMAGE.newKey(5);
        check("a pass picture gets a new name per upload, under its organisation",
            pass1.matches("passes/org-5/[0-9a-f-]{36}\\.png") && !pass1.equals(pass2));
        check("a chat picture gets a new name per upload, under its conversation",
            ImagePurpose.CHAT_IMAGE.newKey(9).matches("chats/9/img-[0-9a-f-]{36}\\.png"));
        for (ImagePurpose purpose : ImagePurpose.values())
            check(purpose.code + ": the key ends in the purpose's one format, never .svg",
                purpose.newKey(1).endsWith("." + purpose.format) && List.of("png", "jpg").contains(purpose.format));
        check("nothing uploads a profile picture", !ImagePurpose.PERSON_PICTURE.uploadable);
        check("an unknown purpose is no purpose", ImagePurpose.of("persons") == null && ImagePurpose.of(null) == null);

        check("removing an event's cover reaches the three extensions it may be stored under",
            ImagePurpose.EVENT_IMAGE.removableKeys(42, null).equals(List.of("events/event-42.png", "events/event-42.jpg", "events/event-42.webp")));
        check("a key the caller names is ignored where the row decides the key",
            ImagePurpose.BUILDING_IMAGE.removableKeys(3, "persons/person-1.png").equals(List.of("buildings/building-3.png")));
        check("a pass picture is removable under its own organisation", ImagePurpose.PASS_IMAGE.removableKeys(5, pass1).equals(List.of(pass1)));
        check("and not under another", ImagePurpose.PASS_IMAGE.removableKeys(6, pass1).isEmpty());
        check("a pass picture from before the organisation was in the name is accepted",
            ImagePurpose.PASS_IMAGE.removableKeys(5, "passes/123e4567-e89b-12d3-a456-426614174000.png").size() == 1);
        for (String foreign : new String[] { null, "", "persons/person-1.png", "events/event-1.png", "passes/../events/event-1.png",
            "passes/org-5/../../events/event-1.png", "passes/org-5/x.png", pass1 + "/x", "x" + pass1, pass1.replace(".png", ".svg") })
            check("a pass removal does not reach " + foreign, ImagePurpose.PASS_IMAGE.removableKeys(5, foreign).isEmpty());
        check("nothing removes a chat picture", ImagePurpose.CHAT_IMAGE.removableKeys(9, ImagePurpose.CHAT_IMAGE.newKey(9)).isEmpty());
    }

    static void sniffer() {
        byte[] png = { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0 };
        byte[] jpg = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0, 0, 0 };
        check("PNG bytes are png", "png".equals(ImageFileSniffer.detect(png, png.length)));
        check("JPEG bytes are jpg", "jpg".equals(ImageFileSniffer.detect(jpg, jpg.length)));
        for (String other : new String[] { "<svg xmlns=\"http://www.w3.org/2000/svg\">", "<?xml version=\"1.0\"?><svg>",
            "<html><script>", "GIF89a......", "RIFF....WEBP", "%PDF-1.7 ...", "MZ.........", "" })
            check("not an image here: " + (other.isEmpty() ? "(empty)" : other.substring(0, Math.min(12, other.length()))),
                ImageFileSniffer.detect(other.getBytes(), other.length()) == null);
        check("a truncated PNG signature is not a PNG", ImageFileSniffer.detect(png, 7) == null);
    }

    static void tickets() {
        ImageUploadTickets.clear();
        Instant start = Instant.parse("2026-12-15T10:00:00Z");
        ImageUploadTickets.useClock(Clock.fixed(start, ZoneOffset.UTC));
        String a = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 3, "buildings/building-3.png");
        String b = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 3, "buildings/building-3.png");
        check("a ticket is 256 random bits, different each time", a.length() == 43 && !a.equals(b));
        ImageUploadTickets.Ticket spent = ImageUploadTickets.consume(a);
        check("a ticket carries its key", spent != null && spent.key().equals("buildings/building-3.png"));
        check("and is spent on first use", ImageUploadTickets.consume(a) == null);
        check("an unknown or missing ticket is nothing", ImageUploadTickets.consume("nope") == null && ImageUploadTickets.consume(null) == null);
        ImageUploadTickets.useClock(Clock.fixed(start.plus(ImageUploadTickets.LIFETIME), ZoneOffset.UTC));
        check("a ticket lapses", ImageUploadTickets.consume(b) == null);
        ImageUploadTickets.clear();
        boolean allIssued = true;
        for (int i = 0; i < ImageUploadTickets.MAX_LIVE; i++)
            allIssued &= ImageUploadTickets.issue(ImagePurpose.CHAT_IMAGE, 1, "k") != null;
        check("the server holds a bounded number of unspent tickets", allIssued && ImageUploadTickets.issue(ImagePurpose.CHAT_IMAGE, 1, "k") == null);
        ImageUploadTickets.useClock(Clock.fixed(start.plus(ImageUploadTickets.LIFETIME.multipliedBy(3)), ZoneOffset.UTC));
        check("and lapsed ones make room again", ImageUploadTickets.issue(ImagePurpose.CHAT_IMAGE, 1, "k") != null);
        ImageUploadTickets.clear();
        ImageUploadTickets.useClock(Clock.systemUTC());
    }

    static void authority() {
        for (ImagePurpose purpose : ImagePurpose.values()) {
            check(purpose.code + ": a caller with no session is refused, upload and removal",
                !allows(purpose, 10, null, true, NOBODY, "/recurring-events@1", "/medias@1", "/rooms-setup@1", "/registration@10", "/support-chats@1")
                    && !allows(purpose, 10, null, false, NOBODY, "/recurring-events@1", "/medias@1", "/rooms-setup@1", "/registration@10", "/support-chats@1"));
            check(purpose.code + ": staff holding no grant are refused", !allows(purpose, 10, null, true, STAFF) && !allows(purpose, 10, null, false, STAFF));
        }
        check("an event's cover: /recurring-events at the event's organisation", allows(ImagePurpose.EVENT_IMAGE, 10, null, true, STAFF, "/recurring-events@1"));
        check("or /program", allows(ImagePurpose.EVENT_IMAGE, 10, null, false, STAFF, "/program@1"));
        check("or a grant for that one event", allows(ImagePurpose.EVENT_IMAGE, 10, null, true, STAFF, "/program@1/10"));
        check("not a grant held at another organisation", !allows(ImagePurpose.EVENT_IMAGE, 11, null, true, STAFF, "/recurring-events@1", "/program@1"));
        check("not a grant for another event", !allows(ImagePurpose.EVENT_IMAGE, 10, null, true, STAFF, "/program@1/12"));
        check("not /medias, which edits no cover", !allows(ImagePurpose.EVENT_IMAGE, 10, null, true, STAFF, "/medias@1"));
        check("not an event that does not exist", !allows(ImagePurpose.EVENT_IMAGE, 99, null, true, STAFF, "/recurring-events@1"));
        check("not a member, whatever they are", !allows(ImagePurpose.EVENT_IMAGE, 10, null, true, MEMBER, "/recurring-events@1"));
        check("the audio/video copy: also /medias", allows(ImagePurpose.EVENT_AV_COVER, 10, null, true, STAFF, "/medias@1"));
        check("the player poster: /medias", allows(ImagePurpose.EVENT_POSTER, 10, null, true, STAFF, "/medias@1")
            && !allows(ImagePurpose.EVENT_POSTER, 10, null, true, STAFF, "/program@1"));
        check("a series' cover: /recurring-events at the series' organisation", allows(ImagePurpose.SERIES_IMAGE, 20, null, true, STAFF, "/recurring-events@1")
            && !allows(ImagePurpose.SERIES_IMAGE, 20, null, true, STAFF, "/recurring-events@2") && !allows(ImagePurpose.SERIES_IMAGE, 21, null, true, STAFF, "/recurring-events@1"));
        check("a building's image: /rooms-setup at its site's organisation", allows(ImagePurpose.BUILDING_IMAGE, 30, null, false, STAFF, "/rooms-setup@1")
            && !allows(ImagePurpose.BUILDING_IMAGE, 30, null, false, STAFF, "/rooms-setup@2") && !allows(ImagePurpose.BUILDING_IMAGE, 31, null, false, STAFF, "/rooms-setup@1"));
        check("a pass picture: /registration at the organisation named", allows(ImagePurpose.PASS_IMAGE, 1, null, true, STAFF, "/registration@1")
            && !allows(ImagePurpose.PASS_IMAGE, 2, null, true, STAFF, "/registration@1"));
        check("or for one of its events", allows(ImagePurpose.PASS_IMAGE, 1, 10L, true, STAFF, "/registration@1/10"));
        check("not by naming an event of another organisation", !allows(ImagePurpose.PASS_IMAGE, 1, 11L, true, STAFF, "/registration@1/11", "/registration@2/11"));
        check("a chat picture: the conversation's own member", allows(ImagePurpose.CHAT_IMAGE, 40, null, true, MEMBER));
        check("not somebody else's conversation, nor one that does not exist", !allows(ImagePurpose.CHAT_IMAGE, 41, null, true, MEMBER) && !allows(ImagePurpose.CHAT_IMAGE, 49, null, true, MEMBER));
        check("staff who may reach /support-chats", allows(ImagePurpose.CHAT_IMAGE, 41, null, true, STAFF, "/support-chats@1"));
        check("nobody removes a chat picture", !allows(ImagePurpose.CHAT_IMAGE, 40, null, false, MEMBER) && !allows(ImagePurpose.CHAT_IMAGE, 40, null, false, STAFF, "/support-chats@1"));
        check("a profile picture is removed by its own account: the member, or another person of the account",
            allows(ImagePurpose.PERSON_PICTURE, 500, null, false, MEMBER) && allows(ImagePurpose.PERSON_PICTURE, 502, null, false, MEMBER));
        check("not another account's, nor a person that does not exist", !allows(ImagePurpose.PERSON_PICTURE, 501, null, false, MEMBER) && !allows(ImagePurpose.PERSON_PICTURE, 599, null, false, MEMBER));
        check("and nobody uploads one", !allows(ImagePurpose.PERSON_PICTURE, 500, null, true, MEMBER));
        check("an id that is no row id is refused before any lookup", !allows(ImagePurpose.EVENT_IMAGE, 0, null, true, STAFF, "/program@1") && !allows(ImagePurpose.EVENT_IMAGE, -10, null, true, STAFF, "/program@1"));
    }

    static void bus() {
        ImageUploadTickets.clear();
        String refusal = failure(ImageBus.refused());
        ImageAuthority.Doors rooms = doors("/rooms-setup@1", "/registration@1");
        Future<String> prepared = ImageBus.prepareUpload(new Object[] { "building-image", 30 }, STAFF, ROWS, rooms);
        check("an allowed caller gets a ticket and the key the server chose",
            prepared.succeeded() && prepared.result().matches("\\{\"ticket\":\"[A-Za-z0-9_-]{43}\",\"key\":\"buildings/building-30\\.png\"\\}"));
        check("the id may arrive as a number, its digits, or a whole double",
            ImageBus.prepareUpload(new Object[] { "building-image", "30" }, STAFF, ROWS, rooms).succeeded()
                && ImageBus.prepareUpload(new Object[] { "building-image", 30.0 }, STAFF, ROWS, rooms).succeeded());
        // ReadOnlyAstArray, the form a browser's array arrives in, is an Iterable<Object>: a list stands in for it.
        check("the argument is read as the bus decodes a browser's array, not only as a Java array",
            ImageBus.prepareUpload(List.of("building-image", 30), STAFF, ROWS, rooms).succeeded()
                && dev.webfx.platform.ast.ReadOnlyAstArray.class.getInterfaces().length > 0
                && Iterable.class.isAssignableFrom(dev.webfx.platform.ast.ReadOnlyAstArray.class));
        check("and a removal sent that way is judged, not waved through",
            refusal.equals(failure(ImageBus.delete(List.of("pass-image", 2, "passes/org-2/123e4567-e89b-12d3-a456-426614174000.png"), STAFF, ROWS, rooms, ImageBus.CLOUD_IMAGES))));
        check("an id no int4 column can hold is no id: 2^32 + 7 would look up row 7 and name another key",
            ImageBus.id(4294967303L) == null && ImageBus.id("4294967303") == null && ImageBus.id(4294967303d) == null
                && ImageBus.id(2147483648L) == null && Long.valueOf(2147483647L).equals(ImageBus.id(2147483647L))
                && refusal.equals(failure(ImageBus.prepareUpload(new Object[] { "building-image", 4294967326L }, STAFF, ROWS, rooms))));
        check("a session that may only read changes nothing here: a support view, a device login",
            Caller.writesAsItself(new one.modality.crm.shared.services.authn.ModalityUserPrincipal(500, 900, null, false))
                && !Caller.writesAsItself(new one.modality.crm.shared.services.authn.ModalityUserPrincipal(500, 900, 700, false))
                && !Caller.writesAsItself(one.modality.crm.shared.services.authn.ModalityUserPrincipal.forDeviceLogin(700, 950))
                && !Caller.writesAsItself(null) && !Caller.writesAsItself("someone"));
        for (Object[] bad : new Object[][] { { "building-image" }, { "building-image", null }, { "building-image", "30; drop" }, { "building-image", 30.5 },
            { "building-image", -30 }, { "buildings", 30 }, { null, 30 }, { "building-image", 31 }, { "pass-image", 1, "x" }, { "person-picture", 500 }, {} })
            check("refused, in the same words whatever the reason: " + java.util.Arrays.toString(bad),
                refusal.equals(failure(ImageBus.prepareUpload(bad, STAFF, ROWS, rooms))));
        check("a refused request left no ticket behind", ImageUploadTickets.issue(ImagePurpose.CHAT_IMAGE, 1, "k") != null);
        ImageUploadTickets.clear();

        // THE FAKE ZONE NO LONGER ANSWERS QUESTIONS, because the real one answered this one wrongly. Until
        // 2026-12-15 this seam had an exists(key) that these checks backed with a map -- it told the truth, every
        // assertion passed, and the removal was a no-op in production: against Bunny that probe answers false for
        // keys that are plainly there, so the delete it guarded never ran. Measured on staging that day, with
        // four series covers rendering in the back office while the server reported every one of them absent.
        // A seam that cannot be asked cannot be wrong about the answer.
        Map<String, Boolean> zone = new HashMap<>(Map.of("buildings/building-30.png", true, "events/event-10.jpg", true, "persons/person-501.png", true));
        List<String> deleted = new ArrayList<>();
        ImageBus.Storage storage = key -> { deleted.add(key); zone.remove(key); return Future.succeededFuture(); };
        Future<String> removed = ImageBus.delete(new Object[] { "building-image", 30 }, STAFF, ROWS, rooms, storage);
        check("a removal reaches the zone", removed.succeeded() && removed.result().equals("{\"deleted\":true}") && deleted.equals(List.of("buildings/building-30.png")));
        removed = ImageBus.delete(new Object[] { "building-image", 30 }, STAFF, ROWS, rooms, storage);
        check("and reaches it again for a key that is already gone, rather than deciding for itself that it is",
              removed.succeeded() && removed.result().equals("{\"deleted\":true}") && deleted.size() == 2);
        removed = ImageBus.delete(new Object[] { "event-image", 10 }, STAFF, ROWS, doors("/program@1"), storage);
        check("an event's cover is removed under every extension it could be held as, the right one among them",
              removed.succeeded() && deleted.contains("events/event-10.jpg") && !zone.containsKey("events/event-10.jpg")
                  && deleted.size() == 5);
        check("a removal the caller may not make reaches nothing",
            refusal.equals(failure(ImageBus.delete(new Object[] { "person-picture", 501 }, MEMBER, ROWS, doors(), storage)))
                && refusal.equals(failure(ImageBus.delete(new Object[] { "pass-image", 1, "persons/person-501.png" }, STAFF, ROWS, rooms, storage)))
                && refusal.equals(failure(ImageBus.delete(new Object[] { "building-image", 30 }, MEMBER, ROWS, rooms, storage)))
                && deleted.size() == 5 && zone.containsKey("persons/person-501.png"));
        check("a pass removal names its event after the key, and the event must be the organisation's",
            ImageBus.delete(new Object[] { "pass-image", 1, "passes/org-1/223e4567-e89b-12d3-a456-426614174000.png", 10 }, STAFF, ROWS, doors("/registration@1/10"), storage).succeeded()
                && refusal.equals(failure(ImageBus.delete(new Object[] { "pass-image", 1, "passes/org-1/223e4567-e89b-12d3-a456-426614174000.png", 11 }, STAFF, ROWS, doors("/registration@1/11", "/registration@2/11"), storage)))
                && refusal.equals(failure(ImageBus.delete(new Object[] { "pass-image", 1, 10 }, STAFF, ROWS, rooms, storage))));
        check("a pass picture is removed by the key the server gave, for its organisation",
            ImageBus.delete(new Object[] { "pass-image", 1, "passes/org-1/123e4567-e89b-12d3-a456-426614174000.png" }, STAFF, ROWS, rooms, storage).succeeded()
                && refusal.equals(failure(ImageBus.delete(new Object[] { "pass-image", 1, "passes/org-2/123e4567-e89b-12d3-a456-426614174000.png" }, STAFF, ROWS, rooms, storage))));
    }

    static void route() throws Exception {
        ImageUploadTickets.clear();
        Vertx vertx = Vertx.vertx();
        try {
            Router router = Router.router(vertx);
            Path uploads = Files.createTempDirectory("kbs-image-route-check");
            List<String> stored = new ArrayList<>();
            boolean built;
            try {
                BunnyImageRestService.registerRoutes(router, uploads, (ticket, file, format) -> {
                    stored.add(ticket.key() + " as " + format + " (" + file.toFile().length() + " bytes)");
                    return Future.succeededFuture();
                });
                built = true;
            } catch (Throwable t) {
                System.out.println("    " + t);
                built = false;
            }
            check("Vert.x accepts the upload routes", built);
            if (!built)
                return;
            HttpServer server = vertx.createHttpServer().requestHandler(router).listen(0).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            HttpClient client = vertx.createHttpClient();
            int port = server.actualPort();
            byte[] png = { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4 };
            byte[] jpg = { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4 };

            String[] noTicket = post(client, port, null, form(png), null, "");
            check("no ticket: 401 image.ticket, before the body is read", "401".equals(noTicket[0]) && noTicket[1].contains("image.ticket") && isEmpty(uploads));
            check("a made-up ticket: 401", "401".equals(post(client, port, "A".repeat(43), form(png), null, "")[0]));

            HttpClient oneOff = vertx.createHttpClient();
            check("a declared length over the limit: 413, ticket or not",
                "413".equals(post(oneOff, port, null, null, String.valueOf(BunnyImageRestService.MAX_BYTES * 2), "")[0]));
            oneOff.close();

            String ticket = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 30, "buildings/building-30.png");
            String[] ok = post(client, port, ticket, form(png), null, "?id=persons/person-1.png&overwrite=false");
            check("a live ticket and PNG bytes: 200 with the ticket's key", "200".equals(ok[0]) && ok[1].equals("{\"key\":\"buildings/building-30.png\"}"));
            check("stored at the ticket's key, whatever the request's own parameters say",
                stored.size() == 1 && stored.get(0).startsWith("buildings/building-30.png as png (12 bytes)"));
            check("the same ticket a second time: 401", "401".equals(post(client, port, ticket, form(png), null, "")[0]) && stored.size() == 1);

            ticket = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 30, "buildings/building-30.png");
            String[] wrong = post(client, port, ticket, form("<svg xmlns=\"http://www.w3.org/2000/svg\"><script/></svg>".getBytes()), null, "");
            check("an SVG sent as image/png: 415, nothing stored", "415".equals(wrong[0]) && wrong[1].contains("image.unsupportedType") && stored.size() == 1);
            ticket = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 30, "buildings/building-30.png");
            check("a JPEG where the key is .png: 415", "415".equals(post(client, port, ticket, form(jpg), null, "")[0]) && stored.size() == 1);
            ticket = ImageUploadTickets.issue(ImagePurpose.EVENT_POSTER, 10, "events/player-posters/event-10.jpg");
            check("a JPEG for a poster: 200", "200".equals(post(client, port, ticket, form(jpg), null, "")[0]) && stored.size() == 2);
            ticket = ImageUploadTickets.issue(ImagePurpose.BUILDING_IMAGE, 30, "buildings/building-30.png");
            String[] noFile = post(client, port, ticket, "--B\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\ny\r\n--B--\r\n".getBytes(), null, "");
            check("a ticket and no file: 400 image.noFile", "400".equals(noFile[0]) && noFile[1].contains("image.noFile"));
            check("GET is not served by this route (405)", "405".equals(String.valueOf(client.request(new RequestOptions().setMethod(HttpMethod.GET).setHost("localhost").setPort(port)
                .setURI(BunnyImageRestService.UPLOAD_PATH)).compose(r -> r.send()).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).statusCode())));
            server.close();
        } finally {
            ImageUploadTickets.clear();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static byte[] form(byte[] file) {
        Buffer buffer = Buffer.buffer("--B\r\nContent-Disposition: form-data; name=\"file\"; filename=\"x.png\"\r\nContent-Type: image/png\r\n\r\n");
        buffer.appendBytes(file).appendString("\r\n--B--\r\n");
        return buffer.getBytes();
    }

    private static String[] post(HttpClient client, int port, String ticket, byte[] body, String declaredLength, String query) throws Exception {
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST).setHost("localhost").setPort(port)
            .setURI(BunnyImageRestService.UPLOAD_PATH + query).putHeader("Content-Type", "multipart/form-data; boundary=B");
        if (ticket != null)
            options.putHeader(BunnyImageRestService.TICKET_HEADER, ticket);
        if (declaredLength != null)
            options.putHeader("Content-Length", declaredLength);
        return client.request(options)
            .compose(request -> declaredLength != null ? request.send() : request.send(Buffer.buffer(body)))
            .compose(response -> response.body().map(b -> new String[] { String.valueOf(response.statusCode()), b.toString() }))
            .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static boolean isEmpty(Path folder) throws Exception {
        try (var files = Files.list(folder)) {
            return files.findAny().isEmpty();
        }
    }
}
