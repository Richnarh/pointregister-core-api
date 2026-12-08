package com.pointregister;

import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Rental and Events pack's own features, end to end (Phase 9): a lot of 200 chairs and a PA system hired out and
 * brought back 30 hours late; the return due and overdue; the return inspection refused for its faults, then counted (4
 * chairs missing, 6 damaged) with the missing, damaged and late-return charges raised, the lot down to 196 and the
 * booking returned; the charges taken from the deposit (until it runs out), invoiced and paid, waived; a cleaning charge
 * by hand; the settlement against the deposit; the returns and utilisation; the features off for an organisation without
 * the pack, and another organisation's booking, return and charges not found.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RentalFlowTest extends FlowTestSupport {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        configure(registry, "asset_rental_flow");
    }

    Member owner;
    String head;
    String chairs;
    String pa;
    String booking;
    String returnId;
    String missingCharge;
    String damagedCharge;
    String lateCharge;

    @Test
    @Order(1)
    void aLotOfChairsAndAPaSystemOutAndOverdue() {
        owner = signUp("Rental Flow Events", "owner@rentalflow.test");
        head = owner.homeBranchId();
        String org = ok(api.get("/organisation", owner.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'RENTAL_EVENTS')");
        ok(api.post("/organisation/sectors", owner.token(), Map.of("sectorCodes", List.of("RENTAL_EVENTS"))));
        chairs = asset(owner, category(owner, "RENTAL_EVENTS", "SEATING_TABLES"), head, "Plastic chairs, white", "9000", "2026-01-01", 60,
                map("quantity", 200, "daily_rate", 300, "replacement_cost", 45)).path("id").asString();
        pa = asset(owner, category(owner, "RENTAL_EVENTS", "SOUND_LIGHTING"), head, "PA system 2 kW", "18000", "2026-01-01", 60,
                map("daily_rate", 900, "replacement_cost", 18000)).path("id").asString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        JsonNode b = ok(api.post("/bookings", owner.token(), map("customerName", "Akosua Darko (wedding)", "startsAt", now.minusDays(3).toString(),
                "endsAt", now.minusHours(30).toString(), "items", List.of(map("assetId", chairs, "ratePerDay", 300), map("assetId", pa, "ratePerDay", 900)),
                "deposit", 1000, "currency", "GHS", "confirm", true))).data();
        booking = b.path("id").asString();
        ok(api.post("/bookings/" + booking + "/check-out", owner.token(), map("version", b.path("version").asLong())));
        JsonNode due = ok(api.get("/rental/returns/due", owner.token())).data();
        assertThat(due.path("out").asInt()).isEqualTo(1);
        assertThat(due.path("overdue").asInt()).isEqualTo(1);
        assertThat(due.path("list").get(0).path("bookingId").asString()).isEqualTo(booking);
        assertThat(due.path("list").get(0).path("pieces").asInt()).isEqualTo(201);
        assertThat(due.path("list").get(0).path("daysOverdue").asInt()).isPositive();
        // the return form's items: each lot's size, replacement cost and rate
        JsonNode items = ok(api.get("/rental/bookings/" + booking + "/items", owner.token())).data();
        assertThat(items.path("items").size()).isEqualTo(2);
        for (JsonNode i : items.path("items")) {
            if (i.path("assetId").asString().equals(chairs)) {
                assertThat(i.path("quantity").asInt()).isEqualTo(200);
                assertThat(i.path("replacementCost").decimalValue()).isEqualByComparingTo("45");
                assertThat(i.path("ratePerDay").decimalValue()).isEqualByComparingTo("300");
            } else {
                assertThat(i.path("quantity").isNull() || i.path("quantity").isMissingNode()).isTrue();
            }
        }
        // picking a rental booking by hirer or number
        assertThat(ok(api.get("/rental/bookings?q=akosua", owner.token())).data().size()).isEqualTo(1);
        assertThat(ok(api.get("/rental/bookings?q=nobody", owner.token())).data().size()).isZero();
    }

    @Test
    @Order(2)
    void theReturnIsCountedAndCharged() {
        long version = ok(api.get("/bookings/" + booking, owner.token())).data().path("version").asLong();
        String path = "/rental/bookings/" + booking + "/returns";
        assertThat(api.post(path, owner.token(), map("lines", List.of(map("assetId", chairs)))).error()).isEqualTo("VERSION_REQUIRED");
        assertThat(api.post(path, owner.token(), map("version", version + 3, "lines", List.of(map("assetId", chairs)))).error()).isEqualTo("VERSION_CONFLICT");
        assertThat(api.post(path, owner.token(), map("version", version, "lines", List.of())).error()).isEqualTo("LINES_REQUIRED");
        assertThat(api.post(path, owner.token(), map("version", version, "lines", List.of(map("assetId", UUID.randomUUID().toString())))).error())
                .isEqualTo("ITEM_UNKNOWN");
        assertThat(api.post(path, owner.token(), map("version", version, "lines", List.of(map("assetId", chairs), map("assetId", chairs)))).error())
                .isEqualTo("ITEM_DUPLICATE");
        assertThat(api.post(path, owner.token(), map("version", version, "lines", List.of(map("assetId", chairs, "returned", 190, "missing", 5)))).error())
                .isEqualTo("COUNT_INVALID");
        assertThat(api.post(path, owner.token(), map("version", version, "returnedAt", OffsetDateTime.now(ZoneOffset.UTC).plusDays(1).toString(),
                "lines", List.of(map("assetId", chairs)))).error()).isEqualTo("DATE_IN_FUTURE");
        JsonNode r = ok(api.post(path, owner.token(), map("version", version, "note", "Back the day after", "lines", List.of(
                map("assetId", chairs, "missing", 4, "damaged", 6, "condition", "FAIR", "note", "Cracked seats"),
                map("assetId", pa, "condition", "GOOD"))))).data();
        returnId = r.path("id").asString();
        assertThat(r.path("number").asString()).startsWith("RI-");
        assertThat(r.path("daysLate").asInt()).isEqualTo(2);
        assertThat(r.path("branchId").asString()).isEqualTo(head);
        assertThat(r.path("branchName").asString()).isNotBlank();
        assertThat(r.path("piecesOut").asInt()).isEqualTo(201);
        assertThat(r.path("piecesBack").asInt()).isEqualTo(197);
        assertThat(r.path("piecesMissing").asInt()).isEqualTo(4);
        assertThat(r.path("piecesDamaged").asInt()).isEqualTo(6);
        assertThat(r.path("lines").size()).isEqualTo(2);
        assertThat(r.path("charges").size()).isEqualTo(3);
        for (JsonNode c : r.path("charges")) {
            switch (c.path("kind").asString()) {
                case "MISSING" -> {
                    missingCharge = c.path("id").asString();
                    assertThat(c.path("amount").decimalValue()).isEqualByComparingTo("180");
                }
                case "DAMAGED" -> {
                    damagedCharge = c.path("id").asString();
                    assertThat(c.path("amount").decimalValue()).isEqualByComparingTo("135");
                }
                case "LATE_RETURN" -> {
                    lateCharge = c.path("id").asString();
                    assertThat(c.path("amount").decimalValue()).isEqualByComparingTo("2400");
                }
                default -> throw new AssertionError(c.toString());
            }
        }
        assertThat(r.path("charged").decimalValue()).isEqualByComparingTo("2715");
        JsonNode b = ok(api.get("/bookings/" + booking, owner.token())).data();
        assertThat(b.path("status").asString()).isEqualTo("RETURNED");
        assertThat(b.path("damageCharges").decimalValue()).isEqualByComparingTo("0");
        assertThat(ok(api.get("/assets/" + chairs, owner.token())).data().path("attributes").path("quantity").asInt()).isEqualTo(196);
        assertThat(api.post(path, owner.token(), map("version", b.path("version").asLong(), "lines", List.of(map("assetId", pa)))).error())
                .isEqualTo("BOOKING_WRONG_STATUS");
        assertThat(ok(api.get("/rental/returns/due", owner.token())).data().path("out").asInt()).isZero();
    }

    @Test
    @Order(3)
    void theChargesAreSettledAgainstTheDeposit() {
        JsonNode all = ok(api.get("/rental/charges", owner.token())).data();
        assertThat(all.path("totals").path("count").asInt()).isEqualTo(3);
        assertThat(all.path("totals").path("byStatus").path("OPEN").asInt()).isEqualTo(3);
        assertThat(all.path("totals").path("currency").asString()).isEqualTo("GHS");
        assertThat(all.path("list").get(0).path("raisedOn").asString()).isEqualTo(today().toString());
        assertThat(all.path("totals").path("byCurrency").path("GHS").path("count").asInt()).isEqualTo(3);
        assertThat(all.path("totals").path("byCurrency").path("GHS").path("amounts").path("OPEN").decimalValue()).isEqualByComparingTo("2715");
        assertThat(ok(api.get("/rental/charges?kind=LATE_RETURN", owner.token())).data().path("list").size()).isEqualTo(1);
        JsonNode missing = ok(api.get("/rental/charges/" + missingCharge, owner.token())).data();
        assertThat(api.patch("/rental/charges/" + missingCharge, owner.token(), map("status", "DEDUCTED")).error()).isEqualTo("VERSION_REQUIRED");
        assertThat(api.patch("/rental/charges/" + missingCharge, owner.token(), map("version", missing.path("version").asLong(), "status", "PAID")).error())
                .isEqualTo("STATUS_INVALID");
        JsonNode deducted = ok(api.patch("/rental/charges/" + missingCharge, owner.token(), map("version", missing.path("version").asLong(), "status", "DEDUCTED"))).data();
        assertThat(deducted.path("status").asString()).isEqualTo("DEDUCTED");
        assertThat(api.patch("/rental/charges/" + missingCharge, owner.token(), map("version", deducted.path("version").asLong(), "unitAmount", 50)).error())
                .isEqualTo("CHARGE_SETTLED");
        long late = ok(api.get("/rental/charges/" + lateCharge, owner.token())).data().path("version").asLong();
        assertThat(api.patch("/rental/charges/" + lateCharge, owner.token(), map("version", late, "status", "DEDUCTED")).error()).isEqualTo("DEPOSIT_EXHAUSTED");
        JsonNode invoiced = ok(api.patch("/rental/charges/" + lateCharge, owner.token(), map("version", late, "status", "INVOICED"))).data();
        assertThat(invoiced.path("invoicedOn").asString()).isEqualTo(today().toString());
        assertThat(api.patch("/rental/charges/" + lateCharge, owner.token(), map("version", invoiced.path("version").asLong(), "status", "PAID",
                "settledOn", today().minusDays(1).toString())).error()).isEqualTo("DATE_INVALID");
        JsonNode paid = ok(api.patch("/rental/charges/" + lateCharge, owner.token(), map("version", invoiced.path("version").asLong(), "status", "PAID",
                "receiptReference", "MoMo 0244123456"))).data();
        assertThat(paid.path("status").asString()).isEqualTo("PAID");
        assertThat(paid.path("receiptReference").asString()).isEqualTo("MoMo 0244123456");
        long damaged = ok(api.get("/rental/charges/" + damagedCharge, owner.token())).data().path("version").asLong();
        assertThat(api.patch("/rental/charges/" + damagedCharge, owner.token(), map("version", damaged, "status", "WAIVED")).error()).isEqualTo("REASON_REQUIRED");
        ok(api.patch("/rental/charges/" + damagedCharge, owner.token(), map("version", damaged, "status", "WAIVED", "reason", "Regular customer")));
        assertThat(api.post("/rental/charges", owner.token(), map("bookingId", booking, "kind", "CLEANING", "unitAmount", 150)).error())
                .isEqualTo("DESCRIPTION_REQUIRED");
        JsonNode cleaning = ok(api.post("/rental/charges", owner.token(), map("bookingId", booking, "kind", "CLEANING", "unitAmount", 150,
                "description", "Chair covers stained"))).data();
        assertThat(cleaning.path("number").asString()).startsWith("RC-");
        assertThat(cleaning.path("status").asString()).isEqualTo("OPEN");
        JsonNode s = ok(api.get("/rental/bookings/" + booking + "/settlement", owner.token())).data();
        assertThat(s.path("deposit").decimalValue()).isEqualByComparingTo("1000");
        assertThat(s.path("charged").decimalValue()).isEqualByComparingTo("2730");
        assertThat(s.path("deducted").decimalValue()).isEqualByComparingTo("180");
        assertThat(s.path("paid").decimalValue()).isEqualByComparingTo("2400");
        assertThat(s.path("waived").decimalValue()).isEqualByComparingTo("135");
        assertThat(s.path("owed").decimalValue()).isEqualByComparingTo("150");
        assertThat(s.path("depositLeft").decimalValue()).isEqualByComparingTo("820");
        JsonNode open = ok(api.get("/rental/charges?status=OPEN", owner.token())).data();
        assertThat(open.path("list").size()).isEqualTo(1);
        assertThat(open.path("totals").path("count").asInt()).isEqualTo(4);
    }

    @Test
    @Order(4)
    void theReturnsAndUtilisation() {
        JsonNode returns = ok(api.get("/rental/returns", owner.token())).data();
        assertThat(returns.path("returns").asInt()).isEqualTo(1);
        assertThat(returns.path("late").asInt()).isEqualTo(1);
        assertThat(returns.path("piecesMissing").asInt()).isEqualTo(4);
        JsonNode one = ok(api.get("/rental/returns/" + returnId, owner.token())).data();
        assertThat(one.path("note").asString()).isEqualTo("Back the day after");
        assertThat(one.path("charges").size()).isEqualTo(3);
        JsonNode use = ok(api.get("/rental/utilisation", owner.token())).data();
        assertThat(use.path("assets").asInt()).isEqualTo(2);
        assertThat(use.path("idle").asInt()).isZero();
        assertThat(use.path("currency").asString()).isEqualTo("GHS");
        assertThat(use.path("revenueByCurrency").path("GHS").decimalValue()).isPositive();
        for (JsonNode a : use.path("list")) {
            assertThat(a.path("bookings").asInt()).isEqualTo(1);
            assertThat(a.path("daysOut").asInt()).isEqualTo(1);
            assertThat(a.path("revenue").decimalValue()).isPositive();
        }
        assertThat(use.path("byCategory").size()).isEqualTo(2);
        assertThat(api.get("/rental/utilisation?from=" + today().minusYears(2) + "&to=" + today(), owner.token()).error()).isEqualTo("WINDOW_TOO_LONG");
    }

    @Test
    @Order(5)
    void theGateAndAnotherOrganisationsBooking() {
        Member plain = signUp("Plain Party Ltd", "owner@plainparty.test");
        ok(api.post("/organisation/sectors", plain.token(), Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))));
        assertThat(api.get("/rental/returns/due", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/rental/charges", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        assertThat(api.get("/rental/utilisation", plain.token()).error()).isEqualTo("FEATURE_NOT_ENABLED");
        Member other = signUp("Other Events Ltd", "owner@otherevents.test");
        String org = ok(api.get("/organisation", other.token())).data().path("id").asString();
        TestDatabases.exec(dbUrl, "INSERT INTO sector_pilot (id, organisation_id, sector_code) VALUES (gen_random_uuid(), '" + org + "', 'RENTAL_EVENTS')");
        ok(api.post("/organisation/sectors", other.token(), Map.of("sectorCodes", List.of("RENTAL_EVENTS"))));
        assertThat(api.get("/rental/returns/" + returnId, other.token()).error()).isEqualTo("RETURN_NOT_FOUND");
        assertThat(api.get("/rental/charges/" + lateCharge, other.token()).error()).isEqualTo("CHARGE_NOT_FOUND");
        assertThat(api.patch("/rental/charges/" + lateCharge, other.token(), map("version", 0)).error()).isEqualTo("CHARGE_NOT_FOUND");
        assertThat(api.get("/rental/bookings/" + booking + "/settlement", other.token()).error()).isEqualTo("BOOKING_NOT_FOUND");
        assertThat(api.get("/rental/bookings/" + booking + "/items", other.token()).error()).isEqualTo("BOOKING_NOT_FOUND");
        assertThat(ok(api.get("/rental/bookings?q=akosua", other.token())).data().size()).isZero();
        assertThat(api.post("/rental/bookings/" + booking + "/returns", other.token(), map("version", 0)).error()).isEqualTo("BOOKING_NOT_FOUND");
        assertThat(api.post("/rental/charges", other.token(), map("bookingId", booking, "kind", "OTHER", "unitAmount", 1, "description", "x")).error())
                .isEqualTo("BOOKING_NOT_FOUND");
        assertThat(ok(api.get("/rental/charges", other.token())).data().path("totals").path("count").asInt()).isZero();
    }

    private static LocalDate today() {
        return com.pointregister.utils.AppTime.today();
    }
}
