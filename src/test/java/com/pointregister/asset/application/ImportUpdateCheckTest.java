package com.pointregister.asset.application;

import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.FieldRules;
import com.pointregister.catalogue.domain.FieldType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** An update sheet's rows checked against a hand-made context. No Spring, no database. */
class ImportUpdateCheckTest {
    static final UUID DESKS = UUID.randomUUID();
    static final UUID CHAIRS = UUID.randomUUID();
    static final ImportCheck.Branch HEAD = new ImportCheck.Branch(UUID.randomUUID(), "HQ", "Head office");
    static final ImportCheck.Branch EAST = new ImportCheck.Branch(UUID.randomUUID(), "B2", "East campus");
    static final UUID ROOM = UUID.randomUUID();
    static final UUID MEMBER = UUID.randomUUID();
    static final UUID DESK_1 = UUID.randomUUID();
    static final UUID DESK_1_EAST = UUID.randomUUID();
    static final UUID DESK_2 = UUID.randomUUID();
    static final UUID SOLD = UUID.randomUUID();

    static ImportUpdateCheck.Context context() {
        List<FieldRules.Spec> deskFields = List.of(
                new FieldRules.Spec("seats", "Seats", FieldType.INTEGER, false, List.of(), null),
                new FieldRules.Spec("material", "Material", FieldType.SELECT, true, List.of("Wood", "Metal"), null));
        List<FieldRules.Spec> chairFields = List.of(new FieldRules.Spec("seats", "Seats", FieldType.INTEGER, false, List.of(), null));
        ObjectNode wood = JsonNodeFactory.instance.objectNode().put("material", "Wood").put("seats", 2);
        Map<String, List<ImportUpdateCheck.Existing>> byCode = new HashMap<>();
        ImportUpdateCheck.Values none = ImportUpdateCheck.Values.NONE;
        // DSK-2 as it is: a desk held by Ama, bought for 100.00 from Acme
        ImportUpdateCheck.Values desk2 = new ImportUpdateCheck.Values("Desk", null, MEMBER, Asset.Condition.GOOD, null, null,
                new BigDecimal("100.00"), "Acme", null, null);
        byCode.put("DSK-1", List.of(
                new ImportUpdateCheck.Existing(DESK_1, 4, HEAD.id(), "HQ", "DESKS", Asset.Status.IN_USE, null, wood, null, none),
                new ImportUpdateCheck.Existing(DESK_1_EAST, 1, EAST.id(), "B2", "DESKS", Asset.Status.IN_USE, null, wood, null, none)));
        byCode.put("DSK-2", List.of(new ImportUpdateCheck.Existing(DESK_2, 7, HEAD.id(), "HQ", "DESKS", Asset.Status.IN_STORE, "TAG-2", wood,
                null, desk2)));
        byCode.put("DSK-3", List.of(new ImportUpdateCheck.Existing(UUID.randomUUID(), 1, HEAD.id(), "HQ", "OLD", Asset.Status.IN_USE, null,
                JsonNodeFactory.instance.objectNode().put("legacy", "x"), null, none)));
        byCode.put("DSK-9", List.of(new ImportUpdateCheck.Existing(SOLD, 2, HEAD.id(), "HQ", "DESKS", Asset.Status.DISPOSED, null, wood,
                "This asset has left the organisation and can no longer be changed", none)));
        return new ImportUpdateCheck.Context(
                Map.of("DESKS", new ImportCheck.Category(DESKS, "DESKS", deskFields), "CHAIRS", new ImportCheck.Category(CHAIRS, "CHAIRS", chairFields)),
                Set.of("seats", "material"),
                Map.of("hq", HEAD, "head office", HEAD, "b2", EAST, "east campus", EAST),
                Map.of("r101", new ImportCheck.Location(ROOM, HEAD.id(), true), "e1", new ImportCheck.Location(UUID.randomUUID(), EAST.id(), true)),
                Map.of("ama@school.test", MEMBER),
                Map.of("tag-2", DESK_2, "tag-taken", UUID.randomUUID()),
                byCode);
    }

