package one.modality.base.server.services.dataclassification;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * What the database holds, per table and per column: whether it is personal, whether it is special
 * category, whether it is a secret, and what the staging anonymiser does to it.
 *
 * <h3>Why four axes and not one</h3>
 *
 * <p>The declaration used to exist only as an INSERT inside {@code scripts/gdpr-anonymise/10-anon-helpers.sql},
 * which runs in exactly one circumstance: a staging refresh. Nothing else could read it — not this server,
 * not the DQL→SQL compiler, and no {@code GRANT} could be derived from it.
 *
 * <p>And its verbs answer a different question. {@code anonymised} / {@code truncated} / {@code kept} /
 * {@code not-pii} say what the anonymiser DOES, which is neither "is this personal" nor "is this a secret".
 * Two rows settle it: {@code person.city_name} is {@code kept} — the bucket is large — and is still the city
 * of an identified person; {@code gateway_parameter.value} is {@code kept} too, and {@code ClientReadSecrets}
 * denies that whole table to clients because provider credentials live in it. Same verb, opposite answers.
 *
 * <h3>UNDECIDED is not NO</h3>
 *
 * <p><b>There is deliberately no {@code boolean isPersonal(...)}.</b> Most rows carry {@link Answer#UNDECIDED}
 * on at least one axis, because the file was bootstrapped from the anonymiser's verbs and only the axis it
 * could derive mechanically was filled in. A boolean accessor would have to fold UNDECIDED into one of the
 * two answers at every call site, silently and differently each time, and the direction it would fold is the
 * dangerous one: treating "nobody has decided" as "not personal" is how a disclosure gate ends up open on the
 * columns nobody got round to reviewing. So every caller sees the third answer and has to say what it does
 * about it.
 *
 * <p>{@link Answer#UNCLASSIFIED} is the fourth, and it is a different fact: the file has no row at all,
 * which for a column means a migration added it without updating the classification. Worth telling apart
 * from UNDECIDED when reporting, even though both mean "do not rely on this".
 *
 * <h3>Where it is read from</h3>
 *
 * <p>The resource sits in this class's own package, so it resolves the same way in a fat jar and in an IDE
 * run — the reason {@code ModalityDbMigrationScriptsProvider} gives for keeping its scripts beside itself.
 * This is a server module and the file must stay out of the client bundles: it names every column holding a
 * credential or special-category data, which is the last thing to serve to a browser.
 *
 * @author Claude Code
 */
public final class DataClassification {

    /** An axis's value for one column. NO is a decision; UNDECIDED and UNCLASSIFIED are the absence of one. */
    public enum Answer {
        YES,
        NO,
        /** {@code REVIEW} in the file: the row exists and nobody has decided. It never means NO. */
        UNDECIDED,
        /** No row at all — for a column, usually a migration that did not update the classification. */
        UNCLASSIFIED,
        /**
         * {@code art10} in the file, and only on the special-category axis: criminal-offence data (UK GDPR
         * Article 10). Not Article 9 special category, but at least as restricted, so a caller asking "is this
         * special-category" must treat it as a yes — it is kept distinct because its lawful basis is not.
         * Any other axis carrying it is a parse error.
         */
        ARTICLE_10
    }

    /**
     * What the staging anonymiser does to a column. The only axis that is complete for every row.
     *
     * <p>{@link #UNLISTED} is {@code unlisted} in the file: a row that exists so the column is classified on
     * the other three axes, but that the anonymiser's manifest never carried and the generator does not emit.
     * It is not a decision about anonymisation — the anonymiser's own check 3 decides what must be listed.
     */
    public enum Disposition { ANONYMISED, TRUNCATED, KEPT, NOT_PII, UNLISTED, UNCLASSIFIED }

    /** One row of the file. */
    public record Row(String table, String column, Answer personal, Answer specialCategory, Answer secret,
                      Disposition disposition, String reason) {}

    private static final String RESOURCE = "classification.tsv";
    /** The column value standing for "every column of this table", as the anonymiser's manifest spells it. */
    private static final String WHOLE_TABLE = "*";

    private static Map<String, Row> rows; // "table.column", lazily loaded

    private DataClassification() {}

    public static Answer personal(String table, String column) {
        Row row = lookup(table, column);
        return row == null ? Answer.UNCLASSIFIED : row.personal();
    }

    public static Answer specialCategory(String table, String column) {
        Row row = lookup(table, column);
        return row == null ? Answer.UNCLASSIFIED : row.specialCategory();
    }

    public static Answer secret(String table, String column) {
        Row row = lookup(table, column);
        return row == null ? Answer.UNCLASSIFIED : row.secret();
    }

    public static Disposition disposition(String table, String column) {
        Row row = lookup(table, column);
        return row == null ? Disposition.UNCLASSIFIED : row.disposition();
    }

    /** The row that governs this column, or null when nothing in the file covers it. */
    public static Row lookup(String table, String column) {
        Map<String, Row> all = all();
        String t = normalise(table);
        // A column row wins over its table's whole-table row, which is the precedence the anonymiser's
        // manifest uses: ('mail','*') says what happens to the table, and a row naming one of its columns
        // overrides it for that column alone.
        Row exact = all.get(t + "." + normalise(column));
        return exact != null ? exact : all.get(t + "." + WHOLE_TABLE);
    }

    /** Every row, keyed {@code table.column}. Loaded once, on first use rather than at boot. */
    public static synchronized Map<String, Row> all() {
        if (rows == null)
            rows = load();
        return rows;
    }

    private static Map<String, Row> load() {
        Map<String, Row> map = new HashMap<>();
        try (InputStream is = DataClassification.class.getResourceAsStream(RESOURCE)) {
            if (is == null)
                throw new IllegalStateException(RESOURCE + " is not on the classpath beside "
                    + DataClassification.class.getName());
            BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                // "--" is a SQL comment the generator emits verbatim into the INSERT, "#" a note to whoever
                // reads this file, and both carry reasoning that no per-row reason column could hold. Neither
                // is data here.
                if (line.isBlank() || line.startsWith("--") || line.startsWith("#"))
                    continue;
                String[] f = line.split("\t", -1);
                if (f.length < 6)
                    throw new IllegalStateException(RESOURCE + " line " + lineNumber + " has " + f.length
                        + " fields, expected at least 6: " + line);
                Row row = new Row(normalise(f[0]), normalise(f[1]), answer(f[2], lineNumber),
                    specialCategory(f[3], lineNumber), answer(f[4], lineNumber), disposition(f[5], lineNumber),
                    f.length > 6 ? f[6] : "");
                map.put(row.table() + "." + row.column(), row);
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not read " + RESOURCE, e);
        }
        return Collections.unmodifiableMap(map);
    }

    // An unrecognised token throws rather than defaulting. A typo that quietly became NO would be a column
    // declared safe by a spelling mistake, and this file exists precisely so that nothing is answered by
    // accident.
    private static Answer answer(String token, int lineNumber) {
        switch (token.trim()) {
            case "yes": return Answer.YES;
            case "no": return Answer.NO;
            case "REVIEW": return Answer.UNDECIDED;
            default: throw new IllegalStateException(RESOURCE + " line " + lineNumber
                + ": expected yes, no or REVIEW, got '" + token + "'");
        }
    }

    private static Answer specialCategory(String token, int lineNumber) {
        return "art10".equals(token.trim()) ? Answer.ARTICLE_10 : answer(token, lineNumber);
    }

    private static Disposition disposition(String token, int lineNumber) {
        switch (token.trim()) {
            case "anonymised": return Disposition.ANONYMISED;
            case "truncated": return Disposition.TRUNCATED;
            case "kept": return Disposition.KEPT;
            case "not-pii": return Disposition.NOT_PII;
            case "unlisted": return Disposition.UNLISTED;
            default: throw new IllegalStateException(RESOURCE + " line " + lineNumber
                + ": unknown anonymiser disposition '" + token + "'");
        }
    }

    private static String normalise(String name) {
        return name == null ? "" : name.trim().toLowerCase();
    }
}
