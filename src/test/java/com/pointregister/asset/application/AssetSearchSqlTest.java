package com.pointregister.asset.application;

import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.domain.FieldType;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The search SQL: what each filter adds, and that nothing a client sends is ever part of the SQL text. */
class AssetSearchSqlTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    UUID org = UUID.randomUUID();
    Map<String, AssetSearchSql.Field> fields = Map.of("brand", AssetSearchSql.Field.of(FieldType.TEXT),
            "seats", AssetSearchSql.Field.of(FieldType.INTEGER), "bought", AssetSearchSql.Field.of(FieldType.DATE),
            "working", AssetSearchSql.Field.of(FieldType.BOOLEAN),
            "material", new AssetSearchSql.Field(FieldType.SELECT, List.of("Wood", "Metal", "Plastic")),
            "uses", new AssetSearchSql.Field(FieldType.MULTI_SELECT, List.of("Exams", "Sports", "Assembly")));

    AssetSearchSql.Context all() {
        return new AssetSearchSql.Context(org, null, null, null, null, null, null, null, fields);
    }

    static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    static AssetFilter filter(String q, List<Asset.Status> statuses, Map<String, JsonNode> attributes) {
        return new AssetFilter(q, "education", null, null, null, null, statuses, null, null, null, null, null, null, null, attributes);
    }

    @Test
    void anEmptyFilterIsTheOrganisationsLiveAssetsNewestFirst() {
        AssetSearchSql.Query q = AssetSearchSql.build(AssetFilter.none(), all(), null, false);
        assertThat(q.sql()).isEqualTo("SELECT a.id FROM asset a WHERE a.organisation_id = :org AND a.deleted_at IS NULL"
                + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') ORDER BY a.created_at DESC, a.id DESC");
        assertThat(q.params()).containsExactly(Map.entry("org", org));
    }

    @Test
    void reachIsAlwaysApplied() {
        UUID b = UUID.randomUUID();
        AssetSearchSql.Query limited = AssetSearchSql.build(AssetFilter.none(),
                new AssetSearchSql.Context(org, List.of(b), null, null, null, null, null, null, null), null, false);
        assertThat(limited.sql()).contains("a.branch_id IN (:reach)");
        assertThat(limited.params().get("reach")).isEqualTo(List.of(b));
        // no reachable branch: a placeholder that matches nothing, never an empty IN ()
        AssetSearchSql.Query none = AssetSearchSql.build(AssetFilter.none(),
                new AssetSearchSql.Context(org, List.of(), null, null, null, null, null, null, null), null, false);
        assertThat(none.params().get("reach")).isEqualTo(List.of(new UUID(0, 0)));
    }

    @Test
    void aMemberLimitedToSomeSectorsSeesOnlyThose() {
        AssetSearchSql.Query limited = AssetSearchSql.build(AssetFilter.none(),
                new AssetSearchSql.Context(org, null, List.of("EDUCATION"), null, null, null, null, null, null), null, false);
        assertThat(limited.sql()).contains("a.sector_code IN (:sectors)");
        assertThat(limited.params().get("sectors")).isEqualTo(List.of("EDUCATION"));
        // no sector at all: a placeholder that matches nothing
        AssetSearchSql.Query none = AssetSearchSql.build(AssetFilter.none(),
                new AssetSearchSql.Context(org, null, List.of(), null, null, null, null, null, null), null, false);
        assertThat(none.params().get("sectors")).isEqualTo(List.of(""));
        // every sector: no condition
        assertThat(AssetSearchSql.build(AssetFilter.none(), all(), null, false).sql()).doesNotContain("sector_code IN");
    }

    @Test
    void nothingTheClientSendsIsWrittenIntoTheSql() {
        String nasty = "x' OR 1=1; DROP TABLE asset; --";
        AssetFilter f = filter(nasty, List.of(Asset.Status.IN_USE),
                Map.of("brand", json("\"" + nasty.replace("'", "\\u0027") + "\""), "material", json("[\"Wood\"]")));
        AssetSearchSql.Query q = AssetSearchSql.build(f, all(), "name", true);
        assertThat(q.sql()).doesNotContain("DROP", "Wood", "1=1", "brand", "material", "IN_USE", "EDUCATION");
        assertThat(q.params().values()).contains("brand", "material", "EDUCATION", List.of("IN_USE"));
        // keys that are not fields of the sector are refused, whatever they hold
        assertThatThrownBy(() -> AssetSearchSql.build(filter(null, null, Map.of("brand' OR 1=1 --", json("\"x\""))), all(), null, false))
                .isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "FIELD_UNKNOWN");
        // and the sort only from the fixed list
        assertThatThrownBy(() -> AssetSearchSql.build(AssetFilter.none(), all(), "name; DROP TABLE asset", false))
                .hasFieldOrPropertyWithValue("details", "FILTER_INVALID");
    }

    @Test
    void textIsMatchedLiterally() {
        AssetSearchSql.Query q = AssetSearchSql.build(filter("50%_off\\", null, null), all(), null, false);
        assertThat(q.params().get("q")).isEqualTo("%50\\%\\_off\\\\%");
        assertThat(q.sql()).contains("a.name ILIKE :q ESCAPE '\\'", "a.code ILIKE :q", "a.tag_code ILIKE :q", "a.description ILIKE :q");
        assertThatThrownBy(() -> AssetSearchSql.build(filter("x".repeat(101), null, null), all(), null, false))
                .hasFieldOrPropertyWithValue("details", "FILTER_INVALID");
    }

    @Test
    void textSearchesRankTheBestMatchFirst() {
        AssetSearchSql.Query q = AssetSearchSql.build(filter("Dell laptop", null, null), all(), null, false);
        // several words: each may start any word of the name or description, as a prefix query of letters and digits only
        assertThat(q.params()).containsEntry("words", "dell:* & laptop:*").containsEntry("exact", "Dell laptop")
                .containsEntry("prefix", "Dell laptop%");
        assertThat(q.sql()).contains("@@ to_tsquery('simple', :words)")
                .contains("ORDER BY CASE WHEN upper(a.code) = upper(:exact)")
                .contains("ts_rank(" + AssetSearchSql.DOCUMENT + ", to_tsquery('simple', :words)) DESC, a.created_at DESC, a.id DESC");
        // one word is matched as text, and ranked by an exact or starting code or name
        AssetSearchSql.Query one = AssetSearchSql.build(filter("DSK-1", null, null), all(), null, false);
        assertThat(one.params()).doesNotContainKey("words");
        assertThat(one.sql()).doesNotContain("ts_rank").contains("THEN 1 ELSE 2 END, a.created_at DESC");
        // a sort asked for wins; relevance without text is the default order
        assertThat(AssetSearchSql.build(filter("DSK", null, null), all(), "name", false).sql()).endsWith("ORDER BY a.name ASC NULLS LAST, a.id");
        assertThat(AssetSearchSql.build(filter(null, null, null), all(), "relevance", false).sql()).endsWith("ORDER BY a.created_at DESC, a.id DESC");
        assertThat(AssetSearch.sorts()).contains("relevance", "name");
    }

    @Test
    void prefixQueriesCarryNoQuerySyntax() {
        assertThat(AssetSearchSql.prefixQuery("o'brien & | ! :* (x)")).isEqualTo("o:* & brien:* & x:*");
        assertThat(AssetSearchSql.prefixQuery("Écran  42")).isEqualTo("écran:* & 42:*");
        assertThat(AssetSearchSql.prefixQuery("laptop")).isNull();
        assertThat(AssetSearchSql.prefixQuery("!!")).isNull();
    }

    @Test
    void subtreesRangesAndFlags() {
        UUID locBranch = UUID.randomUUID();
        AssetFilter f = new AssetFilter(null, null, null, null, null, UUID.randomUUID(), null, List.of(Asset.Condition.POOR),
                LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31), new BigDecimal("100"), null, false, true, null);
        AssetSearchSql.Query q = AssetSearchSql.build(f,
                new AssetSearchSql.Context(org, null, null, "b1.b2", "c3", "EDUCATION", locBranch, "l1.l4", fields), "acquisitionCost", false);
        assertThat(q.sql()).contains(
                "ac.path <@ CAST(:catPath AS ltree)", "b.path <@ CAST(:branchPath AS ltree)", "l.path <@ CAST(:locPath AS ltree)",
                "a.custodian_membership_id = :custodian", "a.current_condition IN (:conditions)",
                "a.acquisition_date >= :acquiredFrom", "a.acquisition_date <= :acquiredTo", "a.acquisition_cost >= :costMin",
                "a.code IS NULL", "AND EXISTS (SELECT 1 FROM media m", "ORDER BY a.acquisition_cost ASC NULLS LAST, a.id");
        assertThat(q.sql()).doesNotContain("costMax");
        assertThat(q.params()).containsEntry("catPath", "c3").containsEntry("locBranch", locBranch).containsEntry("conditions", List.of("POOR"));

        AssetFilter backwards = new AssetFilter(null, null, null, null, null, null, null, null,
                LocalDate.of(2025, 1, 1), LocalDate.of(2024, 1, 1), null, null, null, null, null);
        assertThatThrownBy(() -> AssetSearchSql.build(backwards, all(), null, false)).hasFieldOrPropertyWithValue("details", "FILTER_INVALID");
    }

    @Test
    void eachFieldTypeTakesItsOwnShape() {
        Map<String, JsonNode> a = new LinkedHashMap<>();
        a.put("brand", json("\"Dell\""));
        a.put("seats", json("{\"min\": 2, \"max\": 4}"));
        a.put("bought", json("{\"min\": \"2023-01-01\"}"));
        a.put("working", json("true"));
        a.put("material", json("[\"Wood\", \"Metal\"]"));
        a.put("uses", json("[\"Exams\"]"));
        AssetSearchSql.Query q = AssetSearchSql.build(filter(null, null, a), all(), null, false);
        String sql = q.sql();
        // keys sorted: bought, brand, material, seats, uses, working -> k0..k5
        assertThat(q.params()).containsEntry("k0", "bought").containsEntry("k1", "brand").containsEntry("k3", "seats");
        assertThat(sql).contains("a.attributes ->> :k0 >= :v0", "(a.attributes ->> :k1) ILIKE :v1",
                "a.attributes ->> :k2 IN (:v2)", "jsonb_typeof(a.attributes -> :k3) = 'number'", "CAST(a.attributes ->> :k3 AS numeric)",
                ">= :v3", "<= :w3", "jsonb_exists_any(a.attributes -> :k4, CAST(ARRAY[:v4] AS text[]))",
                "a.attributes -> :k5 = CAST(:v5 AS jsonb)");
        assertThat(q.params()).containsEntry("v0", "2023-01-01").containsEntry("v1", "%Dell%").containsEntry("v2", List.of("Wood", "Metal"))
                .containsEntry("v3", new BigDecimal("2")).containsEntry("w3", new BigDecimal("4")).containsEntry("v5", "true");

        assertShape("seats", "\"lots\"");
        assertShape("seats", "{}");
        assertShape("bought", "{\"min\": \"last year\"}");
        assertShape("working", "\"yes\"");
        assertShape("material", "[]");
        assertShape("material", "[1, 2]");
        assertShape("brand", "\"\"");
    }

    @Test
    void fieldsNeedTheSector() {
        AssetSearchSql.Context noFields = new AssetSearchSql.Context(org, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> AssetSearchSql.build(filter(null, null, Map.of("brand", json("\"Dell\""))), noFields, null, false))
                .hasFieldOrPropertyWithValue("details", "SECTOR_REQUIRED");
        Map<String, JsonNode> many = new HashMap<>();
        for (int i = 0; i < 11; i++) many.put("brand" + i, json("\"x\""));
        assertThatThrownBy(() -> AssetSearchSql.build(filter(null, null, many), all(), null, false))
                .hasFieldOrPropertyWithValue("details", "FILTER_INVALID");
    }

    @Test
    void optionsAreMatchedAsTheFieldSpellsThemAndUnknownOnesRefused() {
        AssetSearchSql.Query q = AssetSearchSql.build(filter(null, null, Map.of("material", json("[\" wood \", \"METAL\", \"Wood\"]"))),
                all(), null, false);
        assertThat(q.params().get("v0")).isEqualTo(List.of("Wood", "Metal"));
        assertShape("material", "[\"Gold\"]");
        assertShape("uses", "[\"exams\", \"Swimming\"]");
    }

    @Test
    void emptyEntriesInListsAreIgnored() {
        List<Asset.Status> withNull = new ArrayList<>();
        withNull.add(null);
        withNull.add(Asset.Status.MISSING);
        AssetSearchSql.Query q = AssetSearchSql.build(filter(null, withNull, null), all(), null, false);
        assertThat(q.params().get("statuses")).isEqualTo(List.of("MISSING"));
        List<Asset.Status> onlyNull = new ArrayList<>();
        onlyNull.add(null);
        assertThat(AssetSearchSql.build(filter(null, onlyNull, null), all(), null, false).sql()).doesNotContain("a.status IN");
        // with no status asked for, disposed assets stay archived; asked for, they are found
        assertThat(AssetSearchSql.build(filter(null, null, null), all(), null, false).sql()).contains("a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')");
        assertThat(AssetSearchSql.build(filter(null, List.of(Asset.Status.DISPOSED), null), all(), null, false).sql())
                .doesNotContain("NOT IN ('DISPOSED'").contains("a.status IN");
    }

    private void assertShape(String key, String value) {
        assertThatThrownBy(() -> AssetSearchSql.build(filter(null, null, Map.of(key, json(value))), all(), null, false))
                .as(key + " = " + value).hasFieldOrPropertyWithValue("details", "FILTER_INVALID");
    }
}
