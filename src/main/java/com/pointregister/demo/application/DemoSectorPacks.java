package com.pointregister.demo.application;

import com.pointregister.platform.PlatformDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.UUID;

/**
 * The sector packs of Phase 9: one pilot organisation per pack, on the pack's pilot list, with the pack enabled and
 * its assets registered, so every sector's categories, fields, evidence rules, plans and features can be tried by hand
 * while the packs are in their pilot. Each signs in as {@code owner@<sector>.pilot.test} with the demo password.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoSectorPacks {
    private static final Logger log = LoggerFactory.getLogger(DemoSectorPacks.class);
    /** The pack, the pilot organisation's name, its region and town. */
    private static final String[][] PILOTS = {
            {"FLEET", "Asante Transport", "AS", "Kumasi"},
            {"REAL_ESTATE", "Cantonments Estates", "GA", "Accra"},
            {"HEALTHCARE", "Korle Bu Partner Clinic", "GA", "Accra"},
            {"MANUFACTURING", "Tema Bottling Works", "GA", "Tema"},
            {"MINING", "Tarkwa Contract Mining", "WP", "Takoradi"},
            {"BANKING", "Gold Coast Savings and Loans", "GA", "Accra"},
            {"PUBLIC_SECTOR", "Ho Municipal Assembly", "TV", "Ho"},
            {"LAND", "Abuakwa Family Lands", "EP", "Koforidua"},
            {"RELIGIOUS", "Christ Assemblies Ghana", "GA", "Accra"},
            {"AGRICULTURE", "Northern Grains Farm", "NP", "Tamale"},
            {"HOSPITALITY", "Coastline Beach Hotel", "CP", "Cape Coast"},
            {"RETAIL", "Akwaaba Beverages Distribution", "AS", "Kumasi"},
            {"RENTAL_EVENTS", "Kente Events Rentals", "GA", "Accra"},
            {"NGO", "Savannah Water Trust", "UE", "Bolgatanga"},
            {"ENERGY", "Volta LPG and Power", "TV", "Ho"},
            {"TELECOM", "Sunrise Towers Ghana", "BO", "Sunyani"},
            {"EDUCATION", "Lakeside Academy", "CP", "Winneba"},
            {"CONSTRUCTION", "Meridian Civil Works", "GA", "Tema"}};

    private final DemoOrganisations orgs;
    private final DemoVolume volume;
    private final PlatformDb platform;
    private final com.pointregister.fleet.application.FleetService fleet;
    private final com.pointregister.realestate.application.RealEstateService estate;
    private final com.pointregister.location.application.LocationService locations;
    private final com.pointregister.asset.application.ConditionService condition;
    private final DemoHealthcare healthcare;
    private final DemoManufacturing manufacturing;
    private final DemoMining mining;
    private final DemoBanking banking;
    private final DemoPublicSector publicSector;
    private final DemoLand land;
    private final DemoReligious religious;
    private final DemoAgriculture agriculture;
    private final DemoTelecom telecom;
    private final DemoHospitality hospitality;
    private final DemoEnergy energy;
    private final DemoRetail retail;
    private final DemoRental rental;
    private final DemoNgo ngo;
    private final DemoEducation education;
    private final DemoConstruction construction;
    private final int assets;

    DemoSectorPacks(DemoOrganisations orgs, DemoVolume volume, PlatformDb platform, com.pointregister.fleet.application.FleetService fleet,
                    com.pointregister.realestate.application.RealEstateService estate,
                    com.pointregister.location.application.LocationService locations, com.pointregister.asset.application.ConditionService condition,
                    DemoHealthcare healthcare, DemoManufacturing manufacturing, DemoMining mining, DemoBanking banking, DemoPublicSector publicSector, DemoLand land, DemoReligious religious,
                    DemoAgriculture agriculture, DemoTelecom telecom, DemoHospitality hospitality, DemoEnergy energy, DemoRetail retail, DemoRental rental, DemoNgo ngo, DemoEducation education, DemoConstruction construction, @Value("${pointregister.demo.pack-pilot-assets:120}") int assets) {
        this.estate = estate;
        this.locations = locations;
        this.condition = condition;
        this.healthcare = healthcare;
        this.manufacturing = manufacturing;
        this.mining = mining;
        this.banking = banking;
        this.publicSector = publicSector;
        this.land = land;
        this.religious = religious;
        this.agriculture = agriculture;
        this.telecom = telecom;
        this.hospitality = hospitality;
        this.energy = energy;
        this.retail = retail;
        this.rental = rental;
        this.ngo = ngo;
        this.education = education;
        this.construction = construction;
        this.orgs = orgs;
        this.fleet = fleet;
        this.volume = volume;
        this.platform = platform;
        this.assets = assets;
    }

    /** The pilot of a pack, loaded (null when it was not built). */
    DemoContext pilotOf(String sector) {
        for (String[] p : PILOTS) {
            if (!p[0].equals(sector)) continue;
            DemoContext d = orgs.context(p[1] + " (" + sector.charAt(0) + sector.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ') + " pilot)",
                    "@" + sector.toLowerCase(Locale.ROOT).replace('_', '-') + ".pilot.test", 9000L + sector.hashCode());
            if (!orgs.exists(d.email("owner"))) return null;
            orgs.load(d, java.util.Map.of(), java.util.Map.of());
            return d;
        }
        return null;
    }

    void build() {
        if (!platform.enabled()) {
            log.info("Demo data: the sector pack pilots need the platform connection (platform.datasource.*): left out");
            return;
        }
        for (String[] p : PILOTS) {
            String sector = p[0];
            DemoContext d = orgs.context(p[1] + " (" + sector.charAt(0) + sector.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ') + " pilot)",
                    "@" + sector.toLowerCase(Locale.ROOT).replace('_', '-') + ".pilot.test", 9000L + sector.hashCode());
            if (orgs.exists(d.email("owner"))) continue;
            DemoSeeder.part("the " + sector + " pilot", () -> volume.packPilot(d, sector, new String[]{p[2], p[3]}, assets, c -> pilot(c.org, sector)));
        }
        DemoSeeder.part("the Fleet pilot's drivers, fuel, trips and accidents", this::fleet);
        DemoSeeder.part("the Real Estate pilot's properties, leases and documents", this::realEstate);
        DemoSeeder.part("the Healthcare pilot's departments, repairs, calibrations and vendors", () -> healthcare.build(PILOTS[2][1]));
        DemoSeeder.part("the Manufacturing pilot's classes, parts lists, counters and breakdowns", () -> manufacturing.build(PILOTS[3][1]));
        DemoSeeder.part("the Mining pilot's engine hours, components, breakdowns and moves between pits", () -> mining.build(PILOTS[4][1]));
        DemoSeeder.part("the Banking pilot's IT estate, licences and data wipes", () -> banking.build(PILOTS[5][1]));
        DemoSeeder.part("the Public Sector pilot's PFM register, GV vehicles, embossing and boards of survey", () -> publicSector.build(PILOTS[6][1]));
        DemoSeeder.part("the Land pilot's parcels, leases, hearings, patrols and documents", () -> land.build(PILOTS[7][1]));
        DemoSeeder.part("the Religious pilot's tree, gifts and letters, hires, postings and trustees", () -> religious.build(PILOTS[8][1]));
        DemoSeeder.part("the Agriculture pilot's fields, seasons, shared machines, loans and livestock", () -> agriculture.build(PILOTS[9][1]));
        DemoSeeder.part("the Hospitality pilot's rooms, checklists, guests' damage and linen", () -> hospitality.build(PILOTS[10][1]));
        DemoSeeder.part("the Retail pilot's outlets, routes, monthly cases, field audits and recoveries", () -> retail.build(PILOTS[11][1]));
        DemoSeeder.part("the Rental and Events pilot's lots, hires, return inspections, charges and deposits", () -> rental.build(PILOTS[12][1]));
        DemoSeeder.part("the Telecom pilot's racks, end-of-life plans and customer equipment", () -> telecom.build(PILOTS[15][1]));
        DemoSeeder.part("the Energy pilot's certificates, HSE rounds, inspections and actions", () -> energy.build(PILOTS[14][1]));
        DemoSeeder.part("the NGO pilot's donors, grants, funded assets, donor approvals and handovers", () -> ngo.build(PILOTS[13][1]));
        DemoSeeder.part("the Education pilot's terms, pupils, laptop and textbook loans, returns, charges and funding", () -> education.build(PILOTS[16][1]));
        DemoSeeder.part("the Construction pilot's projects, plant allocations, hired plant, plant logs and statutory examinations", () -> construction.build(PILOTS[17][1]));
    }

    /**
     * The Real Estate pilot's own features: two properties (blocks, floors, units), leases on most units (one overdue,
     * some ending soon), tenant links and a tenant's fault, building services placed in the blocks and units, and the
     * vault's documents (fire certificates about to expire). Once (when it has no lease yet).
     */
    private void realEstate() {
        String[] p = PILOTS[1];
        DemoContext d = orgs.context(p[1] + " (Real estate pilot)", "@real-estate.pilot.test", 9000L + "REAL_ESTATE".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, java.util.Map.of(), java.util.Map.of());
        if (orgs.has(d, "re_lease")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " real estate");
        java.time.LocalDate today = com.pointregister.utils.AppTime.today();
        UUID head = d.branch.get("head");
        java.util.List<UUID> units = new java.util.ArrayList<>();
        java.util.List<UUID> blocks = new java.util.ArrayList<>();
        java.util.List<UUID> sites = new java.util.ArrayList<>();
        d.as("owner", () -> {
            String[][] properties = {{"Cantonments Court", "CNT"}, {"Airport Residential Towers", "ART"}, {"East Legon Gardens", "ELG"},
                    {"Labone Mews", "LBM"}};
            for (String[] prop : properties) {
                UUID site = place(head, null, com.pointregister.location.domain.Location.Type.SITE, prop[0], prop[1]);
                sites.add(site);
                for (char b = 'A'; b <= 'B'; b++) {
                    UUID block = place(head, site, com.pointregister.location.domain.Location.Type.BUILDING, "Block " + b, prop[1] + "-" + b);
                    blocks.add(block);
                    for (int f = 0; f <= 1; f++) {
                        UUID floor = place(head, block, com.pointregister.location.domain.Location.Type.FLOOR, f == 0 ? "Ground floor" : "First floor",
                                prop[1] + "-" + b + f);
                        for (int u = 1; u <= 3; u++) {
                            units.add(place(head, floor, com.pointregister.location.domain.Location.Type.ROOM, "Unit " + b + f + u,
                                    prop[1] + "-" + b + f + "0" + u));
                        }
                    }
                }
            }
        });
        String[] tenants = {"Akua Mensah", "Kofi Ansah Ltd", "Dr. Yaw Boateng", "Efua Quaye", "Nana Agyeman", "Zenith Consult",
                "Abena Owusu", "Kwame Asante", "Selorm Agbeko", "Mawuli Dzidzornu", "Fiifi Quansah", "Ama Ofori", "Delali Logistics",
                "Ibrahim Mahama", "Esi Nkrumah", "Kojo Frimpong"};
        java.util.List<UUID> leases = new java.util.ArrayList<>();
        java.util.List<UUID> letUnits = new java.util.ArrayList<>();
        d.as("owner", () -> {
            for (int i = 0; i < units.size(); i++) {
                if (i % 4 == 3) continue; // a quarter of the units are vacant
                int k = i;
                // one lease overdue, every fifth ending within two months, the rest well ahead
                java.time.LocalDate ends = k == 0 ? today.minusDays(5) : k % 5 == 1 ? today.plusDays(20 + k) : today.plusMonths(4 + k % 18);
                c.run("lease", () -> {
                    leases.add(estate.createLease(new com.pointregister.realestate.application.RealEstateService.LeaseIn(null, units.get(k),
                            tenants[k % tenants.length], "+23324455" + String.format("%04d", k), null, ends.minusYears(1).plusDays(1), ends,
                            java.math.BigDecimal.valueOf(k % 3 == 0 ? 9000 : 3000 + 250L * (k % 6)),
                            k % 3 == 0 ? com.pointregister.realestate.domain.ReLease.RentPeriod.QUARTERLY
                                    : com.pointregister.realestate.domain.ReLease.RentPeriod.MONTHLY,
                            "GHS", java.math.BigDecimal.valueOf(6000), null, null)).id());
                    letUnits.add(units.get(k));
                });
            }
            // the building services in the blocks, and some equipment in the let units
            java.util.List<com.pointregister.asset.application.AssetService.AssetView> pool = d.live(d.created, a -> head.equals(a.branchId())
                    && DemoContext.free(a), blocks.size() + 6);
            for (int i = 0; i < Math.min(pool.size(), blocks.size() + 6); i++) {
                var a = pool.get(i);
                UUID to = i < blocks.size() ? blocks.get(i) : letUnits.get(Math.min(letUnits.size() - 1, i - blocks.size()));
                c.run("move", () -> condition.move(a.id(), new com.pointregister.asset.application.ConditionService.Move(d.version(a.id()), to,
                        "Placed in the property")));
            }
            for (int i = 0; i < Math.min(10, leases.size()); i++) {
                UUID lease = leases.get(i);
                int k = i;
                c.run("tenant link", () -> {
                    var link = estate.tenantLink(lease);
                    if (k < 4) {
                        var page = estate.tenantPage(link.token());
                        if (!page.assets().isEmpty()) {
                            estate.tenantFault(link.token(), new com.pointregister.realestate.application.RealEstateService.TenantFault(
                                    page.assets().get(k % page.assets().size()).id(), new String[]{"The air conditioner drips water onto the floor",
                                    "The water heater does not heat", "The door lock is stiff", "The ceiling fan makes a grinding noise"}[k], true, page.tenantName(),
                                    "+233244550000"), "demo-data");
                        }
                    }
                });
            }
            String[][] docs = {{"TITLE_DEED", "Land title certificate", "LC/GA/2011/0451"}, {"SITE_PLAN", "Site plan", "SP-2011"},
                    {"FIRE_CERTIFICATE", "Fire certificate", "GNFS/2026/221"}, {"INSURANCE", "Building insurance policy", "SIC/PROP/88710"},
                    {"BUILDING_PERMIT", "Building permit", "AMA/BP/2009/77"}, {"VALUATION", "Valuation report", "VAL-2025-14"}};
            for (int s2 = 0; s2 < sites.size(); s2++) {
                UUID site = sites.get(s2);
                int n = s2;
                for (String[] doc : docs) {
                    java.time.LocalDate expires = "FIRE_CERTIFICATE".equals(doc[0]) ? today.plusDays(12 + n * 40)
                            : "INSURANCE".equals(doc[0]) ? today.plusMonths(5) : null;
                    c.run("document", () -> estate.fileDocument(new com.pointregister.realestate.application.RealEstateService.DocumentIn(null, site,
                            com.pointregister.realestate.domain.ReDocument.DocType.valueOf(doc[0]), doc[1], doc[2] + "-" + (n + 1),
                            expires == null ? null : expires.minusYears(1), expires, d.document(doc[1]), null, null, null)));
                }
            }
        });
        c.report();
    }

    private UUID place(UUID branch, UUID parent, com.pointregister.location.domain.Location.Type type, String name, String code) {
        com.pointregister.location.api.LocationDTO dto = new com.pointregister.location.api.LocationDTO();
        dto.setBranchId(branch);
        dto.setParentId(parent);
        dto.setType(type);
        dto.setName(name);
        dto.setCode(code);
        return locations.create(dto).getId();
    }

    /**
     * The Fleet pilot's own features: drivers (two licences due), two months of fuel and trips on every vehicle with
     * rising odometers, a trip under way, accidents with their damage reports. Once (when it has no driver yet).
     */
    private void fleet() {
        String[] p = PILOTS[0];
        DemoContext d = orgs.context(p[1] + " (Fleet pilot)", "@fleet.pilot.test", 9000L + "FLEET".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, java.util.Map.of(), java.util.Map.of());
        if (orgs.has(d, "fleet_driver")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " fleet");
        java.time.LocalDate today = com.pointregister.utils.AppTime.today();
        java.time.OffsetDateTime now = com.pointregister.utils.AppTime.now();
        java.util.List<UUID> drivers = new java.util.ArrayList<>();
        d.as("owner", () -> {
            String[] names = {"Kwaku Mensah", "Yaw Asante", "Kofi Boateng", "Efua Quaye", "Nana Agyeman", "Abdul Mahama", "Kojo Tetteh", "Ama Ofori"};
            for (int i = 0; i < names.length; i++) {
                int k = i;
                // one licence expired, one expiring this month, the rest well ahead
                java.time.LocalDate expiry = k == 0 ? today.minusDays(4) : k == 1 ? today.plusDays(12) : today.plusMonths(6 + k * 3);
                c.run("driver", () -> drivers.add(fleet.createDriver(new com.pointregister.fleet.application.FleetService.DriverIn(null, null, null,
                        names[k], "+2332440011" + (10 + k), d.branch.get("head"), "DL-" + (480100 + k * 37),
                        k % 3 == 0 ? java.util.List.of("B", "C", "D") : java.util.List.of("B"), expiry, null, null, null, null)).id()));
            }
        });
        java.util.List<com.pointregister.asset.application.AssetService.AssetView> vehicles = d.created.stream()
                .filter(a -> a.attributes() != null && a.attributes().has("registration_number")).limit(12).toList();
        java.util.Random r = d.random;
        d.as("manager", () -> {
            for (var v : vehicles) {
                double odometer = 20000 + r.nextInt(120000);
                for (int day = 60; day > 0; day -= 7 + r.nextInt(5)) {
                    double before = odometer;
                    odometer += 150 + r.nextInt(450);
                    UUID driver = drivers.isEmpty() ? null : drivers.get(2 + r.nextInt(Math.max(1, drivers.size() - 2)));
                    java.time.OffsetDateTime at = now.minusDays(day);
                    double end = odometer;
                    c.run("trip", () -> {
                        var t = fleet.startTrip(new com.pointregister.fleet.application.FleetService.TripStart(v.id(), driver, "Deliveries",
                                "Depot", "Customer sites", at, java.math.BigDecimal.valueOf(before), null));
                        fleet.endTrip(t.id(), new com.pointregister.fleet.application.FleetService.TripEnd(t.version(), at.plusHours(6),
                                java.math.BigDecimal.valueOf(end), null));
                    });
                    double litres = Math.round((end - before) / (9 + r.nextInt(5)) * 10) / 10.0 + 5;
                    double fillAt = end + 5;
                    odometer = fillAt;
                    c.run("fuel", () -> fleet.logFuel(new com.pointregister.fleet.application.FleetService.FuelIn(v.id(), driver, at.plusHours(7),
                            java.math.BigDecimal.valueOf(litres), java.math.BigDecimal.valueOf(Math.round(litres * 14.2 * 100) / 100.0), "GHS",
                            java.math.BigDecimal.valueOf(fillAt), true, null,
                            com.pointregister.fleet.domain.FleetFuel.Payment.values()[r.nextInt(5)], "Goil " + d.name.split(" ")[0], "RC-" + r.nextInt(99999),
                            null)));
                }
            }
            if (!vehicles.isEmpty()) {
                var v = vehicles.getFirst();
                c.run("open trip", () -> fleet.startTrip(new com.pointregister.fleet.application.FleetService.TripStart(v.id(),
                        drivers.size() > 3 ? drivers.get(3) : null, "Airport pick-up", "Head office", "Kotoka Airport", now.minusHours(2), null, null)));
            }
            for (int i = 0; i < Math.min(3, vehicles.size()); i++) {
                var v = vehicles.get(vehicles.size() - 1 - i);
                int k = i;
                c.run("accident", () -> fleet.reportAccident(new com.pointregister.fleet.application.FleetService.AccidentIn(v.id(),
                        drivers.size() > 4 ? drivers.get(4) : null, now.minusDays(5 + k * 9),
                        new String[]{"Accra-Kumasi road near Nkawkaw", "Spintex Road, Accra", "Tema Motorway roundabout"}[k],
                        new String[]{"Hit a pothole and damaged the front suspension", "Side mirror knocked off by a trotro", "Rear-ended at the roundabout"}[k],
                        com.pointregister.asset.domain.DamageReport.Severity.values()[k % 3], java.math.BigDecimal.valueOf(800 + k * 1500L),
                        k == 2, k == 2 ? "Driver treated for whiplash" : null, "Tema Community 1", "ACC/" + (310 + k), k == 1 ? "Kofi Ansah" : null,
                        k == 1 ? "GW 2231-22" : null, k == 1 ? "Enterprise" : null, null, k == 0, java.util.List.of(d.photo("Accident " + (k + 1))))));
            }
        });
        c.report();
    }

    /** On the pack's pilot list, as the platform console puts it there. */
    void pilot(UUID organisationId, String sector) {
        platform.inTransaction(jdbc -> jdbc.update("""
                        INSERT INTO sector_pilot (id, organisation_id, sector_code, note, created_at, created_by)
                        VALUES (?, ?, ?, 'Demo pilot', now(), 'demo-data') ON CONFLICT (organisation_id, sector_code) DO NOTHING""",
                UUID.randomUUID(), organisationId, sector));
    }
}
