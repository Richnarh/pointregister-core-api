package com.pointregister.sync.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The sync rules that need no database. */
class SyncRulesTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final OffsetDateTime NOW = OffsetDateTime.of(2026, 11, 30, 12, 0, 0, 0, ZoneOffset.UTC);

    static void code(Runnable r, String code) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo(code));
    }

    // ---- cursors

    @Test
    void noCursorStartsFromTheBeginning() {
        assertThat(SyncRules.cursor(null)).isEqualTo(SyncRules.Cursor.START);
        assertThat(SyncRules.cursor(" ")).isEqualTo(SyncRules.Cursor.START);
        assertThat(SyncRules.cursor("0")).isEqualTo(SyncRules.Cursor.START);
    }

    @Test
    void aCursorRoundTrips() {
        SyncRules.Cursor c = new SyncRules.Cursor(918273, 42);
        assertThat(c.toString()).isEqualTo("918273.42");
        assertThat(SyncRules.cursor(c.toString())).isEqualTo(c);
    }

    @Test
    void aBrokenCursorIsRefused() {
        code(() -> SyncRules.cursor("abc"), "CURSOR_INVALID");
        code(() -> SyncRules.cursor("1.2.3"), "CURSOR_INVALID");
        code(() -> SyncRules.cursor("-1.2"), "CURSOR_INVALID");
        code(() -> SyncRules.cursor("99999999999999999999.1"), "CURSOR_INVALID");
    }

    @Test
    void aResetStaysPendingUntilTheDeviceAsksFromTheStart() {
        // the server's last answer was the start (a reset, or never synced): a later cursor means that answer was lost
        assertThat(SyncRules.resetPending("0.0")).isTrue();
        assertThat(SyncRules.resetPending(null)).isTrue();
        assertThat(SyncRules.resetPending("918273.42")).isFalse();
    }

    @Test
    void theLimitIsKeptInBounds() {
        assertThat(SyncRules.limit(null)).isEqualTo(500);
        assertThat(SyncRules.limit(0)).isEqualTo(1);
        assertThat(SyncRules.limit(5000)).isEqualTo(1000);
        assertThat(SyncRules.limit(200)).isEqualTo(200);
    }

    // ---- app versions

    @Test
    void appVersionsCompareByNumber() {
        assertThat(SyncRules.compareVersions("1.10.0", "1.9.9")).isPositive();
        assertThat(SyncRules.compareVersions("1.2", "1.2.0")).isZero();
        assertThat(SyncRules.compareVersions("2", "1.99.99")).isPositive();
        assertThat(SyncRules.compareVersions("1.4.2-beta", "1.4.2")).isZero();
        assertThat(SyncRules.compareVersions("1.4.2+77", "1.4.3")).isNegative();
    }

    @Test
    void anAppBelowTheMinimumMustUpgrade() {
        assertThat(SyncRules.belowMinimum("1.0.9", "1.1.0")).isTrue();
        assertThat(SyncRules.belowMinimum("1.1.0", "1.1.0")).isFalse();
        assertThat(SyncRules.belowMinimum("1.0.0", "")).isFalse();
    }

    @Test
    void onlyVersionsAreVersions() {
        assertThat(SyncRules.validVersion("1.4.2")).isTrue();
        assertThat(SyncRules.validVersion("3")).isTrue();
        assertThat(SyncRules.validVersion("v1.2")).isFalse();
        assertThat(SyncRules.validVersion("1..2")).isFalse();
        assertThat(SyncRules.validVersion(null)).isFalse();
    }

    // ---- device times

    @Test
    void deviceTimesUpTo24HoursAheadAreKept() {
        assertThat(SyncRules.occurredAt(null, NOW)).isEqualTo(NOW);
        assertThat(SyncRules.occurredAt(NOW.minusDays(9), NOW)).isEqualTo(NOW.minusDays(9));
        assertThat(SyncRules.occurredAt(NOW.plusHours(24), NOW)).isEqualTo(NOW.plusHours(24));
        code(() -> SyncRules.occurredAt(NOW.plusHours(24).plusSeconds(1), NOW), "OCCURRED_AT_IN_FUTURE");
    }

    // ---- offline edits

    @Test
    void anEditIsReadFieldByField() {
        JsonNode data = JSON.readTree("""
                {"name": "Desk 2", "attributes": {"colour": "red", "legs": 4}, "clear": ["supplier"], "description": null}""");
        Map<String, JsonNode> fields = SyncRules.fields(data);
        assertThat(fields).containsOnlyKeys("name", "attributes.colour", "attributes.legs", "supplier");
        assertThat(fields.get("supplier").isNull()).isTrue();
        assertThat(fields.get("attributes.legs").asInt()).isEqualTo(4);
    }

    @Test
    void theBranchAndSectorAreNotEditedFromADevice() {
        code(() -> SyncRules.fields(JSON.readTree("{\"branchId\": \"x\"}")), "FIELD_NOT_EDITABLE");
        code(() -> SyncRules.fields(JSON.readTree("{\"sectorCode\": \"HEALTH\"}")), "FIELD_NOT_EDITABLE");
        code(() -> SyncRules.fields(JSON.readTree("{\"version\": 3}")), "FIELD_NOT_EDITABLE");
        code(() -> SyncRules.fields(JSON.readTree("{\"foo\": 3}")), "FIELD_NOT_EDITABLE");
        code(() -> SyncRules.fields(JSON.readTree("{\"clear\": [\"branchId\"]}")), "FIELD_NOT_EDITABLE");
    }

    @Test
    void onlyFieldsChangedOnBothSidesOverlap() {
        assertThat(SyncRules.overlapping(Set.of("name", "locationId"), Set.of("locationId", "status"))).containsExactly("locationId");
        assertThat(SyncRules.overlapping(Set.of("name"), Set.of())).isEmpty();
        // the server cannot tell what changed: every field counts
        assertThat(SyncRules.overlapping(Set.of("name", "locationId"), null)).containsExactly("locationId", "name");
    }

    @Test
    void theChangeMergesAttributesIntoTheAssetsOwn() {
        Map<String, JsonNode> fields = new java.util.LinkedHashMap<>(SyncRules.fields(JSON.readTree("""
                {"name": "Desk 2", "attributes": {"colour": "red", "old": null}, "clear": ["supplier"]}""")));
        ObjectNode change = SyncRules.change(fields, 7, JSON.readTree("{\"colour\": \"blue\", \"legs\": 4, \"old\": 1}"));
        assertThat(change.get("version").asLong()).isEqualTo(7);
        assertThat(change.get("name").asString()).isEqualTo("Desk 2");
        assertThat(change.get("attributes")).isEqualTo(JSON.readTree("{\"colour\": \"red\", \"legs\": 4}"));
        assertThat(change.get("clear")).isEqualTo(JSON.readTree("[\"supplier\"]"));
    }

    @Test
    void aChangeWithoutAttributesLeavesThemOut() {
        ObjectNode change = SyncRules.change(Map.of("name", JSON.readTree("\"Desk\"")), 1, JSON.readTree("{\"a\": 1}"));
        assertThat(change.has("attributes")).isFalse();
        assertThat(change.has("clear")).isFalse();
    }

    // ---- scope

    static SyncRules.Scope scope(Set<String> paths, Set<String> sectors) {
        return new SyncRules.Scope(false, paths, false, sectors);
    }

    @Test
    void aNarrowerScopeIsALoss() {
        SyncRules.Scope before = scope(Set.of("hq.accra", "hq.kumasi"), Set.of("EDUCATION", "HEALTH"));
        SyncRules.Scope after = scope(Set.of("hq.accra"), Set.of("EDUCATION", "HEALTH"));
        assertThat(after.lostFrom(before)).isTrue();
        assertThat(after.gainedOver(before)).isFalse();
        assertThat(scope(Set.of("hq.accra", "hq.kumasi"), Set.of("HEALTH")).lostFrom(before)).isTrue();
    }

    @Test
    void aWiderScopeIsAGain() {
        SyncRules.Scope before = scope(Set.of("hq.accra"), Set.of("EDUCATION"));
        assertThat(scope(Set.of("hq.accra", "hq.tema"), Set.of("EDUCATION")).gainedOver(before)).isTrue();
        assertThat(scope(Set.of("hq.accra"), Set.of("EDUCATION", "HEALTH")).gainedOver(before)).isTrue();
        assertThat(new SyncRules.Scope(true, Set.of(), false, Set.of("EDUCATION")).gainedOver(before)).isTrue();
        assertThat(new SyncRules.Scope(true, Set.of(), false, Set.of("EDUCATION")).lostFrom(before)).isFalse();
    }

    @Test
    void aBranchMovedOutAndAnotherMovedInIsBoth() {
        // the reached branches by id: a branch re-parented out of the member's part of the tree leaves the set
        SyncRules.Scope before = scope(Set.of("b1", "b2"), Set.of("EDUCATION"));
        SyncRules.Scope after = scope(Set.of("b1", "b3"), Set.of("EDUCATION"));
        assertThat(after.lostFrom(before)).isTrue();
        assertThat(after.gainedOver(before)).isTrue();
    }

    @Test
    void anUnchangedScopeIsNeither() {
        SyncRules.Scope a = scope(Set.of("hq"), Set.of("EDUCATION"));
        assertThat(a.gainedOver(scope(Set.of("hq"), Set.of("EDUCATION")))).isFalse();
        assertThat(a.lostFrom(scope(Set.of("hq"), Set.of("EDUCATION")))).isFalse();
        assertThat(a.gainedOver(null)).isFalse();
        assertThat(a).isEqualTo(scope(Set.of("hq"), Set.of("EDUCATION")));
    }

    // ---- codes from a block

    @Test
    void aBlockCodeGivesItsNumber() {
        assertThat(SyncRules.blockNumber("DESK-00042", "DESK-", "", 5)).isEqualTo(42L);
        assertThat(SyncRules.blockNumber("desk-00042", "DESK-", "", 5)).isEqualTo(42L);
        assertThat(SyncRules.blockNumber("ED-123456/26", "ED-", "/26", 5)).isEqualTo(123456L);
    }

    @Test
    void aCodeNotOfTheBlocksFormHasNoNumber() {
        assertThat(SyncRules.blockNumber("CHAIR-00042", "DESK-", "", 5)).isNull();
        assertThat(SyncRules.blockNumber("DESK-42", "DESK-", "", 5)).isNull();
        assertThat(SyncRules.blockNumber("DESK-000042", "DESK-", "", 5)).isNull();
        assertThat(SyncRules.blockNumber("DESK-0004A", "DESK-", "", 5)).isNull();
        assertThat(SyncRules.blockNumber("DESK-", "DESK-", "", 5)).isNull();
        assertThat(SyncRules.blockNumber(null, "DESK-", "", 5)).isNull();
    }

    @org.junit.jupiter.api.Test
    void aPhonesPositionIsUsedOnlyWhenItSaysWhereTheAssetIs() {
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(6.68, -1.62, 5.0)).isTrue();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(6.68, -1.62, null)).isTrue();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(6.68, -1.62, 1000.0)).isTrue();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(6.68, -1.62, 1000.5)).isFalse();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(6.68, -1.62, -1.0)).isFalse();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(null, -1.62, 5.0)).isFalse();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(90.5, 0.0, null)).isFalse();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(0.0, -180.5, null)).isFalse();
        org.assertj.core.api.Assertions.assertThat(SyncRules.usable(Double.NaN, 0.0, null)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void theFeedCarriesWhatAnOfflineCountAndTheBlocksNeed() {
        org.assertj.core.api.Assertions.assertThat(SyncFeed.TABLES).extracting(SyncFeed.Table::entity).contains("stocktake",
                "stocktake_scope", "stocktake_line", "inspection_template", "inspection", "customer_site", "site_placement", "bio_group");
        // parents before their children
        var entities = SyncFeed.TABLES.stream().map(SyncFeed.Table::entity).toList();
        org.assertj.core.api.Assertions.assertThat(entities.indexOf("stocktake")).isLessThan(entities.indexOf("stocktake_line"));
        org.assertj.core.api.Assertions.assertThat(entities.indexOf("customer_site")).isLessThan(entities.indexOf("site_placement"));
        // a line is the stock-take's own table under its feed name; the valuation of a group stays on the server
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("stocktake_line").table()).isEqualTo("stocktake_variance");
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("stocktake_line").data()).doesNotContain("resolution");
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("bio_group").data()).contains("- 'fair_value'", "- 'price_per_unit'",
                "- 'cost_to_sell_percent'", "- 'valued_on'");
        // only what is under way: a stock-take being counted, an inspection in progress, an active site or group
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("stocktake_line").live()).contains("'COUNTING'");
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("inspection").live()).contains("'IN_PROGRESS'");
        org.assertj.core.api.Assertions.assertThat(SyncFeed.table("site_placement").live()).contains("'PLACED'", "s.status = 'ACTIVE'".replace("s.", "cs."));
        org.assertj.core.api.Assertions.assertThat(SyncFeed.changes(SyncFeed.table("stocktake_line"))).contains("FROM stocktake_variance t");
    }
}
