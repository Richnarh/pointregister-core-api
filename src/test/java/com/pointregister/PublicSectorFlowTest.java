package com.pointregister;

import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Public Sector pack's features, end to end (Phase 9): the PFM Act register and its export; GV vehicles with their
 * flags; a round of embossing checks; a board of survey from convening to approval, raising the disposals it
 * recommends, and its report; the Auditor-General's audit pack; the features off for an organisation without the pack;
 * and branch reach.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PublicSectorFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_public_sector_flow");
    }

    Member owner;
    Member approver;
    Member elsewhere;
    String head;
    String car;
    String pickup;
    String desk;
    String laptop;
    String building;
    String survey;

    @Test
    @Order(1)
    void anAssemblyWithItsAssets() {
        owner = signUp("Public Sector Flow Assembly", "owner@psflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'PUBLIC_SECTOR')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("PUBLIC_SECTOR"))));
        String north = id(ok(api.post("/branches", owner.token(), Map.of("name", "North sub-metro", "type", "BRANCH", "parentId", head))));
        elsewhere = invite(owner, "north@psflow.test", "ASSET_MANAGER", north, List.of(north));
        approver = invite(owner, "coordinator@psflow.test", "ADMIN", head, List.of());
        String vehicles = category(owner, "PUBLIC_SECTOR", "VEHICLES");
        car = asset(owner, vehicles, head, "Toyota Land Cruiser", "450000", "2020-02-01", 96, map("pfm_class", "Transport equipment",
                "funding_source", "GoG", "gv_plate", "GV 1234-20", "chassis_number", "JTMHV01J804012345", "embossed_number", "HMA/TR/2020/001",
                "insurance_expiry", LocalDate.now().minusDays(3).toString())).path("id").asString();
        pickup = asset(owner, vehicles, head, "Nissan Navara", "310000", "2021-05-01", 96, map("pfm_class", "Transport equipment",
                "funding_source", "DACF", "gv_plate", "GV 1234-20", "chassis_number", "VSKCVND40U0587654")).path("id").asString();
        desk = asset(owner, category(owner, "PUBLIC_SECTOR", "FURNITURE"), head, "Executive desk", "4500", "2021-03-01", 120,
                map("pfm_class", "Furniture and fittings", "funding_source", "IGF", "embossed_number", "HMA/FF/2021/014")).path("id").asString();
        laptop = asset(owner, category(owner, "PUBLIC_SECTOR", "OFFICE_EQUIPMENT"), head, "HP ProBook laptop", "9000", "2022-07-01", 48,
                map("pfm_class", "ICT equipment", "funding_source", "DACF", "embossed_number", "HMA/IT/2022/003")).path("id").asString();
        building = asset(owner, category(owner, "PUBLIC_SECTOR", "OFFICE_BUILDINGS"), head, "Assembly hall annex", "2500000", "2015-01-01", 600,
                map("pfm_class", "Buildings", "funding_source", "GoG", "land_title_number", "LVD/VR/4412")).path("id").asString();
    }

    @Test
    @Order(2)
    void thePfmRegister() {
        JsonNode r = ok(api.get("/public-sector/pfm-register", owner.token())).data();
        assertThat(r.path("page").path("count").asLong()).isEqualTo(5);
        JsonNode transport = null;
        for (JsonNode c : r.path("classes")) if ("Transport equipment".equals(c.path("pfmClass").asString())) transport = c;
        assertThat(transport).isNotNull();
        assertThat(transport.path("assets").asInt()).isEqualTo(2);
        assertThat(transport.path("cost").decimalValue()).isEqualByComparingTo("760000");
        assertThat(r.path("funding").toString()).contains("DACF").contains("IGF");
        assertThat(ok(api.get("/public-sector/pfm-register?pfmClass=ICT%20equipment", owner.token())).data().path("page").path("count").asLong())
                .isEqualTo(1);
        // NONE lists those without a class or a funding source: here none
        assertThat(ok(api.get("/public-sector/pfm-register?fundingSource=NONE", owner.token())).data().path("page").path("count").asLong()).isZero();
        var pdf = api.get("/public-sector/pfm-register/export", owner.token());
        assertThat(pdf.status()).isEqualTo(200);
        assertThat(pdf.raw().headers().firstValue("Content-Type").orElse("")).contains("application/pdf");
        assertThat(api.get("/public-sector/pfm-register/export?format=xlsx", owner.token()).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void gvVehiclesAndTheirFlags() {
        JsonNode v = ok(api.get("/public-sector/vehicles", owner.token())).data();
        assertThat(v.path("vehicles").asInt()).isEqualTo(2);
        assertThat(v.path("flagged").path("DUPLICATE_PLATE").asInt()).isEqualTo(2);
        assertThat(v.path("flagged").path("INSURANCE_EXPIRED").asInt()).isEqualTo(1);
        assertThat(ok(api.get("/public-sector/vehicles?flag=INSURANCE_EXPIRED", owner.token())).data().path("items").get(0).path("assetId").asString())
                .isEqualTo(car);
    }

    @Test
    @Order(4)
    void aRoundOfEmbossingChecks() {
        JsonNode before = ok(api.get("/public-sector/embossing", owner.token())).data();
        assertThat(before.path("states").path("NEVER_CHECKED").asInt()).isEqualTo(3);
        assertThat(before.path("states").path("NOT_EMBOSSED").asInt()).isEqualTo(2);
        JsonNode saved = ok(api.post("/public-sector/embossing-checks", owner.token(), map("checkedBy", "Asset unit", "checks", List.of(
                map("assetId", desk, "numberSeen", "hma-ff-2021-014"), map("assetId", laptop, "numberSeen", "HMA/IT/2022/030"),
                map("assetId", car, "result", "MISSING", "note", "Plate where it was stencilled resprayed"), map("assetId", building))))).data();
        assertThat(saved.path("saved").asInt()).isEqualTo(3);
        assertThat(saved.path("mismatched").asInt()).isEqualTo(2);
        assertThat(saved.path("refused").asInt()).isEqualTo(1);
        assertThat(saved.path("results").get(3).path("error").asString()).isEqualTo("NUMBER_SEEN_REQUIRED");
        JsonNode after = ok(api.get("/public-sector/embossing", owner.token())).data().path("states");
        assertThat(after.path("OK").asInt()).isEqualTo(1);
        assertThat(after.path("MISMATCH").asInt()).isEqualTo(1);
        assertThat(after.path("MISSING").asInt()).isEqualTo(1);
        assertThat(ok(api.get("/public-sector/embossing-checks?assetId=" + laptop, owner.token())).data().path("count").asLong()).isEqualTo(1);
    }

    @Test
    @Order(5)
    void aBoardOfSurveyFromConveningToApproval() {
        JsonNode s = ok(api.post("/public-sector/board-surveys", owner.token(), map("title", "Annual board of survey 2026", "branchId", head,
                "chair", "Hon. Kwame Asare (Coordinating Director)", "members", List.of("Esi Boateng (Finance)", "Yaw Mensah (Works)"),
                "technicalMember", "Yaw Mensah (Works)", "allAssets", true))).data();
        survey = s.path("survey").path("id").asString();
        assertThat(s.path("survey").path("number").asString()).matches("BOS-\\d{4}-00001");
        assertThat(s.path("items").size()).isEqualTo(5);
        finding(s, car, map("finding", "MISSING", "cause", "THEFT_OR_LOSS"));
        finding(s, laptop, map("finding", "OBSOLETE", "conditionSeen", "POOR", "cause", "OBSOLESCENCE"));
        finding(s, desk, map("finding", "SERVICEABLE", "conditionSeen", "GOOD"));
        // a condition recorded by mistake goes back to not recorded
        finding(s, desk, map("clearConditionSeen", true));
        assertThat(item(ok(api.get("/public-sector/board-surveys/" + survey, owner.token())).data(), desk).path("conditionSeen").asString(""))
                .isEmpty();
        assertThat(api.patch("/public-sector/board-surveys/" + survey + "/items/" + item(s, pickup).path("id").asString(), owner.token(),
                map("version", item(s, pickup).path("version").asLong(), "finding", "UNSERVICEABLE", "recommendation", "KEEP")).error())
                .isEqualTo("RECOMMENDATION_INVALID");
        finding(s, pickup, map("finding", "UNSERVICEABLE", "recommendation", "DISPOSE_AUCTION", "cause", "FAIR_WEAR_AND_TEAR",
                "estimatedValue", 15000));
        long version = ok(api.get("/public-sector/board-surveys/" + survey, owner.token())).data().path("survey").path("version").asLong();
        assertThat(api.post("/public-sector/board-surveys/" + survey + "/submit", owner.token(), map("version", version)).error())
                .isEqualTo("FINDINGS_MISSING");
        finding(s, building, map("finding", "SERVICEABLE"));
        JsonNode submitted = ok(api.post("/public-sector/board-surveys/" + survey + "/submit", owner.token(), map("version", version,
                "summary", "Two vehicles and a laptop to go; the rest in good order"))).data();
        long v2 = submitted.path("survey").path("version").asLong();
        // the person who opened the board does not approve its report
        assertThat(api.post("/public-sector/board-surveys/" + survey + "/approve", owner.token(), map("version", v2)).error()).isEqualTo("SELF_APPROVAL");
        JsonNode approved = ok(api.post("/public-sector/board-surveys/" + survey + "/approve", approver.token(), map("version", v2))).data();
        assertThat(approved.path("survey").path("status").asString()).isEqualTo("APPROVED");
        assertThat(item(approved, car).path("disposalNumber").asString()).isNotBlank();
        assertThat(item(approved, pickup).path("disposalNumber").asString()).isNotBlank();
        assertThat(item(approved, desk).path("disposalId").isMissingNode() || item(approved, desk).path("disposalId").isNull()).isTrue();
        // three drafts: auction, scrap, write-off
        assertThat(ok(api.get("/disposals", owner.token())).data().toString()).contains("Board of survey");
        var pdf = api.get("/public-sector/board-surveys/" + survey + "/report", owner.token());
        assertThat(pdf.status()).isEqualTo(200);
        assertThat(pdf.raw().headers().firstValue("Content-Type").orElse("")).contains("application/pdf");
    }

    @Test
    @Order(6)
    void theAuditPackTheGateAndReach() {
        var pack = api.get("/public-sector/audit-pack?year=" + LocalDate.now().getYear(), owner.token());
        assertThat(pack.status()).isEqualTo(200);
        assertThat(pack.raw().headers().firstValue("Content-Type").orElse("")).contains("application/pdf");
        assertThat(api.get("/public-sector/audit-pack?year=" + LocalDate.now().getYear() + "&format=xlsx", owner.token()).status()).isEqualTo(200);
        assertThat(api.get("/public-sector/audit-pack?year=1990", owner.token()).error()).isEqualTo("YEAR_INVALID");
        // the north sub-metro's manager sees none of the head office's
        assertThat(ok(api.get("/public-sector/pfm-register", elsewhere.token())).data().path("page").path("count").asLong()).isZero();
        assertThat(api.get("/public-sector/board-surveys/" + survey, elsewhere.token()).status()).isEqualTo(404);
        Member plain = signUp("Plain Agency Ltd", "owner@plainagency.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/public-sector/pfm-register", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/public-sector/embossing", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/public-sector/board-surveys", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/public-sector/audit-pack", plain.token()).status()).isEqualTo(404);
    }

    private void finding(JsonNode survey, String asset, Map<String, Object> body) {
        JsonNode i = item(ok(api.get("/public-sector/board-surveys/" + this.survey, owner.token())).data(), asset);
        Map<String, Object> b = new java.util.HashMap<>(body);
        b.put("version", i.path("version").asLong());
        ok(api.patch("/public-sector/board-surveys/" + this.survey + "/items/" + i.path("id").asString(), owner.token(), b));
    }

    private static JsonNode item(JsonNode survey, String asset) {
        for (JsonNode i : survey.path("items")) if (asset.equals(i.path("assetId").asString())) return i;
        throw new AssertionError("No item for " + asset + " in " + survey);
    }
}
