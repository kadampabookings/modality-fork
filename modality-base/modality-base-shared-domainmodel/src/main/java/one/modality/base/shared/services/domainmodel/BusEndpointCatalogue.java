package one.modality.base.shared.services.domainmodel;

import dev.webfx.platform.resource.Resource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What each bus endpoint IS, as declared in {@code bus-endpoint-catalogue.tsv}.
 *
 * <h3>Why a declaration beside a registry</h3>
 *
 * <p>The server already knows which endpoints it registered: {@code BusCallModuleBooter} keeps the list,
 * and that list is the authority on what this process answers. What it cannot know is what any of them is
 * FOR — whether a successful call changes stored data, and which kind of caller the operation was written
 * for. Those are judgements, and this file is where they are written down.
 *
 * <p>The two are meant to be joined, not merged. An address the server registers with no row here is
 * reported as UNDECLARED rather than dropped: a catalogue that quietly omitted what it had no row for
 * would be a map with the uncomfortable parts erased, and the uncomfortable parts are the ones an
 * operator is looking for. {@code scripts/ci/check-endpoint-catalogue.py} is the other half — it fails
 * when an endpoint in the source has no row, so the gap cannot grow quietly either.
 *
 * <h3>It says what is MEANT, not what is enforced</h3>
 *
 * <p>The {@code audience} column is a declaration in the sense {@link DomainClassVisibility} uses the word:
 * what the operation is supposed to be reachable by. The endpoint's own guard is what actually refuses.
 * Keeping them apart is the point — the day the two disagree, that is a finding, and a file that derived
 * its column from the guard could never report it. The sibling file's header records what the other way
 * costs: it carried a column copied from an enforcing list, drifted from it in silence, and was deleted.
 *
 * <h3>Read through {@link Resource}, and fail closed</h3>
 *
 * <p>For the reasons {@link DomainClassVisibility} gives at length: the resource is read from other
 * modules, {@code ClassLoader.getResourceAsStream} does not see into a named module under JPMS, and a
 * missing declaration must break the boot rather than quietly answer "nothing is declared" — which here
 * would mean a catalogue reporting all 97 operations as unclassified.
 *
 * @author Claude Code
 */
public final class BusEndpointCatalogue {

    private static final String RESOURCE =
        "one/modality/base/shared/domainmodel/bus-endpoint-catalogue.tsv";

    /** A row that nobody has worked out yet, in the audience and kind columns alike. */
    public static final String UNCLASSIFIED = "?";

    /** What one row says about one address. A blank summary is normal on an unclassified row. */
    public record Entry(String address, String audience, String kind, String summary) {
        public boolean classified() {
            return !UNCLASSIFIED.equals(audience);
        }
    }

    private static Map<String, Entry> entries;
    private static String text;

    private BusEndpointCatalogue() {}

    /** The declaration's own text, so there is one path to the bytes and no second answer. */
    public static synchronized String text() {
        if (text == null) {
            text = Resource.getText(RESOURCE);
            if (text == null || text.isBlank())
                throw new IllegalStateException(
                    "The bus endpoint catalogue is missing or empty: no resource '" + RESOURCE
                    + "'. It is packaged with modality-base-shared-domainmodel, so this is a broken"
                    + " build rather than a missing file.");
        }
        return text;
    }

    /** Every declared address, in the file's order. */
    public static synchronized Map<String, Entry> entries() {
        if (entries == null) {
            Map<String, Entry> read = new LinkedHashMap<>();
            for (String line : text().split("\n")) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#"))
                    continue;
                String[] columns = line.split("\t", -1);
                if (columns.length < 3 || "address".equals(columns[0]))
                    continue;
                read.put(columns[0], new Entry(columns[0], columns[1].strip(), columns[2].strip(),
                                               columns.length > 3 ? columns[3].strip() : ""));
            }
            if (read.isEmpty())
                throw new IllegalStateException(
                    "The bus endpoint catalogue parsed to no rows. The file is present, so this is a"
                    + " format change rather than a missing resource: the columns are"
                    + " address, audience, kind, summary, separated by tabs.");
            entries = Collections.unmodifiableMap(read);
        }
        return entries;
    }

    /** What is declared for one address, or null when nothing is. */
    public static Entry entryOf(String address) {
        return entries().get(address);
    }
}
