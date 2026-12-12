package com.pointregister.catalogue.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The checks on the wording the platform console edits, and the wording V93 seeds. No Spring, no database. */
class WordingRulesTest {

    @Test
    void aTitleAndADescriptionAreTrimmedAndBounded() {
        assertThat(WordingRules.title("  Fuel log ")).isEqualTo("Fuel log");
        assertThat(WordingRules.title("x".repeat(80))).hasSize(80);
        assertThat(code(() -> WordingRules.title("x".repeat(81)))).isEqualTo("TITLE_INVALID");
        assertThat(code(() -> WordingRules.title("   "))).isEqualTo("TITLE_INVALID");
        assertThat(code(() -> WordingRules.title(null))).isEqualTo("TITLE_INVALID");
        assertThat(WordingRules.description("x".repeat(300))).hasSize(300);
        assertThat(code(() -> WordingRules.description("x".repeat(301)))).isEqualTo("DESCRIPTION_INVALID");
        assertThat(code(() -> WordingRules.description(""))).isEqualTo("DESCRIPTION_INVALID");
        // a control character would reach PostgreSQL (NUL: a 500), so it is refused here
        assertThat(code(() -> WordingRules.title("Fuel\u0000log"))).isEqualTo("TITLE_INVALID");
        assertThat(code(() -> WordingRules.value("sectors.intro", "Line\none"))).isEqualTo("VALUE_INVALID");
    }

    @Test
    void aHeadingIsShortAndOtherTextsLonger() {
        assertThat(WordingRules.maxFor("sectors.eyebrow")).isEqualTo(80);
        assertThat(WordingRules.maxFor("sectors.title")).isEqualTo(80);
        assertThat(WordingRules.maxFor("sectors.intro")).isEqualTo(400);
        assertThat(code(() -> WordingRules.value("sectors.title", "x".repeat(81)))).isEqualTo("VALUE_INVALID");
        assertThat(WordingRules.value("sectors.intro", "x".repeat(400))).hasSize(400);
        assertThat(code(() -> WordingRules.value("sectors.intro", "x".repeat(401)))).isEqualTo("VALUE_INVALID");
        assertThat(code(() -> WordingRules.value("sectors.intro", " "))).isEqualTo("VALUE_INVALID");
    }

    @Test
    void codesAndKeysAreNormalisedAsThePathNamesThem() {
        assertThat(WordingRules.code(" pupil_loans ")).isEqualTo("PUPIL_LOANS");
        assertThat(WordingRules.key(" Sectors.Title ")).isEqualTo("sectors.title");
    }

    @Test
    void theVersionReadMustBeSentAndCurrent() {
        WordingRules.version(3L, 3);
        ApiError missing = error(() -> WordingRules.version(null, 3));
        assertThat(missing.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missing.getDetails()).isEqualTo("VERSION_REQUIRED");
        ApiError stale = error(() -> WordingRules.version(2L, 3));
        assertThat(stale.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.getDetails()).isEqualTo("VERSION_CONFLICT");
    }

    @Test
    void theOrderKeepsTheCurrentOneWhenNotSent() {
        assertThat(WordingRules.sortOrder(null, 40)).isEqualTo(40);
        assertThat(WordingRules.sortOrder(0, 40)).isZero();
        assertThat(code(() -> WordingRules.sortOrder(-1, 40))).isEqualTo("SORT_ORDER_INVALID");
    }

    @Test
    void theAuditNamesOnlyWhatChanged() {
        Map<String, Object> d = PlatformWordingService.changes("code", "MAP", "Map", "Map of sites", "Same.", "Same.", 10, 10, true, false);
        assertThat(d).containsOnlyKeys("code", "title", "active");
        assertThat(d.get("title")).isEqualTo(Map.of("from", "Map", "to", "Map of sites"));
        assertThat(d.get("active")).isEqualTo(Map.of("from", true, "to", false));
    }

    @Test
    void everyKnownFeatureIsSeededWithWordingThatPassesTheChecks() throws Exception {
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V93__sector_feature_wording.sql"));
        Matcher m = Pattern.compile("^    \\('([A-Z_]+)', '((?:[^']|'')*)', '((?:[^']|'')*)', (\\d+)\\)[,;]$", Pattern.MULTILINE).matcher(sql);
        Set<String> seeded = new HashSet<>();
        while (m.find()) {
            seeded.add(m.group(1));
            WordingRules.title(m.group(2).replace("''", "'"));
            WordingRules.description(m.group(3).replace("''", "'"));
        }
        assertThat(seeded).isEqualTo(SectorFeatures.KNOWN);
    }

    private static String code(Runnable r) {
        return error(r).getDetails();
    }

    private static ApiError error(Runnable r) {
        try {
            r.run();
        } catch (ApiError e) {
            return e;
        }
        throw new AssertionError("no ApiError");
    }
}
