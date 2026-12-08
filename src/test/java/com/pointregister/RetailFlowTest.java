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
 * The Retail pack's own features, end to end (Phase 9): an outlet (a RETAIL customer site) with a cooler and a display
 * rack placed there, its profile; months of cases recorded against the cooler's minimum; the outlet due an audit and on
 * the plan, audited (the rack not found) and off it; the recovery desk's candidates by reason, a recovery asked for and
 * the rack written off; the features off for an organisation without the pack, and another organisation's outlet and
 * placements not found.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RetailFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_retail_flow");
    }

    Member owner;
    String head;
    String site;
    String cooler;
    String rack;
    String coolerPlacement;
    String rackPlacement;

    @Test
    @Order(1)
    void anOutletWithACoolerAndADisplayRack() {
        owner = signUp("Retail Flow Distributors", "owner@retailflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'RETAIL')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("RETAIL"))));
        cooler = asset(owner, category(owner, "RETAIL", "COOLERS"), head, "Double-door cooler", "11500", "2026-01-01", 84,
                map("serial_number", "SN-FRI-1001", "min_monthly_volume", 40)).path("id").asString();
        rack = asset(owner, category(owner, "RETAIL", "DISPLAYS"), head, "Display rack", "1400", "2026-01-01", 60,
                map("serial_number", "SN-AKW-2002")).path("id").asString();
        site = id(ok(api.post("/sites", owner.token(), map("code", "KSI-OUT-001", "name", "Adum Spot Bar", "branchId", head, "sectorCode", "RETAIL"))));
        JsonNode placed = ok(api.post("/sites/" + site + "/placements", owner.token(), map("assetIds", List.of(cooler, rack), "agreementRef", "AGR-1"))).data();
        coolerPlacement = placementOf(placed, cooler);
        rackPlacement = placementOf(placed, rack);
    }

    @Test
    @Order(2)
    void theOutletHasItsProfileAndEquipment() {
        JsonNode list = ok(api.get("/retail/outlets", owner.token())).data();
        assertThat(list.path("outlets").asInt()).isEqualTo(1);
        JsonNode o = list.path("list").get(0);
        assertThat(o.path("equipment").asInt()).isEqualTo(2);
        assertThat(o.path("profiled").asBoolean()).isFalse();
        assertThat(o.path("auditDays").asInt()).isEqualTo(90);
        assertThat(o.path("auditDue").asString()).isEqualTo(today().plusDays(90).toString());
        assertThat(o.path("flags").size()).isZero();
        JsonNode saved = ok(api.patch("/retail/outlets/" + site, owner.token(), map("outletType", "BAR", "route", "Adum - Kejetia", "salesRep", "Kwame Asare",
                "auditDays", 30))).data();
        assertThat(saved.path("profiled").asBoolean()).isTrue();
        assertThat(saved.path("outletType").asString()).isEqualTo("BAR");
        assertThat(api.patch("/retail/outlets/" + site, owner.token(), map("note", "x")).error()).isEqualTo("VERSION_REQUIRED");
        assertThat(api.patch("/retail/outlets/" + site, owner.token(), map("version", saved.path("version").asLong(), "route", "None")).error())
                .isEqualTo("ROUTE_INVALID");
        assertThat(api.patch("/retail/outlets/" + site, owner.token(), map("version", saved.path("version").asLong(), "auditDays", 3)).error())
                .isEqualTo("DAYS_INVALID");
        JsonNode cleared = ok(api.patch("/retail/outlets/" + site, owner.token(), map("version", saved.path("version").asLong(), "salesRep", ""))).data();
        assertThat(cleared.path("salesRep").isNull() || cleared.path("salesRep").isMissingNode()).isTrue();
        // the counts are of every outlet, whatever the type or flag asked for
        JsonNode shops = ok(api.get("/retail/outlets?outletType=SHOP", owner.token())).data();
        assertThat(shops.path("list").size()).isZero();
        assertThat(shops.path("byType").path("BAR").asInt()).isEqualTo(1);
        assertThat(ok(api.get("/retail/outlets?route=adum%20-%20kejetia", owner.token())).data().path("list").size()).isEqualTo(1);
        assertThat(ok(api.get("/retail/outlets?route=none", owner.token())).data().path("list").size()).isZero();
        JsonNode routes = ok(api.get("/retail/routes", owner.token())).data().path("list");
        assertThat(routes.size()).isEqualTo(1);
        assertThat(routes.get(0).path("route").asString()).isEqualTo("Adum - Kejetia");
        assertThat(routes.get(0).path("outlets").asInt()).isEqualTo(1);
        assertThat(routes.get(0).path("equipment").asInt()).isEqualTo(2);
        // a site of no sector is not an outlet
        String plain = id(ok(api.post("/sites", owner.token(), map("code", "GEN-1", "name", "Head office canteen", "branchId", head))));
        assertThat(api.get("/retail/outlets/" + plain, owner.token()).error()).isEqualTo("OUTLET_NOT_FOUND");
    }

    @Test
    @Order(3)
    void monthsOfCasesAgainstTheCoolersMinimum() {
        // placed five months ago
        TestDatabases.exec(dbUrl, "UPDATE site_placement SET placed_at = now() - interval '5 months' WHERE site_id = '" + site + "'");
        LocalDate last = today().withDayOfMonth(1).minusMonths(1);
        for (int back = 2; back >= 0; back--) {
            ok(api.post("/retail/volumes", owner.token(), map("month", last.minusMonths(back).plusDays(9).toString(), "lines", List.of(
                    map("placementId", coolerPlacement, "cases", 10 + back), map("placementId", rackPlacement, "cases", 0)))));
        }
        // a second figure for a month replaces the first, with the version read
        assertThat(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines", List.of(
                map("placementId", coolerPlacement, "cases", 12)))).error()).isEqualTo("VERSION_REQUIRED");
        long read = ok(api.get("/retail/volumes?placementId=" + coolerPlacement + "&from=" + last + "&to=" + last, owner.token())).data()
                .path("list").get(0).path("version").asLong();
        JsonNode again = ok(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines", List.of(
                map("placementId", coolerPlacement, "cases", 12, "note", "Recounted", "version", read))))).data();
        assertThat(again.get(0).path("belowMinimum").asBoolean()).isTrue();
        assertThat(again.get(0).path("minMonthlyVolume").asInt()).isEqualTo(40);
        assertThat(api.post("/retail/volumes", owner.token(), map("month", today().plusMonths(1).toString(), "lines",
                List.of(map("placementId", coolerPlacement, "cases", 1)))).error()).isEqualTo("DATE_IN_FUTURE");
        assertThat(api.post("/retail/volumes", owner.token(), map("month", last.minusMonths(8).toString(), "lines",
                List.of(map("placementId", coolerPlacement, "cases", 1)))).error()).isEqualTo("MONTH_INVALID");
        assertThat(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines", List.of(map("placementId", coolerPlacement, "cases", 1),
                map("placementId", coolerPlacement, "cases", 2)))).error()).isEqualTo("ITEM_DUPLICATE");
        assertThat(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines",
                List.of(map("placementId", coolerPlacement, "cases", -1)))).error()).isEqualTo("CASES_INVALID");
        assertThat(api.get("/retail/audits/summary?from=2020-01-01", owner.token()).error()).isEqualTo("WINDOW_TOO_LONG");
        JsonNode volumes = ok(api.get("/retail/volumes?siteId=" + site, owner.token())).data();
        assertThat(volumes.path("list").size()).isEqualTo(6);
        assertThat(volumes.path("totalCases").asLong()).isEqualTo(12 + 11 + 12);
        // the outlet: below its minimum, due its audit (30 days, never audited)
        JsonNode detail = ok(api.get("/retail/outlets/" + site, owner.token())).data();
        JsonNode o = detail.path("outlet");
        assertThat(o.path("belowMinimum").asInt()).isEqualTo(1);
        assertThat(o.path("casesLastMonth").asInt()).isEqualTo(12);
        assertThat(o.path("flags").toString()).contains("BELOW_MINIMUM").contains("AUDIT_DUE");
        assertThat(o.path("daysOverdue").asInt()).isPositive();
        JsonNode c = equipmentOf(detail, cooler);
        assertThat(c.path("monthsBelow").asInt()).isEqualTo(3);
        assertThat(c.path("lastMonthCases").asInt()).isEqualTo(12);
        assertThat(c.path("months").size()).isEqualTo(6);
        assertThat(detail.path("months").size()).isEqualTo(12);
        // a figure replaced without its note keeps the note; clearNote removes it
        JsonNode kept = ok(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines", List.of(
                map("placementId", coolerPlacement, "cases", 12, "version", again.get(0).path("version").asLong()))))).data();
        assertThat(kept.get(0).path("note").asString()).isEqualTo("Recounted");
        JsonNode cleared = ok(api.post("/retail/volumes", owner.token(), map("month", last.toString(), "lines", List.of(
                map("placementId", coolerPlacement, "cases", 12, "clearNote", true, "version", kept.get(0).path("version").asLong()))))).data();
        assertThat(cleared.get(0).path("note").isNull() || cleared.get(0).path("note").isMissingNode()).isTrue();
        // a figure entered by mistake is taken away, with its version
        JsonNode wrong = ok(api.post("/retail/volumes", owner.token(), map("month", last.minusMonths(3).toString(), "lines", List.of(
                map("placementId", coolerPlacement, "cases", 99))))).data().get(0);
        String path = "/retail/volumes/" + wrong.path("id").asString();
        assertThat(api.send("DELETE", path, owner.token(), null, null).error()).isEqualTo("VERSION_REQUIRED");
        assertThat(api.send("DELETE", path + "?version=" + (wrong.path("version").asLong() + 1), owner.token(), null, null).error()).isEqualTo("VERSION_CONFLICT");
        ok(api.send("DELETE", path + "?version=" + wrong.path("version").asLong(), owner.token(), null, null));
        assertThat(api.send("DELETE", path + "?version=" + wrong.path("version").asLong(), owner.token(), null, null).error()).isEqualTo("VOLUME_NOT_FOUND");
        assertThat(ok(api.get("/retail/volumes?siteId=" + site, owner.token())).data().path("totalCases").asLong()).isEqualTo(12 + 11 + 12);
    }

    @Test
    @Order(4)
    void theOutletIsOnThePlanAuditedAndOffIt() {
        JsonNode plan = ok(api.get("/retail/audit-plan", owner.token())).data();
        assertThat(plan.path("dueNow").asInt()).isEqualTo(1);
        assertThat(plan.path("neverAudited").asInt()).isEqualTo(1);
        assertThat(plan.path("routes").get(0).path("route").asString()).isEqualTo("Adum - Kejetia");
        assertThat(api.get("/retail/audit-plan?days=91", owner.token()).error()).isEqualTo("DAYS_INVALID");
        // the rack is not found
        ok(api.post("/sites/" + site + "/audits", owner.token(), map("lines", List.of(map("assetId", cooler, "found", true)))));
        assertThat(ok(api.get("/retail/audit-plan", owner.token())).data().path("dueNow").asInt()).isZero();
        JsonNode summary = ok(api.get("/retail/audits/summary", owner.token())).data();
        assertThat(summary.path("audits").asInt()).isEqualTo(1);
        assertThat(summary.path("found").asInt()).isEqualTo(1);
        assertThat(summary.path("missing").asInt()).isEqualTo(1);
        assertThat(summary.path("foundPercent").decimalValue()).isEqualByComparingTo("50.0");
        assertThat(summary.path("byRoute").get(0).path("route").asString()).isEqualTo("Adum - Kejetia");
        assertThat(ok(api.get("/retail/outlets?flag=NOT_FOUND", owner.token())).data().path("list").size()).isEqualTo(1);
    }

    @Test
    @Order(5)
    void theRecoveryDeskAsksForTheRackBackAndItIsWrittenOff() {
        JsonNode desk = ok(api.get("/retail/recovery", owner.token())).data();
        assertThat(desk.path("candidates").asInt()).isEqualTo(2);
        assertThat(desk.path("byReason").path("BELOW_MINIMUM").asInt()).isEqualTo(1);
        assertThat(desk.path("byReason").path("NOT_FOUND").asInt()).isEqualTo(1);
        assertThat(desk.path("byReason").path("NO_SALES").asInt()).isEqualTo(1);
        JsonNode noSales = ok(api.get("/retail/recovery?reason=NO_SALES", owner.token())).data();
        assertThat(noSales.path("list").size()).isEqualTo(1);
        assertThat(noSales.path("list").get(0).path("assetId").asString()).isEqualTo(rack);
        long rackVersion = noSales.path("list").get(0).path("version").asLong();
        assertThat(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", cooler, "version", 0)),
                "reason", "Short")).error()).isEqualTo("PLACEMENT_NOT_FOUND");
        assertThat(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", rackPlacement, "version",
                rackVersion + 5)), "reason", "Missing")).error()).isEqualTo("VERSION_CONFLICT");
        assertThat(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", rackPlacement, "version", rackVersion)), "reason", "Missing",
                "dueDate", today().minusDays(1).toString())).error()).isEqualTo("DATE_IN_PAST");
        assertThat(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", rackPlacement, "version", rackVersion)))).error())
                .isEqualTo("REASON_REQUIRED");
        JsonNode asked = ok(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", rackPlacement, "version", rackVersion)), "reason",
                "Not found at the audit", "dueDate", today().plusDays(7).toString()))).data();
        assertThat(asked.get(0).path("status").asString()).isEqualTo("RECOVERY_REQUESTED");
        assertThat(api.post("/retail/recovery/requests", owner.token(), map("placements", List.of(map("placementId", rackPlacement, "version",
                asked.get(0).path("version").asLong())), "reason", "Again")).error()).isEqualTo("PLACEMENT_CLOSED");
        desk = ok(api.get("/retail/recovery", owner.token())).data();
        assertThat(desk.path("candidates").asInt()).isEqualTo(1);
        assertThat(desk.path("open").asInt()).isEqualTo(1);
        assertThat(desk.path("requested").get(0).path("due").asString()).isEqualTo(today().plusDays(7).toString());
        assertThat(desk.path("requested").get(0).path("branchId").asString()).isEqualTo(head);
        assertThat(desk.path("requested").get(0).path("branchName").asString()).isNotBlank();
        long open = desk.path("requested").get(0).path("version").asLong();
        assertThat(api.post("/site-placements/" + rackPlacement + "/recover", owner.token(), map("outcome", "LOST", "version", open + 1)).error())
                .isEqualTo("VERSION_CONFLICT");
        ok(api.post("/site-placements/" + rackPlacement + "/recover", owner.token(), map("outcome", "LOST", "note", "Gone", "version", open)));
        desk = ok(api.get("/retail/recovery", owner.token())).data();
        assertThat(desk.path("lost").asInt()).isEqualTo(1);
        assertThat(desk.path("lostValue").path("GHS").decimalValue()).isEqualByComparingTo("1400");
        assertThat(desk.path("open").asInt()).isZero();
    }

    @Test
    @Order(6)
    void theGateAndAnotherOrganisationsOutlet() {
        Member plain = signUp("Plain Traders Ltd", "owner@plaintraders.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/retail/outlets", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/retail/recovery", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/retail/audit-plan", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        Member other = signUp("Other Drinks Ltd", "owner@otherdrinks.test");
        String org = ok(api.get("/organisation", other.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'RETAIL')");
        ok(api.post("/organisation/sectors", other.token(), Map.of("sectorCodes", List.of("RETAIL"))));
        assertThat(api.get("/retail/outlets/" + site, other.token()).error()).isEqualTo("OUTLET_NOT_FOUND");
        assertThat(api.patch("/retail/outlets/" + site, other.token(), map("note", "x")).error()).isEqualTo("OUTLET_NOT_FOUND");
        assertThat(api.post("/retail/volumes", other.token(), map("month", today().toString(), "lines",
                List.of(map("placementId", coolerPlacement, "cases", 1)))).error()).isEqualTo("PLACEMENT_NOT_FOUND");
        assertThat(api.post("/retail/recovery/requests", other.token(), map("placements", List.of(map("placementId", coolerPlacement, "version", 0)), "reason", "x")).error())
                .isEqualTo("PLACEMENT_NOT_FOUND");
        assertThat(ok(api.get("/retail/outlets", other.token())).data().path("outlets").asInt()).isZero();
    }

    private static String placementOf(JsonNode placements, String assetId) {
        for (JsonNode p : placements) if (p.path("assetId").asString().equals(assetId)) return p.path("id").asString();
        throw new AssertionError("No placement of " + assetId);
    }

    private static JsonNode equipmentOf(JsonNode detail, String assetId) {
        for (JsonNode e : detail.path("equipment")) if (e.path("assetId").asString().equals(assetId)) return e;
        throw new AssertionError("No equipment " + assetId);
    }

    /** Today on the app's clock, asked each time: a run that crosses midnight still agrees with the server. */
    private static LocalDate today() {
        return com.pointregister.utils.AppTime.today();
    }
}
