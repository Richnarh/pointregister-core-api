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
 * The Agriculture pack's own features, end to end (Phase 9): a field's season planned with the field's crop and area;
 * its tasks booked on a tractor (a clash refused), the tractor lent to a partner at a day rate; the shared equipment
 * view with each partner's use; a task done with its hours on the engine-hours meter, a loan cancelled with its
 * booking; the season planted, harvested with its yield and closed; the features off for an organisation without the
 * pack, and another organisation's season not found.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AgricultureFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_agriculture_flow");
    }

    Member owner;
    String head;
    String field;
    String tractor;
    String season;
    String ploughing;
    String loan;

    @Test
    @Order(1)
    void aFarmWithAFieldAndATractor() {
        owner = signUp("Agriculture Flow Farms", "owner@agriflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'AGRICULTURE')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("AGRICULTURE"))));
        field = asset(owner, category(owner, "AGRICULTURE", "LAND_FIELDS"), head, "River field", "40000", "2020-01-01", null,
                map("area_hectares", 12, "crop", "Maize", "soil_type", "Loam")).path("id").asString();
        tractor = asset(owner, category(owner, "AGRICULTURE", "TRACTORS"), head, "John Deere 5075E", "420000", "2024-01-01", 120,
                map("engine_hours", 500, "horsepower", 75, "shared_with", "Savelugu Farmers' Cooperative")).path("id").asString();
    }

    @Test
    @Order(2)
    void aSeasonTakesTheFieldsCropAndArea() {
        JsonNode s = ok(api.post("/agriculture/seasons", owner.token(), map("fieldId", field, "name", "Main season " + today().getYear(),
                "plantOn", today().plusDays(30).toString(), "harvestOn", today().plusDays(150).toString(), "expectedYieldT", 36))).data();
        season = s.path("id").asString();
        assertThat(s.path("crop").asString()).isEqualTo("Maize");
        assertThat(s.path("areaHectares").decimalValue()).isEqualByComparingTo("12");
        assertThat(s.path("expectedPerHectare").decimalValue()).isEqualByComparingTo("3.00");
        assertThat(s.path("status").asString()).isEqualTo("PLANNED");
        assertThat(api.post("/agriculture/seasons", owner.token(), map("fieldId", tractor, "name", "x", "plantOn", today().toString(),
                "harvestOn", today().plusDays(9).toString())).error()).isEqualTo("NOT_A_FIELD");
        assertThat(api.post("/agriculture/seasons", owner.token(), map("fieldId", field, "name", "x", "plantOn", today().toString(),
                "harvestOn", today().toString())).error()).isEqualTo("DATES_INVALID");
        assertThat(ok(api.get("/agriculture/seasons", owner.token())).data().path("seasons").asInt()).isEqualTo(1);
        // the expected yield cleared
        JsonNode cleared = ok(api.patch("/agriculture/seasons/" + season, owner.token(), map("version", s.path("version").asLong(),
                "clearExpectedYield", true))).data();
        assertThat(cleared.path("expectedYieldT").isNull() || cleared.path("expectedYieldT").isMissingNode()).as("cleared").isTrue();
        // the counts by status are of every status, whatever the list shows
        JsonNode harvested = ok(api.get("/agriculture/seasons?status=HARVESTED", owner.token())).data();
        assertThat(harvested.path("seasons").asInt()).isZero();
        assertThat(harvested.path("byStatus").path("PLANNED").asInt()).isEqualTo(1);
    }

    @Test
    @Order(3)
    void tasksAreBookedOnTheTractorAndItIsLent() {
        JsonNode s = ok(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "PLOUGHING",
                "plannedOn", today().plusDays(10).toString(), "days", 2, "machineId", tractor))).data();
        JsonNode t = s.path("tasks").get(0);
        ploughing = t.path("id").asString();
        assertThat(t.path("bookingNumber").asString()).startsWith("BK-");
        assertThat(t.path("bookingStatus").asString()).isEqualTo("CONFIRMED");
        assertThat(t.path("endsOn").asString()).isEqualTo(today().plusDays(11).toString());
        // the tractor is taken on those days
        assertThat(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "PLANTING",
                "plannedOn", today().plusDays(11).toString(), "machineId", tractor)).status()).isEqualTo(409);
        // lent to the cooperative for two days at GHS 450 a day
        JsonNode lent = ok(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "OTHER",
                "plannedOn", today().plusDays(20).toString(), "days", 2, "machineId", tractor, "partner", "Savelugu Farmers' Cooperative",
                "ratePerDay", 450, "note", "Lent for their ploughing"))).data();
        JsonNode l = lent.path("tasks").get(1);
        loan = l.path("id").asString();
        assertThat(l.path("charge").decimalValue()).isEqualByComparingTo("900");
        assertThat(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "OTHER",
                "plannedOn", today().plusDays(40).toString(), "partner", "Someone")).error()).isEqualTo("MACHINE_REQUIRED");
        assertThat(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "OTHER",
                "plannedOn", today().plusDays(40).toString(), "machineId", field)).error()).isEqualTo("NOT_A_MACHINE");
        // the shared equipment view and the work calendar
        JsonNode eq = ok(api.get("/agriculture/equipment", owner.token())).data();
        JsonNode m = eq.path("list").get(0);
        assertThat(m.path("sharedWith").asString()).isEqualTo("Savelugu Farmers' Cooperative");
        assertThat(m.path("bookings").asInt()).isEqualTo(2);
        assertThat(m.path("bookedDays").asInt()).isEqualTo(4);
        assertThat(m.path("next").path("customer").asString()).isEqualTo("Own use");
        assertThat(eq.path("partners").toString()).contains("Savelugu Farmers' Cooperative").contains("900").doesNotContain("Own use");
        assertThat(m.path("partners").toString()).doesNotContain("Own use");
        assertThat(ok(api.get("/agriculture/tasks?from=" + today() + "&to=" + today().plusDays(30), owner.token())).data().size()).isEqualTo(2);
        assertThat(ok(api.get("/agriculture/tasks?machineId=" + tractor + "&from=" + today().plusDays(15), owner.token())).data().size()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void aTaskDoneGoesOnTheEngineHoursAndACancelledLoanFreesTheTractor() {
        JsonNode t = taskOf(ploughing);
        JsonNode done = ok(api.patch("/agriculture/tasks/" + ploughing, owner.token(), map("version", t.path("version").asLong(), "status", "DONE",
                "hours", 9.5))).data();
        assertThat(done.path("status").asString()).isEqualTo("DONE");
        assertThat(done.path("doneOn").asString()).isEqualTo(today().toString());
        // done before its days: its booking is closed and brought in to today, so the tractor is free on them again
        assertThat(done.path("bookingStatus").asString()).isEqualTo("RETURNED");
        assertThat(ok(api.get("/agriculture/equipment", owner.token())).data().path("list").get(0).path("engineHours").decimalValue())
                .isEqualByComparingTo("509.5");
        assertThat(api.patch("/agriculture/tasks/" + ploughing, owner.token(), map("version", done.path("version").asLong(), "status", "CANCELLED")).error())
                .isEqualTo("TASK_CLOSED");
        assertThat(api.patch("/agriculture/tasks/" + loan, owner.token(), map("version", taskOf(loan).path("version").asLong(), "status", "DONE",
                "doneOn", today().plusDays(1).toString())).error()).isEqualTo("DATE_IN_FUTURE");
        JsonNode cancelled = ok(api.patch("/agriculture/tasks/" + loan, owner.token(), map("version", taskOf(loan).path("version").asLong(),
                "status", "CANCELLED"))).data();
        assertThat(cancelled.path("bookingStatus").asString()).isEqualTo("CANCELLED");
        assertThat(ok(api.get("/agriculture/equipment", owner.token())).data().path("list").get(0).path("bookings").asInt()).isEqualTo(1);
    }

    @Test
    @Order(5)
    void theSeasonIsPlantedHarvestedAndClosed() {
        JsonNode s = ok(api.get("/agriculture/seasons/" + season, owner.token())).data();
        assertThat(api.patch("/agriculture/seasons/" + season, owner.token(), map("version", s.path("version").asLong(), "status", "HARVESTED",
                "actualYieldT", 30)).error()).isEqualTo("STATUS_INVALID");
        JsonNode planted = ok(api.patch("/agriculture/seasons/" + season, owner.token(), map("version", s.path("version").asLong(), "status", "PLANTED",
                "plantOn", today().minusDays(1).toString(), "harvestOn", today().plusDays(120).toString()))).data();
        assertThat(planted.path("plantedOn").asString()).isEqualTo(today().toString());
        assertThat(api.patch("/agriculture/seasons/" + season, owner.token(), map("version", planted.path("version").asLong(), "status", "HARVESTED"))
                .error()).isEqualTo("YIELD_REQUIRED");
        JsonNode harvested = ok(api.patch("/agriculture/seasons/" + season, owner.token(), map("version", planted.path("version").asLong(),
                "status", "HARVESTED", "actualYieldT", 30))).data();
        assertThat(harvested.path("actualPerHectare").decimalValue()).isEqualByComparingTo("2.50");
        assertThat(api.post("/agriculture/seasons/" + season + "/tasks", owner.token(), map("task", "WEEDING", "plannedOn", today().toString())).error())
                .isEqualTo("SEASON_CLOSED");
        JsonNode all = ok(api.get("/agriculture/seasons?status=HARVESTED&year=" + today().getYear(), owner.token())).data();
        assertThat(all.path("actualT").decimalValue()).isEqualByComparingTo("30");
    }

    @Test
    @Order(6)
    void theGateAndAnotherOrganisationsSeason() {
        Member plain = signUp("Plain Grains Ltd", "owner@plaingrains.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/agriculture/seasons", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/agriculture/equipment", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        Member other = signUp("Other Farm Ltd", "owner@otherfarm.test");
        String org = ok(api.get("/organisation", other.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'AGRICULTURE')");
        ok(api.post("/organisation/sectors", other.token(), Map.of("sectorCodes", List.of("AGRICULTURE"))));
        assertThat(api.get("/agriculture/seasons/" + season, other.token()).error()).isEqualTo("SEASON_NOT_FOUND");
        assertThat(api.patch("/agriculture/tasks/" + ploughing, other.token(), map("version", 0, "note", "x")).error()).isEqualTo("TASK_NOT_FOUND");
    }

    private JsonNode taskOf(String id) {
        for (JsonNode t : ok(api.get("/agriculture/seasons/" + season, owner.token())).data().path("tasks")) {
            if (t.path("id").asString().equals(id)) return t;
        }
        throw new AssertionError("no task " + id);
    }

    /** Today on the app's clock, asked each time: a run that crosses midnight still agrees with the server. */
    private static LocalDate today() {
        return com.pointregister.utils.AppTime.today();
    }
}
