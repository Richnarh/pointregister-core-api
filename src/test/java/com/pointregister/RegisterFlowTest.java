package com.pointregister;

import com.pointregister.support.ApiClient;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The register in use, end to end (Phases 2 and 3): branches and rooms, members by role and branch, assets registered
 * with codes, custody (assign, acknowledge, return, check-out), moves, condition and damage, a movement between
 * branches dispatched and received, an exit held for Finance's approval, a stock-take counted and reconciled, global
 * search, scanning a code, the reports, and branch reach (a field officer sees only their branch; the rest is 404).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RegisterFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_register_flow");
    }

    Member owner;
    Member manager;
    Member finance;
    Member officer;
    String head;
    String kumasi;
    String headRoom;
    String headStore;
    String kumasiRoom;
    String laptops;
    String laptop;
    String laptopCode;
    String desk;

    @Test
    @Order(1)
    void anOrganisationWithBranchesRoomsAndPeople() {
        owner = signUp("Register Flow Ltd", "owner@register.test");
        head = owner.homeBranchId();
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS", "EDUCATION"))));
        kumasi = id(ok(api.post("/branches", owner.token(), Map.of("name", "Kumasi", "type", "BRANCH", "parentId", head, "code", "KSI"))));
        String site = id(ok(api.post("/locations", owner.token(), Map.of("branchId", head, "type", "SITE", "name", "Head site", "code", "HQ"))));
        headRoom = id(ok(api.post("/locations", owner.token(), Map.of("branchId", head, "parentId", site, "type", "ROOM", "name", "ICT room",
                "code", "HQ-1"))));
        headStore = id(ok(api.post("/locations", owner.token(), Map.of("branchId", head, "parentId", site, "type", "ROOM", "name", "Store",
                "code", "HQ-2"))));
        kumasiRoom = id(ok(api.post("/locations", owner.token(), Map.of("branchId", kumasi, "type", "SITE", "name", "Kumasi site",
                "code", "KSI-1"))));
        manager = invite(owner, "manager@register.test", "ASSET_MANAGER", head, List.of());
        finance = invite(owner, "finance@register.test", "FINANCE", head, List.of());
        officer = invite(owner, "officer@register.test", "FIELD_OFFICER", kumasi, List.of(kumasi));
        assertThat(officer.membershipId()).isNotBlank();
    }

    @Test
    @Order(2)
    void assetsAreRegisteredWithCodesAndATimeline() {
        laptops = category(manager, "GENERAL_BUSINESS", "COMPUTERS");
        JsonNode a = asset(manager, laptops, head, "Dell Latitude 1", "7800", "2025-06-10", 48);
        laptop = a.path("id").asString();
        laptopCode = a.path("code").asString();
        assertThat(laptopCode).isNotBlank();
        assertThat(a.path("status").asString()).isEqualTo("IN_USE");
        desk = asset(manager, category(manager, "EDUCATION", "FURNITURE"), kumasi, "Student desk 1", "420", "2024-02-01", 120)
                .path("id").asString();
        JsonNode events = ok(api.get("/assets/" + laptop + "/events", manager.token())).data();
        assertThat(events.toString()).contains("REGISTERED");
        // the list, narrowed to a branch
        JsonNode page = ok(api.get("/assets?branchId=" + kumasi, manager.token())).data();
        assertThat(page.path("pageResult").toString()).contains("Student desk 1").doesNotContain("Dell Latitude 1");
    }

    @Test
    @Order(3)
    void custodyAssignAcknowledgeReturnAndCheckOut() {
        JsonNode assigned = ok(api.post("/assets/" + laptop + "/assign", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "membershipId", finance.membershipId(), "note", "For the audit"))).data();
        String custody = assigned.path("custody").path("id").asString();
        assertThat(assigned.path("asset").path("custodianMembershipId").asString()).isEqualTo(finance.membershipId());
        ok(api.post("/custody/" + custody + "/acknowledge", finance.token(), null));
        assertThat(ok(api.get("/custody/mine", finance.token())).data().toString()).contains(laptop);
        // assigned already: a second hand-out is refused
        assertThat(api.post("/assets/" + laptop + "/assign", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "membershipId", manager.membershipId())).status()).isEqualTo(409);
        ok(api.post("/assets/" + laptop + "/return", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "condition", "GOOD", "status", "IN_STORE")));
        ok(api.post("/assets/" + laptop + "/checkout", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "membershipId", finance.membershipId(), "dueAt", java.time.OffsetDateTime.now().plusDays(3).toString())));
        ok(api.post("/assets/" + laptop + "/checkin", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "condition", "GOOD")));
        assertThat(ok(api.get("/assets/" + laptop + "/custody", manager.token())).data().size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @Order(4)
    void movesConditionAndDamage() {
        ok(api.post("/assets/" + laptop + "/move", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "locationId", headRoom, "note", "To the ICT room")));
        assertThat(ok(api.get("/assets/" + laptop, manager.token())).data().path("locationId").asString()).isEqualTo(headRoom);
        ok(api.post("/assets/" + laptop + "/condition", manager.token(), Map.of("version", version("/assets/" + laptop, manager),
                "condition", "FAIR", "note", "Worn keys")));
        JsonNode damage = ok(api.post("/assets/" + laptop + "/damage-reports", manager.token(), Map.of("version",
                version("/assets/" + laptop, manager), "cause", "ACCIDENT", "severity", "MINOR", "description", "Cracked hinge",
                "mediaIds", List.of(photo(manager))))).data();
        ok(api.post("/damage-reports/" + damage.path("id").asString() + "/resolve", manager.token(), Map.of("version",
                damage.path("version").asLong(), "resolution", "REPAIRED", "note", "Hinge replaced", "condition", "GOOD")));
        assertThat(ok(api.get("/assets/" + laptop + "/damage-reports", manager.token())).data().toString()).contains("RESOLVED");
    }

    @Test
    @Order(5)
    void aMovementBetweenBranchesIsDispatchedAndReceived() {
        JsonNode m = ok(api.post("/movements", manager.token(), Map.of("type", "BRANCH_TO_BRANCH", "fromBranchId", head, "toBranchId", kumasi,
                "notes", "Laptop for Kumasi", "assetIds", List.of(laptop)))).data();
        String id = m.path("movement").path("id").asString();
        JsonNode sent = ok(api.post("/movements/" + id + "/dispatch", manager.token(), Map.of("version", m.path("movement").path("version").asLong(),
                "items", List.of(Map.of("assetId", laptop)), "carrier", "Office van"))).data();
        assertThat(ok(api.get("/assets/" + laptop, manager.token())).data().path("status").asString()).isEqualTo("IN_TRANSIT");
        // the officer of Kumasi receives it into their room
        ok(api.post("/movements/" + id + "/receive", officer.token(), Map.of("version", sent.path("movement").path("version").asLong(),
                "items", List.of(Map.of("assetId", laptop)), "toLocationId", kumasiRoom)));
        JsonNode now = ok(api.get("/assets/" + laptop, manager.token())).data();
        assertThat(now.path("branchId").asString()).isEqualTo(kumasi);
        assertThat(now.path("status").asString()).isEqualTo("IN_USE");
    }

    @Test
    @Order(6)
    void branchReachAField0fficerSeesOnlyTheirBranch() {
        String hq = asset(manager, laptops, head, "Head office printer", "3000", "2025-01-01", 60).path("id").asString();
        assertThat(api.get("/assets/" + hq, officer.token()).status()).isEqualTo(404);
        assertThat(api.get("/assets/" + laptop, officer.token()).status()).isEqualTo(200);
        JsonNode page = ok(api.get("/assets", officer.token())).data().path("pageResult");
        assertThat(page.toString()).contains("Student desk 1").doesNotContain("Head office printer");
    }

    @Test
    @Order(7)
    void anExitWaitsForFinanceThenLeavesTheRegister() {
        ok(api.post("/approval-rules", owner.token(), Map.of("subjectType", "EXIT", "minValue", 1000, "level", 1, "approverRole", "FINANCE",
                "description", "Finance approves exits of GHS 1,000 or more")));
        String chair = asset(manager, laptops, head, "Old monitor", "2500", "2019-01-01", 60).path("id").asString();
        JsonNode exit = ok(api.post("/asset-exits", manager.token(), Map.of("assetId", chair, "version", version("/assets/" + chair, manager),
                "type", "SOLD", "reason", "Replaced", "proceeds", 300, "currency", "GHS", "counterparty", "Staff member",
                "mediaIds", List.of(document(manager))))).data();
        assertThat(exit.path("status").asString()).isEqualTo("PENDING_APPROVAL");
        // the requester cannot approve their own request
        assertThat(api.post("/asset-exits/" + exit.path("id").asString() + "/approve", manager.token(), Map.of("approve", true)).status())
                .isIn(403, 409);
        JsonNode decided = ok(api.post("/asset-exits/" + exit.path("id").asString() + "/approve", finance.token(),
                Map.of("approve", true, "note", "Fine"))).data();
        assertThat(decided.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(ok(api.get("/assets/" + chair, manager.token())).data().path("status").asString()).isEqualTo("DISPOSED");
    }

    @Test
    @Order(8)
    void aStocktakeIsCountedReconciledAndClosed() {
        String spare = asset(manager, laptops, head, "Spare laptop", "6000", "2025-03-01", 48).path("id").asString();
        String missing = asset(manager, laptops, head, "Lost tablet", "2000", "2025-03-01", 36).path("id").asString();
        String spareCode = ok(api.get("/assets/" + spare, manager.token())).data().path("code").asString();
        JsonNode t = ok(api.post("/stocktakes", manager.token(), Map.of("name", "Head office count", "branchId", head))).data();
        String id = t.path("id").asString();
        t = ok(api.post("/stocktakes/" + id + "/start", manager.token(), Map.of("version", t.path("version").asLong()))).data();
        // the spare is found in the store (not where the register has it); one code is unknown
        ok(api.post("/stocktakes/" + id + "/scans", manager.token(), Map.of("scans", List.of(
                Map.of("clientId", "c1", "method", "SCAN", "code", spareCode, "locationId", headStore),
                Map.of("clientId", "c2", "method", "SCAN", "code", "NOT-OURS-1")))));
        t = ok(api.post("/stocktakes/" + id + "/finish-count", manager.token(), Map.of("version", version("/stocktakes/" + id, manager)))).data();
        JsonNode lines = ok(api.get("/stocktakes/" + id + "/lines?size=100", manager.token())).data().path("pageResult");
        assertThat(lines.toString()).contains(missing);
        List<Map<String, Object>> resolutions = new java.util.ArrayList<>();
        for (JsonNode l : lines) {
            if (!l.path("needsReconciling").asBoolean()) continue;
            String result = l.path("result").asString();
            Map<String, Object> r = new HashMap<>();
            r.put("lineId", l.path("id").asString());
            r.put("resolution", "WRONG_LOCATION".equals(result) ? "RELOCATE" : "IGNORE");
            if (!"WRONG_LOCATION".equals(result)) r.put("note", "Out for repair during the count");
            resolutions.add(r);
        }
        if (!resolutions.isEmpty()) ok(api.post("/stocktakes/" + id + "/reconcile", manager.token(), Map.of("lines", resolutions)));
        // the unknown code is settled before the count closes: left off the register, with a reason
        assertThat(api.post("/stocktakes/" + id + "/close", manager.token(), Map.of("version", version("/stocktakes/" + id, manager))).error())
                .isEqualTo("STOCKTAKE_UNRECONCILED");
        ok(api.post("/stocktakes/" + id + "/unknown-codes", manager.token(), Map.of("code", "NOT-OURS-1",
                "note", "A contractor's tool, not ours")));
        // the manager settled differences by ignoring them, so someone else closes the count (segregation of duties)
        assertThat(api.post("/stocktakes/" + id + "/close", manager.token(), Map.of("version", version("/stocktakes/" + id, manager))).error())
                .isEqualTo("SEPARATE_CLOSER_REQUIRED");
        JsonNode closed = ok(api.post("/stocktakes/" + id + "/close", owner.token(), Map.of("version", version("/stocktakes/" + id, manager))))
                .data();
        assertThat(closed.path("status").asString()).isEqualTo("CLOSED");
        assertThat(ok(api.get("/assets/" + spare, manager.token())).data().path("locationId").asString()).isEqualTo(headStore);
    }

    @Test
    @Order(9)
    void searchScanAndReports() {
        JsonNode found = ok(api.get("/search?q=" + laptopCode, manager.token())).data();
        assertThat(found.path("assets").toString()).contains(laptop);
        assertThat(ok(api.get("/scan/" + laptopCode, manager.token())).data().toString()).contains(laptop);
        // the officer's search stays inside Kumasi
        assertThat(ok(api.get("/search?q=printer", officer.token())).data().path("assets").toString()).doesNotContain("Head office printer");
        for (String type : List.of("register", "by-branch", "by-custodian", "missing")) {
            ApiClient.FileResponse pdf = api.file("/reports/" + type + "?format=pdf", manager.token());
            assertThat(pdf.status()).as(type).isEqualTo(200);
            assertThat(new String(pdf.bytes(), 0, 4)).as(type).isEqualTo("%PDF");
        }
        ApiClient.FileResponse xlsx = api.file("/reports/register?format=xlsx", manager.token());
        assertThat(xlsx.status()).isEqualTo(200);
        assertThat(xlsx.bytes()[0]).isEqualTo((byte) 'P');
        ApiClient.FileResponse passport = api.file("/assets/" + laptop + "/passport", manager.token());
        assertThat(passport.status()).isEqualTo(200);
        assertThat(api.file("/reports/no-such-report", manager.token()).status()).isEqualTo(404);
    }

    @Test
    @Order(10)
    void theAuditLogRecordedTheWork() {
        JsonNode log = ok(api.get("/audit-log?size=200", owner.token())).data();
        assertThat(log.path("count").asLong()).isGreaterThan(10);
    }
}
