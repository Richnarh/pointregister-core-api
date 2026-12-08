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
 * The Hospitality pack's own features, end to end (Phase 9): a room made a guest room, its checklist due, begun (one at a
 * time), failed and the flag raised; a guest's damage to the TV charged with its damage report, to towels taken off the
 * linen's count, charged, paid and waived; the linen counted, discarded and bought against its par level; the features
 * off for an organisation without the pack, and another organisation's room not found.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HospitalityFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_hospitality_flow");
    }

    Member owner;
    String head;
    String location;
    String room;
    String tv;
    String towels;
    String tvCharge;
    String towelCharge;

    @Test
    @Order(1)
    void aHotelWithARoomATvAndTowels() {
        owner = signUp("Hospitality Flow Hotel", "owner@hotelflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'HOSPITALITY')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("HOSPITALITY"))));
        location = id(ok(api.post("/locations", owner.token(), Map.of("branchId", head, "type", "ROOM", "name", "Room 101", "code", "R101"))));
        tv = asset(owner, category(owner, "HOSPITALITY", "ROOM_ELECTRONICS"), head, "Samsung 43in TV", "3200", "2025-01-01", 60,
                map("room_number", "101", "guest_charge", 2500, "brand", "Samsung")).path("id").asString();
        ok(api.post("/assets/" + tv + "/move", owner.token(), map("version", version("/assets/" + tv, owner), "locationId", location)));
        towels = asset(owner, category(owner, "HOSPITALITY", "LINEN"), head, "Bath towels", "9000", "2026-01-01", 24,
                map("quantity", 180, "par_level", 200, "guest_charge", 45)).path("id").asString();
        // the asset list: the branch itself only, and in no one's custody (or in a member's)
        assertThat(ok(api.get("/assets?branchId=" + head + "&branchOnly=true&noCustodian=true", owner.token())).data().path("count").asInt())
                .isEqualTo(2);
        assertThat(ok(api.get("/assets?custodianMembershipId=" + owner.membershipId(), owner.token())).data().path("count").asInt()).isZero();
    }

    @Test
    @Order(2)
    void theRoomIsAGuestRoomAndItsChecklistIsDue() {
        JsonNode r = ok(api.post("/hospitality/rooms", owner.token(), map("locationId", location, "roomNumber", "101", "roomType", "DELUXE", "beds", 2,
                "checklistDays", 3))).data();
        room = r.path("id").asString();
        assertThat(r.path("items").asInt()).isEqualTo(1);
        assertThat(r.path("flags").toString()).contains("CHECKLIST_DUE");
        assertThat(r.path("checklistDue").asString()).isEqualTo(today().toString());
        assertThat(api.post("/hospitality/rooms", owner.token(), map("locationId", location, "roomNumber", "101")).error()).isEqualTo("ROOM_EXISTS");
        assertThat(api.post("/hospitality/rooms", owner.token(), map("locationId", head, "roomNumber", "1")).error()).isEqualTo("LOCATION_NOT_FOUND");
        String floor = id(ok(api.post("/locations", owner.token(), Map.of("branchId", head, "type", "FLOOR", "name", "First floor", "code", "F1"))));
        assertThat(api.post("/hospitality/rooms", owner.token(), map("locationId", floor, "roomNumber", "1")).error()).isEqualTo("NOT_A_ROOM");
        // no room checklist made yet
        assertThat(api.post("/hospitality/rooms/" + room + "/checklists", owner.token(), Map.of()).error()).isEqualTo("CHECKLIST_REQUIRED");
        ok(api.post("/inspection-templates", owner.token(), map("name", "Room check", "kind", "ROOM", "items", List.of(
                map("key", "bed", "label", "Bed made", "type", "CHECK", "required", true),
                map("key", "tv", "label", "TV works", "type", "PASS_FAIL", "required", true)))));
        JsonNode check = ok(api.post("/hospitality/rooms/" + room + "/checklists", owner.token(), Map.of())).data();
        assertThat(check.path("contextType").asString()).isEqualTo("HOSPITALITY_ROOM");
        assertThat(check.path("locationId").asString()).isEqualTo(location);
        assertThat(api.post("/hospitality/rooms/" + room + "/checklists", owner.token(), Map.of()).error()).isEqualTo("CHECKLIST_OPEN");
        String inspection = check.path("id").asString();
        JsonNode answered = ok(api.put("/inspections/" + inspection + "/answers", owner.token(), map("answers", List.of(
                map("key", "bed", "value", "true"), map("key", "tv", "value", "FAIL", "note", "Screen cracked"))))).data();
        ok(api.post("/inspections/" + inspection + "/complete", owner.token(), map("version", answered.path("version").asLong())));
        JsonNode after = ok(api.get("/hospitality/rooms/" + room, owner.token())).data();
        assertThat(after.path("room").path("lastChecklist").path("result").asString()).isEqualTo("FAIL");
        assertThat(after.path("room").path("flags").toString()).contains("CHECKLIST_FAILED").doesNotContain("CHECKLIST_DUE");
        assertThat(after.path("room").path("checklistDue").asString()).isEqualTo(today().plusDays(3).toString());
        assertThat(after.path("checklists").get(0).path("failed").asInt()).isEqualTo(1);
        assertThat(after.path("items").get(0).path("guestCharge").decimalValue()).isEqualByComparingTo("2500");
        JsonNode list = ok(api.get("/hospitality/rooms?flag=CHECKLIST_FAILED", owner.token())).data();
        assertThat(list.path("rooms").asInt()).isEqualTo(1);
        assertThat(list.path("byType").path("DELUXE").asInt()).isEqualTo(1);
        // the counts are of every room, whatever the type asked for
        JsonNode suites = ok(api.get("/hospitality/rooms?roomType=SUITE", owner.token())).data();
        assertThat(suites.path("rooms").asInt()).isZero();
        assertThat(suites.path("byType").path("DELUXE").asInt()).isEqualTo(1);
        assertThat(after.path("items").get(0).path("linen").asBoolean()).isFalse();
        assertThat(after.path("items").get(0).path("currency").asString()).isEqualTo("GHS");
    }

    @Test
    @Order(3)
    void aGuestsDamageIsChargedWithItsReportAndTheTowelsComeOffTheCount() {
        JsonNode d = ok(api.post("/hospitality/damage", owner.token(), map("roomId", room, "assetId", tv, "guestName", "Kofi Mensah",
                "stayReference", "RES-4471", "description", "Screen cracked", "mediaIds", List.of(photo(owner))))).data();
        tvCharge = d.path("id").asString();
        assertThat(d.path("number").asString()).startsWith("GD-" + today().getYear() + "-");
        assertThat(d.path("amount").decimalValue()).isEqualByComparingTo("2500");
        assertThat(d.path("damageReportId").isNull()).isFalse();
        assertThat(ok(api.get("/assets/" + tv + "/damage-reports", owner.token())).data().size()).isEqualTo(1);
        // the towels: three, at the guest charge, off the linen's count
        JsonNode t = ok(api.post("/hospitality/damage", owner.token(), map("roomId", room, "assetId", towels, "quantity", 3, "guestName", "Kofi Mensah",
                "description", "Towels stained with hair dye"))).data();
        towelCharge = t.path("id").asString();
        assertThat(t.path("amount").decimalValue()).isEqualByComparingTo("135");
        assertThat(ok(api.get("/hospitality/par-stock", owner.token())).data().path("list").get(0).path("quantity").asInt()).isEqualTo(177);
        assertThat(api.post("/hospitality/damage", owner.token(), map("roomId", room, "guestName", "x", "description", "Carpet burn")).error())
                .isEqualTo("AMOUNT_REQUIRED");
        assertThat(api.post("/hospitality/damage", owner.token(), map("roomId", room, "assetId", towels, "quantity", 500, "guestName", "x",
                "description", "y")).error()).isEqualTo("QUANTITY_INVALID");
        // charged to the bill, then paid; the towels waived
        JsonNode charged = ok(api.patch("/hospitality/damage/" + tvCharge, owner.token(), map("version", d.path("version").asLong(), "status", "CHARGED"))).data();
        assertThat(api.patch("/hospitality/damage/" + tvCharge, owner.token(), map("version", charged.path("version").asLong(), "amount", 10)).error())
                .isEqualTo("DAMAGE_CHARGED");
        JsonNode paid = ok(api.patch("/hospitality/damage/" + tvCharge, owner.token(), map("version", charged.path("version").asLong(), "status", "PAID",
                "receiptReference", "RCT-0099"))).data();
        assertThat(paid.path("paidOn").asString()).isEqualTo(today().toString());
        assertThat(api.patch("/hospitality/damage/" + towelCharge, owner.token(), map("version", t.path("version").asLong(), "status", "PAID")).error())
                .isEqualTo("STATUS_INVALID");
        assertThat(api.patch("/hospitality/damage/" + towelCharge, owner.token(), map("version", t.path("version").asLong(), "status", "WAIVED")).error())
                .isEqualTo("REASON_REQUIRED");
        ok(api.patch("/hospitality/damage/" + towelCharge, owner.token(), map("version", t.path("version").asLong(), "status", "WAIVED",
                "reason", "Loyal guest")));
        JsonNode all = ok(api.get("/hospitality/damage", owner.token())).data();
        assertThat(all.path("totals").path("amounts").path("PAID").decimalValue()).isEqualByComparingTo("2500");
        assertThat(all.path("totals").path("byStatus").path("WAIVED").asInt()).isEqualTo(1);
        // one status listed, every status counted; by currency; one charge by id or number
        JsonNode paidOnly = ok(api.get("/hospitality/damage?status=PAID", owner.token())).data();
        assertThat(paidOnly.path("list").size()).isEqualTo(1);
        assertThat(paidOnly.path("totals").path("byStatus").path("WAIVED").asInt()).isEqualTo(1);
        assertThat(paidOnly.path("totals").path("byCurrency").path("PAID").path("GHS").decimalValue()).isEqualByComparingTo("2500");
        String number = ok(api.get("/hospitality/damage/" + tvCharge, owner.token())).data().path("number").asString();
        assertThat(ok(api.get("/hospitality/damage?number=" + number.toLowerCase(), owner.token())).data().path("list").get(0).path("id").asString())
                .isEqualTo(tvCharge);
    }

    @Test
    @Order(4)
    void theLinenIsCountedDiscardedAndBoughtAgainstItsPar() {
        JsonNode lines = ok(api.post("/hospitality/par-stock/entries", owner.token(), map("lines", List.of(
                map("assetId", towels, "kind", "COUNT", "quantity", 170, "note", "Monthly count"))))).data();
        assertThat(lines.get(0).path("quantity").asInt()).isEqualTo(170);
        assertThat(lines.get(0).path("shortfall").asInt()).isEqualTo(30);
        assertThat(lines.get(0).path("lastCountedOn").asString()).isEqualTo(today().toString());
        ok(api.post("/hospitality/par-stock/entries", owner.token(), map("lines", List.of(map("assetId", towels, "kind", "DISCARD", "quantity", 10)))));
        assertThat(api.post("/hospitality/par-stock/entries", owner.token(), map("lines", List.of(map("assetId", towels, "kind", "DISCARD", "quantity", 160))))
                .error()).isEqualTo("QUANTITY_INVALID");
        assertThat(api.post("/hospitality/par-stock/entries", owner.token(), map("lines", List.of(map("assetId", tv, "kind", "COUNT", "quantity", 1))))
                .error()).isEqualTo("NOT_LINEN");
        assertThat(api.post("/hospitality/par-stock/entries", owner.token(), map("entryOn", today().plusDays(1).toString(), "lines",
                List.of(map("assetId", towels, "kind", "PURCHASE", "quantity", 5)))).error()).isEqualTo("DATE_IN_FUTURE");
        ok(api.post("/hospitality/par-stock/entries", owner.token(), map("lines", List.of(map("assetId", towels, "kind", "PURCHASE", "quantity", 60)))));
        JsonNode par = ok(api.get("/hospitality/par-stock", owner.token())).data();
        JsonNode l = par.path("list").get(0);
        assertThat(l.path("quantity").asInt()).isEqualTo(220);
        assertThat(l.path("shortfall").asInt()).isZero();
        assertThat(l.path("discarded90").asInt()).isEqualTo(10);
        assertThat(l.path("damaged90").asInt()).isEqualTo(3);
        assertThat(l.path("purchased90").asInt()).isEqualTo(60);
        assertThat(par.path("below").asInt()).isZero();
        JsonNode entries = ok(api.get("/hospitality/par-stock/entries?assetId=" + towels, owner.token())).data();
        assertThat(entries.size()).isEqualTo(4);
        assertThat(entries.toString()).contains("DAMAGED").contains("GD-");
    }

    @Test
    @Order(5)
    void theGateAndAnotherOrganisationsRoom() {
        Member plain = signUp("Plain Inns Ltd", "owner@plaininns.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/hospitality/rooms", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/hospitality/par-stock", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        Member other = signUp("Other Hotel Ltd", "owner@otherhotel.test");
        String org = ok(api.get("/organisation", other.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'HOSPITALITY')");
        ok(api.post("/organisation/sectors", other.token(), Map.of("sectorCodes", List.of("HOSPITALITY"))));
        assertThat(api.get("/hospitality/rooms/" + room, other.token()).error()).isEqualTo("ROOM_NOT_FOUND");
        assertThat(api.patch("/hospitality/damage/" + tvCharge, other.token(), map("version", 0, "note", "x")).error()).isEqualTo("DAMAGE_NOT_FOUND");
        assertThat(api.get("/hospitality/damage/" + tvCharge, other.token()).error()).isEqualTo("DAMAGE_NOT_FOUND");
        assertThat(api.post("/hospitality/damage", other.token(), map("roomId", room, "guestName", "x", "description", "y", "amount", 1)).error())
                .isEqualTo("ROOM_NOT_FOUND");
    }

    /** Today on the app's clock, asked each time: a run that crosses midnight still agrees with the server. */
    private static LocalDate today() {
        return com.pointregister.utils.AppTime.today();
    }
}
