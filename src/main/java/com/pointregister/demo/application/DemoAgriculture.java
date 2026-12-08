package com.pointregister.demo.application;

import com.pointregister.agriculture.application.AgricultureService;
import com.pointregister.agriculture.domain.Season;
import com.pointregister.agriculture.domain.SeasonTask;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.biological.application.BiologicalService;
import com.pointregister.biological.domain.BioGroup;
import com.pointregister.biological.domain.BioMovement;
import com.pointregister.booking.application.BookingService;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * The Agriculture pilot's own features (Phase 9): fields with their soils and crops; tractors, harvesters, sprayers,
 * implements and pumps, some shared with farmer groups; two years of seasons (the main rains and the irrigated dry
 * season), planted, harvested with their yields, one abandoned, the coming main season planned, each with its tasks
 * booked on the machines (done ones with their engine hours, some overdue); tractors lent to partner groups in the dry
 * months; and the biological assets: flocks, herds, ponds and an orchard over a year, with births, deaths, sales, monthly
 * counts and quarterly valuations.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoAgriculture {
    private static final String[] CROPS = {"Maize", "Soya beans", "Rice", "Groundnuts", "Sorghum", "Yam", "Cowpea"};
    private static final String[] SOILS = {"Loam", "Sandy", "Clay", "Laterite"};
    private static final String[] PARTNERS = {"Savelugu Farmers' Cooperative", "Tolon Women Farmers Group", "Kumbungu Rice Growers"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final AgricultureService agri;
    private final BookingService bookings;
    private final BiologicalService bio;

    DemoAgriculture(DemoOrganisations orgs, AssetService assets, AgricultureService agri, BookingService bookings, BiologicalService bio) {
        this.orgs = orgs;
        this.assets = assets;
        this.agri = agri;
        this.bookings = bookings;
        this.bio = bio;
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Agriculture pilot)", "@agriculture.pilot.test", 9000L + "AGRICULTURE".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "agr_season")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " agriculture");
        LocalDate today = AppTime.today();
        List<UUID> farms = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) farms.add(d.branch.get(k));
        if (farms.isEmpty()) return;
        Map<String, UUID> leaf = new HashMap<>();
        List<UUID> fields = new ArrayList<>();
        List<UUID> irrigated = new ArrayList<>();
        Map<String, List<UUID>> machines = new HashMap<>();
        d.as("owner", () -> {
            d.leaves("AGRICULTURE").forEach(x -> leaf.put(x.code(), x.id()));
            // fields: 14 across the farms, the first four by the river (irrigated in the dry season)
            String[] names = {"River field", "Dam field", "Valley bottom", "Pump field", "North block", "South block", "East block", "West block",
                    "Hilltop", "Baobab field", "Shea field", "Road field", "Long field", "Corner field"};
            for (int i = 0; i < names.length; i++) {
                int k = i;
                UUID farm = farms.get(i % farms.size());
                ObjectNode a = JsonNodeFactory.instance.objectNode();
                a.put("area_hectares", 6 + (i * 7) % 35);
                a.put("soil_type", k < 4 ? "Clay" : SOILS[k % SOILS.length]);
                a.put("crop", k < 4 ? "Rice" : CROPS[k % CROPS.length]);
                a.put("planting_season", k < 4 ? "All year" : "Major season");
                c.run("field", () -> {
                    UUID id = register(leaf.get("LAND_FIELDS"), farm, names[k], a, BigDecimal.valueOf(15_000L + k * 4_000L), today.minusYears(6), null);
                    fields.add(id);
                    if (k < 4) irrigated.add(id);
                });
            }
            // the machines: tractors, harvesters, sprayers, planters and ploughs, pumps; some shared with a farmer group
            Object[][] kit = {
                    {"TRACTORS", "John Deere 5075E tractor", "John Deere", "5075E", 75, 420_000},
                    {"TRACTORS", "Massey Ferguson 375 tractor", "Massey Ferguson", "MF 375", 75, 310_000},
                    {"TRACTORS", "New Holland TT75 tractor", "New Holland", "TT75", 75, 330_000},
                    {"TRACTORS", "Mahindra 575 DI tractor", "Mahindra", "575 DI", 47, 210_000},
                    {"HARVESTERS", "Claas Dominator 130 combine", "Claas", "Dominator 130", 0, 950_000},
                    {"HARVESTERS", "Kubota DC-70 rice harvester", "Kubota", "DC-70", 0, 640_000},
                    {"SPRAYERS", "Boom sprayer 600 L", "Jacto", "Condor 600", 0, 45_000},
                    {"SPRAYERS", "Mist blower sprayer", "Solo", "451", 0, 9_500},
                    {"IMPLEMENTS", "Two-row maize planter", "Baldan", "PSE-2", 0, 38_000},
                    {"IMPLEMENTS", "Disc plough, three discs", "Baldan", "AF3", 0, 26_000},
                    {"IMPLEMENTS", "Disc harrow, 20 discs", "Baldan", "GTC-20", 0, 31_000},
                    {"IMPLEMENTS", "Ridger, three rows", "Agrimaster", "R3", 0, 18_000},
                    {"IRRIGATION", "Diesel pump, river intake", "Kirloskar", "KDS-5", 0, 24_000},
                    {"IRRIGATION", "Solar pump, dam field", "Lorentz", "PS2-4000", 0, 68_000},
                    {"IRRIGATION", "Drip line set, valley bottom", "Netafim", "Family drip", 0, 15_000}};
            for (int i = 0; i < kit.length; i++) {
                Object[] m = kit[i];
                int k = i;
                ObjectNode a = JsonNodeFactory.instance.objectNode();
                a.put("manufacturer", (String) m[2]);
                a.put("model", (String) m[3]);
                if ((int) m[4] > 0) a.put("horsepower", (int) m[4]);
                if (m[0].equals("TRACTORS") || m[0].equals("HARVESTERS") || (m[0].equals("IRRIGATION") && ((String) m[1]).contains("pump"))) a.put("engine_hours", 400 + k * 260);
                if (k % 3 == 1 && !m[0].equals("IRRIGATION")) a.put("shared_with", PARTNERS[k % PARTNERS.length]);
                c.run("machine", () -> machines.computeIfAbsent((String) m[0], x -> new ArrayList<>())
                        .add(register(leaf.get((String) m[0]), farms.get(k % farms.size()), (String) m[1], a, BigDecimal.valueOf(((Number) m[5]).longValue()),
                                today.minusYears(1 + k % 5), 120)));
            }
        });
        if (fields.isEmpty() || machines.getOrDefault("TRACTORS", List.of()).isEmpty()) {
            c.report();
            return;
        }
        // two years of seasons, and the coming one
        int y = today.getYear();
        Object[][] seasons = {
                {"Main season " + (y - 1), LocalDate.of(y - 1, 6, 1), LocalDate.of(y - 1, 10, 15), false},
                {"Dry season " + (y - 1) + "/" + (y % 100), LocalDate.of(y - 1, 11, 20), LocalDate.of(y, 3, 10), true},
                {"Main season " + y, LocalDate.of(y, 6, 1), LocalDate.of(y, 10, 20), false},
                {"Dry season " + y + "/" + ((y + 1) % 100), LocalDate.of(y, 11, 20), LocalDate.of(y + 1, 3, 10), true},
                {"Main season " + (y + 1), LocalDate.of(y + 1, 6, 1), LocalDate.of(y + 1, 10, 20), false}};
        d.as("owner", () -> {
            for (Object[] s : seasons) {
                List<UUID> on = (boolean) s[3] ? irrigated : fields;
                for (int i = 0; i < on.size(); i++) season(c, d, on.get(i), i, (String) s[0], (LocalDate) s[1], (LocalDate) s[2], machines, today);
            }
            // tractors lent to the partner groups in the dry months, at a day rate
            List<UUID> tractors = machines.get("TRACTORS");
            int[][] months = {{y, 1}, {y, 2}, {y, 4}, {y, 12}, {y + 1, 1}};
            for (int[] ym : months) {
                for (int t = 0; t < tractors.size(); t++) {
                    UUID tractor = tractors.get(t);
                    int k = t;
                    LocalDate from = LocalDate.of(ym[0], ym[1], 3 + t * 6);
                    String partner = PARTNERS[(t + ym[1]) % PARTNERS.length];
                    c.run("loan", () -> bookings.create(new BookingService.NewBooking(null, partner, "+23324455" + (1000 + k), null,
                            "Tractor lent for ploughing", null, at(from, 6), at(from.plusDays(1 + k % 2), 18),
                            List.of(new BookingService.ItemIn(tractor, new BigDecimal("450"))), BigDecimal.ZERO, "GHS", null, true)));
                }
            }
        });
        // the biological assets: a year of flocks, herds, ponds and an orchard
        UUID pens = farms.get(0);
        d.as("manager", () -> biological(c, pens, today));
        c.report();
    }

    /** A field's season: planned, and (by its dates) planted and harvested, with its tasks booked on the machines. */
    private void season(DemoVolume.Counter c, DemoContext d, UUID field, int i, String name, LocalDate plant, LocalDate harvest,
                        Map<String, List<UUID>> machines, LocalDate today) {
        Random r = d.random;
        AgricultureService.SeasonView[] s = new AgricultureService.SeasonView[1];
        c.run("season", () -> s[0] = agri.createSeason(new AgricultureService.SeasonIn(field, name, null, null, plant, harvest,
                BigDecimal.valueOf(8 + r.nextInt(40)).setScale(1), null)));
        if (s[0] == null) return;
        UUID id = s[0].id();
        // the machines, one slot each so no two fields want the same machine on the same day
        List<UUID> tractors = machines.getOrDefault("TRACTORS", List.of());
        List<UUID> harvesters = machines.getOrDefault("HARVESTERS", List.of());
        List<UUID> sprayers = machines.getOrDefault("SPRAYERS", List.of());
        List<UUID> implements_ = machines.getOrDefault("IMPLEMENTS", List.of());
        List<Object[]> tasks = new ArrayList<>();
        if (!tractors.isEmpty()) {
            tasks.add(new Object[]{SeasonTask.Task.PLOUGHING, plant.minusDays(16).plusDays((long) (i / tractors.size()) * 3), 2, tractors.get(i % tractors.size())});
        }
        if (!implements_.isEmpty()) tasks.add(new Object[]{SeasonTask.Task.PLANTING, plant.plusDays(i), 1, implements_.getFirst()});
        tasks.add(new Object[]{SeasonTask.Task.FERTILISING, plant.plusDays(21 + i % 5), 1, null});
        if (!sprayers.isEmpty()) {
            tasks.add(new Object[]{SeasonTask.Task.SPRAYING, plant.plusDays(35).plusDays(i / sprayers.size()), 1, sprayers.get(i % sprayers.size())});
        }
        tasks.add(new Object[]{SeasonTask.Task.WEEDING, plant.plusDays(45 + i % 7), 2, null});
        if (!harvesters.isEmpty()) {
            tasks.add(new Object[]{SeasonTask.Task.HARVEST, harvest.plusDays((long) (i / harvesters.size()) * 3), 2, harvesters.get(i % harvesters.size())});
        }
        for (Object[] t : tasks) {
            c.run("task", () -> s[0] = agri.addTask(id, new AgricultureService.TaskIn((SeasonTask.Task) t[0], (LocalDate) t[1], (Integer) t[2],
                    (UUID) t[3], null, null, null)));
        }
        // what has happened by today: planted, the past tasks done (a few left overdue), harvested with the yield; one abandoned
        boolean abandon = i == 9 && name.startsWith("Main season " + (today.getYear() - 1));
        if (abandon) {
            c.run("abandoned", () -> agri.updateSeason(id, new AgricultureService.SeasonChange(s[0].version(), Season.Status.ABANDONED, null, null, null,
                    null, null, null, "Flooded in August; replanting not possible", null)));
            return;
        }
        boolean lateToPlant = i % 5 == 2;
        if (plant.isAfter(today) || (lateToPlant && plant.isAfter(today.minusDays(30)))) {
            doneTasks(c, id, today, i);
            return;
        }
        c.run("planted", () -> s[0] = agri.updateSeason(id, new AgricultureService.SeasonChange(s[0].version(), Season.Status.PLANTED, null, null,
                plant.plusDays(i % 4), null, null, null, null, null)));
        doneTasks(c, id, today, i);
        LocalDate harvested = harvest.plusDays(3 + i % 9);
        // a few of this year's main season still standing past their harvest date
        if (harvested.isAfter(today) || (i % 6 == 5 && name.equals("Main season " + today.getYear()))) return;
        BigDecimal expected = s[0].expectedYieldT() == null ? new BigDecimal("20") : s[0].expectedYieldT();
        BigDecimal got = expected.multiply(BigDecimal.valueOf(70 + r.nextInt(45))).divide(BigDecimal.valueOf(100), 1, java.math.RoundingMode.HALF_UP);
        AgricultureService.SeasonView now = agri.season(id);
        c.run("harvested", () -> agri.updateSeason(id, new AgricultureService.SeasonChange(now.version(), Season.Status.HARVESTED, null, null, null,
                harvested, null, got, null, null)));
    }

    /** The season's tasks before today done, with the machine's hours; every seventh left undone (overdue). */
    private void doneTasks(DemoVolume.Counter c, UUID season, LocalDate today, int i) {
        AgricultureService.SeasonView s = agri.season(season);
        int n = 0;
        for (AgricultureService.TaskView t : s.tasks()) {
            n++;
            if (!t.endsOn().isBefore(today) || t.status() != SeasonTask.Status.PLANNED) continue;
            if ((i + n) % 7 == 3 && t.endsOn().isAfter(today.minusDays(40))) continue;
            BigDecimal hours = t.machineId() == null ? null : BigDecimal.valueOf(t.days() * 7L + (i + n) % 4);
            c.run("task done", () -> agri.updateTask(t.id(), new AgricultureService.TaskChange(t.version(), SeasonTask.Status.DONE, t.endsOn(), hours, null)));
        }
    }

    private void biological(DemoVolume.Counter c, UUID branch, LocalDate today) {
        LocalDate opened = today.minusDays(370);
        // code, name, kind, species, unit, opening, opening value, price each, born a month, die a month, sold a month
        Object[][] groups = {
                {"BRO-1", "Broiler house 1", BioGroup.Kind.POULTRY, "Cobb 500 broilers", "bird", 4000, "120000", "48", 0, 40, 600, true},
                {"LAY-1", "Layer house 1", BioGroup.Kind.POULTRY, "Lohmann Brown layers", "bird", 2500, "150000", "75", 0, 18, 60, true},
                {"GFL-1", "Guinea fowl flock", BioGroup.Kind.POULTRY, "Local guinea fowl", "bird", 600, "36000", "80", 70, 12, 50, false},
                {"CAT-1", "Sanga cattle herd", BioGroup.Kind.LIVESTOCK, "Sanga cattle", "head", 85, "510000", "7000", 3, 1, 2, false},
                {"SHP-1", "Djallonke sheep flock", BioGroup.Kind.LIVESTOCK, "Djallonke sheep", "head", 140, "168000", "1300", 12, 2, 9, false},
                {"GOT-1", "Goat herd", BioGroup.Kind.LIVESTOCK, "West African Dwarf goats", "head", 120, "120000", "1100", 11, 2, 8, false},
                {"PND-1", "Tilapia pond 1", BioGroup.Kind.FISH, "Nile tilapia", "kg", 2200, "55000", "28", 0, 30, 140, true},
                {"MNG-1", "Mango orchard", BioGroup.Kind.TREE, "Keitt mango", "trees", 900, "450000", "520", 0, 1, 0, false}};
        Map<String, UUID> id = new HashMap<>();
        for (Object[] g : groups) {
            c.run("group", () -> id.put((String) g[0], bio.createGroup(new BiologicalService.GroupIn(null, (String) g[0], (String) g[1], (BioGroup.Kind) g[2],
                    (String) g[3], (String) g[4], branch, null, "AGRICULTURE", opened, BigDecimal.valueOf((int) g[5]), new BigDecimal((String) g[6]),
                    "Pilot farm stock", null, null)).id()));
        }
        Map<String, Integer> held = new HashMap<>();
        for (Object[] g : groups) held.put((String) g[0], (int) g[5]);
        // twelve months, oldest first: births and restocking, deaths, sales; a count at each month's end, a valuation each quarter
        for (int m = 11; m >= 0; m--) {
            LocalDate month = today.minusMonths(m).withDayOfMonth(1);
            if (month.isBefore(opened)) month = opened.plusDays(1);
            for (Object[] g : groups) {
                String code = (String) g[0];
                UUID group = id.get(code);
                if (group == null) continue;
                int born = (int) g[8], die = (int) g[9], sell = (int) g[10];
                boolean restock = (boolean) g[11];
                BigDecimal price = new BigDecimal((String) g[7]);
                LocalDate d1 = month.plusDays(2), d2 = month.plusDays(9), d3 = month.plusDays(17), d4 = month.plusDays(24);
                if (d4.isAfter(today)) continue;
                int have = held.get(code);
                if (born > 0) {
                    move(c, group, BioMovement.Kind.BIRTH, born, d1, null, null, "Born this month");
                    have += born;
                } else if (restock && m % 2 == 0) {
                    int add = Math.max(1, (int) g[5] / 4);
                    move(c, group, BioMovement.Kind.PURCHASE, add, d1, price.multiply(new BigDecimal("0.6")), "Akate Farms", "Restocking");
                    have += add;
                }
                int dead = Math.min(have, die + (m == 4 && code.startsWith("BRO") ? die * 3 : 0));
                if (dead > 0) {
                    move(c, group, BioMovement.Kind.DEATH, dead, d2, null, null, m == 4 && code.startsWith("BRO") ? "Heat stress" : "Natural losses");
                    have -= dead;
                }
                int sold = Math.min(have, sell);
                if (sold > 0) {
                    move(c, group, BioMovement.Kind.SALE, sold, d3, price, code.startsWith("CAT") || code.startsWith("SHP") || code.startsWith("GOT")
                            ? "Tamale livestock market" : "Aboabo traders", null);
                    have -= sold;
                }
                held.put(code, have);
                int counted = Math.max(0, have - (m % 3 == 1 && !code.startsWith("MNG") ? 1 + have / 400 : 0));
                c.run("count", () -> bio.count(group, new BiologicalService.CountIn(d4, BigDecimal.valueOf(counted), "Monthly count")));
                held.put(code, counted);
                if (m % 3 == 0) {
                    BigDecimal quarterPrice = price.multiply(BigDecimal.valueOf(95 + (11 - m))).divide(BigDecimal.valueOf(100), 2, java.math.RoundingMode.HALF_UP);
                    c.run("valuation", () -> bio.value(group, new BiologicalService.ValueIn(d4, quarterPrice, new BigDecimal("5.00"),
                            "Tamale market prices", null)));
                }
            }
        }
    }

    private void move(DemoVolume.Counter c, UUID group, BioMovement.Kind kind, int quantity, LocalDate on, BigDecimal price, String party, String reason) {
        c.run("movement", () -> bio.move(group, new BiologicalService.MoveIn(kind, BigDecimal.valueOf(quantity), on, price, null, party, reason, null)));
    }

    /** {@code life}: months, or null for land (not depreciated). */
    private UUID register(UUID category, UUID branch, String name, ObjectNode attrs, BigDecimal cost, LocalDate on, Integer life) {
        return assets.create(new AssetService.NewAsset(category, branch, null, null, null, null, name, "Farm asset", Asset.Status.IN_USE,
                Asset.Condition.GOOD, Asset.Condition.GOOD, on, cost, "GHS", null, null, on, life, attrs)).id();
    }

    private static OffsetDateTime at(LocalDate day, int hour) {
        return OffsetDateTime.of(day, LocalTime.of(hour, 0), ZoneOffset.UTC);
    }
}
