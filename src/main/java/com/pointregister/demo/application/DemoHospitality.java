package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.DamageReport;
import com.pointregister.hospitality.application.HospitalityService;
import com.pointregister.hospitality.domain.GuestDamage;
import com.pointregister.hospitality.domain.HotelRoom;
import com.pointregister.hospitality.domain.StockEntry;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.location.api.LocationDTO;
import com.pointregister.location.application.LocationService;
import com.pointregister.location.domain.Location;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The Hospitality pilot's own features (Phase 9): two hotels (the beach hotel at the head office, a smaller one at the
 * branch), each a building with floors of guest rooms (standard, deluxe, family, executive and suites) and their beds,
 * TVs, air conditioners, minibars and safes, a few in poor repair; room checklists over the past fortnight (most passed,
 * some failed, some rooms due, a few under way); six months of linen counts, discards and purchases against the par
 * levels (some lots now below par); and guests' damage over the six months: TVs and furniture with their damage
 * reports, towels and sheets off the linen's count, a carpet or a mattress, most paid, some on the bill, some open and
 * a couple waived.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoHospitality {
    private static final String[] GUESTS = {"Kofi Mensah", "Ama Owusu", "Yaw Boateng", "Efua Asante", "Kwame Darko", "Abena Ofori", "Daniel Tetteh",
            "Grace Addo", "Michael Quaye", "Sarah Johnson", "Pieter de Vries", "Chen Wei", "Akosua Frimpong", "Emmanuel Nkrumah", "Linda Agyeman"};
    /** The linen: its name, how many a bed (or a room) needs at par, the charge to a guest for one. */
    private static final Object[][] LINEN = {
            {"Bed sheets, double", 3, true, 180}, {"Pillowcases", 6, true, 40}, {"Duvet covers", 3, true, 260}, {"Bath towels", 3, false, 95},
            {"Hand towels", 3, false, 45}, {"Bath mats", 2, false, 60}, {"Bathrobes", 2, false, 350}, {"Pool towels", 2, false, 110}};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final LocationService locations;
    private final HospitalityService hotel;
    private final InspectionService inspections;

    DemoHospitality(DemoOrganisations orgs, AssetService assets, LocationService locations, HospitalityService hotel, InspectionService inspections) {
        this.orgs = orgs;
        this.assets = assets;
        this.locations = locations;
        this.hotel = hotel;
        this.inspections = inspections;
    }

    private record Hotel(UUID branch, String name, String code, int floors, int perFloor) {
    }

    private record RoomMade(UUID id, UUID location, UUID branch, String number, HotelRoom.RoomType type, int beds, List<UUID> items) {
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Hospitality pilot)", "@hospitality.pilot.test", 9000L + "HOSPITALITY".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "htl_room")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " hospitality");
        LocalDate today = AppTime.today();
        Random r = new Random(7_310);
        List<Hotel> hotels = new ArrayList<>();
        if (d.branch.get("head") != null) hotels.add(new Hotel(d.branch.get("head"), "Beach wing", "BW", 3, 8));
        if (d.branch.get("north") != null) hotels.add(new Hotel(d.branch.get("north"), "Garden wing", "GW", 2, 6));
        if (hotels.isEmpty()) return;
        Map<String, UUID> leaf = new HashMap<>();
        List<RoomMade> rooms = new ArrayList<>();
        Map<UUID, List<UUID>> linenOf = new HashMap<>();
        UUID[] template = new UUID[1];
        d.as("owner", () -> {
            d.leaves("HOSPITALITY").forEach(x -> leaf.put(x.code(), x.id()));
            for (Hotel h : hotels) {
                UUID building = place(h.branch(), null, Location.Type.BUILDING, h.name(), h.code());
                UUID service = place(h.branch(), building, Location.Type.FLOOR, "Ground floor", h.code() + "-G");
                UUID store = place(h.branch(), service, Location.Type.ROOM, "Linen store", h.code() + "-LIN");
                UUID laundry = place(h.branch(), service, Location.Type.ROOM, "Laundry", h.code() + "-LAU");
                int bedsInHotel = 0;
                for (int f = 1; f <= h.floors(); f++) {
                    UUID floor = place(h.branch(), building, Location.Type.FLOOR, "Floor " + f, h.code() + "-" + f);
                    for (int n = 1; n <= h.perFloor(); n++) {
                        String number = (h.code().equals("BW") ? "" : "G") + f + String.format(Locale.ROOT, "%02d", n);
                        HotelRoom.RoomType type = n == h.perFloor() ? HotelRoom.RoomType.SUITE : n == h.perFloor() - 1 ? HotelRoom.RoomType.FAMILY
                                : f == h.floors() ? (n % 2 == 0 ? HotelRoom.RoomType.EXECUTIVE : HotelRoom.RoomType.DELUXE)
                                : n % 3 == 0 ? HotelRoom.RoomType.DELUXE : HotelRoom.RoomType.STANDARD;
                        int beds = type == HotelRoom.RoomType.FAMILY ? 3 : type == HotelRoom.RoomType.STANDARD && n % 2 == 1 ? 2 : 1;
                        bedsInHotel += beds;
                        int k = rooms.size();
                        int b = beds;
                        c.run("room", () -> {
                            UUID loc = place(h.branch(), floor, Location.Type.ROOM, "Room " + number, h.code() + "-" + number);
                            HospitalityService.RoomView v = hotel.createRoom(new HospitalityService.RoomIn(loc, number, type, b,
                                    type == HotelRoom.RoomType.SUITE ? 1 : 3, null));
                            rooms.add(new RoomMade(v.id(), loc, h.branch(), number, type, b, furnish(c, leaf, h.branch(), loc, number, type, b, k, today)));
                        });
                    }
                }
                // the linen: lots in the store at par (and a little over), the pool towels in the laundry
                List<UUID> lots = new ArrayList<>();
                for (Object[] l : LINEN) {
                    int perUnit = (int) l[1];
                    int par = (boolean) l[2] ? bedsInHotel * perUnit : (h.floors() * h.perFloor()) * perUnit;
                    if (((String) l[0]).startsWith("Pool")) par = 60;
                    int p = par;
                    ObjectNode a = JsonNodeFactory.instance.objectNode();
                    a.put("par_level", p);
                    a.put("quantity", p + p / 8);
                    a.put("guest_charge", (int) l[3]);
                    c.run("linen", () -> lots.add(register(leaf.get("LINEN"), h.branch(), ((String) l[0]).startsWith("Pool") ? laundry : store,
                            (String) l[0], a, BigDecimal.valueOf((long) p * (int) l[3] / 3), today.minusMonths(8), 24, Asset.Condition.GOOD)));
                }
                linenOf.put(h.branch(), lots);
            }
            c.run("checklist", () -> template[0] = inspections.createTemplate(new InspectionService.TemplateIn(null, "Room inspection", "ROOM",
                    "HOSPITALITY", null, List.of(
                    item("bed", "Bed made, linen fresh", "CHECK", true, null, null),
                    item("bathroom", "Bathroom clean, no hair or marks", "CHECK", true, null, null),
                    item("towels", "Towels at par", "PASS_FAIL", true, null, null),
                    item("minibar", "Minibar", "CHOICE", false, List.of("Full", "Restock", "Items missing"), List.of("Items missing")),
                    item("tv", "TV and remote work", "PASS_FAIL", true, null, null),
                    item("ac", "Air conditioner cools", "PASS_FAIL", true, null, null),
                    item("notes", "Notes", "TEXT", false, null, null)), true, null)).id());
        });
        if (rooms.isEmpty()) {
            c.report();
            return;
        }
        d.as("owner", () -> {
            checklists(d, c, rooms, template[0]);
            for (Hotel h : hotels) linen(c, linenOf.getOrDefault(h.branch(), List.of()), today, r);
            damage(d, c, rooms, linenOf, today, r);
        });
        c.report();
    }

    /** A room's items: its beds, TV and air conditioner, a minibar in the better rooms, a safe in the suites; a few in poor repair. */
    private List<UUID> furnish(DemoVolume.Counter c, Map<String, UUID> leaf, UUID branch, UUID loc, String number, HotelRoom.RoomType type, int beds,
                               int k, LocalDate today) {
        List<UUID> items = new ArrayList<>();
        String typeName = type.name().charAt(0) + type.name().substring(1).toLowerCase(Locale.ROOT);
        LocalDate bought = today.minusMonths(6 + k % 30);
        for (int b = 1; b <= beds; b++) {
            int n = b;
            c.run("item", () -> items.add(register(leaf.get("BEDS_FURNITURE"), branch, loc, (beds == 1 ? "King bed" : "Bed " + n) + ", room " + number,
                    attrs("room_number", number, "room_type", typeName, "guest_charge", 1800), BigDecimal.valueOf(6_500), bought, 96,
                    k % 13 == 6 && n == 1 ? Asset.Condition.POOR : Asset.Condition.GOOD)));
        }
        c.run("item", () -> items.add(register(leaf.get("ROOM_ELECTRONICS"), branch, loc, "Samsung 43in TV, room " + number,
                attrs("room_number", number, "room_type", typeName, "guest_charge", 2500, "brand", "Samsung", "serial_number", "SMG43-" + (10_400 + k),
                        "warranty_expiry", bought.plusYears(2).toString()), BigDecimal.valueOf(3_400), bought, 60,
                k % 9 == 4 ? Asset.Condition.BROKEN : Asset.Condition.GOOD)));
        c.run("item", () -> items.add(register(leaf.get("ROOM_AC"), branch, loc, "LG split AC, room " + number,
                attrs("room_number", number, "room_type", typeName, "brand", "LG", "serial_number", "LGAC-" + (55_000 + k),
                        "warranty_expiry", bought.plusYears(3).toString()), BigDecimal.valueOf(5_200), bought, 84, Asset.Condition.GOOD)));
        if (type != HotelRoom.RoomType.STANDARD) {
            c.run("item", () -> items.add(register(leaf.get("ROOM_ELECTRONICS"), branch, loc, "Minibar fridge, room " + number,
                    attrs("room_number", number, "room_type", typeName, "guest_charge", 900, "brand", "Dometic", "serial_number", "DMB-" + (3_100 + k)),
                    BigDecimal.valueOf(1_600), bought, 60, Asset.Condition.GOOD)));
        }
        if (type == HotelRoom.RoomType.SUITE || type == HotelRoom.RoomType.EXECUTIVE) {
            c.run("item", () -> items.add(register(leaf.get("ROOM_ELECTRONICS"), branch, loc, "In-room safe, room " + number,
                    attrs("room_number", number, "room_type", typeName, "guest_charge", 1200, "brand", "Yale", "serial_number", "YS-" + (700 + k)),
                    BigDecimal.valueOf(1_100), bought, 96, Asset.Condition.GOOD)));
        }
        return items;
    }

    /**
     * The checklists of the past fortnight: an older one and a recent one in most rooms (one in six recent ones failed),
     * none yet in every seventh room (due), one under way in every eleventh.
     */
    private void checklists(DemoContext d, DemoVolume.Counter c, List<RoomMade> rooms, UUID template) {
        if (template == null) return;
        for (int i = 0; i < rooms.size(); i++) {
            RoomMade room = rooms.get(i);
            if (i % 7 == 0) continue;
            int k = i;
            if (i % 2 == 0) c.run("checklist done", () -> check(d, room, template, false, 24 * (8 + k % 5)));
            if (i % 11 == 3) {
                c.run("checklist under way", () -> {
                    InspectionService.InspectionView v = hotel.startChecklist(room.id(), new HospitalityService.ChecklistIn(template));
                    inspections.answer(v.id(), new InspectionService.Answers(List.of(new InspectionService.AnswerIn("bed", "true", null, null))));
                });
                continue;
            }
            c.run("checklist done", () -> check(d, room, template, k % 6 == 1, 2 + (k % 6) * 22));
        }
    }

    private void check(DemoContext d, RoomMade room, UUID template, boolean fail, int hoursAgo) {
        InspectionService.InspectionView v = hotel.startChecklist(room.id(), new HospitalityService.ChecklistIn(template));
        boolean minibar = room.type() != HotelRoom.RoomType.STANDARD;
        List<InspectionService.AnswerIn> answers = new ArrayList<>(List.of(
                new InspectionService.AnswerIn("bed", "true", null, null),
                new InspectionService.AnswerIn("bathroom", "true", null, null),
                new InspectionService.AnswerIn("towels", fail && room.number().endsWith("1") ? "FAIL" : "PASS",
                        fail && room.number().endsWith("1") ? "Two bath towels short" : null, null),
                new InspectionService.AnswerIn("tv", fail && !room.number().endsWith("1") ? "FAIL" : "PASS",
                        fail && !room.number().endsWith("1") ? "Remote missing" : null, null),
                new InspectionService.AnswerIn("ac", "PASS", null, null)));
        if (minibar) answers.add(new InspectionService.AnswerIn("minibar", fail ? "Items missing" : "Full", fail ? "Two beers and crisps not charged" : null, null));
        v = inspections.answer(v.id(), new InspectionService.Answers(answers));
        inspections.complete(v.id(), new InspectionService.Complete(v.version(), fail ? "Reported to housekeeping" : null, null, null));
        orgs.backdateInspection(d, v.id(), hoursAgo);
    }

    /** Six months of the linen: worn pieces discarded each month, purchases every third month, a count at each month's end; some lots end below par. */
    private void linen(DemoVolume.Counter c, List<UUID> lots, LocalDate today, Random r) {
        if (lots.isEmpty()) return;
        for (int m = 6; m >= 1; m--) {
            LocalDate on = today.minusMonths(m).withDayOfMonth(26);
            int month = m;
            List<HospitalityService.StockLine> discards = new ArrayList<>(), buys = new ArrayList<>(), counts = new ArrayList<>();
            for (int i = 0; i < lots.size(); i++) {
                AssetService.AssetView a = assets.get(lots.get(i));
                int qty = a.attributes().path("quantity").asInt(0);
                int par = a.attributes().path("par_level").asInt(0);
                int worn = Math.max(1, qty * (2 + r.nextInt(5)) / 100);
                discards.add(new HospitalityService.StockLine(a.id(), StockEntry.Kind.DISCARD, Math.min(worn, qty - 1), "Worn or stained beyond use"));
                int afterDiscard = qty - Math.min(worn, qty - 1);
                // purchases every third month; the last one skipped for every third lot (so it ends below par)
                int bought = (month == 4 || month == 1) && !(month == 1 && i % 3 == 0) ? Math.max(1, par / 5 + r.nextInt(Math.max(1, par / 10))) : 0;
                if (bought > 0) buys.add(new HospitalityService.StockLine(a.id(), StockEntry.Kind.PURCHASE, bought, "Order from Accra Linen Supplies"));
                int lost = r.nextInt(Math.max(1, (afterDiscard + bought) / 60) + 1);
                counts.add(new HospitalityService.StockLine(a.id(), StockEntry.Kind.COUNT, Math.max(1, afterDiscard + bought - lost),
                        lost > 0 ? lost + " not found at the count" : "Month-end count"));
            }
            c.run("linen discarded", () -> hotel.recordStock(new HospitalityService.StockIn(on.minusDays(6), discards)));
            if (!buys.isEmpty()) c.run("linen bought", () -> hotel.recordStock(new HospitalityService.StockIn(on.minusDays(3), buys)));
            c.run("linen counted", () -> hotel.recordStock(new HospitalityService.StockIn(on, counts)));
        }
    }

    /**
     * Guests' damage over six months, about two a week: TVs and furniture (with their damage reports and a photo), linen
     * (off the lot's count), the room itself (a carpet burn, a stained mattress). Older ones paid, the last weeks' on the
     * bill or open, a couple waived.
     */
    private void damage(DemoContext d, DemoVolume.Counter c, List<RoomMade> rooms, Map<UUID, List<UUID>> linenOf, LocalDate today, Random r) {
        String[][] roomDamage = {{"Cigarette burn on the carpet", "600"}, {"Red wine stain on the mattress", "1200"}, {"Curtain torn from its rail", "450"},
                {"Wall marked with hair dye", "350"}, {"Bathroom mirror cracked", "800"}};
        for (int w = 0; w < 50; w++) {
            RoomMade room = rooms.get((w * 7 + 3) % rooms.size());
            LocalDate on = today.minusDays(3 + w * 3L + r.nextInt(3));
            String guest = GUESTS[w % GUESTS.length];
            String stay = "RES-" + (24_000 + w * 37);
            int kind = w % 5;
            int k = w;
            c.run("damage", () -> {
                HospitalityService.DamageView v;
                if (kind == 0 || kind == 3) {
                    // a towel, a sheet or a bathrobe
                    List<UUID> lots = linenOf.getOrDefault(room.branch(), List.of());
                    UUID lot = lots.get((k / 5) % lots.size());
                    v = hotel.reportDamage(new HospitalityService.DamageIn(room.id(), lot, 1 + k % 3, guest, stay, on,
                            k % 2 == 0 ? "Stained with make-up beyond cleaning" : "Taken from the room", null, null, null, null));
                } else if (kind == 1 && room.items().size() > room.beds()) {
                    // the beds come first, then the TV
                    UUID tv = room.items().get(room.beds());
                    v = hotel.reportDamage(new HospitalityService.DamageIn(room.id(), tv, null, guest, stay, on, "Screen cracked",
                            null, null, DamageReport.Severity.MODERATE, List.of(d.photo("Damage in room " + room.number()))));
                } else {
                    String[] what = roomDamage[k % roomDamage.length];
                    v = hotel.reportDamage(new HospitalityService.DamageIn(room.id(), null, null, guest, stay, on, what[0], new BigDecimal(what[1]),
                            null, null, null));
                }
                // older ones paid (a couple waived), the last fortnight's on the bill or open
                if (k >= 6) {
                    if (k % 17 == 9) {
                        hotel.updateDamage(v.id(), new HospitalityService.DamageChange(v.version(), GuestDamage.Status.WAIVED, null, null, null,
                                "Long-staying corporate guest; goodwill", null, null));
                        return;
                    }
                    v = hotel.updateDamage(v.id(), new HospitalityService.DamageChange(v.version(), GuestDamage.Status.CHARGED, on, null, null, null, null, null));
                    if (k >= 9) {
                        hotel.updateDamage(v.id(), new HospitalityService.DamageChange(v.version(), GuestDamage.Status.PAID, null, on.plusDays(1 + k % 3),
                                "RCT-" + (8_800 + k), null, null, null));
                    }
                } else if (k % 2 == 1) {
                    hotel.updateDamage(v.id(), new HospitalityService.DamageChange(v.version(), GuestDamage.Status.CHARGED, on, null, null, null, null, null));
                }
            });
        }
    }

    private UUID place(UUID branch, UUID parent, Location.Type type, String name, String code) {
        LocationDTO dto = new LocationDTO();
        dto.setBranchId(branch);
        dto.setParentId(parent);
        dto.setType(type);
        dto.setName(name);
        dto.setCode(code);
        return locations.create(dto).getId();
    }

    private UUID register(UUID category, UUID branch, UUID location, String name, ObjectNode attrs, BigDecimal cost, LocalDate on, Integer life,
                          Asset.Condition condition) {
        return assets.create(new AssetService.NewAsset(category, branch, location, null, null, null, name, "Hotel asset", Asset.Status.IN_USE,
                Asset.Condition.NEW, condition, on, cost, "GHS", null, null, on, life, attrs)).id();
    }

    private static ObjectNode attrs(Object... kv) {
        ObjectNode a = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i < kv.length; i += 2) {
            Object v = kv[i + 1];
            if (v instanceof Integer n) a.put((String) kv[i], n);
            else a.put((String) kv[i], String.valueOf(v));
        }
        return a;
    }

    private static InspectionService.ItemIn item(String key, String label, String type, boolean required, List<String> options, List<String> fail) {
        return new InspectionService.ItemIn(key, label, type, required, false, options, fail, null, null, null, false);
    }
}