    static ImportSheet.Parsed sheet(List<Map<String, Object>> rows) {
        Set<String> keys = new LinkedHashSet<>();
        List<ImportSheet.Row> out = new ArrayList<>();
        int n = 3;
        for (Map<String, Object> r : rows) {
            keys.addAll(r.keySet());
            out.add(new ImportSheet.Row(n++, r));
        }
        return new ImportSheet.Parsed(new ArrayList<>(keys), out, List.of());
    }

    static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void aRowBecomesTheFormsEditOfTheAssetItNames() {
        var result = ImportUpdateCheck.check(sheet(List.of(row("code", "dsk-2", "version", "7", "name", "Teacher's desk", "location", "R101",
                "custodian", "Ama@School.test", "status", "IN_USE", "acquisition_cost", "350.5", "acquisition_date", "2026-01-15",
                "supplier", "", "f.seats", "4"))), context());
        assertThat(result.problems()).isEmpty();
        ImportUpdateCheck.Update u = result.rows().getFirst();
        assertThat(u.assetId()).isEqualTo(DESK_2);
        assertThat(u.code()).isEqualTo("DSK-2");
        AssetService.AssetChange c = u.change();
        assertThat(c.version()).isEqualTo(7L);
        assertThat(c.name()).isEqualTo("Teacher's desk");
        assertThat(c.locationId()).isEqualTo(ROOM);
        // the custodian the asset already has is no change
        assertThat(c.custodianMembershipId()).isNull();
        assertThat(c.status()).isEqualTo(Asset.Status.IN_USE);
        assertThat(c.acquisitionCost()).isEqualByComparingTo(new BigDecimal("350.50"));
        assertThat(c.acquisitionDate()).isEqualTo(LocalDate.of(2026, 1, 15));
        // a blank cell keeps the value; the fields are the stored ones with the row's on top
        assertThat(c.supplier()).isNull();
        assertThat(c.attributes().get("seats").asInt()).isEqualTo(4);
        assertThat(c.attributes().get("material").asString()).isEqualTo("Wood");
        assertThat(c.clear()).isNull();
        assertThat(c.code()).isNull();
    }

