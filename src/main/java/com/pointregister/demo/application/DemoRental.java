package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.booking.application.BookingService;
import com.pointregister.rental.application.RentalService;
import com.pointregister.rental.domain.RentalCharge;
import com.pointregister.rental.domain.ReturnLine;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The Rental and Events pilot's own features (Phase 9): an Accra party hire company's lots (200 plastic chairs, gold
 * chiavari chairs, banquet tables, canopies, table cloths, chair covers, chafing dishes, glasses) and single items (PA
 * systems, lights, stages, generators) with their day rates, deposits and replacement costs; six months of weddings,
 * funerals, naming ceremonies and corporate events booked on them, checked out and brought back through return
 * inspections: most on time and whole, some late, some with pieces damaged or missing (charged, and the missing taken
 * off the lot), a few cleaning charges by hand; the charges invoiced, paid, taken from deposits or waived, the recent ones
 * still open. Some hires are out now, a few overdue, the next fortnight booked; and some assets stand idle.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoRental {
    /** Category, name, pieces in the lot (null: a single item), day rate of the lot, deposit, replacement cost a piece, copies. */
    private static final Object[][] KIT = {
            {"SEATING_TABLES", "Plastic chairs, white", 200, 300, 500, 45, 3}, {"SEATING_TABLES", "Chiavari chairs, gold", 100, 600, 1_000, 180, 2},
            {"SEATING_TABLES", "Round banquet tables", 20, 400, 600, 650, 2}, {"SEATING_TABLES", "Rectangular tables", 30, 350, 500, 420, 2},
            {"TENTS_CANOPIES", "Canopies 10 x 20 ft", 4, 800, 1_000, 3_500, 3}, {"TENTS_CANOPIES", "Marquee 20 x 40 ft", null, 2_500, 3_000, 38_000, 1},
            {"DECOR", "Table cloths, ivory", 120, 240, 300, 60, 2}, {"DECOR", "Chair covers with gold sashes", 200, 300, 300, 35, 2},
            {"CATERING", "Chafing dishes", 24, 360, 400, 280, 2}, {"CATERING", "Glass tumblers", 300, 150, 300, 12, 1},
            {"SOUND_LIGHTING", "PA system 2 kW", null, 900, 1_500, 18_000, 2}, {"SOUND_LIGHTING", "LED par light set", null, 450, 800, 7_500, 2},
            {"STAGING", "Stage platform 8 x 4 m", null, 1_000, 1_500, 25_000, 1}, {"POWER", "Generator 30 kVA", null, 1_200, 2_000, 45_000, 2}};
    private static final String[] EVENTS = {"wedding", "funeral", "naming ceremony", "church harvest", "end of year party", "product launch",
            "birthday party", "graduation", "engagement", "conference"};
    private static final String[] CUSTOMERS = {"Akosua Darko", "Kwesi Appiah", "Grace Mensah", "Emmanuel Tetteh", "Abena Boakye", "Yaw Asamoah",
            "Ruth Agyeman", "Kofi Annan Events", "Patience Ofori", "Ebenezer Lamptey", "Mawuli Agbeko", "Naa Adjeley Quaye", "Fiifi Brew",
            "Golden Tulip Catering", "Joyce Amponsah", "Stanbic Staff Club"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final BookingService bookings;
    private final RentalService rental;

    DemoRental(DemoOrganisations orgs, AssetService assets, BookingService bookings, RentalService rental) {
        this.orgs = orgs;
        this.assets = assets;
        this.bookings = bookings;
        this.rental = rental;
    }

    /** A rental asset: its day rate and pieces, and when it is free again. */
    private static final class Kit {
        final UUID id;
        final BigDecimal rate;
        final int deposit;
        final boolean lot;
        /** The pieces in the lot now (missing pieces come off it). */
        int pieces;
        OffsetDateTime freeFrom;

        Kit(UUID id, BigDecimal rate, int deposit, boolean lot, int pieces, OffsetDateTime freeFrom) {
            this.id = id;
            this.rate = rate;
            this.deposit = deposit;
            this.lot = lot;
            this.pieces = pieces;
            this.freeFrom = freeFrom;
        }
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Rental events pilot)", "@rental-events.pilot.test", 9000L + "RENTAL_EVENTS".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "rnt_return")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " rental");
        OffsetDateTime now = AppTime.now().truncatedTo(ChronoUnit.HOURS);
        LocalDate today = AppTime.today();
        Random r = new Random(8_821);
        UUID head = d.branch.get("head");
        UUID north = d.branch.get("north");
        if (head == null) return;
        d.as("owner", () -> {
            Map<String, UUID> leaf = new HashMap<>();
            d.leaves("RENTAL_EVENTS").forEach(x -> leaf.put(x.code(), x.id()));
            // the kit: lots and single items, most at the head office, some at the branch
            List<Kit> kit = new ArrayList<>();
            int serial = 100;
            for (Object[] k : KIT) {
                for (int copy = 0; copy < (int) k[6]; copy++) {
                    int s = serial++;
                    UUID branch = copy == 1 && north != null ? north : head;
                    ObjectNode a = JsonNodeFactory.instance.objectNode();
                    if (k[2] != null) a.put("quantity", (int) k[2]);
                    a.put("daily_rate", (int) k[3]);
                    a.put("deposit", (int) k[4]);
                    a.put("replacement_cost", (int) k[5]);
                    if ("SOUND_LIGHTING".equals(k[0]) || "POWER".equals(k[0])) {
                        a.put("brand", "POWER".equals(k[0]) ? "Perkins" : "Yamaha");
                        a.put("serial_number", "SN-" + (70_000 + s));
                    }
                    if ("POWER".equals(k[0])) {
                        a.put("capacity_kva", 30);
                        a.put("running_hours", 400 + r.nextInt(1200));
                    }
                    if ("TENTS_CANOPIES".equals(k[0])) a.put("size", ((String) k[1]).contains("Marquee") ? "20 x 40 ft" : "10 x 20 ft");
                    if ("SEATING_TABLES".equals(k[0]) || "DECOR".equals(k[0])) a.put("colour", ((String) k[1]).contains("gold") ? "Gold" : "White");
                    LocalDate bought = today.minusMonths(8 + r.nextInt(30));
                    BigDecimal cost = BigDecimal.valueOf((long) (int) k[5] * (k[2] == null ? 1 : (int) k[2]));
                    String name = k[1] + (copy == 0 ? "" : " (" + (char) ('A' + copy) + ")");
                    c.run("rental kit", () -> {
                        AssetService.AssetView v = assets.create(new AssetService.NewAsset(leaf.get((String) k[0]), branch, null, null, null, null, name,
                                k[2] == null ? "Hired out for events" : "A lot of " + k[2] + ", hired out as one", Asset.Status.IN_STORE, Asset.Condition.NEW,
                                Asset.Condition.GOOD, bought, cost.setScale(2), "GHS", "Party Mart Accra", null, bought, 60, a));
                        kit.add(new Kit(v.id(), BigDecimal.valueOf((int) k[3]).setScale(2), (int) k[4], k[2] != null, k[2] == null ? 1 : (int) k[2], now.minusDays(400)));
                    });
                }
            }
            if (kit.size() < 6) return;
            // the two generators stand idle: they are left out of the events
            List<Kit> hired = kit.subList(0, kit.size() - 2);
            // six months of events, every one to three days, and the next fortnight booked
            int n = 0;
            for (OffsetDateTime start = now.minusDays(180).withHour(8); start.isBefore(now.plusDays(14)); start = start.plusDays(1 + r.nextInt(3))) {
                int k = n++;
                int days = 1 + r.nextInt(3);
                OffsetDateTime begins = start;
                OffsetDateTime ends = start.plusDays(days).withHour(18);
                List<Kit> free = new ArrayList<>(hired.stream().filter(x -> !x.freeFrom.isAfter(begins.minusHours(12))).toList());
                if (free.size() < 2) continue;
                Collections.shuffle(free, r);
                List<Kit> taken = free.subList(0, Math.min(free.size(), 2 + r.nextInt(3)));
                String customer = CUSTOMERS[k % CUSTOMERS.length];
                String purpose = EVENTS[(k * 3) % EVENTS.length];
                int deposit = taken.stream().mapToInt(x -> x.deposit).sum();
                boolean past = ends.isBefore(now.minusHours(6));
                boolean current = !begins.isAfter(now) && !past;
                // the past and current are confirmed; one in four of the coming ones is only requested, one in twelve is cancelled
                boolean cancel = !past && !current && k % 12 == 5;
                boolean confirm = past || current || k % 4 != 1;
                BookingService.BookingView[] b = new BookingService.BookingView[1];
                c.run("booking", () -> b[0] = bookings.create(new BookingService.NewBooking(null, customer + " (" + purpose + ")",
                        String.format(Locale.ROOT, "+23324%07d", 3_100_000 + k * 37), null, purpose.substring(0, 1).toUpperCase(Locale.ROOT) + purpose.substring(1),
                        null, begins, ends, taken.stream().map(x -> new BookingService.ItemIn(x.id, x.rate)).toList(), BigDecimal.valueOf(deposit).setScale(2), "GHS",
                        null, confirm)));
                if (b[0] == null) continue;
                if (cancel) {
                    c.run("booking cancelled", () -> bookings.cancel(b[0].id(), new BookingService.Cancel("The family moved the date")));
                    continue;
                }
                if (!past && !current) {
                    taken.forEach(x -> x.freeFrom = ends.plusHours(12));
                    continue;
                }
                c.run("checked out", () -> {
                    b[0] = bookings.checkOut(b[0].id(), new BookingService.CheckOut(b[0].version(), null));
                    orgs.stamp(d, "UPDATE booking SET checked_out_at = :t WHERE id = :id", "t", begins.minusHours(3), "id", b[0].id());
                });
                if (b[0].status() != com.pointregister.booking.domain.Booking.Status.CHECKED_OUT) continue;
                // out now; and one in nine of the last three weeks' hires not back yet (overdue)
                boolean overdue = past && ends.isAfter(now.minusDays(21)) && k % 9 == 4;
                if (current || overdue) {
                    taken.forEach(x -> x.freeFrom = now.plusDays(30));
                    continue;
                }
                // back: most on time, one in six one to three days late (never later than now)
                OffsetDateTime back = k % 6 == 2 ? ends.plusDays(1 + r.nextInt(3)).plusHours(3) : ends.plusHours(r.nextInt(2));
                OffsetDateTime returnedAt = back.isAfter(now.minusHours(1)) ? now.minusHours(1) : back;
                List<RentalService.ReturnLineIn> lines = new ArrayList<>();
                for (Kit x : taken) {
                    Integer missing = null;
                    Integer damaged = null;
                    ReturnLine.Condition condition = ReturnLine.Condition.GOOD;
                    String note = null;
                    if (x.lot && x.pieces > 2) {
                        if (r.nextInt(5) == 0) {
                            // never the whole lot, and the lot keeps at least two pieces
                            missing = Math.min(1 + r.nextInt(4), x.pieces - 2);
                            note = "Short on the count at the venue";
                        }
                        if (r.nextInt(4) == 0) {
                            damaged = Math.min(1 + r.nextInt(6), x.pieces - (missing == null ? 0 : missing));
                            condition = ReturnLine.Condition.FAIR;
                            note = note == null ? "Cracked or stained pieces" : note + "; some cracked";
                        }
                    } else if (r.nextInt(12) == 0) {
                        damaged = 1;
                        condition = ReturnLine.Condition.POOR;
                        note = "Damaged in transport back";
                    }
                    lines.add(new RentalService.ReturnLineIn(x.id, null, damaged, missing, condition, null, null, note));
                    if (missing != null) x.pieces -= missing;
                }
                RentalService.ReturnView[] v = new RentalService.ReturnView[1];
                long version = b[0].version();
                c.run("return inspection", () -> {
                    v[0] = rental.recordReturn(b[0].id(), new RentalService.ReturnIn(version, returnedAt, lines, null, null,
                            k % 6 == 2 ? "Brought back late by the hirer" : null));
                    orgs.stamp(d, "UPDATE booking SET returned_at = :t WHERE id = :id", "t", returnedAt, "id", b[0].id());
                    orgs.stamp(d, "UPDATE rnt_return SET created_at = :t WHERE id = :id", "t", returnedAt, "id", v[0].id());
                    orgs.stamp(d, "UPDATE rnt_charge SET created_at = :t WHERE return_id = :id", "t", returnedAt, "id", v[0].id());
                });
                taken.forEach(x -> x.freeFrom = returnedAt);
                if (v[0] == null) continue;
                // one in ten needs cleaning, charged by hand
                if (k % 10 == 7) {
                    c.run("cleaning charge", () -> {
                        RentalService.ChargeView x = rental.createCharge(new RentalService.ChargeIn(b[0].id(), null, RentalCharge.Kind.CLEANING, 1,
                                new BigDecimal("150.00"), "Table cloths and covers returned with food and wax stains", null));
                        orgs.stamp(d, "UPDATE rnt_charge SET created_at = :t WHERE id = :id", "t", returnedAt.plusHours(2), "id", x.id());
                    });
                }
                // what became of the charges: older ones settled, recent ones mostly still open
                boolean old = returnedAt.isBefore(now.minusDays(30));
                RentalService.Settlement st = rental.settlement(b[0].id());
                List<RentalService.ChargeView> charges = new ArrayList<>(st.charges());
                BigDecimal[] left = {st.depositLeft()};
                for (int i = 0; i < charges.size(); i++) {
                    RentalService.ChargeView x = charges.get(i);
                    int pick = (k + i) % 10;
                    LocalDate on = returnedAt.atZoneSameInstant(AppTime.ZONE).toLocalDate().plusDays(old ? 3 + pick : 1);
                    LocalDate settled = on.isAfter(today) ? today : on;
                    String receipt = String.format(Locale.ROOT, "MoMo %010d", 24_000_000L + k * 101 + i);
                    if ((old ? pick < 4 : pick < 2) && left[0].compareTo(x.amount()) >= 0) {
                        left[0] = left[0].subtract(x.amount());
                        c.run("charge from deposit", () -> rental.updateCharge(x.id(), new RentalService.ChargeChange(x.version(), RentalCharge.Status.DEDUCTED,
                                null, settled, null, null, null, null, null)));
                    } else if (old ? pick < 7 : pick < 4) {
                        c.run("charge invoiced", () -> {
                            RentalService.ChargeView y = rental.updateCharge(x.id(), new RentalService.ChargeChange(x.version(), RentalCharge.Status.INVOICED,
                                    settled, null, null, null, null, null, null));
                            if (old && pick < 6) rental.updateCharge(y.id(), new RentalService.ChargeChange(y.version(), RentalCharge.Status.PAID, null, settled,
                                    receipt, null, null, null, null));
                        });
                    } else if (old && pick == 7 || x.kind() == RentalCharge.Kind.LATE_RETURN && pick == 9) {
                        c.run("charge waived", () -> rental.updateCharge(x.id(), new RentalService.ChargeChange(x.version(), RentalCharge.Status.WAIVED,
                                null, null, null, "Regular customer; waived by the manager", null, null, null)));
                    }
                }
            }
        });
        c.report();
    }
}
