package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.retail.application.RetailService;
import com.pointregister.retail.domain.RetailOutlet;
import com.pointregister.site.application.SiteService;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The Retail pilot's own features (Phase 9): a beverage distributor's outlets around its head office and its branch,
 * two sales routes each with their representatives, every outlet a RETAIL customer site with its profile (shops, bars,
 * kiosks, chop bars, supermarkets, wholesalers ...) and one to three coolers, freezers, display racks or dispensers
 * placed there five to nine months ago; six months of cases sold through each (most above their minimum, some sliding
 * below it, a few selling nothing, some months not yet in); field audits over those months (most outlets audited on
 * time, some overdue, a few never), with assets now and then not found; recoveries asked for (some overdue), assets
 * brought back and two lost. The recovery desk then has candidates of every reason.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoRetail {
    private static final String[] PLACES = {"Adum", "Bantama", "Asafo", "Suame", "Tafo", "Ahodwo", "Kejetia", "Santasi", "Asokwa", "Bremang",
            "Kwadaso", "Atonsu", "Oforikrom", "Ayigya", "Ejisu"};
    private static final Object[][] TRADES = {{"Provision Shop", RetailOutlet.OutletType.SHOP}, {"Spot Bar", RetailOutlet.OutletType.BAR},
            {"Chop Bar", RetailOutlet.OutletType.RESTAURANT}, {"Mini Mart", RetailOutlet.OutletType.SUPERMARKET}, {"Kiosk", RetailOutlet.OutletType.KIOSK},
            {"Wholesale Depot", RetailOutlet.OutletType.WHOLESALER}, {"Filling Station Shop", RetailOutlet.OutletType.FUEL_STATION},
            {"Guest House", RetailOutlet.OutletType.HOTEL}, {"Cold Store", RetailOutlet.OutletType.SHOP}};
    private static final String[] OWNERS = {"Mrs Akua Boatemaa", "Mr Kwabena Ofori", "Ms Adwoa Sarpong", "Mr Yaw Owusu", "Mrs Comfort Arthur",
            "Mr Issah Mohammed", "Ms Selina Tetteh", "Mr Nana Yeboah", "Mrs Gifty Ankrah", "Mr Kojo Antwi", "Mrs Esi Mensah", "Mr Alhassan Iddrisu"};
    /** The equipment: category, name, brand, capacity (litres), minimum monthly cases, cost. */
    private static final Object[][] KIT = {
            {"COOLERS", "Single-door cooler", "Frigoglass", 380, 40, 6_800}, {"COOLERS", "Double-door cooler", "Frigoglass", 800, 80, 11_500},
            {"COOLERS", "Countertop cooler", "Vestfrost", 90, 15, 3_200}, {"FREEZERS", "Chest freezer", "Haier Thermocool", 300, 20, 4_900},
            {"DISPLAYS", "Branded display rack", "Akwaaba", null, null, 1_400}, {"DISPENSERS", "Draught dispenser", "Celli", null, 60, 9_800}};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final SiteService sites;
    private final RetailService retail;

    DemoRetail(DemoOrganisations orgs, AssetService assets, SiteService sites, RetailService retail) {
        this.orgs = orgs;
        this.assets = assets;
        this.sites = sites;
        this.retail = retail;
    }

    /** An asset placed at an outlet and how it sells: 0 healthy, 1 sliding below its minimum, 2 nothing sold, 3 no figures yet. */
    private record Placed(UUID placement, UUID asset, Integer minimum, int pattern, LocalDate placedMonth) {
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Retail pilot)", "@retail.pilot.test", 9000L + "RETAIL".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "rtl_outlet")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " retail");
        LocalDate today = AppTime.today();
        OffsetDateTime now = AppTime.now();
        Random r = new Random(8_420);
        List<String[]> routes = new ArrayList<>();
        if (d.branch.get("head") != null) {
            routes.add(new String[]{"head", "Adum - Kejetia", "Kwame Asare", "KSI"});
            routes.add(new String[]{"head", "Santasi - Kwadaso", "Abena Pokua", "KSI"});
        }
        if (d.branch.get("north") != null) {
            routes.add(new String[]{"north", "Market Circle", "Yaw Darko", "BR1"});
            routes.add(new String[]{"north", "Town East", "Efua Quansah", "BR1"});
        }
        if (routes.isEmpty()) return;
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> {
            d.leaves("RETAIL").forEach(x -> leaf.put(x.code(), x.id()));
            int outlet = 0;
            int serial = 1000;
            Map<UUID, List<Placed>> byOutlet = new LinkedHashMap<>();
            Map<UUID, SiteService.SiteView> siteOf = new HashMap<>();
            for (String[] route : routes) {
                UUID branch = d.branch.get(route[0]);
                for (int k = 0; k < 12; k++) {
                    int n = outlet++;
                    Object[] trade = TRADES[(n * 5 + k) % TRADES.length];
                    String place = PLACES[(n * 7) % PLACES.length];
                    String code = String.format(Locale.ROOT, "%s-OUT-%03d", route[3], 1 + n);
                    String name = place + " " + trade[0] + (n >= PLACES.length ? " " + (1 + n / PLACES.length) : "");
                    double lat = 6.69 + (r.nextDouble() - 0.5) * 0.08;
                    double lng = -1.62 + (r.nextDouble() - 0.5) * 0.08;
                    SiteService.SiteView[] made = new SiteService.SiteView[1];
                    c.run("outlet", () -> made[0] = sites.createSite(new SiteService.SiteIn(null, code, name, null, branch, "RETAIL",
                            place + " Road, Kumasi", OWNERS[n % OWNERS.length], String.format(Locale.ROOT, "+23324%07d", 5200000 + n * 41),
                            dec(lat), dec(lng), null, null, null, null, null, null)));
                    if (made[0] == null) continue;
                    SiteService.SiteView site = made[0];
                    siteOf.put(site.id(), site);
                    // the profile: trade, route, representative, audited every 30, 60 or 90 days
                    int auditDays = n % 6 == 0 ? 30 : n % 3 == 0 ? 60 : 90;
                    c.run("outlet profile", () -> retail.updateOutlet(site.id(), new RetailService.OutletChange(null, (RetailOutlet.OutletType) trade[1],
                            route[1], route[2], auditDays, n % 8 == 5 ? "Owner asks for a second cooler before the festive season" : null)));
                    // one to three assets, placed five to nine months ago
                    int count = n % 9 == 8 ? 0 : 1 + (n % 4 == 0 ? 2 : n % 3 == 0 ? 1 : 0);
                    if (count == 0) continue;
                    List<UUID> ids = new ArrayList<>();
                    List<Object[]> kit = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        Object[] k0 = KIT[(n + i * 2) % KIT.length];
                        int s = serial++;
                        ObjectNode a = JsonNodeFactory.instance.objectNode();
                        a.put("serial_number", "SN-" + k0[2].toString().substring(0, 3).toUpperCase(Locale.ROOT) + "-" + (40_000 + s));
                        a.put("brand", (String) k0[2]);
                        a.put("outlet_name", name);
                        a.put("outlet_owner", OWNERS[n % OWNERS.length]);
                        a.put("sales_rep", route[2]);
                        a.put("placement_agreement", String.format(Locale.ROOT, "PA-2026-%04d", s));
                        if (k0[3] != null) a.put("capacity_litres", (int) k0[3]);
                        if (k0[4] != null) a.put("min_monthly_volume", (int) k0[4]);
                        LocalDate bought = today.minusMonths(10 + r.nextInt(14));
                        c.run("outlet equipment", () -> {
                            ids.add(assets.create(new AssetService.NewAsset(leaf.get((String) k0[0]), branch, null, null, null,
                                    null, k0[1] + " " + (40_000 + s), "Placed at a customer outlet", Asset.Status.IN_STORE, Asset.Condition.NEW,
                                    Asset.Condition.GOOD, bought, new BigDecimal((int) k0[5] + ".00"), "GHS", "Akwaaba Beverages Supply", null, bought, 84, a)).id());
                            kit.add(k0);
                        });
                    }
                    if (ids.isEmpty()) continue;
                    int monthsAgo = 5 + r.nextInt(5);
                    OffsetDateTime placedAt = now.minusMonths(monthsAgo).minusDays(r.nextInt(20));
                    String agreement = String.format(Locale.ROOT, "AGR-%s-%03d", route[3], 1 + n);
                    List<SiteService.PlacementView> placed = new ArrayList<>();
                    c.run("placement", () -> {
                        placed.addAll(sites.place(site.id(), new SiteService.PlaceIn(ids, agreement, new BigDecimal(500 * (1 + n % 3) + ".00"))));
                        orgs.stamp(d, "UPDATE site_placement SET placed_at = :t, created_at = :t WHERE site_id = :s", "t", placedAt, "s", site.id());
                    });
                    if (placed.isEmpty()) continue;
                    List<Placed> list = new ArrayList<>();
                    for (int i = 0; i < placed.size(); i++) {
                        Object[] k0 = kit.get(i);
                        // most sell well; every fifth asset slides below its minimum, every eleventh sells nothing, every thirteenth has no figures
                        int idx = list.size() + n * 3;
                        int pattern = idx % 13 == 12 ? 3 : idx % 11 == 10 ? 2 : idx % 5 == 4 ? 1 : 0;
                        list.add(new Placed(placed.get(i).id(), placed.get(i).assetId(), (Integer) k0[4], pattern,
                                placedAt.atZoneSameInstant(AppTime.ZONE).toLocalDate().withDayOfMonth(1)));
                    }
                    byOutlet.put(site.id(), list);
                    // field audits: every 25 to 80 days since the placement; a few outlets never audited, some overdue now
                    int every = n % 7 == 6 ? 0 : auditDays - 5 + r.nextInt(15);
                    if (every > 0) {
                        int stopShort = n % 5 == 2 ? auditDays + 10 + r.nextInt(30) : r.nextInt(Math.max(1, auditDays / 2));
                        long sinceDays = java.time.Duration.between(placedAt, now).toDays();
                        for (long at = 20; at <= sinceDays - stopShort; at += every) {
                            OffsetDateTime at0 = placedAt.plusDays(at).withHour(9 + r.nextInt(8));
                            // never later than now
                            OffsetDateTime when = at0.isAfter(now.minusHours(1)) ? now.minusHours(1) : at0;
                            List<SiteService.AuditLineIn> lines = new ArrayList<>();
                            for (Placed p : list) {
                                boolean found = (p.pattern() != 2 || r.nextInt(3) != 0) && r.nextInt(25) != 0;
                                lines.add(new SiteService.AuditLineIn(p.asset(), found, found ? (r.nextInt(7) == 0 ? "Door seal worn" : null)
                                        : "Not on the premises; the owner says it went for repair"));
                            }
                            c.run("field audit", () -> {
                                SiteService.AuditView v = sites.audit(site.id(), new SiteService.AuditIn(lines, dec(lat + 0.0001), dec(lng - 0.0001),
                                        "Routine outlet audit", null));
                                orgs.stamp(d, "UPDATE site_audit SET audited_at = :t, created_at = :t WHERE id = :id", "t", when, "id", v.id());
                            });
                        }
                        orgs.stamp(d, """
                                UPDATE site_placement p SET last_audit_at = (SELECT max(a.audited_at) FROM site_audit a JOIN site_audit_line l ON l.audit_id = a.id
                                                                             WHERE l.placement_id = p.id)
                                WHERE p.site_id = :s AND p.last_audit_at IS NOT NULL""", "s", site.id());
                    }
                }
            }
            // six months of cases, a month at a time
            LocalDate last = today.withDayOfMonth(1).minusMonths(1);
            for (int back = 5; back >= 0; back--) {
                LocalDate month = last.minusMonths(back);
                int b = back;
                List<RetailService.VolumeLine> lines = new ArrayList<>();
                for (List<Placed> list : byOutlet.values()) {
                    for (Placed p : list) {
                        if (month.isBefore(p.placedMonth()) || p.pattern() == 3) continue;
                        int min = p.minimum() == null ? 30 : p.minimum();
                        int cases = switch (p.pattern()) {
                            case 1 -> b >= 4 ? min + r.nextInt(Math.max(1, min / 2)) : Math.max(0, min - 4 - r.nextInt(Math.max(1, min / 2)));
                            case 2 -> b >= 3 ? Math.max(1, min / 2 + r.nextInt(Math.max(1, min / 2))) : 0;
                            default -> min + r.nextInt(Math.max(2, min)) + (b == 0 ? min / 4 : 0);
                        };
                        // the month just gone is not in for some of the outlets yet
                        if (b == 0 && (p.placement().hashCode() & 7) == 0) continue;
                        lines.add(new RetailService.VolumeLine(p.placement(), cases, null, null));
                    }
                }
                for (int from = 0; from < lines.size(); from += 400) {
                    List<RetailService.VolumeLine> part = lines.subList(from, Math.min(lines.size(), from + 400));
                    c.run("monthly cases", () -> retail.recordVolumes(new RetailService.VolumeIn(month, part)));
                }
            }
            // what came of some of the outlets: recoveries asked for (some overdue), assets back, two lost
            int i = 0;
            for (Map.Entry<UUID, List<Placed>> e : byOutlet.entrySet()) {
                int k = i++;
                if (e.getValue().isEmpty()) continue;
                Placed p = e.getValue().getFirst();
                if (k % 9 == 2) {
                    c.run("recovery asked", () -> sites.requestRecovery(p.placement(), new SiteService.RecoveryRequest(
                            k % 2 == 0 ? "Sales below the agreed minimum three months running" : "Outlet relocating; agreement ends",
                            today.plusDays(k % 4 == 0 ? -6 - k % 10 : 7 + k % 20))));
                } else if (k % 9 == 5) {
                    c.run("recovered", () -> {
                        sites.recover(p.placement(), new SiteService.Recover(SiteService.Outcome.RECOVERED, null, null, "Collected for servicing"));
                        orgs.stamp(d, "UPDATE site_placement SET closed_at = :t WHERE id = :id", "t", now.minusHours(2 + k % 20), "id", p.placement());
                    });
                } else if (k == 13 || k == 31) {
                    c.run("lost", () -> {
                        sites.recover(p.placement(), new SiteService.Recover(SiteService.Outcome.LOST, null, null,
                                "Outlet burgled; police report filed"));
                        orgs.stamp(d, "UPDATE site_placement SET closed_at = :t WHERE id = :id", "t", now.minusHours(6 + k % 30), "id", p.placement());
                    });
                }
            }
        });
        c.report();
    }

    private static BigDecimal dec(double v) {
        return BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP);
    }
}
