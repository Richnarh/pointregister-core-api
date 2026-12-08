package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.telecom.application.CpeService;
import com.pointregister.telecom.application.EndOfLifeService;
import com.pointregister.telecom.application.RackService;
import com.pointregister.telecom.application.TelecomRules;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The Telecom pilot's own features (Phase 9): racks in its data centre and branch sites with routers, switches and
 * servers mounted at their units (front, rear and full depth; one rack nearly full); network equipment and servers
 * whose vendor support has ended, is ending or runs on, some with a plan (replace, extend, retire, accept the risk; a few
 * carried out); and customer equipment (routers, ONTs, decoders) at customers' homes and shops around Sunyani, Techiman
 * and Berekum: contracts running, ending, ended and overdue, recoveries asked for, recovered and lost, with stock in
 * store. Once (when nothing is mounted yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoTelecom {
    private static final String[] FIRST = {"Kwame", "Ama", "Yaw", "Akosua", "Kofi", "Abena", "Kwabena", "Efua", "Kojo", "Adwoa", "Fiifi", "Esi",
            "Nana", "Afia", "Kwaku", "Akua"};
    private static final String[] LAST = {"Mensah", "Owusu", "Boateng", "Asante", "Darko", "Ofori", "Appiah", "Amoako", "Sarpong", "Agyeman",
            "Badu", "Frimpong", "Gyamfi", "Opoku"};
    private static final String[] SHOPS = {"Adom Pharmacy", "Nyame Bekyere Stores", "Sunyani Tech Hub", "Golden Spoon Restaurant",
            "Abusua Hardware", "Berekum Rural Bank agency", "Techiman Cold Store", "Grace Hair Salon"};
    /** Towns of the pilot's area: name, latitude, longitude. */
    private static final Object[][] TOWNS = {{"Sunyani", 7.3349, -2.3123}, {"Techiman", 7.5862, -1.9381}, {"Berekum", 7.4534, -2.5840},
            {"Dormaa Ahenkro", 7.2770, -2.8722}, {"Odumase", 7.3713, -2.3298}};
    private static final String[] STREETS = {"Fiapre Road", "Penkwase", "Area 3", "Abesim", "Estate", "Newtown", "Zongo", "Market Street",
            "Kotokrom", "Ridge"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final RackService racks;
    private final CpeService cpe;
    private final EndOfLifeService eol;
    private final CrudService cs;
    private final TransactionTemplate tx;

    DemoTelecom(DemoOrganisations orgs, AssetService assets, RackService racks, CpeService cpe, EndOfLifeService eol, CrudService cs,
                PlatformTransactionManager transactions) {
        this.orgs = orgs;
        this.assets = assets;
        this.racks = racks;
        this.cpe = cpe;
        this.eol = eol;
        this.cs = cs;
        this.tx = new TransactionTemplate(transactions);
    }

    /** A device to rack: name, manufacturer, model, height in U, category, cost, face. */
    private record Kit(String name, String manufacturer, String model, int units, String category, long cost, TelecomRules.Face face) {
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Telecom pilot)", "@telecom.pilot.test", 9000L + "TELECOM".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "rack_mount")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " telecom");
        Random r = d.random;
        LocalDate today = AppTime.today();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("TELECOM").forEach(x -> leaf.put(x.code(), x.id())));
        List<UUID> branches = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) branches.add(d.branch.get(k));
        List<UUID> devices = new ArrayList<>();

        // ---- racks and what is in them
        Kit[] core = {new Kit("Core router", "Cisco", "ASR 9001", 2, "ROUTERS_SWITCHES", 420000, TelecomRules.Face.FULL),
                new Kit("Aggregation switch", "Huawei", "S6730-H", 1, "ROUTERS_SWITCHES", 95000, TelecomRules.Face.FRONT),
                new Kit("Patch panel 48 port", "Panduit", "CPP48", 1, "FIBRE", 4000, TelecomRules.Face.REAR),
                new Kit("Access switch", "Cisco", "Catalyst 2960-X", 1, "ROUTERS_SWITCHES", 28000, TelecomRules.Face.FRONT),
                new Kit("Firewall", "Fortinet", "FortiGate 200F", 1, "ROUTERS_SWITCHES", 120000, TelecomRules.Face.FRONT),
                new Kit("OLT chassis", "Huawei", "MA5800-X7", 6, "FIBRE", 310000, TelecomRules.Face.FULL),
                new Kit("Billing server", "Dell", "PowerEdge R740", 2, "SERVERS", 160000, TelecomRules.Face.FULL),
                new Kit("Monitoring server", "HPE", "ProLiant DL360 Gen10", 1, "SERVERS", 85000, TelecomRules.Face.FULL),
                new Kit("Storage array", "NetApp", "FAS2750", 4, "SERVERS", 280000, TelecomRules.Face.FULL),
                new Kit("DWDM shelf", "Nokia", "1830 PSS-8", 3, "FIBRE", 350000, TelecomRules.Face.FULL)};
        // rack name, branch index, height, how many kits (the first rack nearly full)
        Object[][] rackPlan = {{"Sunyani DC rack A01", 0, 42, 22}, {"Sunyani DC rack A02", 0, 42, 10}, {"Techiman exchange cabinet", 1, 24, 7},
                {"Berekum street cabinet", 2 % Math.max(1, branches.size()), 12, 4}};
        d.as("owner", () -> {
            int serial = 0;
            for (Object[] rp : rackPlan) {
                UUID branch = branches.get((int) rp[1] % branches.size());
                int height = (int) rp[2];
                ObjectNode ra = attrs("manufacturer", "APC", "model", height == 42 ? "NetShelter SX 42U" : "Wall cabinet");
                ra.put("rack_units_tall", height);
                UUID rack = register(leaf.get("RACKS"), branch, (String) rp[0], ra, height == 42 ? 18000 : 6500, 180);
                int front = 1, rear = 1;
                for (int i = 0; i < (int) rp[3]; i++) {
                    Kit k = core[(i + serial) % core.length];
                    int unit = switch (k.face()) {
                        case FRONT -> front;
                        case REAR -> rear;
                        case FULL -> Math.max(front, rear);
                    };
                    if (unit + k.units() - 1 > height) break;
                    if (k.face() != TelecomRules.Face.REAR) front = unit + k.units();
                    if (k.face() != TelecomRules.Face.FRONT) rear = unit + k.units();
                    int n = devices.size();
                    ObjectNode a = attrs("manufacturer", k.manufacturer(), "model", k.model(), "serial_number", "SN-" + (k.manufacturer().substring(0, 2)
                            .toUpperCase(Locale.ROOT)) + (300000 + n * 37), "mac_address", k.category().equals("SERVERS") ? null
                            : String.format("3C:52:82:%02X:%02X:%02X", n, n * 7 % 256, n * 13 % 256), "end_of_support", support(n, today));
                    a.put("rack_units_tall", k.units());
                    int fu = unit;
                    c.run("racked device", () -> {
                        UUID asset = register(leaf.get(k.category()), branch, k.name() + " " + (n + 1), a, k.cost(), 84);
                        devices.add(asset);
                        racks.mount(rack, new RackService.MountIn(asset, fu, k.units(), k.face(), n % 9 == 0 ? "Fed from PDU B" : null));
                    });
                }
                serial++;
            }
            // radios and transmission at the tower sites, not racked
            for (int i = 0; i < 14; i++) {
                int n = devices.size() + i;
                boolean radio = i % 2 == 0;
                ObjectNode a = attrs("manufacturer", radio ? "Ericsson" : "Huawei", "model", radio ? "MINI-LINK 6352" : "OptiX RTN 950",
                        "serial_number", "SN-RT" + (500000 + n * 41), "site_id", "BO-SNY-" + String.format("%03d", 100 + i), "end_of_support", support(n, today));
                c.run("radio", () -> devices.add(register(leaf.get(radio ? "RADIO" : "FIBRE"), branches.get(n % branches.size()),
                        radio ? "Microwave link " + (n + 1) : "Transmission node " + (n + 1), a, radio ? 140000 : 90000, 96)));
            }
        });

        // ---- plans for devices whose support ends
        d.as("owner", () -> {
            int made = 0;
            for (UUID asset : devices) {
                if (made >= 18) break;
                EndOfLifeService.DeviceView v = eol.get(asset);
                if (v.state() != TelecomRules.SupportState.ENDED && v.state() != TelecomRules.SupportState.ENDING) continue;
                int k = made++;
                TelecomRules.Decision decision = TelecomRules.Decision.values()[k % 4];
                LocalDate eos = v.endOfSupport();
                c.run("end-of-life plan", () -> {
                    EndOfLifeService.DeviceView p = eol.plan(asset, new EndOfLifeService.PlanIn(null, decision, today.plusDays(20 + k * 9L),
                            decision == TelecomRules.Decision.ACCEPT_RISK ? null : BigDecimal.valueOf(decision == TelecomRules.Decision.REPLACE ? 150000 + k * 5000 : 22000),
                            decision == TelecomRules.Decision.EXTEND_SUPPORT ? (eos == null ? today : eos).plusYears(2) : null, null, null,
                            switch (decision) {
                                case REPLACE -> "Budgeted in the network refresh";
                                case EXTEND_SUPPORT -> "Third-party support quoted by the vendor's partner";
                                case RETIRE -> "Traffic moves to the new aggregation ring";
                                case ACCEPT_RISK -> "Spare unit held in store; signed off by the CTO";
                            }));
                    if (k % 5 == 1) eol.done(asset, new EndOfLifeService.DoneIn(p.plan().version()));
                });
            }
        });

        // ---- customer premises equipment
        String[][] cpeKinds = {{"Fibre ONT", "Huawei", "EchoLife HG8245H"}, {"Wi-Fi router", "TP-Link", "Archer C80"}, {"4G LTE router", "ZTE", "MF286D"},
                {"Satellite decoder", "MultiChoice", "Explora 3"}};
        d.as("owner", () -> {
            List<UUID> stock = new ArrayList<>();
            for (int i = 0; i < 150; i++) {
                int n = i;
                String[] kind = cpeKinds[n % cpeKinds.length];
                ObjectNode a = attrs("manufacturer", kind[1], "model", kind[2], "serial_number", "CPE" + (2400000 + n * 53),
                        "mac_address", String.format("A0:F3:C1:%02X:%02X:%02X", n % 256, n * 3 % 256, n * 11 % 256));
                c.run("customer equipment", () -> stock.add(registerStock(leaf.get("CUSTOMER_PREMISES"), branches.get(n % branches.size()),
                        kind[0] + " " + String.format("%03d", n + 1), a)));
            }
            // 130 out at customers; the rest stays in store
            for (int i = 0; i < Math.min(130, stock.size()); i++) {
                int n = i;
                UUID asset = stock.get(n);
                Object[] town = TOWNS[n % TOWNS.length];
                boolean shop = n % 6 == 0;
                String customer = shop ? SHOPS[n % SHOPS.length] : FIRST[r.nextInt(FIRST.length)] + " " + LAST[r.nextInt(LAST.length)];
                LocalDate installed = today.minusDays(40 + r.nextInt(900));
                // contracts: most 1 or 2 years from installation (so some ended, some ending), some open-ended
                LocalDate end = n % 7 == 3 ? null : installed.plusYears(n % 2 == 0 ? 1 : 2);
                if (n % 11 == 4) end = today.plusDays(5 + r.nextInt(20));
                LocalDate contract = end != null && end.isBefore(installed) ? installed : end;
                BigDecimal lat = BigDecimal.valueOf((double) town[1] + (r.nextDouble() - 0.5) * 0.04);
                BigDecimal lng = BigDecimal.valueOf((double) town[2] + (r.nextDouble() - 0.5) * 0.04);
                c.run("installation", () -> {
                    CpeService.CpeView v = cpe.install(new CpeService.InstallIn(asset, (shop ? "BUS-" : "RES-") + (50300 + n * 7), customer,
                            "024" + (4100000 + n * 313), "House " + (1 + n % 80) + ", " + STREETS[n % STREETS.length] + ", " + town[0], lat, lng, installed,
                            contract, n % 3 == 0 ? "Isaac Tetteh" : n % 3 == 1 ? "Mavis Adjei" : "Sammy Kumi", shop ? "Business line, installed in the back office" : null));
                    // what happened since: recoveries asked for, recovered, lost
                    if (n % 10 == 2) {
                        v = cpe.requestRecovery(v.id(), new CpeService.RecoveryIn(v.version(), "Customer moved away; account closed",
                                today.plusDays(14)));
                        // half of them asked for weeks ago and now past their date (the API refuses a date before today)
                        if (n % 20 == 2) {
                            UUID id = v.id();
                            system(d, () -> cs.sql("UPDATE cpe_install SET recovery_due = :due WHERE id = :id").param("due", today.minusDays(6))
                                    .param("id", id).update());
                        }
                    } else if (n % 10 == 5 || n % 10 == 8) {
                        LocalDate on = laterOf(installed.plusDays(30), today.minusDays(3 + r.nextInt(60)));
                        on = on.isAfter(today) ? today : on;
                        v = cpe.requestRecovery(v.id(), new CpeService.RecoveryIn(v.version(), "Contract ended", null));
                        boolean lost = n % 30 == 5;
                        cpe.recover(v.id(), new CpeService.RecoverIn(v.version(), lost ? CpeService.Outcome.LOST : CpeService.Outcome.RECOVERED, on,
                                null, null, lost ? "Customer cannot be found; the house is empty" : n % 4 == 0 ? "Returned with its power supply missing" : null));
                    }
                });
            }
        });
        c.report();
    }

    private <T> T system(DemoContext d, java.util.function.Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return work.get();
        }));
    }

    /** End of vendor support: ended, ending within months, years away, or not recorded. */
    private static String support(int n, LocalDate today) {
        return switch (n % 6) {
            case 0 -> today.minusMonths(2 + n % 14).toString();
            case 1, 4 -> today.plusDays(30 + (n * 17L) % 140).toString();
            case 5 -> null;
            default -> today.plusYears(1 + n % 4).toString();
        };
    }

    private static LocalDate laterOf(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }

    private UUID register(UUID category, UUID branch, String name, ObjectNode attrs, long cost, int life) {
        LocalDate bought = AppTime.today().minusMonths(8 + Math.abs(name.hashCode()) % 60);
        return assets.create(new AssetService.NewAsset(category, branch, null, null, null, null, name, "Network estate", Asset.Status.IN_USE,
                Asset.Condition.GOOD, Asset.Condition.GOOD, bought, BigDecimal.valueOf(cost), "GHS", "Afriwave Networks",
                "INV-NET-" + Math.abs(name.hashCode() % 9999), bought, life, attrs)).id();
    }

    private UUID registerStock(UUID category, UUID branch, String name, ObjectNode attrs) {
        LocalDate bought = AppTime.today().minusMonths(34);
        return assets.create(new AssetService.NewAsset(category, branch, null, null, null, null, name, "Customer equipment stock", Asset.Status.IN_STORE,
                Asset.Condition.NEW, Asset.Condition.NEW, bought, BigDecimal.valueOf(650), "GHS", "Afriwave Networks", "INV-CPE-2401", bought, 48,
                attrs)).id();
    }

    private static ObjectNode attrs(String... kv) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) if (kv[i + 1] != null) o.put(kv[i], kv[i + 1]);
        return o;
    }
}
