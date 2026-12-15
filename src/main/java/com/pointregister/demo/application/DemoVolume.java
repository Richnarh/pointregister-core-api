package com.pointregister.demo.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.asset.application.ExitService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetExit;
import com.pointregister.asset.domain.DamageReport;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.SectorService;
import com.pointregister.location.api.LocationDTO;
import com.pointregister.location.application.LocationService;
import com.pointregister.location.domain.Location;
import com.pointregister.movement.application.MovementService;
import com.pointregister.movement.domain.Movement;
import com.pointregister.organisation.api.BranchDTO;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.stocktake.application.StocktakeService;
import com.pointregister.stocktake.domain.StocktakeLine;
import com.pointregister.stocktake.domain.StocktakeScan;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * Volume: many branches, rooms, people and assets, and the day-to-day activity on them (custody, moves, condition,
 * damage, movements, exits, stock-takes), all through the services. Used for "more of everything" in Ridgeview and for
 * the load-test organisations, whose size is set by {@code pointregister.demo.load.*}.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoVolume {
    private static final java.util.Set<String> LAND_PARCELS = java.util.Set.of("RESIDENTIAL_PLOTS", "COMMERCIAL_PLOTS", "AGRICULTURAL_LAND", "UNDEVELOPED_LAND");

    private static final Logger log = LoggerFactory.getLogger(DemoVolume.class);
    static final String[] FIRST = {"Kwabena", "Akua", "Yaa", "Kojo", "Esi", "Kwesi", "Adwoa", "Kwaku", "Afua", "Fiifi", "Ekow", "Aba",
            "Selorm", "Delali", "Elikem", "Mawuli", "Sena", "Abdul", "Fuseini", "Amina", "Zainab", "Ibrahim", "Naa", "Nii", "Dede", "Lamptey"};
    static final String[] LAST = {"Mensah", "Owusu", "Boateng", "Asante", "Agyeman", "Osei", "Appiah", "Addo", "Quaye", "Tetteh",
            "Amoah", "Ofori", "Danso", "Nkrumah", "Sarpong", "Dzidzornu", "Agbeko", "Mahama", "Alhassan", "Iddrisu", "Lartey", "Ankrah"};
    private static final String[][] TOWNS = {{"GA", "Accra"}, {"GA", "Tema"}, {"AS", "Kumasi"}, {"AS", "Obuasi"}, {"CP", "Cape Coast"},
            {"CP", "Winneba"}, {"WP", "Takoradi"}, {"EP", "Koforidua"}, {"TV", "Ho"}, {"NP", "Tamale"}, {"BO", "Sunyani"},
            {"UE", "Bolgatanga"}, {"UW", "Wa"}, {"BE", "Techiman"}, {"OT", "Dambai"}, {"WN", "Sefwi Wiawso"}};

    private final DemoOrganisations orgs;
    private final DemoMaintenance maintenance;
    private final DemoNotifications notifications;
    private final DemoFinance finance;
    private final SectorService sectors;
    private final BranchService branches;
    private final LocationService locations;
    private final AssetService assets;
    private final CustodyService custody;
    private final ConditionService condition;
    private final ExitService exits;
    private final MovementService movements;
    private final StocktakeService stocktakes;
    private final int loadOrganisations;
    private final int loadBranches;
    private final int loadAssets;
    private final int loadMembers;
    private final int ridgeviewAssets;

    DemoVolume(DemoOrganisations orgs, DemoMaintenance maintenance, DemoFinance finance, DemoNotifications notifications, SectorService sectors, BranchService branches,
               LocationService locations, AssetService assets, CustodyService custody, ConditionService condition, ExitService exits,
               MovementService movements, StocktakeService stocktakes,
               @Value("${pointregister.demo.load.organisations:3}") int loadOrganisations,
               @Value("${pointregister.demo.load.branches:30}") int loadBranches,
               @Value("${pointregister.demo.load.assets:2000}") int loadAssets,
               @Value("${pointregister.demo.load.members:25}") int loadMembers,
               @Value("${pointregister.demo.ridgeview-extra-assets:400}") int ridgeviewAssets) {
        this.orgs = orgs;
        this.maintenance = maintenance;
        this.finance = finance;
        this.notifications = notifications;
        this.sectors = sectors;
        this.branches = branches;
        this.locations = locations;
        this.assets = assets;
        this.custody = custody;
        this.condition = condition;
        this.exits = exits;
        this.movements = movements;
        this.stocktakes = stocktakes;
        this.loadOrganisations = loadOrganisations;
        this.loadBranches = loadBranches;
        this.loadAssets = loadAssets;
        this.loadMembers = loadMembers;
        this.ridgeviewAssets = ridgeviewAssets;
    }

    /** Who may hold assets of which branches: null for everyone with every branch. */
    private final Map<String, Set<String>> reach = new HashMap<>();
    /** Each branch's rooms, by key. */
    private final Map<String, List<String>> roomsOf = new LinkedHashMap<>();

    // ---- Ridgeview: more of everything

    /** Nine more branches with rooms and people, a few hundred more assets, and their activity. Once. */
    void ridgeview(DemoContext d) {
        if (orgs.hasBranchCode(d, "AEA")) {
            log.info("Demo data: {} has its extra branches already", d.name);
            return;
        }
        reach.clear();
        roomsOf.clear();
        d.as("owner", () -> {
            branch(d, "accra.east", "head", "Accra East Division", "AEA", Branch.Type.DIVISION, "GA", "Accra");
            branch(d, "madina", "accra.east", "Madina Office", "MAD", Branch.Type.BRANCH, "GA", "Madina");
            branch(d, "spintex", "accra.east", "Spintex Warehouse", "SPX", Branch.Type.DEPOT, "GA", "Accra");
            branch(d, "capecoast", "head", "Cape Coast Campus", "CCC", Branch.Type.CAMPUS, "CP", "Cape Coast");
            branch(d, "ho", "head", "Ho Clinic", "HOC", Branch.Type.CLINIC, "TV", "Ho");
            branch(d, "tamale", "head", "Tamale Office", "TML", Branch.Type.BRANCH, "NP", "Tamale");
            branch(d, "sunyani", "head", "Sunyani Depot", "SNY", Branch.Type.DEPOT, "BO", "Sunyani");
            branch(d, "koforidua", "head", "Koforidua Site Office", "KFD", Branch.Type.SITE_OFFICE, "EP", "Koforidua");
            branch(d, "kumasi.north", "kumasi", "Kumasi North Campus", "KSN", Branch.Type.CAMPUS, "AS", "Kumasi");
            for (String b : List.of("accra.east", "madina", "spintex", "capecoast", "ho", "tamale", "sunyani", "koforidua", "kumasi.north")) {
                rooms(d, b, 2, 3);
            }
            // the first part's rooms, so new assets go there too
            d.room.forEach((key, id) -> {
                String b = key.startsWith("hq.") ? "head" : key.startsWith("tema.") ? "tema" : key.startsWith("ksi.") ? "kumasi"
                        : key.startsWith("ksa.") ? "kumasi.annex" : key.startsWith("tkd.") ? "takoradi" : null;
                if (b != null && d.branch.containsKey(b)) roomsOf.computeIfAbsent(b, x -> new ArrayList<>()).add(key);
            });
        });
        person(d, "accra.officer", "Nana Ama Lartey", "FIELD_OFFICER", "accra.east", List.of("madina", "spintex"), List.of());
        person(d, "capecoast.officer", "Fiifi Quansah", "FIELD_OFFICER", "capecoast", List.of(), List.of());
        person(d, "north.officer", "Fuseini Alhassan", "FIELD_OFFICER", "tamale", List.of("sunyani"), List.of());
        person(d, "ho.nurse", "Selorm Agbeko", "VIEWER", "ho", List.of(), List.of("GENERAL_BUSINESS"));
        person(d, "kumasi.north.officer", "Yaa Asantewaa Osei", "FIELD_OFFICER", "kumasi.north", List.of(), List.of());
        person(d, "koforidua.officer", "Kwaku Danso", "FIELD_OFFICER", "koforidua", List.of(), List.of());
        for (String k : List.of("owner", "admin", "manager", "finance", "auditor")) reach.put(k, null);
        reach.put("kumasi.officer", Set.of("kumasi", "kumasi.annex"));
        reach.put("tema.storekeeper", Set.of("tema"));
        int before = d.created.size();
        d.as("manager", () -> register(d, ridgeviewAssets, 5000));
        List<AssetService.AssetView> added = d.created.subList(before, d.created.size());
        d.as("manager", () -> activity(d, new ArrayList<>(added), "manager", "koforidua", "capecoast"));
    }

    // ---- a second organisation for transfers

    /** "Harbourline Logistics (Demo)": two port offices, its people, a hundred assets; verified, so it can trade with Ridgeview. */
    void harbourline(DemoContext d) {
        reach.clear();
        roomsOf.clear();
        orgs.start(d, "Mawuli Dzidzornu", "GA");
        d.as("owner", () -> {
            sectors.enable(List.of("GENERAL_BUSINESS"));
            branch(d, "tema.port", "head", "Tema Port Office", "TPO", Branch.Type.BRANCH, "GA", "Tema");
            branch(d, "takoradi.port", "head", "Takoradi Port Office", "KPO", Branch.Type.BRANCH, "WP", "Takoradi");
            for (String b : List.of("head", "tema.port", "takoradi.port")) rooms(d, b, 1, 3);
        });
        orgs.person(d, "admin", "Esi Nkrumah", "ADMIN", "head", Membership.BranchScope.ALL, List.of(), List.of());
        orgs.person(d, "manager", "Delali Agbeko", "ASSET_MANAGER", "head", Membership.BranchScope.ALL, List.of(), List.of());
        orgs.person(d, "finance", "Ibrahim Mahama", "FINANCE", "head", Membership.BranchScope.ALL, List.of(), List.of());
        orgs.person(d, "port.officer", "Nii Ankrah", "FIELD_OFFICER", "tema.port", Membership.BranchScope.SELECTED, List.of(), List.of());
        orgs.verify(d);
        d.as("manager", () -> register(d, 100, 900000));
    }

    /**
     * A pilot organisation of a sector pack (Phase 9): signed up, put on the pack's pilot list (by {@code pilot}, as the
     * platform console would), the pack enabled, three branches with rooms, its people, {@code assets} assets of the
     * pack's categories and their activity. Built once (its owner's email is the guard).
     */
    void packPilot(DemoContext d, String sectorCode, String[] town, int assets, java.util.function.Consumer<DemoContext> pilot) {
        reach.clear();
        roomsOf.clear();
        orgs.start(d, fullName(d.name.hashCode()), town[0]);
        pilot.accept(d);
        d.as("owner", () -> {
            sectors.enable(List.of(sectorCode));
            String[] second = TOWNS[Math.abs(sectorCode.hashCode()) % TOWNS.length];
            branch(d, "north", "head", second[1] + " Branch", "BR1", Branch.Type.BRANCH, second[0], second[1]);
            branch(d, "depot", "head", town[1] + " Depot", "DP1", Branch.Type.DEPOT, town[0], town[1]);
            for (String b : List.of("head", "north", "depot")) rooms(d, b, 1, 3);
        });
        people(d, 10);
        d.as("manager", () -> register(d, assets, 50000 + Math.abs(sectorCode.hashCode() % 40000)));
        d.as("manager", () -> activity(d, new ArrayList<>(d.created), "manager", null, null));
        log.info("Demo data: {} piloting {}: {} assets; sign in as owner{} with password {}", d.name, sectorCode, d.created.size(), d.domain,
                DemoSeeder.PASSWORD);
    }

    /** A room of the branch, for an item received there. */
    UUID roomOf(DemoContext d, String branchKey) {
        List<String> keys = roomsOf.getOrDefault(branchKey, List.of());
        if (!keys.isEmpty()) return d.room.get(keys.getFirst());
        return d.room.entrySet().stream().filter(e -> e.getKey().startsWith(branchKey + ".")).map(Map.Entry::getValue).findFirst().orElse(null);
    }

    // ---- the load-test organisations

    /** {@code pointregister.demo.load.organisations} organisations, each with its branches, people, assets and activity. */
    void loadOrganisations() {
        for (int n = 1; n <= loadOrganisations; n++) {
            int no = n;
            DemoSeeder.part("load-test organisation " + n, () -> loadOrganisation(no));
        }
    }

    private void loadOrganisation(int n) {
        String[] names = {"Volta Agro Processing", "Northern Star Schools", "Coastline Health Services", "Golden Gate Mining Supplies",
                "Savannah Logistics", "Akwaaba Hotels", "Lakeside Utilities", "Kente Textiles"};
        String name = names[(n - 1) % names.length] + (n > names.length ? " " + n : "") + " (Load test)";
        DemoContext d = orgs.context(name, "@load" + n + ".test", 7000L + n);
        if (orgs.exists(d.email("owner"))) {
            log.info("Demo data: {} exists already", name);
            return;
        }
        reach.clear();
        roomsOf.clear();
        String[] town = TOWNS[n % TOWNS.length];
        orgs.start(d, FIRST[n % FIRST.length] + " " + LAST[(n * 3) % LAST.length], town[0]);
        d.as("owner", () -> {
            sectors.enable(List.of("EDUCATION", "GENERAL_BUSINESS"));
            tree(d, loadBranches);
            for (String b : new ArrayList<>(d.branch.keySet())) rooms(d, b, 1 + d.random.nextInt(2), 2 + d.random.nextInt(3));
        });
        people(d, loadMembers);
        orgs.verify(d);
        d.as("manager", () -> register(d, loadAssets, 10000 * n));
        List<String> keys = new ArrayList<>(d.branch.keySet());
        d.as("manager", () -> activity(d, new ArrayList<>(d.created), "manager", keys.get(keys.size() - 1), keys.get(keys.size() / 2)));
        maintenance.volume(d);
        finance.volume(d);
        notifications.volume(d);
        log.info("Demo data: {} built: {} branches, {} members, {} assets; sign in as owner{} with password {}", name, d.branch.size(),
                d.people.size(), d.created.size(), d.domain, DemoSeeder.PASSWORD);
    }

    /** Divisions under the head office, branches under them, and a few sub-branches: {@code count} branches in all. */
    private void tree(DemoContext d, int count) {
        int divisions = Math.max(2, Math.min(6, count / 6));
        List<String> parents = new ArrayList<>();
        for (int i = 1; i <= divisions && d.branch.size() < count; i++) {
            String[] town = TOWNS[(i * 5) % TOWNS.length];
            String key = "div" + i;
            branch(d, key, "head", town[1] + " Division", "D" + String.format("%02d", i), Branch.Type.DIVISION, town[0], town[1]);
            parents.add(key);
        }
        Branch.Type[] types = {Branch.Type.BRANCH, Branch.Type.DEPOT, Branch.Type.CAMPUS, Branch.Type.CLINIC, Branch.Type.SITE_OFFICE};
        int i = 1;
        while (d.branch.size() < count) {
            String parent = i % 7 == 0 && i > divisions ? "b" + (i - 3) : parents.get(i % parents.size());
            if (!d.branch.containsKey(parent)) parent = parents.get(i % parents.size());
            String[] town = TOWNS[(i * 3 + 1) % TOWNS.length];
            Branch.Type type = types[i % types.length];
            String label = switch (type) {
                case DEPOT -> "Depot";
                case CAMPUS -> "Campus";
                case CLINIC -> "Clinic";
                case SITE_OFFICE -> "Site Office";
                default -> "Branch";
            };
            branch(d, "b" + i, parent, town[1] + " " + label + " " + i, "B" + String.format("%03d", i), type, town[0], town[1]);
            i++;
        }
    }

    /** The usual roles, then field officers for one to three branches each, technicians and a few viewers limited to a sector. */
    private void people(DemoContext d, int count) {
        List<String> all = List.of("admin:ADMIN", "manager:ASSET_MANAGER", "finance:FINANCE", "finance2:FINANCE", "auditor:AUDITOR");
        int k = 0;
        for (String p : all) {
            String[] kv = p.split(":");
            orgs.person(d, kv[0], fullName(d.org.hashCode() + k++), kv[1], "head", Membership.BranchScope.ALL, List.of(), List.of());
            reach.put(kv[0], null);
        }
        reach.put("owner", null);
        List<String> branchKeys = d.branch.keySet().stream().filter(b -> !b.equals("head")).toList();
        int i = 0;
        while (d.people.size() < count) {
            i++;
            String home = branchKeys.get(i % branchKeys.size());
            if (i % 9 == 0) {
                orgs.person(d, "viewer" + i, fullName(i * 7), "VIEWER", home, Membership.BranchScope.SELECTED, List.of(),
                        List.of(i % 2 == 0 ? "EDUCATION" : "GENERAL_BUSINESS"));
            } else if (i % 5 == 0) {
                orgs.person(d, "technician" + i, fullName(i * 11), "TECHNICIAN", home, Membership.BranchScope.ALL, List.of(), List.of());
                reach.put("technician" + i, null);
            } else {
                List<String> extra = new ArrayList<>();
                for (int e = 1; e <= i % 3; e++) extra.add(branchKeys.get((i + e * 4) % branchKeys.size()));
                extra.remove(home);
                List<String> distinct = extra.stream().distinct().toList();
                orgs.person(d, "officer" + i, fullName(i * 13), "FIELD_OFFICER", home, Membership.BranchScope.SELECTED, distinct, List.of());
                Set<String> r = new HashSet<>(distinct);
                r.add(home);
                reach.put("officer" + i, r);
            }
        }
    }

    static String fullName(int seed) {
        int s = Math.abs(seed);
        return FIRST[s % FIRST.length] + " " + LAST[(s / FIRST.length) % LAST.length];
    }

    private void person(DemoContext d, String key, String name, String role, String home, List<String> extra, List<String> sectorCodes) {
        orgs.person(d, key, name, role, home, Membership.BranchScope.SELECTED, extra, sectorCodes);
        Set<String> r = new HashSet<>(extra);
        r.add(home);
        if (!"VIEWER".equals(role)) reach.put(key, r);
    }

    private void branch(DemoContext d, String key, String parent, String name, String code, Branch.Type type, String region, String city) {
        BranchDTO dto = new BranchDTO();
        dto.setParentId(d.branch.get(parent));
        dto.setName(name);
        dto.setCode(code);
        dto.setType(type);
        dto.setRegionCode(region);
        dto.setCity(city);
        d.branch.put(key, branches.create(dto).getId());
    }

    /** A site, its buildings and their rooms, with codes from the branch's. */
    private void rooms(DemoContext d, String branchKey, int buildings, int roomsEach) {
        String code = branchKey.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        code = code.length() > 6 ? code.substring(0, 6) : code;
        UUID site = place(d, branchKey, null, Location.Type.SITE, "Main site", code);
        String[] buildingNames = {"Administration Block", "Warehouse", "Annex", "Workshop", "Teaching Block"};
        String[] roomNames = {"Office", "Store", "Meeting Room", "Server Room", "Lab", "Workshop Bay", "Reception", "Records Room"};
        List<String> keys = roomsOf.computeIfAbsent(branchKey, k -> new ArrayList<>());
        for (int b = 1; b <= buildings; b++) {
            UUID building = place(d, branchKey, site, Location.Type.BUILDING, buildingNames[(b + code.length()) % buildingNames.length],
                    code + "-B" + b);
            for (int r = 1; r <= roomsEach; r++) {
                String key = branchKey + ".r" + b + r;
                d.room.put(key, place(d, branchKey, building, Location.Type.ROOM, roomNames[(b * 3 + r) % roomNames.length] + " " + b + "." + r,
                        code + "-" + b + "0" + r));
                keys.add(key);
            }
        }
    }

    private UUID place(DemoContext d, String branchKey, UUID parent, Location.Type type, String name, String code) {
        LocationDTO dto = new LocationDTO();
        dto.setBranchId(d.branch.get(branchKey));
        dto.setParentId(parent);
        dto.setType(type);
        dto.setName(name);
        dto.setCode(code);
        return locations.create(dto).getId();
    }

    // ---- the register

    /** What a kind of asset costs (GHS, low and high) and how long it lasts (months), by words in the category's code. */
    record Profile(int low, int high, int life, String[] models) {
    }

    static Profile profile(String code) {
        String c = code.toUpperCase(Locale.ROOT);
        // the Rental pack's delivery vehicles (its only general stock)
        if (c.equals("TRANSPORT")) {
            return new Profile(90_000, 420_000, 96, new String[]{"Toyota Hiace delivery van", "Kia K2700 truck", "Nissan Urvan van",
                    "Hyundai H100 pickup", "Isuzu NPR box truck"});
        }
        // the Fleet pack's vehicle kinds by name, so trips and fuel are logged against vehicles that read as vehicles
        if (c.contains("MOTORBIKE") || c.contains("TRICYCLE")) {
            return new Profile(9_000, 28_000, 48, new String[]{"Honda Ace 125 motorbike", "Haojue HJ125 motorbike", "Royal Aboboyaa tricycle", "Yamaha Crux motorbike"});
        }
        if (c.contains("TRAILER")) return new Profile(40_000, 220_000, 120, new String[]{"Flatbed trailer", "Fuel tanker trailer", "Lowbed trailer"});
        if (c.equals("CARS") || c.contains("SUV")) {
            return new Profile(90_000, 380_000, 72, new String[]{"Toyota Corolla", "Hyundai Elantra", "Toyota RAV4", "Kia Sportage", "Toyota Land Cruiser Prado"});
        }
        if (c.contains("PICKUP") || c.contains("VAN")) {
            return new Profile(120_000, 420_000, 84, new String[]{"Toyota Hilux", "Nissan Navara", "Mitsubishi L200", "Hyundai H100 van", "Toyota HiAce van"});
        }
        // the Hospitality pack's rooms, laundry, public areas and plant
        if (c.equals("BEDS_FURNITURE")) return new Profile(900, 9_000, 96, new String[]{"King bed with mattress", "Twin bed", "Wardrobe", "Writing desk", "Armchair", "Bedside table"});
        if (c.equals("ROOM_ELECTRONICS")) return new Profile(600, 6_500, 60, new String[]{"43-inch LED TV", "In-room safe", "Minibar fridge", "Electric kettle", "Hair dryer"});
        if (c.equals("ROOM_AC")) return new Profile(3_500, 9_000, 84, new String[]{"LG 1.5 HP split AC", "Samsung 1 HP split AC", "Midea 2 HP split AC"});
        if (c.equals("LAUNDRY")) return new Profile(8_000, 95_000, 96, new String[]{"Industrial washer 25 kg", "Tumble dryer 30 kg", "Flatwork ironer", "Steam press"});
        if (c.equals("PUBLIC_AREAS")) return new Profile(1_200, 45_000, 96, new String[]{"Lobby sofa set", "Restaurant table set", "Pool loungers", "Reception counter", "Bar stools"});
        if (c.equals("PLANT")) return new Profile(15_000, 220_000, 120, new String[]{"Perkins 100 kVA generator", "Hot water boiler", "Water treatment unit", "Borehole pump"});
        // the Agriculture pack's machines, stores and stock
        if (c.equals("TRACTORS")) return new Profile(180_000, 450_000, 120, new String[]{"John Deere 5055E tractor", "Massey Ferguson 290 tractor", "Kubota M7040 tractor", "Sonalika DI 60 tractor"});
        if (c.equals("IMPLEMENTS")) return new Profile(12_000, 45_000, 120, new String[]{"Disc plough", "Disc harrow", "Ridger", "Boom slasher", "Seed drill"});
        if (c.equals("HARVESTERS")) return new Profile(250_000, 900_000, 120, new String[]{"Rice thresher", "Maize sheller", "Combine harvester", "Groundnut picker"});
        if (c.equals("SPRAYERS")) return new Profile(1_500, 45_000, 60, new String[]{"Knapsack sprayer", "Motorised mist blower", "Boom sprayer"});
        if (c.equals("IRRIGATION")) return new Profile(4_000, 70_000, 96, new String[]{"Diesel water pump", "Solar borehole pump", "Drip irrigation kit", "Sprinkler set"});
        if (c.equals("STORAGE")) return new Profile(15_000, 350_000, 240, new String[]{"Grain silo, 50 t", "Maize crib", "Cold room", "Warehouse bay", "Hermetic storage bags, lot"});
        if (c.equals("PROCESSING")) return new Profile(8_000, 180_000, 120, new String[]{"Grain dryer", "Rice mill", "Hammer mill", "Shea butter press", "Cassava grater"});
        if (c.equals("LIVESTOCK")) return new Profile(3_000, 60_000, 60, new String[]{"Sanga breeding bull", "Ram, Djallonke", "Boar, Large White", "Cattle kraal"});
        if (c.equals("POULTRY")) return new Profile(5_000, 80_000, 60, new String[]{"Broiler house", "Layer cages, 500 birds", "Brooder unit", "Feeder and drinker set"});
        if (c.equals("FISH")) return new Profile(4_000, 60_000, 84, new String[]{"Fish cage, Volta", "Concrete fish pond", "Aerator", "Fish feed mixer"});
        if (c.equals("PLANTATIONS")) return new Profile(20_000, 300_000, 240, new String[]{"Cashew block", "Mango orchard", "Shea parkland", "Oil palm block"});
        // the Telecom pack's sites, network, data centre, power and customer equipment
        if (c.equals("SITES")) return new Profile(250_000, 1_800_000, 300, new String[]{"Greenfield tower, 45 m", "Rooftop site", "Monopole, 30 m", "Street cabinet site"});
        if (c.equals("RADIO")) return new Profile(40_000, 220_000, 96, new String[]{"Ericsson MINI-LINK 6352", "Huawei RTN 950A", "Nokia Wavence UBT", "Ericsson Radio 4415"});
        if (c.equals("ROUTERS_SWITCHES")) return new Profile(8_000, 420_000, 84, new String[]{"Cisco ASR 920 router", "Huawei S5735 switch", "Juniper MX204 router", "Cisco Catalyst 9300 switch"});
        if (c.equals("FIBRE")) return new Profile(5_000, 350_000, 120, new String[]{"Huawei OptiX OSN 1800", "Optical distribution frame", "Nokia 1830 PSS-8", "Fibre splice closure"});
        if (c.equals("RACKS")) return new Profile(4_000, 20_000, 180, new String[]{"APC NetShelter 42U rack", "Wall cabinet 12U", "Open frame rack 24U"});
        if (c.equals("BATTERIES")) return new Profile(6_000, 90_000, 60, new String[]{"Narada 48 V battery bank", "Eltek rectifier shelf", "Huawei 48 V lithium battery"});
        if (c.equals("SOLAR")) return new Profile(15_000, 180_000, 240, new String[]{"Solar array, 6 kWp", "Victron inverter", "Solar charge controller"});
        if (c.equals("CUSTOMER_PREMISES")) return new Profile(300, 1_500, 48, new String[]{"Huawei HG8245H ONT", "TP-Link Archer router", "ZTE MF286D LTE router", "MultiChoice decoder"});
        // the Energy pack's plant, fuel station equipment, tanks, cylinders and safety equipment
        if (c.equals("TRANSFORMERS")) return new Profile(60_000, 900_000, 300, new String[]{"ABB 500 kVA transformer", "Schneider ring main unit", "Siemens 11 kV switchgear"});
        if (c.equals("DISPENSERS")) return new Profile(45_000, 120_000, 120, new String[]{"Tokheim Quantium dispenser", "Gilbarco Encore pump", "Tatsuno Sunny dispenser"});
        if (c.equals("UNDERGROUND_TANKS")) return new Profile(90_000, 260_000, 300, new String[]{"Underground tank, 45,000 litres", "Underground tank, 30,000 litres", "Double-wall tank, 50,000 litres"});
        if (c.equals("STORAGE_TANKS")) return new Profile(300_000, 1_500_000, 360, new String[]{"LPG bullet, 50 t", "LPG bullet, 20 t", "Diesel day tank, 10,000 litres"});
        if (c.equals("CYLINDERS")) return new Profile(450, 1_200, 120, new String[]{"12.5 kg LPG cylinder", "14.5 kg LPG cylinder", "6 kg LPG cylinder", "50 kg LPG cylinder"});
        if (c.equals("PIPELINES")) return new Profile(20_000, 250_000, 300, new String[]{"LPG transfer line", "Fuel fill line", "Emergency shut-off valve", "Pressure relief valve"});
        if (c.equals("SAFETY_EQUIPMENT")) return new Profile(500, 25_000, 60, new String[]{"9 kg dry powder extinguisher", "Foam trolley", "Fire hose reel", "Gas detector", "Spill kit"});
        if (c.equals("TANKERS")) return new Profile(350_000, 900_000, 120, new String[]{"LPG bobtail", "Fuel tanker, 33,000 litres", "Water bowser"});
        // the Land pack's structures and boundary markers
        if (c.equals("STRUCTURES")) return new Profile(40_000, 600_000, 300, new String[]{"Perimeter wall", "Gatehouse", "Caretaker's lodge", "Borehole and tank stand", "Storage shed"});
        if (c.equals("BOUNDARY_MARKERS")) return new Profile(300, 2_500, 600, new String[]{"Concrete boundary pillar", "Survey beacon", "Corner pillar", "Signboard"});
        // the Mining pack's fleet
        if (c.equals("EXCAVATORS")) return new Profile(1_800_000, 6_500_000, 120, new String[]{"CAT 336 excavator", "Komatsu PC450 excavator", "Liebherr R 9200 excavator", "Hitachi EX1200 excavator"});
        if (c.equals("HAUL_TRUCKS")) return new Profile(3_500_000, 12_000_000, 120, new String[]{"CAT 777 haul truck", "Komatsu HD785 dump truck", "Bell B40E articulated dumper", "Volvo A45G hauler"});
        if (c.equals("LOADERS_DOZERS")) return new Profile(1_200_000, 5_000_000, 120, new String[]{"CAT 988 wheel loader", "CAT D9 dozer", "Komatsu D155 dozer", "Volvo L220 loader"});
        if (c.equals("DRILL_RIGS")) return new Profile(1_500_000, 7_000_000, 120, new String[]{"Sandvik DR410i drill rig", "Epiroc SmartROC D65", "Atlas Copco DM45"});
        if (c.equals("GRADERS")) return new Profile(900_000, 3_000_000, 120, new String[]{"CAT 16M grader", "Komatsu GD825 grader"});
        if (c.equals("ENGINES")) return new Profile(250_000, 900_000, 60, new String[]{"CAT C15 engine", "Cummins QSK19 engine", "Komatsu SAA6D engine"});
        if (c.equals("TRANSMISSIONS")) return new Profile(150_000, 600_000, 60, new String[]{"Powershift transmission", "Allison 6000 transmission"});
        if (c.equals("FINAL_DRIVES")) return new Profile(80_000, 300_000, 60, new String[]{"Final drive (left)", "Final drive (right)"});
        if (c.equals("CRUSHERS")) return new Profile(800_000, 4_000_000, 180, new String[]{"Metso jaw crusher", "Sandvik cone crusher", "Vibrating screen"});
        if (c.equals("PUMPS")) return new Profile(60_000, 450_000, 96, new String[]{"Pit dewatering pump", "Slurry pump", "Diesel trash pump"});
        if (c.equals("LIGHT_VEHICLES")) return new Profile(250_000, 600_000, 72, new String[]{"Toyota Land Cruiser 79 pickup", "Toyota Hilux 4x4", "Mine bus"});
        if (c.equals("SITE_EQUIPMENT")) return new Profile(2_000, 80_000, 60, new String[]{"Gas detector", "Lighting tower", "Fire suppression unit", "Radio base station"});
        if (c.equals("PACKAGING")) {
            return new Profile(180_000, 1_400_000, 120, new String[]{"Krones bottle filler", "Capper", "Labeller", "Shrink wrapper", "Case packer", "Palletiser"});
        }
        if (c.equals("PROCESSING")) {
            return new Profile(150_000, 1_200_000, 120, new String[]{"Syrup mixer", "CIP skid", "Bottle washer", "Pasteuriser", "Carbonator", "Water treatment unit"});
        }
        if (c.equals("CNC_MACHINES")) return new Profile(90_000, 600_000, 120, new String[]{"CNC lathe", "CNC milling centre", "Surface grinder", "Pillar drill"});
        if (c.equals("CONVEYORS")) return new Profile(40_000, 250_000, 120, new String[]{"Bottle conveyor", "Case conveyor", "Accumulation table", "Pallet conveyor"});
        if (c.equals("COMPRESSORS")) return new Profile(60_000, 400_000, 120, new String[]{"Screw air compressor", "High-pressure PET compressor", "Air dryer"});
        if (c.equals("BOILERS")) return new Profile(200_000, 900_000, 180, new String[]{"Steam boiler 2 t/h", "Thermal oil heater"});
        if (c.equals("CHILLERS")) return new Profile(120_000, 500_000, 120, new String[]{"Glycol chiller", "Cooling tower"});
        if (c.equals("MATERIAL_HANDLING")) return new Profile(80_000, 350_000, 96, new String[]{"Toyota forklift 2.5 t", "Electric pallet truck", "Reach truck"});
        if (c.equals("TOOLING")) return new Profile(15_000, 180_000, 96, new String[]{"PET preform mould", "Change parts set", "Cap mould"});
        if (c.equals("QUALITY_LAB")) return new Profile(5_000, 90_000, 96, new String[]{"Brix refractometer", "CO2 tester", "pH meter", "Torque tester"});
        if (c.contains("BUS")) return new Profile(250_000, 900_000, 96, new String[]{"Toyota Coaster bus", "Mercedes-Benz Sprinter minibus", "Yutong coach"});
        if (c.contains("TRUCK") || c.contains("TANKER")) {
            return new Profile(300_000, 1_200_000, 120, new String[]{"Isuzu NPR truck", "Tata tipper truck", "MAN TGS tanker", "Howo dump truck"});
        }
        if (c.contains("VEHICLE")) {
            return new Profile(120_000, 480_000, 96, new String[]{"Toyota Hilux", "Nissan Navara", "Toyota Coaster bus", "Hyundai H100", "Mitsubishi L200"});
        }
        if (c.contains("GENERATOR")) return new Profile(35_000, 160_000, 120, new String[]{"Perkins 60 kVA generator", "Cummins 100 kVA generator", "FG Wilson 30 kVA generator"});
        if (c.contains("SERVER")) return new Profile(30_000, 95_000, 60, new String[]{"Dell PowerEdge server", "HPE ProLiant server", "Synology NAS"});
        if (c.contains("COMPUTER") || c.contains("LAPTOP")) return new Profile(4_000, 13_000, 48, new String[]{"Dell Latitude laptop", "HP EliteBook", "Lenovo ThinkPad", "HP ProDesk desktop", "MacBook Air"});
        if (c.contains("TABLET") || c.contains("PHONE")) return new Profile(1_500, 7_000, 36, new String[]{"Samsung Galaxy Tab", "iPad", "Tecno Camon phone", "Samsung A54 phone"});
        if (c.contains("PRINT")) return new Profile(2_000, 18_000, 60, new String[]{"HP LaserJet printer", "Canon imageRUNNER copier", "Epson EcoTank printer"});
        if (c.contains("PROJECT")) return new Profile(3_000, 9_000, 60, new String[]{"Epson projector", "Smart board", "Samsung 65-inch display"});
        if (c.contains("NETWORK")) return new Profile(1_200, 25_000, 60, new String[]{"Cisco switch", "Ubiquiti access point", "MikroTik router", "Fortinet firewall"});
        if (c.contains("LAB")) return new Profile(1_500, 30_000, 120, new String[]{"Microscope", "Fume cupboard", "Centrifuge", "Analytical balance", "Incubator"});
        if (c.contains("KITCHEN")) return new Profile(3_000, 35_000, 96, new String[]{"Industrial cooker", "Chest freezer", "Gas range", "Food warmer"});
        if (c.contains("COLLECTION") || c.contains("BOOK")) return new Profile(500, 6_000, 120, new String[]{"Reference collection", "Textbook set", "Encyclopaedia set"});
        if (c.contains("FURNITURE") || c.contains("STORAGE")) return new Profile(250, 4_500, 120, new String[]{"Office desk", "Ergonomic chair", "Filing cabinet", "Steel cupboard", "Conference table", "Bookshelf", "Student desk", "Bunk bed"});
        if (c.contains("MACHIN") || c.contains("PLANT") || c.contains("EQUIP")) return new Profile(5_000, 120_000, 120, new String[]{"Air compressor", "Water pump", "Forklift", "Welding machine", "Split air conditioner"});
        return new Profile(800, 15_000, 84, new String[]{"Split air conditioner", "Water dispenser", "Ceiling fan", "CCTV camera", "Safe"});
    }

    /** The Agriculture leaves under MACHINERY and IRRIGATION: the shared equipment view's machines. */
    private static final Set<String> FARM_MACHINES = Set.of("TRACTORS", "IMPLEMENTS", "HARVESTERS", "SPRAYERS", "IRRIGATION");

    /** {@code count} assets spread over every branch's rooms and every category of the enabled sectors. */
    private void register(DemoContext d, int count, int serialFrom) {
        List<String[]> categories = new ArrayList<>();
        Map<UUID, CategoryService.CategoryView> byId = new HashMap<>();
        for (String sector : sectors.enabledCodes()) {
            for (CategoryService.CategoryView c : d.leaves(sector)) {
                // parcels come from the Land pilot with their boundaries, tenure and leases, not as generic stock
                if (sector.equals("LAND") && LAND_PARCELS.contains(c.code())) continue;
                // the items for hire are lots with a rate and quantity, made by the Religious pilot
                if (sector.equals("RELIGIOUS") && c.code().equals("RENTABLE")) continue;
                // fields come from the Agriculture pilot with their area, soil and crop (and their seasons)
                if (sector.equals("AGRICULTURE") && c.code().equals("LAND_FIELDS")) continue;
                // machines and irrigation come from the pilot with their bookings, so shared equipment shows machines in use
                if (sector.equals("AGRICULTURE") && FARM_MACHINES.contains(c.code())) continue;
                // racks come from the Telecom pilot with their height and what is mounted in them
                if (sector.equals("TELECOM") && c.code().equals("RACKS")) continue;
                // linen comes from the Hospitality pilot as lots with their quantity and par level
                if (sector.equals("HOSPITALITY") && c.code().equals("LINEN")) continue;
                // the hire kit comes from the Rental pilot as lots with their rates, deposits and replacement costs; only its delivery vans
                // are general stock, so utilisation shows the kit (and its two idle generators), not a register of unhired office items
                if (sector.equals("RENTAL_EVENTS") && !c.code().equals("TRANSPORT")) continue;
                categories.add(new String[]{sector, c.id().toString()});
                byId.put(c.id(), c);
            }
        }
        if (categories.isEmpty()) throw new IllegalStateException("No categories to register assets in");
        // a Rental-only organisation has just its delivery vans as general stock: a fleet of six, not the full volume
        if (categories.stream().allMatch(c -> c[0].equals("RENTAL_EVENTS"))) count = Math.min(count, 6);
        List<String> branchKeys = roomsOf.keySet().stream().filter(b -> !roomsOf.get(b).isEmpty()).toList();
        Map<UUID, tools.jackson.databind.node.ObjectNode> attributes = new HashMap<>();
        String[] suppliers = {"Melcom Ltd", "CompuGhana", "Telefonika", "Japan Motors", "Toyota Ghana", "Office World", "Franko Trading",
                "Kingdom Books", "Scientific Supplies Ghana", "Electroland Ghana"};
        int failures = 0;
        for (int i = 0; i < count; i++) {
            String[] cat = categories.get(d.random.nextInt(categories.size()));
            UUID categoryId = UUID.fromString(cat[1]);
            Profile p = profile(byId.get(categoryId).code());
            String branchKey = branchKeys.get(d.random.nextInt(branchKeys.size()));
            String roomKey = d.pick(roomsOf.get(branchKey));
            int serial = serialFrom + i;
            int age = 1 + d.random.nextInt(110);
            LocalDate acquired = AppTime.today().minusMonths(age).minusDays(d.random.nextInt(28));
            BigDecimal cost = BigDecimal.valueOf(p.low() + (long) d.random.nextInt(Math.max(1, p.high() - p.low())))
                    .setScale(2, RoundingMode.HALF_UP);
            Asset.Condition cond = age > 72 ? (d.random.nextInt(4) == 0 ? Asset.Condition.POOR : Asset.Condition.FAIR)
                    : age > 24 ? Asset.Condition.GOOD : Asset.Condition.NEW;
            Asset.Status status = d.random.nextInt(10) == 0 ? Asset.Status.IN_STORE : Asset.Status.IN_USE;
            String name = d.pick(Arrays.asList(p.models())) + " " + serial;
            tools.jackson.databind.node.ObjectNode attrs = attributes.computeIfAbsent(categoryId, x -> d.attributes(cat[0], x, serial)).deepCopy();
            // a serial number of its own
            List<String> serialKeys = new ArrayList<>();
            attrs.propertyNames().forEach(k -> {
                if (k.contains("serial")) serialKeys.add(k);
            });
            serialKeys.forEach(k -> attrs.put(k, "SN-" + serial));
            try {
                AssetService.AssetView a = assets.create(new AssetService.NewAsset(categoryId, d.branch.get(branchKey), d.room.get(roomKey),
                        null, null, null, name, "Demo asset", status, cond, cond, acquired, cost, "GHS", d.pick(Arrays.asList(suppliers)),
                        "INV-" + serial, acquired.plusDays(7 + d.random.nextInt(30)), p.life(), attrs));
                d.created.add(a);
            } catch (RuntimeException e) {
                DemoReport.refused(d.name, "registration of " + name, e);
                if (++failures <= 5) log.warn("Demo data: asset {} not registered: {}", name, e.getMessage());
            }
            if ((i + 1) % 500 == 0) log.info("Demo data: {}: {} of {} assets registered", d.name, i + 1, count);
        }
    }

    // ---- what happens to them

    /**
     * Custody, check-outs, moves, condition changes, damage (half resolved), movements between branches (done and in
     * transit), exits under the approval threshold, a reconciled stock-take and one still being counted.
     */
    void activity(DemoContext d, List<AssetService.AssetView> pool, String actor, String countedBranch, String openCountBranch) {
        Collections.shuffle(pool, d.random);
        Deque<AssetService.AssetView> todo = new ArrayDeque<>(pool);
        int n = pool.size();
        List<String> holders = reach.keySet().stream().filter(d.people::containsKey).sorted().toList();
        Counter c = new Counter(d.name);
        // custody: one in ten assigned, a third of those acknowledged; one in thirty checked out
        for (int i = 0; i < n / 10 && !todo.isEmpty(); i++) {
            AssetService.AssetView a = todo.pop();
            String who = holderFor(d, a, holders);
            if (who == null) continue;
            c.run("assign", () -> custody.assign(a.id(), new CustodyService.HandOut(d.version(a.id()), d.membership(who), null, null,
                    "Issued for daily work", null)));
            if (i % 3 == 0) {
                c.run("acknowledge", () -> d.as(who, () -> custody.acknowledge(custody.history(a.id()).getFirst().id())));
            }
        }
        for (int i = 0; i < n / 30 && !todo.isEmpty(); i++) {
            AssetService.AssetView a = todo.pop();
            String who = holderFor(d, a, holders);
            if (who == null) continue;
            int days = i % 4 == 0 ? -3 : 2 + i % 20;
            c.run("checkout", () -> custody.checkout(a.id(), new CustodyService.HandOut(d.version(a.id()), d.membership(who),
                    AppTime.now().plusDays(Math.max(1, days)), null, "Field work", null)));
        }
        // moves within a branch and condition changes
        for (int i = 0; i < n / 15 && !todo.isEmpty(); i++) {
            AssetService.AssetView a = todo.pop();
            List<String> rooms = roomsIn(d, a.branchId());
            if (rooms.size() < 2) continue;
            UUID to = d.room.get(d.pick(rooms));
            if (to.equals(a.locationId())) continue;
            c.run("move", () -> condition.move(a.id(), new ConditionService.Move(d.version(a.id()), to, "Rearranged the rooms")));
        }
        Asset.Condition[] worse = {Asset.Condition.FAIR, Asset.Condition.POOR, Asset.Condition.BROKEN};
        for (int i = 0; i < n / 25 && !todo.isEmpty(); i++) {
            AssetService.AssetView a = todo.pop();
            Asset.Condition to = worse[i % worse.length];
            c.run("condition", () -> condition.changeCondition(a.id(), new ConditionService.ConditionChange(d.version(a.id()), to,
                    to == Asset.Condition.BROKEN ? Asset.Status.UNDER_REPAIR : null, "Seen during the monthly walk-round")));
        }
        // damage: one in twenty, half resolved
        DamageReport.Cause[] causes = DamageReport.Cause.values();
        DamageReport.Severity[] severities = {DamageReport.Severity.MINOR, DamageReport.Severity.MODERATE, DamageReport.Severity.MAJOR};
        for (int i = 0; i < n / 20 && !todo.isEmpty(); i++) {
            AssetService.AssetView a = todo.pop();
            int k = i;
            c.run("damage", () -> {
                ConditionService.DamageView dv = condition.reportDamage(a.id(), new ConditionService.NewDamage(d.version(a.id()),
                        AppTime.today().minusDays(k % 60), causes[k % causes.length], severities[k % severities.length],
                        "Damage found on " + a.name(), BigDecimal.valueOf(100L + (k * 37L) % 4000), "GHS", null, null, null, null,
                        k % 7 == 0 ? Asset.Status.UNDER_REPAIR : null, List.of(d.photo("Damage " + (k + 1))), true));
                if (k % 2 == 0) {
                    condition.resolve(dv.id(), new ConditionService.Resolve(dv.version(), k % 4 == 0 ? DamageReport.Resolution.REPAIRED
                            : DamageReport.Resolution.NO_ACTION, "Handled by the branch", Asset.Condition.GOOD, Asset.Status.IN_USE));
                }
            });
        }
        // movements between branches of cheap assets: completed and in transit
        List<String> branchKeys = new ArrayList<>(d.branch.keySet());
        for (int i = 0; i < Math.max(4, n / 60) && todo.size() > 3; i++) {
            List<AssetService.AssetView> batch = new ArrayList<>();
            AssetService.AssetView first = todo.pop();
            batch.add(first);
            for (Iterator<AssetService.AssetView> it = todo.iterator(); it.hasNext() && batch.size() < 1 + i % 3; ) {
                AssetService.AssetView x = it.next();
                if (x.branchId().equals(first.branchId())) {
                    batch.add(x);
                    it.remove();
                }
            }
            if (batch.stream().map(a -> a.acquisitionCost() == null ? BigDecimal.ZERO : a.acquisitionCost()).reduce(BigDecimal.ZERO, BigDecimal::add)
                    .compareTo(new BigDecimal("19000")) > 0) continue;
            String to = branchKeys.get((i * 7 + 3) % branchKeys.size());
            if (d.branch.get(to).equals(first.branchId())) continue;
            boolean complete = i % 3 != 0;
            int k = i;
            c.run("movement", () -> {
                MovementService.MovementView m = movements.create(new MovementService.NewMovement(Movement.Type.BRANCH_TO_BRANCH,
                        first.branchId(), d.branch.get(to), null, null, null, "TR-" + (1000 + k), "Rebalancing stock between branches",
                        AppTime.today().plusDays(3), null, null, null, null, batch.stream().map(AssetService.AssetView::id).toList()));
                m = movements.dispatch(m.movement().id(), new MovementService.Dispatch(m.movement().version(),
                        m.items().stream().map(x -> new MovementService.ScannedItem(x.assetId(), null, null, null)).toList(), null,
                        "VIP Transport", "GT " + (1000 + k) + "-23", "WB-" + (70000 + k), null, null, null));
                if (complete) {
                    MovementService.MovementView sent = m;
                    movements.receive(sent.movement().id(), new MovementService.Receipt(sent.movement().version(),
                            sent.items().stream().map(x -> new MovementService.ScannedItem(x.assetId(), null, null, null)).toList(), null, null, null));
                }
            });
        }
        // exits under the approval threshold
        AssetExit.Type[] types = {AssetExit.Type.SCRAPPED, AssetExit.Type.SOLD, AssetExit.Type.DONATED, AssetExit.Type.LOST, AssetExit.Type.STOLEN};
        int exited = 0;
        for (Iterator<AssetService.AssetView> it = todo.iterator(); it.hasNext() && exited < Math.max(3, n / 80); ) {
            AssetService.AssetView a = it.next();
            if (a.acquisitionCost() == null || a.acquisitionCost().compareTo(new BigDecimal("4500")) >= 0) continue;
            it.remove();
            AssetExit.Type t = types[exited++ % types.length];
            int no = exited;
            c.run("exit", () -> exits.request(new ExitService.NewExit(a.id(), d.version(a.id()), t, "End of its use at the branch", null,
                    t == AssetExit.Type.SOLD || t == AssetExit.Type.SCRAPPED ? new BigDecimal("150") : null, "GHS",
                    t == AssetExit.Type.DONATED ? "Community school" : t == AssetExit.Type.SOLD ? "Staff member" : null,
                    t == AssetExit.Type.LOST || t == AssetExit.Type.STOLEN ? "POLICE-" + (500 + no) : "EX-" + (900 + no),
                    List.of(d.document("Exit note " + no)))));
        }
        // stock-takes: one counted and reconciled, one being counted
        if (countedBranch != null && d.branch.containsKey(countedBranch)) c.run("stock-take", () -> countedStocktake(d, countedBranch));
        if (openCountBranch != null && d.branch.containsKey(openCountBranch)) c.run("open stock-take", () -> openStocktake(d, openCountBranch));
        c.report();
    }

    private String holderFor(DemoContext d, AssetService.AssetView a, List<String> holders) {
        List<String> fit = new ArrayList<>();
        for (String h : holders) {
            Set<String> r = reach.get(h);
            if (r == null || r.stream().anyMatch(b -> a.branchId().equals(d.branch.get(b)))) fit.add(h);
        }
        // an officer of the branch when there is one
        List<String> local = fit.stream().filter(h -> reach.get(h) != null).toList();
        if (!local.isEmpty() && d.random.nextBoolean()) return d.pick(local);
        return fit.isEmpty() ? null : d.pick(fit);
    }

    private List<String> roomsIn(DemoContext d, UUID branchId) {
        for (Map.Entry<String, List<String>> e : roomsOf.entrySet()) {
            if (branchId.equals(d.branch.get(e.getKey()))) return e.getValue();
        }
        return List.of();
    }

    private void countedStocktake(DemoContext d, String branchKey) {
        StocktakeService.StocktakeView t = stocktakes.create(new StocktakeService.NewStocktake("Quarterly count " + branchKey,
                d.branch.get(branchKey), List.of(), "Counted by the branch team"));
        t = stocktakes.start(t.id(), new StocktakeService.Step(t.version()));
        List<StocktakeService.ScanIn> scans = new ArrayList<>();
        int n = 0;
        for (AssetService.AssetView a : d.inBranch(branchKey)) {
            // one in twelve not found
            if (++n % 12 == 0) continue;
            scans.add(new StocktakeService.ScanIn("v-" + branchKey + "-" + n, StocktakeScan.Method.SCAN, a.code(), null, a.locationId(), null));
        }
        for (int i = 0; i < scans.size(); i += 200) {
            stocktakes.scan(t.id(), new StocktakeService.ScanBatch(scans.subList(i, Math.min(scans.size(), i + 200))));
        }
        t = stocktakes.get(t.id());
        t = stocktakes.finishCount(t.id(), new StocktakeService.Step(t.version()));
        List<StocktakeService.Resolution> resolutions = new ArrayList<>();
        for (StocktakeService.LineView l : stocktakes.lines(t.id(), PageRequest.of(0, 1000), null, true).pageResult()) {
            StocktakeLine.Resolution r = switch (l.result()) {
                case WRONG_LOCATION -> StocktakeLine.Resolution.RELOCATE;
                default -> StocktakeLine.Resolution.IGNORE;
            };
            resolutions.add(new StocktakeService.Resolution(l.id(), r, r == StocktakeLine.Resolution.IGNORE ? "Out for repair during the count" : null));
        }
        if (!resolutions.isEmpty()) stocktakes.reconcile(t.id(), new StocktakeService.Resolutions(resolutions));
        // segregation of duties: someone other than the reconciler closes the count
        UUID closing = t.id();
        d.as(d.other("owner", "admin", "manager"), () -> stocktakes.close(closing, new StocktakeService.Step(stocktakes.get(closing).version())));
    }

    private void openStocktake(DemoContext d, String branchKey) {
        StocktakeService.StocktakeView t = stocktakes.create(new StocktakeService.NewStocktake("Year-end count " + branchKey,
                d.branch.get(branchKey), List.of(), null));
        t = stocktakes.start(t.id(), new StocktakeService.Step(t.version()));
        List<StocktakeService.ScanIn> scans = new ArrayList<>();
        int n = 0;
        for (AssetService.AssetView a : d.inBranch(branchKey)) {
            if (++n % 2 == 0) continue;
            scans.add(new StocktakeService.ScanIn("o-" + branchKey + "-" + n, StocktakeScan.Method.SCAN, a.code(), null, a.locationId(), null));
        }
        scans.add(new StocktakeService.ScanIn("o-" + branchKey + "-x", StocktakeScan.Method.SCAN, "OLD-TAG-" + branchKey.length(), null, null, null));
        for (int i = 0; i < scans.size(); i += 200) {
            stocktakes.scan(t.id(), new StocktakeService.ScanBatch(scans.subList(i, Math.min(scans.size(), i + 200))));
        }
    }

    /** Counts what was done and what was refused (an asset held by something else, a rule), and says so once. */
    static final class Counter {
        private final String organisation;
        private final Map<String, int[]> counts = new TreeMap<>();

        Counter(String organisation) {
            this.organisation = organisation;
        }

        void run(String what, Runnable work) {
            int[] c = counts.computeIfAbsent(what, k -> new int[2]);
            try {
                work.run();
                c[0]++;
            } catch (RuntimeException e) {
                DemoReport.refused(organisation, what, e);
                if (++c[1] <= 3) log.warn("Demo data: {}: a {} was refused: {}", organisation, what, e.getMessage());
            }
        }

        void report() {
            StringBuilder s = new StringBuilder();
            counts.forEach((k, v) -> s.append(k).append(' ').append(v[0]).append(v[1] > 0 ? " (" + v[1] + " refused)" : "").append(", "));
            log.info("Demo data: {}: {}", organisation, s.length() > 2 ? s.substring(0, s.length() - 2) : "nothing");
        }
    }
}
