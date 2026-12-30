package one.modality.event.server.rest.festivalbanners;

import dev.webfx.platform.ast.AST;
import dev.webfx.platform.ast.AstArray;
import dev.webfx.platform.ast.AstObject;
import dev.webfx.platform.ast.ReadOnlyAstArray;
import dev.webfx.platform.ast.ReadOnlyAstObject;
import dev.webfx.platform.util.Numbers;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One festival's banner: which festival, its dates, the day the home page starts showing it, and its images by
 * language and shape. The rules and the JSON, with no I/O ({@code FestivalBannersCheck}).
 *
 * <p>The same record is what the feed offers (images are addresses on the feed's site, {@code showFrom} null) and
 * what is published (images are keys in the storage zone).
 *
 * @param season    {@code spring}, {@code summer} or {@code fall}
 * @param startDate ISO day, or null when the feed gives none
 * @param showFrom  ISO day the home page switches to this banner, or null for an offer of the feed
 * @param images    language → shape ({@link #WIDE}, {@link #SQUARE}) → address or key
 */
record FestivalBanner(String season, int year, String startDate, String endDate, String showFrom,
                      Map<String, Map<String, String>> images) {

    static final List<String> SEASONS = List.of("spring", "summer", "fall");
    /** The front office's languages, English first: it is what the others fall back to. */
    static final List<String> LANGUAGES = List.of("en", "fr", "de", "es", "pt", "zh", "vi");
    static final String WIDE = "wide", SQUARE = "square";
    static final List<String> SHAPES = List.of(WIDE, SQUARE);
    /** Longer than any festival; what it catches is a mistyped month or year. */
    static final int MAX_DAYS = 60;
    /** How many years of one festival are kept: the one shown, and up to two waiting for their day. */
    static final int KEPT_YEARS = 3;

    boolean sameFestival(FestivalBanner other) {
        return other != null && season.equals(other.season) && year == other.year;
    }

    /** Whether both English images are there, which every other language falls back to. */
    boolean hasFallbackImages() {
        Map<String, String> english = images.get("en");
        return english != null && SHAPES.stream().allMatch(english::containsKey);
    }

    FestivalBanner withImages(Map<String, Map<String, String>> otherImages) {
        return new FestivalBanner(season, year, startDate, endDate, showFrom, otherImages);
    }

    /** Whether this may be published: a known festival, real dates in its year and in order, and a day to show it. */
    boolean isPublishable() {
        LocalDate start = day(startDate), end = day(endDate), from = day(showFrom);
        return SEASONS.contains(season) && start != null && end != null && from != null && start.getYear() == year
            && !end.isBefore(start) && ChronoUnit.DAYS.between(start, end) <= MAX_DAYS;
    }

    /** An ISO day, or null for anything else. */
    static LocalDate day(String iso) {
        if (iso == null || iso.length() != 10)
            return null;
        try {
            return LocalDate.parse(iso);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * {@code published} with {@code changes} in place of the same festivals, in season then year order, keeping the
     * {@link #KEPT_YEARS} latest years of each season.
     */
    static List<FestivalBanner> merge(List<FestivalBanner> published, List<FestivalBanner> changes) {
        List<FestivalBanner> all = new ArrayList<>(changes);
        published.stream().filter(p -> changes.stream().noneMatch(p::sameFestival)).forEach(all::add);
        List<FestivalBanner> kept = new ArrayList<>();
        for (String season : SEASONS)
            all.stream().filter(b -> b.season.equals(season))
                .sorted(Comparator.comparingInt(FestivalBanner::year).reversed()).limit(KEPT_YEARS)
                .sorted(Comparator.comparingInt(FestivalBanner::year)).forEach(kept::add);
        return kept;
    }

    // --- JSON ---

    static AstArray toAst(List<FestivalBanner> banners) {
        AstArray array = AST.createArray();
        for (FestivalBanner banner : banners) {
            AstObject images = AST.createObject();
            banner.images.forEach((language, byShape) -> {
                AstObject shapes = AST.createObject();
                byShape.forEach(shapes::set);
                images.set(language, shapes);
            });
            AstObject json = AST.createObject()
                .set("season", banner.season)
                .set("year", banner.year)
                .set("startDate", banner.startDate)
                .set("endDate", banner.endDate)
                .set("showFrom", banner.showFrom)
                .set("images", images);
            array.push(json);
        }
        return array;
    }

    /** Reads what {@link #toAst} wrote, or a publish request (which names no images); null when it is neither. */
    static List<FestivalBanner> fromAst(ReadOnlyAstArray array) {
        if (array == null)
            return null;
        List<FestivalBanner> banners = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            ReadOnlyAstObject json = array.getElement(i) instanceof ReadOnlyAstObject o ? o : null;
            Integer year = json == null ? null : Numbers.toInteger(json.get("year"));
            if (year == null || !SEASONS.contains(string(json, "season")))
                return null;
            banners.add(new FestivalBanner(string(json, "season"), year, string(json, "startDate"),
                string(json, "endDate"), string(json, "showFrom"), images(json.get("images"))));
        }
        return banners;
    }

    private static Map<String, Map<String, String>> images(Object value) {
        Map<String, Map<String, String>> images = new LinkedHashMap<>();
        if (value instanceof ReadOnlyAstObject json)
            for (String language : LANGUAGES)
                if (json.get(language) instanceof ReadOnlyAstObject byShape)
                    for (String shape : SHAPES)
                        if (string(byShape, shape) != null)
                            images.computeIfAbsent(language, l -> new LinkedHashMap<>()).put(shape, string(byShape, shape));
        return images;
    }

    static String string(ReadOnlyAstObject json, String key) {
        return json.get(key) instanceof String s && !s.isBlank() ? s : null;
    }
}
