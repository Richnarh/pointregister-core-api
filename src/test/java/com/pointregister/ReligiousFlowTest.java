package com.pointregister;

import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Religious Organisations pack's features, end to end (Phase 9): the faith tree a level at a time; the donation
 * register and a letter of appreciation; a hire of chairs and a canopy quoted, booked, paid and receipted; a minister's
 * items handed over at a posting; the trustees' resolution on vested property and the hold until it is carried; the
 * features off for an organisation without the pack.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReligiousFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_religious_flow");
    }

    Member owner;
    Member pastorA;
    Member pastorB;
    Member trustee1;
    Member trustee2;
    Member trustee3;
    String head;
    String keyboard;
    String speakers;
    String chairs;
    String canopy;
    String chapel;
    String house;
    String booking;
    Member areaViewer;

    @Test
    @Order(1)
    void aFaithBodyWithItsTree() {
        owner = signUp("Religious Flow Assemblies", "owner@relflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'RELIGIOUS')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("RELIGIOUS"))));
        ok(api.put("/religious/tree/" + head + "/level", owner.token(), Map.of("level", "Headquarters")));
        JsonNode tree = ok(api.post("/religious/tree/nodes", owner.token(), Map.of("parentId", head, "level", "Area",
                "names", List.of("Accra Area", "Kumasi Area")))).data();
        assertThat(tree.size()).isEqualTo(3);
        assertThat(tree.toString()).contains("\"level\":\"Headquarters\"").contains("\"level\":\"Area\"");
        String accra = "";
        for (JsonNode n : tree) if ("Accra Area".equals(n.path("name").asString())) accra = n.path("branchId").asString();
        JsonNode deeper = ok(api.post("/religious/tree/nodes", owner.token(), Map.of("parentId", accra, "level", "District",
                "names", List.of("Osu District", "Madina District", "Tema District")))).data();
        assertThat(deeper.size()).isEqualTo(6);
        assertThat(api.post("/religious/tree/nodes", owner.token(), Map.of("parentId", head, "level", "Area", "names", List.of())).error())
                .isEqualTo("NAMES_REQUIRED");
        pastorA = invite(owner, "pastor.a@relflow.test", "ASSET_MANAGER", head, List.of());
        pastorB = invite(owner, "pastor.b@relflow.test", "ASSET_MANAGER", head, List.of());
        trustee1 = invite(owner, "trustee1@relflow.test", "VIEWER", head, List.of());
        trustee2 = invite(owner, "trustee2@relflow.test", "VIEWER", head, List.of());
        trustee3 = invite(owner, "trustee3@relflow.test", "VIEWER", head, List.of());
        areaViewer = invite(owner, "area.viewer@relflow.test", "VIEWER", accra, List.of(accra));
        keyboard = asset(owner, category(owner, "RELIGIOUS", "INSTRUMENTS"), head, "Yamaha keyboard", "8500", "2025-03-02", 60,
                map("acquired_by", "Donated", "donor_name", "Mr. Kofi Mensah", "donation_date", "2025-03-02")).path("id").asString();
        speakers = asset(owner, category(owner, "RELIGIOUS", "PUBLIC_ADDRESS"), head, "JBL speakers", "12000", "2025-06-01", 60,
                map("acquired_by", "Donated", "donor_name", "Mr. Kofi Mensah", "donation_date", "2025-06-01")).path("id").asString();
        chairs = asset(owner, category(owner, "RELIGIOUS", "RENTABLE"), head, "Plastic chairs (lot)", "6000", "2024-01-10", 60,
                map("acquired_by", "Purchased", "rental_rate", 2, "quantity", 200)).path("id").asString();
        canopy = asset(owner, category(owner, "RELIGIOUS", "RENTABLE"), head, "Canopies (lot)", "9000", "2024-01-10", 60,
                map("acquired_by", "Purchased", "rental_rate", 150, "quantity", 4)).path("id").asString();
        chapel = asset(owner, category(owner, "RELIGIOUS", "WORSHIP_BUILDINGS"), head, "Old chapel at Osu", "900000", "1998-01-01", 600,
                map("acquired_by", "Built by members", "trustees_vested", true, "seating_capacity", 400)).path("id").asString();
        house = asset(owner, category(owner, "RELIGIOUS", "MISSION_HOUSES"), head, "Mission house", "650000", "2005-01-01", 600,
                map("acquired_by", "Built by members", "resident_minister", "pastor.a")).path("id").asString();
    }

    @Test
    @Order(2)
    void theDonationRegisterAndALetterOfAppreciation() {
        JsonNode d = ok(api.get("/religious/donations", owner.token())).data();
        assertThat(d.path("items").asInt()).isEqualTo(2);
        assertThat(d.path("value").decimalValue()).isEqualByComparingTo("20500");
        assertThat(d.path("donors").get(0).path("donor").asString()).isEqualTo("Mr. Kofi Mensah");
        JsonNode letter = ok(api.post("/religious/donations/letters", owner.token(), map("donor", "Mr. Kofi Mensah",
                "signedBy", "Rev. Dr. Ama Owusu, Head Pastor"))).data();
        assertThat(letter.path("number").asString()).matches("THX-\\d{4}-00001");
        assertThat(letter.path("assetIds").size()).isEqualTo(2);
        assertThat(api.post("/religious/donations/letters", owner.token(), map("donor", "Mr. Kofi Mensah")).error()).isEqualTo("NOTHING_TO_THANK");
        assertThat(ok(api.get("/religious/donations", owner.token())).data().path("donors").get(0).path("thanked").asInt()).isEqualTo(2);
        var pdf = api.get("/religious/donations/letters/" + letter.path("id").asString() + "/pdf", owner.token());
        assertThat(pdf.status()).isEqualTo(200);
        assertThat(pdf.raw().headers().firstValue("Content-Type").orElse("")).contains("application/pdf");
        // the letters follow reach: someone limited to the Accra Area sees no letter for gifts at the head office
        assertThat(ok(api.get("/religious/donations/letters", owner.token())).data().size()).isEqualTo(1);
        assertThat(ok(api.get("/religious/donations/letters", areaViewer.token())).data().size()).isZero();
        assertThat(ok(api.get("/religious/donations/letters?branchId=" + areaViewer.homeBranchId(), owner.token())).data().size()).isZero();
        assertThat(api.get("/religious/donations/letters/" + letter.path("id").asString() + "/pdf", areaViewer.token()).status()).isEqualTo(404);
    }

    @Test
    @Order(3)
    void aHireQuotedBookedPaidAndReceipted() {
        OffsetDateTime from = OffsetDateTime.now().plusDays(5).truncatedTo(ChronoUnit.HOURS);
        OffsetDateTime to = from.plusHours(30);
        JsonNode q = ok(api.post("/religious/rentals/quote", owner.token(), map("from", from.toString(), "to", to.toString(),
                "items", List.of(map("assetId", chairs, "quantity", 100), map("assetId", canopy, "quantity", 2))))).data();
        assertThat(q.path("days").asInt()).isEqualTo(2);
        assertThat(q.path("total").decimalValue()).isEqualByComparingTo("1000");
        assertThat(api.post("/religious/rentals/quote", owner.token(), map("from", from.toString(), "to", to.toString(),
                "items", List.of(map("assetId", keyboard)))).error()).isEqualTo("NOT_FOR_HIRE");
        // the booking takes each lot's day rate from the quote
        booking = ok(api.post("/bookings", owner.token(), map("customerName", "Mrs. Efua Quaye (wedding)", "customerPhone", "+233244000777",
                "startsAt", from.toString(), "endsAt", to.toString(), "confirm", true, "items", List.of(
                        map("assetId", chairs, "ratePerDay", q.path("lines").get(0).path("lotPerDay").decimalValue()),
                        map("assetId", canopy, "ratePerDay", q.path("lines").get(1).path("lotPerDay").decimalValue()))))).data().path("id").asString();
        assertThat(q.path("lines").get(0).path("free").asBoolean()).isTrue();
        // quoted again for the same days: the lots are already booked
        JsonNode again = ok(api.post("/religious/rentals/quote", owner.token(), map("from", from.plusHours(2).toString(), "to", to.toString(),
                "items", List.of(map("assetId", chairs, "quantity", 10))))).data();
        assertThat(again.path("lines").get(0).path("free").asBoolean()).isFalse();
        assertThat(again.path("lines").get(0).path("conflicts").get(0).path("bookingId").asString()).isEqualTo(booking);
        JsonNode r = ok(api.get("/religious/rentals", owner.token())).data();
        assertThat(r.path("due").decimalValue()).isEqualByComparingTo("1000");
        JsonNode paid = ok(api.post("/religious/rentals/" + booking + "/payments", owner.token(), map("amount", 600, "method", "MOBILE_MONEY",
                "payer", "Mrs. Efua Quaye", "reference", "MM-77812"))).data();
        assertThat(paid.path("receiptNumber").asString()).matches("RCT-\\d{4}-00001");
        assertThat(api.post("/religious/rentals/" + booking + "/payments", owner.token(), map("amount", 500, "method", "CASH")).error())
                .isEqualTo("OVERPAYMENT");
        JsonNode after = ok(api.get("/religious/rentals", owner.token())).data();
        assertThat(after.path("balance").decimalValue()).isEqualByComparingTo("400");
        assertThat(after.path("paidByMonth").toString()).contains("600");
        var pdf = api.get("/religious/rentals/payments/" + paid.path("id").asString() + "/receipt", owner.token());
        assertThat(pdf.status()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void aMinistersItemsHandedOverAtAPosting() {
        assign(keyboard, pastorA);
        assign(house, pastorA);
        // what the posting will hand over, and the pickers open to those who assign custody
        assertThat(ok(api.get("/religious/postings/holdings?membershipId=" + pastorA.membershipId() + "&branchId=" + head, owner.token())).data().size())
                .isEqualTo(2);
        assertThat(ok(api.get("/members/pick?q=pastor", owner.token())).data().size()).isEqualTo(2);
        assertThat(ok(api.get("/members/pick?q=pastor", pastorA.token())).data().size()).isEqualTo(2);
        assertThat(api.get("/members/pick", trustee1.token()).status()).isEqualTo(403);
        JsonNode p = ok(api.post("/religious/postings", owner.token(), map("outgoingMembershipId", pastorA.membershipId(),
                "incomingMembershipId", pastorB.membershipId(), "branchId", head, "note", "Rev. A posted to Kumasi"))).data();
        assertThat(p.path("number").asString()).matches("POST-\\d{4}-00001");
        assertThat(p.path("items").size()).isEqualTo(2);
        assertThat(ok(api.get("/assets/" + keyboard, owner.token())).data().path("custodianMembershipId").asString()).isEqualTo(pastorB.membershipId());
        assertThat(ok(api.get("/assets/" + house, owner.token())).data().path("attributes").path("resident_minister").asString())
                .isEqualTo(p.path("incomingName").asString());
        assertThat(api.post("/religious/postings", owner.token(), map("outgoingMembershipId", pastorA.membershipId(),
                "incomingMembershipId", pastorB.membershipId(), "branchId", head)).error()).isEqualTo("NOTHING_TO_HAND_OVER");
        assertThat(api.get("/religious/postings/" + p.path("id").asString() + "/handover", owner.token()).status()).isEqualTo(200);
    }

    @Test
    @Order(5)
    void vestedPropertyLeavesOnlyOnTheTrusteesResolution() {
        for (Member t : List.of(trustee1, trustee2, trustee3)) ok(api.post("/religious/trustees", owner.token(), Map.of("membershipId", t.membershipId())));
        assertThat(ok(api.get("/religious/trustees", owner.token())).data().size()).isEqualTo(3);
        var held = api.post("/asset-exits", owner.token(), map("assetId", chapel, "version", version("/assets/" + chapel, owner), "type", "SOLD",
                "reason", "Congregation moved", "proceeds", 400000, "currency", "GHS", "counterparty", "Osu Developers", "mediaIds", List.of(document(owner))));
        assertThat(held.error()).isEqualTo("ASSET_HELD");
        assertThat(held.body().path("message").asString()).contains("trustees");
        assertThat(api.post("/religious/resolutions", owner.token(), map("action", "DISPOSE", "assetIds", List.of(keyboard), "reason", "x")).error())
                .isEqualTo("NOT_VESTED");
        JsonNode r = ok(api.post("/religious/resolutions", owner.token(), map("action", "DISPOSE", "assetIds", List.of(chapel),
                "reason", "The congregation has moved to the new chapel; sell the old one"))).data();
        assertThat(r.path("quorum").asInt()).isEqualTo(2);
        assertThat(r.path("createdByName").asString("")).isNotEmpty();
        assertThat(r.path("createdAt").asString("")).isNotEmpty();
        String id = r.path("id").asString();
        assertThat(api.post("/religious/resolutions/" + id + "/vote", owner.token(), map("version", r.path("version").asLong(), "approve", true)).error())
                .isEqualTo("NOT_A_TRUSTEE");
        JsonNode one = ok(api.post("/religious/resolutions/" + id + "/vote", trustee1.token(), map("version", r.path("version").asLong(), "approve", true))).data();
        assertThat(one.path("status").asString()).isEqualTo("PENDING");
        assertThat(api.post("/religious/resolutions/" + id + "/vote", trustee1.token(), map("version", one.path("version").asLong(), "approve", true)).error())
                .isEqualTo("ALREADY_VOTED");
        JsonNode two = ok(api.post("/religious/resolutions/" + id + "/vote", trustee2.token(), map("version", one.path("version").asLong(), "approve", true,
                "note", "Agreed at the meeting"))).data();
        assertThat(two.path("status").asString()).isEqualTo("APPROVED");
        assertThat(api.post("/religious/resolutions/" + id + "/vote", trustee3.token(), map("version", two.path("version").asLong(), "approve", false)).error())
                .isEqualTo("RESOLUTION_DECIDED");
        ok(api.post("/asset-exits", owner.token(), map("assetId", chapel, "version", version("/assets/" + chapel, owner), "type", "SOLD",
                "reason", "Congregation moved", "proceeds", 400000, "currency", "GHS", "counterparty", "Osu Developers", "mediaIds", List.of(document(owner)))));
    }

    @Test
    @Order(6)
    void theGate() {
        Member plain = signUp("Plain Society Ltd", "owner@plainsociety.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/religious/tree", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/religious/donations", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/religious/rentals", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/religious/trustees", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/religious/rentals/" + booking + "/payments", plain.token()).status()).isEqualTo(404);
        assertThat(LocalDate.now()).isNotNull();
    }

    private void assign(String asset, Member to) {
        ok(api.post("/assets/" + asset + "/assign", owner.token(), Map.of("membershipId", to.membershipId(), "version", version("/assets/" + asset, owner))));
    }
}
