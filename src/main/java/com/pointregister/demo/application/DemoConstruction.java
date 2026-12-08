package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.construction.application.HireService;
import com.pointregister.construction.application.LogService;
import com.pointregister.construction.application.ProjectService;
import com.pointregister.construction.application.StatutoryService;
import com.pointregister.construction.domain.PlantHire;
import com.pointregister.construction.domain.Project;
import com.pointregister.construction.domain.StatutoryInspection;
import com.pointregister.movement.application.ThirdPartyService;
import com.pointregister.movement.domain.ThirdParty;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

/**
 * The Construction pilot's own features (Phase 9): four projects (a road rehabilitation and an office block running, a
 * school block planned, a warehouse completed last year); its own plant (excavators, a loader, a grader, a roller,
 * cranes and a telehandler, mixers, generators, a compressor, tippers, pick-ups, scaffolding and props, cabins and a
 * total station) allocated to the running projects, one excavator transferred between them, the warehouse's plant
 * released; plant hired in from two suppliers (a crane off hire, a dozer overdue for off-hire, a concrete pump due off,
 * a lighting tower); four weeks of daily plant logs with a breakdown; and the statutory examinations: cranes examined
 * (one due soon), the telehandler failed, weekly scaffold inspections with one overdue, a compressor's pressure test.
 * Once (when no project is recorded yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoConstruction {
    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final ProjectService projects;
    private final HireService hires;
    private final LogService logs;
    private final StatutoryService statutory;
    private final ThirdPartyService thirdParties;

    DemoConstruction(DemoOrganisations orgs, AssetService assets, ProjectService projects, HireService hires, LogService logs,
                     StatutoryService statutory, ThirdPartyService thirdParties) {
        this.orgs = orgs;
        this.assets = assets;
        this.projects = projects;
        this.hires = hires;
        this.logs = logs;
        this.statutory = statutory;
        this.thirdParties = thirdParties;
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Construction pilot)", "@construction.pilot.test", 9000L + "CONSTRUCTION".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "con_project")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " construction");
        LocalDate today = AppTime.today();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("CONSTRUCTION").forEach(x -> leaf.put(x.code(), x.id())));
        UUID head = d.branch.get("head");
        UUID north = d.branch.get("north") != null ? d.branch.get("north") : head;
        UUID yard = d.branch.get("depot") != null ? d.branch.get("depot") : head;

        // ---- the plant yard: what the contractor owns
        Map<String, UUID> plant = new LinkedHashMap<>();
        d.as("owner", () -> {
            add(c, plant, leaf, "EX1", yard, "EARTHMOVING", "CAT 320 excavator", 1450000, 36, a("make", "Caterpillar", "model", "320", "serial_number", "CAT0320GKBX01244",
                    "operating_weight_t", "21.5", "engine_hours", "6120", "internal_rate", "2800", "daily_rate", "3500", "insurance_expiry", today.plusMonths(5).toString()));
            add(c, plant, leaf, "EX2", yard, "EARTHMOVING", "Komatsu PC200 excavator", 1290000, 48, a("make", "Komatsu", "model", "PC200-8", "serial_number", "KMTPC200C55871",
                    "operating_weight_t", "20.1", "engine_hours", "9480", "internal_rate", "2600", "daily_rate", "3300"));
            add(c, plant, leaf, "LD1", yard, "EARTHMOVING", "CAT 950 wheel loader", 1180000, 40, a("make", "Caterpillar", "model", "950GC", "serial_number", "CAT0950GCM5R00871",
                    "engine_hours", "5310", "internal_rate", "2400", "daily_rate", "3000"));
            add(c, plant, leaf, "GR1", yard, "EARTHMOVING", "CAT 140 motor grader", 1520000, 30, a("make", "Caterpillar", "model", "140K", "engine_hours", "4405",
                    "internal_rate", "3000", "daily_rate", "3800"));
            add(c, plant, leaf, "RL1", yard, "COMPACTION", "Bomag BW 211 roller", 640000, 52, a("make", "Bomag", "model", "BW 211 D-5", "operating_weight_t", "11.2",
                    "engine_hours", "7020", "internal_rate", "1500", "daily_rate", "1900"));
            add(c, plant, leaf, "MC1", yard, "LIFTING", "Liebherr LTM 1060 mobile crane", 3900000, 60, a("make", "Liebherr", "model", "LTM 1060-3.1",
                    "safe_working_load_t", "60", "engine_hours", "3870", "internal_rate", "6500", "daily_rate", "8500", "insurance_expiry", today.plusMonths(8).toString()));
            add(c, plant, leaf, "TC1", head, "LIFTING", "Potain MC 125 tower crane", 2750000, 70, a("make", "Potain", "model", "MC 125", "safe_working_load_t", "6",
                    "internal_rate", "4200"));
            add(c, plant, leaf, "TH1", yard, "LIFTING", "JCB 535-125 telehandler", 820000, 34, a("make", "JCB", "model", "535-125", "safe_working_load_t", "3.5",
                    "engine_hours", "2950", "internal_rate", "1800", "daily_rate", "2300"));
            add(c, plant, leaf, "CM1", head, "CONCRETE", "Altrad 350 L concrete mixer", 28000, 20, a("make", "Altrad", "capacity", "350 L drum", "internal_rate", "180"));
            add(c, plant, leaf, "CM2", north, "CONCRETE", "Altrad 350 L concrete mixer", 28000, 20, a("make", "Altrad", "capacity", "350 L drum", "internal_rate", "180"));
            add(c, plant, leaf, "GN1", head, "POWER_AIR", "Perkins 100 kVA generator", 210000, 44, a("make", "FG Wilson", "capacity", "100 kVA", "engine_hours", "11240",
                    "internal_rate", "650", "daily_rate", "900"));
            add(c, plant, leaf, "AC1", north, "POWER_AIR", "Atlas Copco XAS 97 compressor", 165000, 38, a("make", "Atlas Copco", "model", "XAS 97", "engine_hours", "3410",
                    "internal_rate", "450", "daily_rate", "650"));
            for (int i = 1; i <= 3; i++) {
                add(c, plant, leaf, "TP" + i, yard, "TIPPERS", "Sinotruk Howo tipper " + i, 690000, 24 + i * 6, a("make", "Sinotruk", "model", "Howo 371",
                        "registration_number", "GT " + (4410 + i) + "-2" + i, "capacity", "20 m3", "odometer_km", String.valueOf(84000 + i * 21000),
                        "internal_rate", "1600", "daily_rate", "2100", "insurance_expiry", today.plusMonths(i * 3L).toString()));
            }
            add(c, plant, leaf, "PU1", head, "LIGHT_VEHICLES", "Toyota Hilux site pick-up", 420000, 30, a("make", "Toyota", "model", "Hilux 2.4",
                    "registration_number", "GR 7721-23", "odometer_km", "96400", "internal_rate", "450"));
            add(c, plant, leaf, "SC1", head, "SCAFFOLDING", "Tube and fitting scaffold lot A (600 tubes)", 185000, 26, a("quantity", "600", "size", "6 m tubes",
                    "internal_rate", "300"));
            add(c, plant, leaf, "SC2", north, "SCAFFOLDING", "System scaffold lot B (Layher)", 260000, 18, a("quantity", "420", "internal_rate", "380"));
            add(c, plant, leaf, "SC3", head, "SCAFFOLDING", "Mobile access tower", 24000, 14, a("quantity", "1", "size", "8 m", "internal_rate", "60"));
            add(c, plant, leaf, "FW1", head, "FORMWORK", "Steel props lot (240 props)", 96000, 22, a("quantity", "240", "size", "3.5 m", "internal_rate", "120"));
            add(c, plant, leaf, "CB1", head, "SITE_CABINS", "Site office cabin, 20 ft", 58000, 40, a("size", "20 ft", "internal_rate", "90"));
            add(c, plant, leaf, "CB2", north, "SITE_CABINS", "Store container, 40 ft", 46000, 50, a("size", "40 ft", "internal_rate", "70"));
            add(c, plant, leaf, "TS1", head, "SURVEYING", "Leica TS07 total station", 86000, 16, a("make", "Leica", "model", "TS07", "serial_number", "LCA-1873320",
                    "calibration_due", today.plusMonths(2).toString(), "internal_rate", "250"));
        });

        // ---- projects
        Map<String, ProjectService.ProjectView> pr = new LinkedHashMap<>();
        d.as("owner", () -> {
            c.run("project", () -> pr.put("road", projects.create(new ProjectService.ProjectIn(north, "RWC-24-031", "Takoradi - Agona Nkwanta road rehabilitation",
                    "Ghana Highway Authority", "Kwabena Osei", Project.Status.ACTIVE, today.minusMonths(7), today.plusMonths(9),
                    new BigDecimal("4200000"), "GHS", "Lot 2: 18 km of asphalt overlay and drainage."))));
            c.run("project", () -> pr.put("office", projects.create(new ProjectService.ProjectIn(head, "RWC-25-007", "Harbour View office block, Tema",
                    "Harbour View Properties Ltd", "Efua Mensah", Project.Status.ACTIVE, today.minusMonths(5), today.plusMonths(11),
                    new BigDecimal("1650000"), "GHS", "Six storeys, reinforced concrete frame."))));
            c.run("project", () -> pr.put("school", projects.create(new ProjectService.ProjectIn(head, "RWC-25-012", "Six-classroom block, Kasoa",
                    "Awutu Senya East Municipal Assembly", null, Project.Status.PLANNED, today.plusDays(20), today.plusMonths(8), new BigDecimal("380000"),
                    "GHS", null))));
            c.run("project", () -> pr.put("warehouse", projects.create(new ProjectService.ProjectIn(head, "RWC-23-019", "Spintex warehouse and yard",
                    "Coastal Logistics Ltd", "Kojo Asante", Project.Status.ACTIVE, today.minusMonths(16), today.minusMonths(6), new BigDecimal("1750000"),
                    "GHS", null))));
        });
        if (pr.size() < 4) {
            c.report();
            return;
        }

        // ---- allocations: the warehouse's plant came back when it finished; the road and the office block have theirs now
        d.as("owner", () -> {
            UUID wh = pr.get("warehouse").id();
            List<UUID> whPlant = ids(plant, "EX2", "RL1", "TP3", "SC1");
            c.run("allocation (past)", () -> {
                List<ProjectService.AllocationView> made = projects.allocate(wh, new ProjectService.AllocateIn(whPlant, today.minusMonths(15), null, null));
                for (ProjectService.AllocationView x : made) {
                    projects.release(x.id(), new ProjectService.ReleaseIn(x.version(), today.minusMonths(6).minusDays(3), "Back to the yard."));
                }
                ProjectService.ProjectView w = projects.get(wh);
                projects.close(wh, new ProjectService.CloseIn(w.version(), Project.Status.COMPLETED, today.minusMonths(6)));
            });
            UUID road = pr.get("road").id();
            c.run("allocation", () -> projects.allocate(road, new ProjectService.AllocateIn(ids(plant, "EX1", "EX2", "LD1", "GR1", "RL1", "TP1", "TP2", "AC1",
                    "SC2", "CB2", "CM2"), today.minusMonths(6), null, null)));
            UUID office = pr.get("office").id();
            c.run("allocation", () -> projects.allocate(office, new ProjectService.AllocateIn(ids(plant, "TC1", "MC1", "TH1", "CM1", "GN1", "SC1", "SC3", "FW1",
                    "CB1", "TS1", "PU1"), today.minusMonths(4), null, "Mobilised for the frame.")));
            // the Komatsu went to the office block's basement dig a month ago
            c.run("transfer", () -> {
                ProjectService.AllocationView x = projects.allocations(road, plant.get("EX2"), true, null, null,
                        org.springframework.data.domain.PageRequest.of(0, 5)).allocations().pageResult().getFirst();
                projects.transfer(x.id(), new ProjectService.TransferIn(x.version(), office, today.minusDays(30), null, "Basement excavation."));
            });
        });

        // ---- plant hired in
        Map<String, HireService.HireView> hired = new LinkedHashMap<>();
        d.as("owner", () -> {
            UUID[] sup = new UUID[2];
            c.run("supplier", () -> sup[0] = thirdParties.create(new ThirdPartyService.ThirdPartyInput("Western Plant Hire Ltd", ThirdParty.Type.LESSOR,
                    "Isaac Quaye", "031 202 4417", "hire@westernplant.example", null, null, null)).id());
            c.run("supplier", () -> sup[1] = thirdParties.create(new ThirdPartyService.ThirdPartyInput("Accra Crane Services", ThirdParty.Type.LESSOR,
                    "Rita Addo", "030 290 1188", "bookings@accracranes.example", null, null, null)).id());
            if (sup[0] == null || sup[1] == null) return;
            UUID road = pr.get("road").id(), office = pr.get("office").id();
            c.run("hire", () -> hired.put("crane", hires.create(new HireService.HireIn(sup[1], null, office, "Grove GMK 5130 mobile crane, 130 t",
                    "Mobile crane", "ACS-PO-2291", new BigDecimal("42000"), PlantHire.RateUnit.WEEK, "GHS", today.minusDays(52), today.minusDays(38),
                    "Roof steel lift, with operator."))));
            c.run("hire", () -> hired.put("dozer", hires.create(new HireService.HireIn(sup[0], null, road, "CAT D6 dozer", "Dozer", "WPH-7714",
                    new BigDecimal("98000"), PlantHire.RateUnit.MONTH, "GHS", today.minusDays(75), today.minusDays(5), "Bulk earthworks, km 6 to 11."))));
            c.run("hire", () -> hired.put("pump", hires.create(new HireService.HireIn(sup[0], null, office, "Putzmeister 36 m concrete pump", "Concrete pump",
                    "WPH-7790", new BigDecimal("6500"), PlantHire.RateUnit.DAY, "GHS", today.minusDays(12), today.plusDays(2), "Slab pours, levels 3 and 4."))));
            c.run("hire", () -> hired.put("light", hires.create(new HireService.HireIn(sup[0], null, road, "Lighting tower, 4 x 1000 W", "Lighting tower",
                    "WPH-7802", new BigDecimal("1900"), PlantHire.RateUnit.WEEK, "GHS", today.minusDays(20), null, "Night works at the culverts."))));
            HireService.HireView crane = hired.get("crane");
            if (crane != null) {
                c.run("off-hire", () -> hired.put("crane", hires.offHire(crane.id(), new HireService.OffHireIn(crane.version(), today.minusDays(37),
                        "ACS-OH-0412", null))));
            }
        });

        // ---- four weeks of daily plant sheets (no Sundays); the CAT 320 broke down for three days last week
        d.as("owner", () -> {
            List<String> codes = List.of("EX1", "EX2", "LD1", "GR1", "RL1", "TP1", "TP2", "AC1", "TC1", "MC1", "TH1", "GN1");
            Map<String, Double> meter = new HashMap<>(Map.of("EX1", 6120.0, "EX2", 9480.0, "LD1", 5310.0, "GR1", 4405.0, "RL1", 7020.0, "MC1", 3870.0,
                    "TH1", 2950.0, "GN1", 11240.0, "AC1", 3410.0));
            String[] operators = {"Yaw Boateng", "Kofi Agyeman", "Ibrahim Issah", "Kwesi Darko", "Seth Ansah", "Mawuli Tetteh", "Nii Quaye", "Edem Fosu"};
            for (int back = 28; back >= 1; back--) {
                LocalDate day = today.minusDays(back);
                if (day.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
                List<LogService.LogItem> items = new ArrayList<>();
                for (int k = 0; k < codes.size(); k++) {
                    String code = codes.get(k);
                    UUID id = plant.get(code);
                    if (id == null) continue;
                    double worked, idle, down;
                    if (code.equals("EX1") && back >= 6 && back <= 8) {
                        worked = 0;
                        idle = 0;
                        down = 9;
                    } else if (code.equals("MC1") && (back + k) % 3 != 0) {
                        worked = 1.5;
                        idle = 7.5;
                        down = 0;
                    } else if (day.getDayOfWeek() == DayOfWeek.SATURDAY) {
                        worked = 4 + (back + k) % 2;
                        idle = 1;
                        down = 0;
                    } else {
                        worked = 6 + (back * 7 + k * 3) % 4;
                        idle = 9 - worked + 1;
                        down = (back + k) % 11 == 0 ? 1 : 0;
                    }
                    Double m = meter.get(code);
                    if (m != null) meter.put(code, m + worked);
                    items.add(new LogService.LogItem(id, null, null, bd(worked), bd(idle), bd(down), operators[(k + back) % operators.length],
                            m == null ? null : bd(m + worked), worked > 0 && m != null ? bd(Math.round(worked * 9.5)) : null,
                            down >= 9 ? "Hydraulic pump failed: waiting for the part." : null));
                }
                for (String h : List.of("dozer", "pump", "light")) {
                    HireService.HireView v = hired.get(h);
                    if (v == null || day.isBefore(v.onHireOn())) continue;
                    double worked = h.equals("light") ? 0 : 7 + back % 2;
                    double idle = h.equals("light") ? 10 : 2;
                    items.add(new LogService.LogItem(null, v.id(), null, bd(worked), bd(idle), bd(0), null, null, null,
                            h.equals("light") ? "Night shift only: logged as standing by in the day." : null));
                }
                if (!items.isEmpty()) c.run("plant log", () -> logs.create(new LogService.LogsIn(day, items)));
            }
        });

        // ---- statutory examinations
        d.as("owner", () -> {
            exam(c, plant, "MC1", StatutoryInspection.Kind.THOROUGH_EXAMINATION, today.minusMonths(4), StatutoryInspection.Result.PASS, null, "LE-26-0418");
            exam(c, plant, "TC1", StatutoryInspection.Kind.THOROUGH_EXAMINATION, today.minusMonths(12).plusDays(18), StatutoryInspection.Result.PASS_WITH_DEFECTS,
                    "Slewing ring bolts to be re-torqued within a month.", "LE-25-1102");
            exam(c, plant, "TH1", StatutoryInspection.Kind.THOROUGH_EXAMINATION, today.minusMonths(13), StatutoryInspection.Result.PASS, null, "LE-25-0973");
            exam(c, plant, "TH1", StatutoryInspection.Kind.THOROUGH_EXAMINATION, today.minusDays(10), StatutoryInspection.Result.FAIL,
                    "Boom extension chain worn beyond limits; load indicator not working.", null);
            exam(c, plant, "AC1", StatutoryInspection.Kind.PRESSURE_TEST, today.minusMonths(7), StatutoryInspection.Result.PASS, null, "PV-26-0221");
            exam(c, plant, "GN1", StatutoryInspection.Kind.ELECTRICAL_TEST, today.minusMonths(2), StatutoryInspection.Result.PASS, null, null);
            for (int w = 6; w >= 0; w--) {
                exam(c, plant, "SC1", StatutoryInspection.Kind.SCAFFOLD_INSPECTION, today.minusDays(w * 7L + 2), w == 3 ? StatutoryInspection.Result.PASS_WITH_DEFECTS
                        : StatutoryInspection.Result.PASS, w == 3 ? "Two toe boards missing on the east lift: fixed the same day." : null, null);
                if (w >= 2) exam(c, plant, "SC2", StatutoryInspection.Kind.SCAFFOLD_INSPECTION, today.minusDays(w * 7L + 4), StatutoryInspection.Result.PASS, null, null);
            }
        });
        c.report();
    }

    private void exam(DemoVolume.Counter c, Map<String, UUID> plant, String code, StatutoryInspection.Kind kind, LocalDate on,
                      StatutoryInspection.Result result, String defects, String certificate) {
        UUID id = plant.get(code);
        if (id == null) return;
        boolean lifting = kind == StatutoryInspection.Kind.THOROUGH_EXAMINATION || kind == StatutoryInspection.Kind.PRESSURE_TEST;
        c.run("statutory inspection", () -> statutory.record(new StatutoryService.StatutoryIn(id, kind, on, null, result,
                lifting ? "Ing. Samuel Ofori" : "Prosper Gyamfi (site safety)", lifting ? "Ghana Standards Authority, Inspection Division" : null,
                certificate, defects, null)));
    }

    /** An asset of the contractor, bought {@code monthsAgo}. */
    private void add(DemoVolume.Counter c, Map<String, UUID> plant, Map<String, UUID> leaf, String key, UUID branch, String category, String name, long cost,
                     int monthsAgo, ObjectNode attrs) {
        UUID cat = leaf.get(category);
        if (cat == null) return;
        LocalDate on = AppTime.today().minusMonths(monthsAgo);
        c.run(category.toLowerCase(Locale.ROOT).replace('_', ' '), () -> plant.put(key, assets.create(new AssetService.NewAsset(cat, branch, null, null, null,
                null, name, null, Asset.Status.IN_USE, Asset.Condition.NEW, Asset.Condition.GOOD, on, BigDecimal.valueOf(cost), "GHS",
                "Mantrac Ghana", "INV-CON-" + Math.abs(name.hashCode() % 99999), on, 120, attrs)).id()));
    }

    private static List<UUID> ids(Map<String, UUID> plant, String... keys) {
        List<UUID> out = new ArrayList<>();
        for (String k : keys) if (plant.get(k) != null) out.add(plant.get(k));
        return out;
    }

    private static BigDecimal bd(double v) {
        return BigDecimal.valueOf(v).setScale(1, java.math.RoundingMode.HALF_UP);
    }

    /** The template's number fields (INTEGER and DECIMAL); every other field is text, even when it is all digits (a model "320"). */
    private static final Set<String> NUMBERS = Set.of("year_of_manufacture", "operating_weight_t", "safe_working_load_t", "engine_hours", "odometer_km",
            "quantity", "internal_rate", "daily_rate");

    /** Attributes: the number fields as numbers (whole or decimal), the rest as text. */
    private static ObjectNode a(String... kv) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String v = kv[i + 1];
            if (v == null) continue;
            if (!NUMBERS.contains(kv[i])) o.put(kv[i], v);
            else if (v.matches("[0-9]{1,9}")) o.put(kv[i], Integer.parseInt(v));
            else o.put(kv[i], new BigDecimal(v));
        }
        return o;
    }
}
