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
 * The Land pack's features, end to end (Phase 9): parcels with their flags and their map from the boundaries; ground
 * rent paid moving the due date; court hearings keeping the next court date and litigation; a patrol finding an
 * encroachment and the actions that resolve it; the document vault; the features off for an organisation without the
 * pack; and branch reach.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LandFlowTest extends FlowTestSupport {
    static final String SQUARE = "5.600000, -0.190000\n5.601000, -0.190000\n5.601000, -0.189000\n5.600000, -0.189000";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_land_flow");
    }

    Member owner;
    Member elsewhere;
    String head;
    String plot;
    String farm;
    String hearing;

    @Test
    @Order(1)
    void aFamilyWithItsParcels() {
        owner = signUp("Land Flow Family", "owner@landflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'LAND')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("LAND"))));
        String north = id(ok(api.post("/branches", owner.token(), Map.of("name", "Aburi lands", "type", "BRANCH", "parentId", head))));
        elsewhere = invite(owner, "aburi@landflow.test", "ASSET_MANAGER", north, List.of(north));
        plot = asset(owner, category(owner, "LAND", "RESIDENTIAL_PLOTS"), head, "East Legon plot 12", "350000", "2018-05-01", null,
                map("parcel_number", "EL/12/2018", "land_tenure", "Leasehold", "area_acres", 3.0, "gps_boundary", SQUARE, "lessee", "Kofi Mensah",
                        "lease_start", "2001-01-01", "lease_expiry", LocalDate.now().plusDays(60).toString(), "ground_rent_amount", 1200,
                        "ground_rent_due", LocalDate.now().minusDays(10).toString(), "property_rates_due", LocalDate.now().plusMonths(4).toString(),
                        "litigation_status", "None", "digital_address", "GA-492-7710")).path("id").asString();
        farm = asset(owner, category(owner, "LAND", "AGRICULTURAL_LAND"), head, "Nsawam family farmland", "120000", "2010-01-01", null,
                map("parcel_number", "NS/04/2010", "land_tenure", "Family land", "area_acres", 10)).path("id").asString();
    }

    @Test
    @Order(2)
    void parcelsWithTheirFlagsAndTheirMap() {
        JsonNode p = ok(api.get("/land/parcels", owner.token())).data();
        assertThat(p.path("parcels").asInt()).isEqualTo(2);
        assertThat(p.path("truncated").asBoolean()).isFalse();
        assertThat(p.path("acres").decimalValue()).isEqualByComparingTo("13");
        assertThat(p.path("flagged").path("LEASE_ENDING").asInt()).isEqualTo(1);
        assertThat(p.path("flagged").path("GROUND_RENT_OVERDUE").asInt()).isEqualTo(1);
        assertThat(p.path("flagged").path("NO_BOUNDARY").asInt()).isEqualTo(1);
        assertThat(p.path("flagged").path("INSPECTION_DUE").asInt()).isEqualTo(2);
        JsonNode line = parcel(plot);
        assertThat(line.path("parcel").path("measuredAcres").asDouble()).isBetween(2.95, 3.1);
        assertThat(line.path("boundary").size()).isEqualTo(4);
        JsonNode map = ok(api.get("/land/map", owner.token())).data();
        assertThat(map.path("features").size()).isEqualTo(1);
        assertThat(map.path("withoutBoundary").asInt()).isEqualTo(1);
        JsonNode geometry = map.path("features").get(0).path("geometry");
        assertThat(geometry.path("type").asString()).isEqualTo("Polygon");
        // a closed ring: four corners and back to the first
        assertThat(geometry.path("coordinates").get(0).size()).isEqualTo(5);
        assertThat(map.path("features").get(0).path("properties").path("state").asString()).isEqualTo("LEASED");
    }

    @Test
    @Order(3)
    void groundRentPaidMovesItsDueDate() {
        int year = LocalDate.now().minusDays(10).getYear();
        ok(api.post("/land/parcels/" + plot + "/payments", owner.token(), map("kind", "GROUND_RENT", "year", year, "amount", 1200,
                "paidTo", "Lands Commission", "reference", "GR-2026-0091")));
        assertThat(parcel(plot).path("parcel").path("flags").toString()).doesNotContain("GROUND_RENT_OVERDUE");
        assertThat(parcel(plot).path("parcel").path("groundRentDue").asString()).isEqualTo(LocalDate.now().minusDays(10).plusYears(1).toString());
        assertThat(api.post("/land/parcels/" + plot + "/payments", owner.token(), map("kind", "GROUND_RENT", "year", year, "amount", 1200)).error())
                .isEqualTo("YEAR_PAID");
        assertThat(ok(api.get("/land/payments?parcelId=" + plot, owner.token())).data().size()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void courtHearingsKeepTheNextCourtDate() {
        JsonNode h = ok(api.post("/land/parcels/" + farm + "/hearings", owner.token(), map("court", "High Court, Land Division, Accra",
                "hearingOn", LocalDate.now().plusDays(7).toString(), "suitNumber", "LD/0412/2025", "purpose", "Hearing of the motion",
                "lawyer", "Ama Ofori Esq."))).data();
        hearing = h.path("id").asString();
        JsonNode f = parcel(farm).path("parcel");
        assertThat(f.path("nextCourtDate").asString()).isEqualTo(LocalDate.now().plusDays(7).toString());
        assertThat(f.path("litigation").asString()).isEqualTo("Pending");
        assertThat(f.path("flags").toString()).contains("COURT_SOON").contains("IN_LITIGATION");
        assertThat(ok(api.get("/land/hearings", owner.token())).data().size()).isEqualTo(1);
        // adjourned a month: the next hearing is added and the parcel follows it
        ok(api.patch("/land/hearings/" + hearing, owner.token(), map("version", h.path("version").asLong(), "status", "ADJOURNED",
                "adjournedTo", LocalDate.now().plusDays(37).toString(), "outcome", "Adjourned for the defendant's witness")));
        assertThat(parcel(farm).path("parcel").path("nextCourtDate").asString()).isEqualTo(LocalDate.now().plusDays(37).toString());
        assertThat(parcel(farm).path("parcel").path("flags").toString()).doesNotContain("COURT_SOON");
        JsonNode next = ok(api.get("/land/hearings?parcelId=" + farm, owner.token())).data().get(1);
        assertThat(api.patch("/land/hearings/" + next.path("id").asString(), owner.token(), map("version", next.path("version").asLong(),
                "status", "ADJOURNED")).error()).isEqualTo("ADJOURNED_TO_REQUIRED");
        assertThat(api.patch("/land/hearings/" + next.path("id").asString(), owner.token(), map("version", next.path("version").asLong(),
                "status", "ADJOURNED", "adjournedTo", LocalDate.now().plusDays(37).toString())).error()).isEqualTo("ADJOURNED_TO_INVALID");
        ok(api.patch("/land/hearings/" + next.path("id").asString(), owner.token(), map("version", next.path("version").asLong(),
                "status", "JUDGMENT", "outcome", "Judgment for the family")));
        JsonNode done = parcel(farm).path("parcel");
        assertThat(done.path("litigation").asString()).isEqualTo("Judgment given");
        assertThat(done.path("nextCourtDate").asString("")).isEmpty();
    }

    @Test
    @Order(5)
    void aPatrolFindsAnEncroachmentAndItIsResolved() {
        JsonNode d = ok(api.post("/land/parcels/" + plot + "/patrols", owner.token(), map("visitedBy", "Caretaker", "pillarsIntact", false,
                "signboardStanding", true, "note", "A kiosk on the north side", "latitude", 5.6009, "longitude", -0.1895, "mediaIds", List.of(photo(owner)),
                "encroachments", List.of(map("kind", "STRUCTURE", "description", "Wooden kiosk built over the north pillar", "encroacher", "Unknown"))))).data();
        assertThat(d.path("parcel").path("flags").toString()).contains("ENCROACHED").doesNotContain("INSPECTION_DUE");
        assertThat(d.path("parcel").path("lastInspected").asString()).isEqualTo(LocalDate.now().toString());
        assertThat(d.path("patrols").get(0).path("mediaIds").size()).isEqualTo(1);
        JsonNode e = ok(api.get("/land/encroachments?status=OPEN", owner.token())).data().get(0);
        JsonNode warned = ok(api.post("/land/encroachments/" + e.path("id").asString() + "/actions", owner.token(), map("version", e.path("version").asLong(),
                "action", "WARNING_LETTER", "note", "Served on the kiosk owner"))).data();
        assertThat(warned.path("actions").size()).isEqualTo(1);
        assertThat(api.post("/land/encroachments/" + e.path("id").asString() + "/actions", owner.token(), map("version", warned.path("version").asLong(),
                "action", "PRAYER")).error()).isEqualTo("ACTION_INVALID");
        assertThat(api.post("/land/encroachments/" + e.path("id").asString() + "/actions", owner.token(), map("version", warned.path("version").asLong(),
                "action", "POLICE", "on", LocalDate.now().plusDays(1).toString())).error()).isEqualTo("DATE_INVALID");
        assertThat(api.post("/land/encroachments/" + e.path("id").asString() + "/actions", owner.token(), map("version", warned.path("version").asLong(),
                "action", "POLICE", "on", LocalDate.now().minusDays(1).toString())).error()).isEqualTo("DATE_INVALID");
        // resolved with a note alone: the note is kept on a RESOLVED entry
        JsonNode resolved = ok(api.post("/land/encroachments/" + e.path("id").asString() + "/actions", owner.token(), map("version", warned.path("version").asLong(),
                "note", "Kiosk removed by its owner", "resolve", true))).data();
        assertThat(resolved.path("status").asString()).isEqualTo("RESOLVED");
        assertThat(resolved.path("actions").get(1).path("action").asString()).isEqualTo("RESOLVED");
        assertThat(resolved.path("actions").get(1).path("note").asString()).isEqualTo("Kiosk removed by its owner");
        assertThat(parcel(plot).path("parcel").path("flags").toString()).doesNotContain("ENCROACHED");
        assertThat(ok(api.get("/land/map", owner.token())).data().path("features").get(0).path("properties").path("state").asString()).isEqualTo("LEASED");
    }

    @Test
    @Order(6)
    void theDocumentVaultTheGateAndReach() {
        ok(api.post("/land/documents", owner.token(), map("parcelId", plot, "docType", "INDENTURE", "title", "Indenture, East Legon plot 12",
                "reference", "LVD/IND/2018/221", "issuedOn", "2018-05-01", "mediaId", document(owner))));
        assertThat(api.post("/land/documents", owner.token(), map("parcelId", plot, "docType", "OTHER", "title", "No file")).error()).isEqualTo("FILE_REQUIRED");
        assertThat(ok(api.get("/land/documents?parcelId=" + plot, owner.token())).data().size()).isEqualTo(1);
        assertThat(parcel(plot).path("documents").size()).isEqualTo(1);
        // the Aburi manager sees none of the head office's parcels
        assertThat(ok(api.get("/land/parcels", elsewhere.token())).data().path("parcels").asInt()).isZero();
        assertThat(api.get("/land/parcels/" + plot, elsewhere.token()).status()).isEqualTo(404);
        assertThat(api.patch("/land/hearings/" + hearing, elsewhere.token(), map("version", 0, "status", "HEARD")).status()).isEqualTo(404);
        // a hearing is changed, not read, at its own address: 405, not a 500
        assertThat(api.get("/land/hearings/" + hearing, owner.token()).status()).isEqualTo(405);
        Member plain = signUp("Plain Holdings Ltd", "owner@plainholdings.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/land/parcels", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/land/hearings", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/land/encroachments", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
    }

    private JsonNode parcel(String id) {
        return ok(api.get("/land/parcels/" + id, owner.token())).data();
    }
}
