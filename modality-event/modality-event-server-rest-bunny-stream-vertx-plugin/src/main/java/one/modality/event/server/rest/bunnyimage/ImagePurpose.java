package one.modality.event.server.rest.bunnyimage;

import java.util.List;
import java.util.UUID;

/**
 * What an image in the storage zone is FOR. The purpose, with the id of the row the image belongs to, is all a
 * client says; where the bytes land follows from it here, on the server.
 *
 * <p>Until 2026-12-15 the client named the whole storage key ({@code /rest/images/upload?id=…}), so any caller —
 * no session was asked for — could overwrite or delete any image in the zone. The keys below are the ones those
 * clients built, kept so every image already stored is still found where it is.
 *
 * <p>Each purpose has ONE format: the key ends in it and {@link ImageFileSniffer} holds the bytes to it. No
 * purpose produces {@code .svg}, which a browser would run as a document.
 */
enum ImagePurpose {

    /** An event's cover: {@code events/event-<id>.png}. Older covers were stored as .jpg or .webp. */
    EVENT_IMAGE("event-image", "png", true),
    /** The copy of the cover the audio and video pages show: {@code events/audio-video-covers/event-<id>-cover.png}. */
    EVENT_AV_COVER("event-av-cover", "png", true),
    /** What the video player shows when nothing plays: {@code events/player-posters/event-<id>.jpg}. */
    EVENT_POSTER("event-poster", "jpg", true),
    /** A recurring series' cover: {@code series/series-<id>.png}. */
    SERIES_IMAGE("series-image", "png", true),
    /** {@code buildings/building-<id>.png}. */
    BUILDING_IMAGE("building-image", "png", true),
    /** A picture placed on a pass template: {@code passes/org-<organizationId>/<uuid>.png}, a new name per upload. */
    PASS_IMAGE("pass-image", "png", true),
    /** A picture sent in a support conversation: {@code chats/<conversationId>/img-<uuid>.png}, a new name per upload. */
    CHAT_IMAGE("chat-image", "png", true);

    /*
     * NO PERSON_PICTURE. A member's profile picture was persons/person-<id>.png, uploadable=false and removable by
     * the account it belonged to -- the one purpose kept for removal alone, so that pictures taken before the front
     * office dropped the upload could still be taken down. On 2026-12-15 the persons/ folder was removed from the
     * storage zone outright, as a GDPR decision: there is no longer a picture to remove, nor anywhere to put one.
     * The rule this follows is the project's own -- not collecting a class of personal data beats securing it -- so
     * do not restore the purpose to serve a picture; restore the folder's absence instead.
     */

    /** The extensions an event cover may be stored under; an upload writes the first and removes the others. */
    static final List<String> EVENT_IMAGE_EXTENSIONS = List.of("png", "jpg", "webp");

    final String code;
    final String format;
    final boolean uploadable;

    ImagePurpose(String code, String format, boolean uploadable) {
        this.code = code;
        this.format = format;
        this.uploadable = uploadable;
    }

    static ImagePurpose of(Object code) {
        for (ImagePurpose purpose : values())
            if (purpose.code.equals(code))
                return purpose;
        return null;
    }

    /** Whether each upload gets a name of its own, so the key of an existing image has to be told to remove it. */
    boolean namedPerUpload() {
        return this == PASS_IMAGE || this == CHAT_IMAGE;
    }

    /**
     * Whether anything removes an image of this purpose. A picture sent in a conversation is part of the thread
     * and no screen takes one back, so there is no way to ask.
     */
    boolean removable() {
        return this != CHAT_IMAGE;
    }

    /** Where an upload for this target lands. {@code targetId} has been checked to be a row id by then. */
    String newKey(long targetId) {
        return switch (this) {
            case EVENT_IMAGE -> "events/event-" + targetId + ".png";
            case EVENT_AV_COVER -> "events/audio-video-covers/event-" + targetId + "-cover.png";
            case EVENT_POSTER -> "events/player-posters/event-" + targetId + ".jpg";
            case SERIES_IMAGE -> "series/series-" + targetId + ".png";
            case BUILDING_IMAGE -> "buildings/building-" + targetId + ".png";
            case PASS_IMAGE -> "passes/org-" + targetId + "/" + UUID.randomUUID() + ".png";
            case CHAT_IMAGE -> "chats/" + targetId + "/img-" + UUID.randomUUID() + ".png";
        };
    }

    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    /**
     * The keys a removal for this target may touch; empty when there is nothing it may.
     *
     * <p>For a pass picture, whose name is random, {@code namedKey} is accepted only in the exact form this class
     * writes for THAT organisation: that is the ownership check. One exception, narrower than it looks: pictures
     * uploaded before 2026-12-15 are {@code passes/<uuid>.png}, with no organisation in the name. They are
     * accepted for any organisation whose pass designer the caller may use; the name is 122 random bits, so only
     * someone who can read a template holding it knows it.
     */
    List<String> removableKeys(long targetId, String namedKey) {
        if (!removable())
            return List.of();
        if (this == EVENT_IMAGE)
            return EVENT_IMAGE_EXTENSIONS.stream().map(ext -> "events/event-" + targetId + "." + ext).toList();
        if (this != PASS_IMAGE)
            return List.of(newKey(targetId));
        boolean own = namedKey != null && (namedKey.matches("passes/org-" + targetId + "/" + UUID_PATTERN + "\\.png")
            || namedKey.matches("passes/" + UUID_PATTERN + "\\.png"));
        return own ? List.of(namedKey) : List.of();
    }
}
