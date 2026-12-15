package one.modality.event.server.rest.bunnyimage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What an uploaded file IS, from its first bytes — never from its name or the content type the browser sent,
 * both of which are the caller's to choose ({@code AudioFileSniffer} does the same for recordings).
 *
 * <p>PNG and JPEG only: every client re-encodes to one of them before sending. SVG has no signature here on
 * purpose — it is a document that runs script when opened from the CDN.
 */
final class ImageFileSniffer {

    private ImageFileSniffer() {
    }

    private static final int[] PNG = { 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A };

    /** The format of the file at {@code path}: {@code "png"}, {@code "jpg"}, or null when it is neither. */
    static String detect(Path path) throws IOException {
        byte[] head = new byte[PNG.length];
        int read;
        try (InputStream in = Files.newInputStream(path)) {
            read = in.readNBytes(head, 0, head.length);
        }
        return detect(head, read);
    }

    static String detect(byte[] head, int length) {
        if (length >= PNG.length) {
            boolean png = true;
            for (int i = 0; i < PNG.length && png; i++)
                png = (head[i] & 0xFF) == PNG[i];
            if (png)
                return "png";
        }
        if (length >= 3 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF)
            return "jpg";
        return null;
    }
}