    @Test
    void clearEmptiesWhatTheFormMayEmpty() {
        var ok = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "version", "7", "tag_code", "(clear)", "custodian", "(CLEAR)",
                "invoice_number", "(clear)", "f.seats", "(clear)"))), context());
        assertThat(ok.problems()).isEmpty();
        AssetService.AssetChange c = ok.rows().getFirst().change();
        // the invoice number is already empty: clearing it is no change
        assertThat(c.clear()).containsExactlyInAnyOrder("tagCode", "custodianMembershipId");
        assertThat(c.tagCode()).isNull();
        assertThat(c.attributes().has("seats")).isFalse();

        var bad = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "version", "7", "name", "(clear)", "f.material", "(clear)"))), context());
        assertThat(bad.problems()).extracting(ImportCheck.Problem::column).containsExactlyInAnyOrder("name", "f.material");
    }

    @Test
    void theBranchTellsApartACodeUsedInTwoBranchesAndNeverMovesAnAsset() {
        var twice = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-1", "version", "4", "name", "Desk"))), context());
        assertThat(twice.problems()).singleElement().satisfies(p -> {
            assertThat(p.column()).isEqualTo("branch");
            assertThat(p.message()).contains("more than one branch");
        });
        var east = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-1", "branch", "East campus", "version", "1", "name", "Desk"))), context());
        assertThat(east.problems()).isEmpty();
        assertThat(east.rows().getFirst().assetId()).isEqualTo(DESK_1_EAST);

        var moved = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "branch", "B2", "version", "7"))), context());
        assertThat(moved.problems()).singleElement().satisfies(p -> assertThat(p.message()).contains("changes by a movement"));
    }

    @Test
    void aStaleVersionUnknownCodeRepeatOrDisposedAssetIsRefused() {
        var result = ImportUpdateCheck.check(sheet(List.of(
                row("code", "DSK-2", "version", "6"),
                row("code", "NOPE-1", "version", "1"),
                row("code", "DSK-9", "version", "2"),
                row("code", "DSK-1", "branch", "HQ", "version", "4"),
                row("code", "dsk-1", "branch", "hq", "version", "4"),
                row("code", "bad code!", "version", "1"),
                row("code", "DSK-1", "branch", "B2", "version", ""))), context());
        assertThat(result.rows()).isEmpty();
        assertThat(result.problems()).extracting(ImportCheck.Problem::row, ImportCheck.Problem::column)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(3, "version"), org.assertj.core.groups.Tuple.tuple(4, "code"),
                        org.assertj.core.groups.Tuple.tuple(5, "code"), org.assertj.core.groups.Tuple.tuple(7, "code"),
                        org.assertj.core.groups.Tuple.tuple(8, "code"), org.assertj.core.groups.Tuple.tuple(9, "version"));
        assertThat(result.problems().get(0).message()).contains("download a new update sheet");
        assertThat(result.problems().get(3).message()).contains("twice");
    }

    @Test
    void theRowIsCheckedAsTheFormWouldCheckIt() {
        var result = ImportUpdateCheck.check(sheet(List.of(
                row("code", "DSK-2", "version", "7", "location", "E1"),
                row("code", "DSK-1", "branch", "HQ", "version", "4", "tag_code", "TAG-TAKEN", "status", "DISPOSED", "f.material", "Plastic"))),
                context());
        assertThat(result.problems()).extracting(ImportCheck.Problem::row, ImportCheck.Problem::column).contains(
                org.assertj.core.groups.Tuple.tuple(3, "location"), org.assertj.core.groups.Tuple.tuple(4, "tag_code"),
                org.assertj.core.groups.Tuple.tuple(4, "status"), org.assertj.core.groups.Tuple.tuple(4, "f.material"));
        // a column the update can't change refuses the whole sheet before any row
        assertThat(ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "version", "7", "currency", "USD"))), context()).problems())
                .singleElement().satisfies(p -> assertThat(p.message()).contains("can't be changed by an update sheet"));
    }

    @Test
    void anotherCategoryKeepsOnlyTheFieldsItHas() {
        var result = ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "version", "7", "category", "chairs"))), context());
        assertThat(result.problems()).isEmpty();
        AssetService.AssetChange c = result.rows().getFirst().change();
        assertThat(c.categoryId()).isEqualTo(CHAIRS);
        assertThat(c.attributes().has("material")).isFalse();
        assertThat(c.attributes().get("seats").asInt()).isEqualTo(2);
    }

    @Test
    void aRowSentBackAsTheSheetGaveItChangesNothing() {
        // every cell as the update sheet writes it, even the hidden category OLD and its stray field
        var result = ImportUpdateCheck.check(sheet(List.of(
                row("code", "DSK-2", "branch", "HQ", "version", "7", "category", "DESKS", "name", "Desk", "tag_code", "TAG-2", "custodian",
                        "ama@school.test", "status", "IN_STORE", "acquired_condition", "GOOD", "acquisition_cost", "100", "supplier", "Acme",
                        "f.material", "Wood", "f.seats", "2"),
                row("code", "DSK-3", "version", "1", "category", "OLD", "f.seats", ""))), context());
        assertThat(result.problems()).isEmpty();
        assertThat(result.rows()).hasSize(2).allSatisfy(u -> assertThat(u.change()).isNull());
        // the version column is required: a sheet without it could overwrite newer values
        assertThat(ImportUpdateCheck.check(sheet(List.of(row("code", "DSK-2", "name", "X"))), context()).problems())
                .extracting(ImportCheck.Problem::column).containsExactly("version");
    }

    @Test
    void theSheetShowsFieldValuesAsTheyAreTyped() {
        var nodes = JsonNodeFactory.instance;
        assertThat(ImportService.cellText(nodes.arrayNode().add("Wood").add("Metal"))).isEqualTo("Wood; Metal");
        assertThat(ImportService.cellText(nodes.booleanNode(true))).isEqualTo("Yes");
        assertThat(ImportService.cellText(nodes.numberNode(new BigDecimal("12.5")))).isEqualTo("12.5");
        assertThat(ImportService.cellText(nodes.nullNode())).isNull();
        assertThat(ImportService.cellText(null)).isNull();
    }
}
