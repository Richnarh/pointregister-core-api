package com.pointregister;

import com.pointregister.support.ApiClient.Response;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The General Business pack, end to end (Phase 9): a field officer asks for two laptops, the owner approves and issues
 * them from the store (the request fulfilled, the officer holding both); a declined request; an all risks policy on
 * three assets, the uncovered printer, a claim lodged, approved and settled, another keeping its asset on the policy,
 * the renewal carrying the assets over, the renewal cancelled; the officer leaves: a clearance lists what they hold,
 * one laptop back, a checked-out printer checked in, the other laptop lost and charged, completed with its certificate;
 * the features off for an organisation without the sector, and another organisation's records not found.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BusinessFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_business_flow");
    }

    Member owner;
    Member officer;
    String head;
    String laptop1;
    String laptop2;
    String desk;
    String printer;
    String request;
    String policy;
    String claim;
    String clearance;

    @Test
    @Order(1)
    void anOfficerAsksForTwoLaptopsAndGetsThem() {
        owner = signUp("Business Flow Ltd", "owner@bizflow.test");
        head = owner.homeBranchId();
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        officer = invite(owner, "officer@bizflow.test", "FIELD_OFFICER", head, List.of(head));
        String computers = category(owner, "GENERAL_BUSINESS", "COMPUTERS");
        laptop1 = inStore(computers, "Lenovo ThinkPad 1", "8900");
        laptop2 = inStore(computers, "Lenovo ThinkPad 2", "8900");
        desk = asset(owner, category(owner, "GENERAL_BUSINESS", "FURNITURE"), head, "Executive desk", "2400", "2025-01-01", 120).path("id").asString();
        printer = asset(owner, category(owner, "GENERAL_BUSINESS", "PRINTERS"), head, "HP LaserJet", "4200", "2025-01-01", 60).path("id").asString();

        assertThat(refused(api.post("/business/requests", officer.token(), map("item", " ", "quantity", 1)), 400)).isEqualTo("ITEM_REQUIRED");
        assertThat(refused(api.post("/business/requests", officer.token(), map("item", "Laptops", "quantity", 51)), 400)).isEqualTo("QUANTITY_INVALID");
        assertThat(refused(api.post("/business/requests", officer.token(), map("item", "Laptops", "neededBy", today().minusDays(1).toString())), 400))
                .isEqualTo("DATE_INVALID");
        JsonNode r = ok(api.post("/business/requests", officer.token(), map("item", "Laptops for the new auditors", "quantity", 2,
                "categoryId", computers, "neededBy", today().plusDays(7).toString(), "priority", "URGENT", "reason", "Two join on Monday"))).data();
        request = r.path("id").asString();
        assertThat(r.path("number").asString()).startsWith("ER-" + today().getYear() + "-");
        assertThat(r.path("status").asString()).isEqualTo("SUBMITTED");
        assertThat(r.path("branchId").asString()).isEqualTo(head);
        assertThat(r.path("mine").asBoolean()).isTrue();
        // the officer may ask, not approve
        assertThat(api.post("/business/requests/" + request + "/approve", officer.token(), map("version", r.path("version").asLong())).status())
                .isEqualTo(403);
        JsonNode mine = ok(api.get("/business/requests", officer.token())).data();
        assertThat(mine.path("count").asInt()).isEqualTo(1);
        assertThat(mine.path("byStatus").path("SUBMITTED").asInt()).isEqualTo(1);

        assertThat(refused(api.post("/business/requests/" + request + "/approve", owner.token(), map("version", 99)), 409)).isEqualTo("VERSION_CONFLICT");
        JsonNode approved = ok(api.post("/business/requests/" + request + "/approve", owner.token(), map("version", r.path("version").asLong(),
                "note", "Take two from the store"))).data();
        assertThat(approved.path("status").asString()).isEqualTo("APPROVED");
        assertThat(approved.path("decidedByName").asString()).isNotBlank();
        JsonNode candidates = ok(api.get("/business/requests/" + request + "/candidates", owner.token())).data();
        assertThat(candidates.size()).isEqualTo(2);

        // all or nothing: the desk is in use, so the laptop before it is not handed out either
        Response notInStore = api.post("/business/requests/" + request + "/issue", owner.token(), map("version", approved.path("version").asLong(),
                "assetIds", List.of(laptop1, desk)));
        assertThat(refused(notInStore, 409)).isEqualTo("ASSET_NOT_IN_STORE");
        assertThat(notInStore.data().path("assetId").asString()).isEqualTo(desk);
        assertThat(ok(api.get("/assets/" + laptop1, owner.token())).data().path("status").asString()).isEqualTo("IN_STORE");
        JsonNode one = ok(api.post("/business/requests/" + request + "/issue", owner.token(), map("version", approved.path("version").asLong(),
                "assetIds", List.of(laptop1), "condition", "NEW"))).data();
        assertThat(one.path("issued").asInt()).isEqualTo(1);
        assertThat(one.path("status").asString()).isEqualTo("APPROVED");
        assertThat(refused(api.post("/business/requests/" + request + "/issue", owner.token(), map("version", one.path("version").asLong(),
                "assetIds", List.of(laptop1))), 409)).isEqualTo("ALREADY_ISSUED");
        JsonNode both = ok(api.post("/business/requests/" + request + "/issue", owner.token(), map("version", one.path("version").asLong(),
                "assetIds", List.of(laptop2)))).data();
        assertThat(both.path("status").asString()).isEqualTo("FULFILLED");
        assertThat(both.path("issues").size()).isEqualTo(2);
        assertThat(both.path("issues").get(0).path("withRequester").asBoolean()).isTrue();
        assertThat(ok(api.get("/assets/" + laptop2, owner.token())).data().path("custodianMembershipId").asString()).isEqualTo(officer.membershipId());
        assertThat(refused(api.post("/business/requests/" + request + "/issue", owner.token(), map("version", both.path("version").asLong(),
                "assetIds", List.of(desk))), 409)).isEqualTo("STATUS_INVALID");

        // declined: a reason is needed; a declined request is not cancelled
        JsonNode chair = ok(api.post("/business/requests", officer.token(), map("item", "A standing desk"))).data();
        String chairId = chair.path("id").asString();
        assertThat(refused(api.post("/business/requests/" + chairId + "/decline", owner.token(), map("version", chair.path("version").asLong())), 400))
                .isEqualTo("NOTE_REQUIRED");
        JsonNode declined = ok(api.post("/business/requests/" + chairId + "/decline", owner.token(), map("version", chair.path("version").asLong(),
                "note", "Not in this year's budget"))).data();
        assertThat(declined.path("status").asString()).isEqualTo("DECLINED");
        assertThat(refused(api.post("/business/requests/" + chairId + "/cancel", officer.token(), map("version", declined.path("version").asLong())), 409))
                .isEqualTo("STATUS_INVALID");
        JsonNode all = ok(api.get("/business/requests", owner.token())).data();
        assertThat(all.path("byStatus").path("FULFILLED").asInt()).isEqualTo(1);
        assertThat(all.path("byStatus").path("DECLINED").asInt()).isEqualTo(1);
        assertThat(all.path("open").asInt()).isZero();
        assertThat(ok(api.get("/business/requests?status=DECLINED", owner.token())).data().path("list").size()).isEqualTo(1);
    }

    @Test
    @Order(2)
    void aPolicyItsAssetsAClaimAndTheRenewal() {
        Map<String, Object> body = map("policyNumber", "ALL-2026-0047", "insurer", "Enterprise Insurance", "broker", "Marsh Ghana", "kind", "ALL_RISKS",
                "startsOn", today().minusDays(300).toString(), "endsOn", today().plusDays(20).toString(), "sumInsured", 250000, "premium", 1875,
                "excess", 500, "currency", "GHS");
        JsonNode p = ok(api.post("/business/policies", owner.token(), body)).data();
        policy = p.path("id").asString();
        assertThat(p.path("status").asString()).isEqualTo("EXPIRING");
        assertThat(refused(api.post("/business/policies", owner.token(), body), 409)).isEqualTo("POLICY_EXISTS");
        Map<String, Object> backwards = new HashMap<>(body);
        backwards.put("policyNumber", "X-1");
        backwards.put("endsOn", today().minusDays(400).toString());
        assertThat(refused(api.post("/business/policies", owner.token(), backwards), 400)).isEqualTo("PERIOD_INVALID");

        JsonNode covered = ok(api.post("/business/policies/" + policy + "/assets", owner.token(), map("version", p.path("version").asLong(),
                "assetIds", List.of(laptop1, laptop2, desk)))).data();
        assertThat(covered.path("assets").asInt()).isEqualTo(3);
        assertThat(covered.path("coveredAssets").size()).isEqualTo(3);
        assertThat(covered.path("coveredValue").decimalValue()).isEqualByComparingTo("20200");

        JsonNode summary = ok(api.get("/business/insurance/summary", owner.token())).data();
        assertThat(summary.path("inForce").asInt()).isEqualTo(1);
        assertThat(summary.path("assets").asInt()).isEqualTo(4);
        assertThat(summary.path("covered").asInt()).isEqualTo(3);
        assertThat(summary.path("uncovered").asInt()).isEqualTo(1);
        assertThat(summary.path("renewalsDue").get(0).path("id").asString()).isEqualTo(policy);
        JsonNode uncovered = ok(api.get("/business/insurance/uncovered", owner.token())).data();
        assertThat(uncovered.path("count").asInt()).isEqualTo(1);
        assertThat(uncovered.path("list").get(0).path("assetId").asString()).isEqualTo(printer);

        assertThat(refused(api.post("/business/claims", owner.token(), claimBody(printer, today().minusDays(3), "4200")), 409)).isEqualTo("ASSET_NOT_COVERED");
        assertThat(refused(api.post("/business/claims", owner.token(), claimBody(laptop1, today().minusDays(400), "8000")), 409))
                .isEqualTo("INCIDENT_OUTSIDE_COVER");
        JsonNode c = ok(api.post("/business/claims", owner.token(), claimBody(laptop1, today().minusDays(3), "8000"))).data();
        assertThat(c.path("policyCurrency").asString()).isEqualTo("GHS");
        claim = c.path("id").asString();
        assertThat(c.path("status").asString()).isEqualTo("LODGED");
        assertThat(c.path("number").asString()).startsWith("IC-");
        assertThat(c.path("currency").asString()).isEqualTo("GHS");
        assertThat(refused(api.patch("/business/claims/" + claim, owner.token(), map("version", c.path("version").asLong(), "status", "SETTLED")), 409))
                .isEqualTo("STATUS_INVALID");
        assertThat(refused(api.patch("/business/claims/" + claim, owner.token(), map("version", c.path("version").asLong(), "status", "APPROVED")), 400))
                .isEqualTo("AMOUNT_REQUIRED");
        assertThat(refused(api.patch("/business/claims/" + claim, owner.token(), map("version", c.path("version").asLong(), "status", "APPROVED",
                "approvedAmount", 9000)), 400)).isEqualTo("AMOUNT_INVALID");
        JsonNode a = ok(api.patch("/business/claims/" + claim, owner.token(), map("version", c.path("version").asLong(), "status", "APPROVED",
                "approvedAmount", 7500, "insurerReference", "ENT-CLM-88"))).data();
        assertThat(a.path("status").asString()).isEqualTo("APPROVED");
        JsonNode s = ok(api.patch("/business/claims/" + claim, owner.token(), map("version", a.path("version").asLong(), "status", "SETTLED",
                "settledAmount", 7000))).data();
        assertThat(s.path("status").asString()).isEqualTo("SETTLED");
        assertThat(s.path("settledOn").asString()).isEqualTo(today().toString());
        assertThat(s.path("daysOpen").isNull() || s.path("daysOpen").isMissingNode()).isTrue();

        // an open claim keeps its asset on the policy
        ok(api.post("/business/claims", owner.token(), claimBody(laptop2, today().minusDays(1), "900")));
        long v = version("/business/policies/" + policy, owner);
        assertThat(refused(api.send("DELETE", "/business/policies/" + policy + "/assets/" + laptop2 + "?version=" + v, owner.token(), null, null), 409))
                .isEqualTo("CLAIM_OPEN");
        JsonNode off = ok(api.send("DELETE", "/business/policies/" + policy + "/assets/" + desk + "?version=" + v, owner.token(), null, null)).data();
        assertThat(off.path("assets").asInt()).isEqualTo(2);
        JsonNode claims = ok(api.get("/business/claims", owner.token())).data();
        assertThat(claims.path("count").asInt()).isEqualTo(2);
        assertThat(claims.path("open").asInt()).isEqualTo(1);
        assertThat(claims.path("settledByCurrency").path("GHS").decimalValue()).isEqualByComparingTo("7000");

        JsonNode renewal = ok(api.post("/business/policies/" + policy + "/renew", owner.token(), map("version", off.path("version").asLong(),
                "premium", 1990))).data();
        assertThat(renewal.path("startsOn").asString()).isEqualTo(today().plusDays(21).toString());
        assertThat(renewal.path("status").asString()).isEqualTo("UPCOMING");
        assertThat(renewal.path("renewedFromId").asString()).isEqualTo(policy);
        assertThat(renewal.path("assets").asInt()).isEqualTo(2);
        assertThat(renewal.path("premium").decimalValue()).isEqualByComparingTo("1990");
        JsonNode old = ok(api.get("/business/policies/" + policy, owner.token())).data();
        assertThat(old.path("renewedById").asString()).isEqualTo(renewal.path("id").asString());
        assertThat(refused(api.post("/business/policies/" + policy + "/renew", owner.token(), map("version", old.path("version").asLong())), 409))
                .isEqualTo("ALREADY_RENEWED");
        String renewalId = renewal.path("id").asString();
        JsonNode cancelled = ok(api.post("/business/policies/" + renewalId + "/cancel", owner.token(), map("version", renewal.path("version").asLong(),
                "reason", "Moved to another insurer"))).data();
        assertThat(cancelled.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(refused(api.post("/business/policies/" + renewalId + "/assets", owner.token(), map("version", cancelled.path("version").asLong(),
                "assetIds", List.of(desk))), 409)).isEqualTo("POLICY_CLOSED");
        JsonNode cover = ok(api.get("/business/assets/" + laptop1 + "/insurance", owner.token())).data();
        assertThat(cover.path("covered").asBoolean()).isTrue();
        assertThat(cover.path("policies").size()).isEqualTo(2);
        assertThat(cover.path("claims").size()).isEqualTo(1);
        assertThat(ok(api.get("/business/policies?status=CANCELLED", owner.token())).data().path("list").size()).isEqualTo(1);
    }

    @Test
    @Order(3)
    void theOfficerLeavesAndIsCleared() {
        ok(api.post("/assets/" + printer + "/checkout", owner.token(), map("version", version("/assets/" + printer, owner),
                "membershipId", officer.membershipId(), "dueAt", java.time.OffsetDateTime.now().plusDays(3).toString())));
        JsonNode holdings = ok(api.get("/business/clearances/holdings?membershipId=" + officer.membershipId(), owner.token())).data();
        assertThat(holdings.path("items").size()).isEqualTo(3);
        assertThat(refused(api.post("/business/clearances", owner.token(), map("membershipId", officer.membershipId(), "reason", "RESIGNED")), 400))
                .isEqualTo("LAST_DAY_REQUIRED");
        JsonNode c = ok(api.post("/business/clearances", owner.token(), map("membershipId", officer.membershipId(),
                "lastDay", today().plusDays(3).toString(), "reason", "RESIGNED", "note", "Exit interview on Friday"))).data();
        clearance = c.path("id").asString();
        assertThat(c.path("number").asString()).startsWith("LC-");
        assertThat(c.path("items").asInt()).isEqualTo(3);
        assertThat(c.path("pending").asInt()).isEqualTo(3);
        // its last day is to come: open, not overdue
        JsonNode overdue = ok(api.get("/business/clearances?overdue=true", owner.token())).data();
        assertThat(overdue.path("list").size()).isZero();
        assertThat(overdue.path("byStatus").path("OPEN").asInt()).isEqualTo(1);
        assertThat(refused(api.post("/business/clearances", owner.token(), map("membershipId", officer.membershipId(),
                "lastDay", today().plusDays(3).toString(), "reason", "RESIGNED")), 409)).isEqualTo("CLEARANCE_OPEN");
        assertThat(refused(api.post("/business/clearances/" + clearance + "/complete", owner.token(), map("version", c.path("version").asLong())), 409))
                .isEqualTo("ITEMS_PENDING");

        JsonNode back = ok(api.post("/business/clearances/" + clearance + "/items/" + laptop1 + "/resolve", owner.token(), map("version",
                c.path("version").asLong(), "outcome", "RETURNED", "condition", "FAIR", "note", "Scratched lid"))).data();
        assertThat(back.path("returned").asInt()).isEqualTo(1);
        assertThat(ok(api.get("/assets/" + laptop1, owner.token())).data().path("custodianMembershipId").isNull()
                || ok(api.get("/assets/" + laptop1, owner.token())).data().path("custodianMembershipId").isMissingNode()).isTrue();
        assertThat(refused(api.post("/business/clearances/" + clearance + "/items/" + laptop1 + "/resolve", owner.token(), map("version",
                back.path("version").asLong(), "outcome", "RETURNED")), 409)).isEqualTo("ALREADY_RESOLVED");
        JsonNode checkedIn = ok(api.post("/business/clearances/" + clearance + "/items/" + printer + "/resolve", owner.token(), map("version",
                back.path("version").asLong(), "outcome", "RETURNED"))).data();
        assertThat(refused(api.post("/business/clearances/" + clearance + "/items/" + laptop2 + "/resolve", owner.token(), map("version",
                checkedIn.path("version").asLong(), "outcome", "REASSIGNED")), 400)).isEqualTo("MEMBER_REQUIRED");
        assertThat(refused(api.post("/business/clearances/" + clearance + "/items/" + laptop2 + "/resolve", owner.token(), map("version",
                checkedIn.path("version").asLong(), "outcome", "REASSIGNED", "toMembershipId", officer.membershipId())), 400)).isEqualTo("SAME_MEMBER");
        assertThat(refused(api.get("/business/clearances/" + clearance + "/certificate", owner.token()), 409)).isEqualTo("CLEARANCE_NOT_CLEARED");
        JsonNode lost = ok(api.post("/business/clearances/" + clearance + "/items/" + laptop2 + "/resolve", owner.token(), map("version",
                checkedIn.path("version").asLong(), "outcome", "LOST", "chargeAmount", 1200, "note", "Lost on a trotro"))).data();
        assertThat(lost.path("pending").asInt()).isZero();
        assertThat(lost.path("lost").asInt()).isEqualTo(1);
        assertThat(lost.path("charges").path("GHS").decimalValue()).isEqualByComparingTo("1200");
        assertThat(ok(api.get("/assets/" + laptop2, owner.token())).data().path("status").asString()).isEqualTo("MISSING");
        JsonNode done = ok(api.post("/business/clearances/" + clearance + "/complete", owner.token(), map("version", lost.path("version").asLong()))).data();
        assertThat(done.path("status").asString()).isEqualTo("CLEARED");
        assertThat(api.file("/business/clearances/" + clearance + "/certificate", owner.token()).status()).isEqualTo(200);
        assertThat(ok(api.get("/business/clearances?status=CLEARED", owner.token())).data().path("list").size()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void theGateAndAnotherOrganisationsRecords() {
        Member plain = signUp("Plain School Ltd", "owner@plainschool.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("EDUCATION"))));
        assertThat(api.get("/business/requests", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/business/policies", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/business/clearances", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        Member other = signUp("Other Business Ltd", "owner@otherbiz.test");
        ok(api.post("/organisation/sectors", other.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(refused(api.get("/business/requests/" + request, other.token()), 404)).isEqualTo("REQUEST_NOT_FOUND");
        assertThat(refused(api.get("/business/policies/" + policy, other.token()), 404)).isEqualTo("POLICY_NOT_FOUND");
        assertThat(refused(api.get("/business/claims/" + claim, other.token()), 404)).isEqualTo("CLAIM_NOT_FOUND");
        assertThat(refused(api.get("/business/clearances/" + clearance, other.token()), 404)).isEqualTo("CLEARANCE_NOT_FOUND");
        assertThat(ok(api.get("/business/policies", other.token())).data().path("count").asInt()).isZero();
    }

    private String inStore(String category, String name, String cost) {
        Response r = api.post("/assets", owner.token(), map("categoryId", category, "branchId", head, "name", name, "acquisitionCost",
                new java.math.BigDecimal(cost), "currency", "GHS", "acquisitionDate", "2026-01-01", "status", "IN_STORE"));
        return ok(r).data().path("id").asString();
    }

    private Map<String, Object> claimBody(String asset, LocalDate incident, String amount) {
        return map("policyId", policy, "assetId", asset, "incidentOn", incident.toString(), "kind", "THEFT", "description",
                "Taken from a parked car", "policeReport", "OSU/CID/2231", "amountClaimed", new java.math.BigDecimal(amount));
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Africa/Accra"));
    }
}
