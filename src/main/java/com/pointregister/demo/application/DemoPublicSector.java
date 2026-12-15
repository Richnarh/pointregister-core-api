package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.publicsector.application.PublicSectorService;
import com.pointregister.publicsector.domain.BoardSurveyItem;
import com.pointregister.publicsector.domain.EmbossingCheck;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The Public Sector pilot's own features (Phase 9): an assembly's register in the PFM Act's classes with funding sources
 * and embossed numbers (its pilot assets classed, and more of each class: GV vehicles, land and buildings, roads and
 * markets, furniture and equipment); GV vehicles with their plates (one plate on two vehicles, insurance and
 * roadworthy lapsed on a few); rounds of embossing checks (most matching, some mismatched, illegible or missing, some
 * over a year old); last year's board of survey approved with its disposals raised, and this year's under way. Once
 * (when it has no board of survey yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoPublicSector {
    private static final String[] FUNDING = {"GoG", "IGF", "DACF", "Donor", "GoG", "IGF"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final PublicSectorService ps;
    private final DemoFinance finance;

    DemoPublicSector(DemoOrganisations orgs, AssetService assets, PublicSectorService ps, DemoFinance finance) {
        this.finance = finance;
        this.orgs = orgs;
        this.assets = assets;
        this.ps = ps;
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Public sector pilot)", "@public-sector.pilot.test", 9000L + "PUBLIC_SECTOR".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "ps_board_survey")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " public sector");
        Random r = d.random;
        Map<UUID, String> codeOf = new HashMap<>();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("PUBLIC_SECTOR").forEach(x -> {
            codeOf.put(x.id(), x.code());
            leaf.put(x.code(), x.id());
        }));
        List<UUID> branches = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) branches.add(d.branch.get(k));
        List<UUID> all = new ArrayList<>();
        List<String> embossed = new ArrayList<>();
        d.as("owner", () -> {
            // the pilot's own assets: classed, funded, embossed
            // those still on the register (the pilot's activity has sold or written off a few)
            List<AssetService.AssetView> pilot = d.live(d.created.stream().filter(a -> "PUBLIC_SECTOR".equals(a.sectorCode())).toList(),
                    a -> a.status() != Asset.Status.DISPOSED && a.status() != Asset.Status.TRANSFERRED_OUT, Integer.MAX_VALUE);
            for (int i = 0; i < pilot.size(); i++) {
                AssetService.AssetView a = pilot.get(i);
                int k = i;
                String code = codeOf.getOrDefault(a.categoryId(), "OFFICE_EQUIPMENT");
                c.run("classed asset", () -> {
                    AssetService.AssetView now = assets.get(a.id());
                    ObjectNode attrs = now.attributes() == null ? JsonNodeFactory.instance.objectNode() : ((ObjectNode) now.attributes()).deepCopy();
                    attrs.put("pfm_class", pfmClass(code, k));
                    attrs.put("funding_source", FUNDING[k % FUNDING.length]);
                    String number = embossedNumber(code, a.acquisitionDate(), k);
                    attrs.put("embossed_number", number);
                    attrs.remove("embossing_checked_on");
                    if ("VEHICLES".equals(code)) {
                        attrs.put("gv_plate", "GV " + (2100 + k) + "-" + (18 + k % 7));
                        attrs.put("chassis_number", "JTMHV0" + (4000000 + k * 97));
                    }
                    assets.update(a.id(), new AssetService.AssetChange(now.version(), null, null, null, null, null, null, null, null, null, null,
                            null, null, null, null, null, null, attrs, null));
                    all.add(a.id());
                    embossed.add(number);
                });
            }
            // more of each class
            String[][] more = {{"VEHICLES", "Toyota Hilux double cabin", "14", "380000", "96"}, {"VEHICLES", "Nissan Patrol", "4", "620000", "96"},
                    {"VEHICLES", "Yamaha motorbike (revenue collectors)", "8", "28000", "48"},
                    {"LAND", "Assembly land", "4", "900000", "0"}, {"OFFICE_BUILDINGS", "Office block", "3", "4500000", "600"},
                    {"RESIDENTIAL", "Staff bungalow", "5", "1200000", "600"}, {"ROADS_BRIDGES", "Feeder road", "4", "3200000", "240"},
                    {"MARKETS_FACILITIES", "Market stalls block", "3", "850000", "300"}, {"WATER_SANITATION", "Borehole with pump", "6", "95000", "180"},
                    {"PLANT_MACHINERY", "Refuse truck", "2", "780000", "120"}, {"OFFICE_EQUIPMENT", "Desktop computer", "30", "7800", "48"},
                    {"OFFICE_EQUIPMENT", "Photocopier", "6", "24000", "60"}, {"FURNITURE", "Office desk", "40", "3200", "120"},
                    {"FURNITURE", "Conference chair", "60", "900", "120"}};
            int k = 0;
            for (String[] m : more) {
                UUID cat = leaf.get(m[0]);
                if (cat == null) continue;
                for (int i = 0; i < Integer.parseInt(m[2]); i++) {
                    int n = k++;
                    int life = Integer.parseInt(m[4]);
                    LocalDate bought = AppTime.today().minusMonths(3 + r.nextInt(84));
                    ObjectNode attrs = JsonNodeFactory.instance.objectNode();
                    attrs.put("pfm_class", pfmClass(m[0], n));
                    attrs.put("funding_source", FUNDING[n % FUNDING.length]);
                    String number = embossedNumber(m[0], bought, 500 + n);
                    if (!m[0].equals("LAND") && !m[0].equals("ROADS_BRIDGES")) attrs.put("embossed_number", number);
                    if (m[0].equals("VEHICLES")) {
                        // one plate on two vehicles; insurance and roadworthy lapsed on a few
                        attrs.put("gv_plate", n == 3 ? "GV 3100-19" : "GV " + (3100 + n) + "-" + (19 + n % 6));
                        attrs.put("chassis_number", "MR0FB8CD" + (5000000 + (n == 5 ? 1 : n) * 31));
                        attrs.put("insurance_expiry", AppTime.today().plusDays(n % 5 == 2 ? -20 : 90 + n * 7).toString());
                        attrs.put("roadworthy_expiry", AppTime.today().plusDays(n % 7 == 4 ? -45 : 60 + n * 5).toString());
                    }
                    if (m[0].equals("LAND")) {
                        attrs.put("land_title_number", "LC/VR/" + (2000 + n));
                        attrs.put("gazette_reference", "EI " + (100 + n) + " of " + (1990 + n));
                        attrs.put("site_area_acres", 2 + n);
                    }
                    if (m[0].equals("OFFICE_BUILDINGS") || m[0].equals("RESIDENTIAL")) attrs.put("land_title_number", "LC/VR/" + (3000 + n));
                    if (m[0].startsWith("ROADS") || m[0].startsWith("MARKETS") || m[0].startsWith("WATER")) attrs.put("project_reference", "DACF/P/" + (700 + n));
                    UUID branch = branches.get(n % branches.size());
                    String name = m[1] + " " + (i + 1);
                    c.run("register", () -> {
                        UUID id = assets.create(new AssetService.NewAsset(cat, branch, null, null, null, null, name, "Assembly asset", Asset.Status.IN_USE,
                                Asset.Condition.GOOD, n % 9 == 0 ? Asset.Condition.POOR : Asset.Condition.GOOD, bought,
                                new BigDecimal(m[3]), "GHS", "Government Supplies Ltd", "LPO-" + (9000 + n), bought, life == 0 ? null : life, attrs)).id();
                        all.add(id);
                        embossed.add(attrs.has("embossed_number") ? attrs.get("embossed_number").asString() : null);
                    });
                }
            }
        });
        // the books: depreciation and book values on the register
        finance.pilotBooks(d, "PUBLIC_SECTOR");
        // embossing checks: last year's round on half, this year's on a third; most match
        d.as("manager", () -> {
            for (int round = 0; round < 2; round++) {
                LocalDate on = round == 0 ? AppTime.today().minusMonths(14) : AppTime.today().minusDays(20);
                List<PublicSectorService.CheckIn> checks = new ArrayList<>();
                for (int i = 0; i < all.size(); i++) {
                    if (embossed.get(i) == null || (round == 0 ? i % 2 != 0 : i % 3 != 0)) continue;
                    int k = i;
                    String seen = embossed.get(i);
                    if (round == 1 && k % 17 == 0) checks.add(new PublicSectorService.CheckIn(all.get(k), seen.replace("/0", "/1"), null, "Different number"));
                    else if (round == 1 && k % 23 == 0) checks.add(new PublicSectorService.CheckIn(all.get(k), null, EmbossingCheck.Result.ILLEGIBLE, "Paint worn"));
                    else if (round == 1 && k % 29 == 0) checks.add(new PublicSectorService.CheckIn(all.get(k), null, EmbossingCheck.Result.MISSING, null));
                    else checks.add(new PublicSectorService.CheckIn(all.get(k), seen, null, null));
                }
                for (int from = 0; from < checks.size(); from += 400) {
                    List<PublicSectorService.CheckIn> batch = checks.subList(from, Math.min(from + 400, checks.size()));
                    c.run("embossing round", () -> ps.recordChecks(new PublicSectorService.Checks(on, "Asset management unit", List.copyOf(batch))));
                }
            }
        });
        // last year's board, approved with its disposals; this year's under way
        UUID head = d.branch.get("head");
        if (head == null || all.isEmpty()) {
            c.report();
            return;
        }
        List<UUID> boardAssets = all.subList(0, Math.min(30, all.size()));
        String[] survey = new String[1];
        d.as("manager", () -> c.run("board of survey", () -> {
            var s = ps.createSurvey(new PublicSectorService.SurveyIn(null, "Annual board of survey " + (AppTime.today().getYear() - 1), head,
                    AppTime.today().minusMonths(11), "Mr. Kwame Asare (Municipal Coordinating Director)",
                    List.of("Mrs. Esi Boateng (Finance Officer)", "Mr. Yaw Mensah (Works Engineer)", "Ms. Akosua Dede (Internal Auditor)"),
                    List.copyOf(boardAssets), false, null, "Mr. Yaw Mensah (Works Engineer)", "Mrs. Esi Boateng (Finance Officer)"));
            survey[0] = s.survey().id().toString();
            for (var i : s.items()) {
                int k = boardAssets.indexOf(i.assetId());
                BoardSurveyItem.Finding f = k % 10 == 3 ? BoardSurveyItem.Finding.UNSERVICEABLE : k % 10 == 6 ? BoardSurveyItem.Finding.OBSOLETE
                        : k % 15 == 9 ? BoardSurveyItem.Finding.MISSING : k % 7 == 2 ? BoardSurveyItem.Finding.REPAIRABLE : BoardSurveyItem.Finding.SERVICEABLE;
                // the cause of each state, and a market value for what may be sold (Form SMM10)
                BoardSurveyItem.Cause cause = switch (f) {
                    case SERVICEABLE -> null;
                    case MISSING -> BoardSurveyItem.Cause.THEFT_OR_LOSS;
                    case OBSOLETE -> BoardSurveyItem.Cause.OBSOLESCENCE;
                    default -> k % 4 == 1 ? BoardSurveyItem.Cause.ACCIDENT : BoardSurveyItem.Cause.FAIR_WEAR_AND_TEAR;
                };
                BigDecimal estimate = f == BoardSurveyItem.Finding.SERVICEABLE || f == BoardSurveyItem.Finding.MISSING ? null
                        : BigDecimal.valueOf(300L + 45L * k);
                ps.recordFinding(s.survey().id(), i.id(), new PublicSectorService.ItemIn(i.version(), f, null,
                        f == BoardSurveyItem.Finding.MISSING ? null : f == BoardSurveyItem.Finding.SERVICEABLE ? "GOOD" : "POOR", null, null,
                        cause, estimate));
            }
            long v = ps.survey(s.survey().id()).survey().version();
            ps.submit(s.survey().id(), new PublicSectorService.SurveyIn(v, null, null, null, null, null, null, null,
                    "Most assets serviceable; unserviceable and obsolete items to auction or scrap; missing items to be written off after inquiry",
                    null, null));
        }));
        if (survey[0] != null) {
            d.as("admin", () -> c.run("board approved", () -> {
                UUID id = UUID.fromString(survey[0]);
                ps.approve(id, new PublicSectorService.SurveyIn(ps.survey(id).survey().version(), null, null, null, null, null, null, null, null,
                        null, null));
            }));
        }
        d.as("manager", () -> c.run("board of survey", () -> {
            List<UUID> current = all.subList(Math.max(0, all.size() - 40), all.size());
            var s = ps.createSurvey(new PublicSectorService.SurveyIn(null, "Annual board of survey " + AppTime.today().getYear(), head,
                    AppTime.today().minusDays(6), "Mr. Kwame Asare (Municipal Coordinating Director)",
                    List.of("Mrs. Esi Boateng (Finance Officer)", "Mr. Kofi Owusu (Procurement)", "Mr. Yaw Mensah (Works Engineer)"),
                    List.copyOf(current), false, null, "Mr. Yaw Mensah (Works Engineer)", null));
            int n = 0;
            for (var i : s.items()) {
                if (n++ % 2 == 1) continue;
                ps.recordFinding(s.survey().id(), i.id(), new PublicSectorService.ItemIn(i.version(), BoardSurveyItem.Finding.SERVICEABLE, null, "GOOD", null, null,
                        null, null));
            }
        }));
        c.report();
    }

    private static String pfmClass(String code, int k) {
        return switch (code) {
            case "LAND" -> "Land";
            case "OFFICE_BUILDINGS", "RESIDENTIAL" -> "Buildings";
            case "ROADS_BRIDGES", "WATER_SANITATION", "MARKETS_FACILITIES" -> "Infrastructure";
            case "VEHICLES" -> "Transport equipment";
            case "PLANT_MACHINERY" -> "Plant and machinery";
            case "OFFICE_EQUIPMENT" -> k % 3 == 0 ? "Office equipment" : "ICT equipment";
            default -> "Furniture and fittings";
        };
    }

    private static String embossedNumber(String code, LocalDate acquired, int k) {
        String c = switch (code) {
            case "VEHICLES" -> "TR";
            case "OFFICE_EQUIPMENT" -> "IT";
            case "FURNITURE" -> "FF";
            case "PLANT_MACHINERY" -> "PM";
            case "OFFICE_BUILDINGS", "RESIDENTIAL" -> "BD";
            default -> "IN";
        };
        return "HMA/" + c + "/" + (acquired == null ? 2020 : acquired.getYear()) + "/" + String.format(Locale.ROOT, "%03d", k + 1);
    }
}
