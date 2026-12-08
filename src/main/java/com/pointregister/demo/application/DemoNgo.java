package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.factory.CrudService;
import com.pointregister.ngo.application.DonorApprovalService;
import com.pointregister.ngo.application.GrantService;
import com.pointregister.ngo.application.HandoverService;
import com.pointregister.ngo.domain.DonorApproval;
import com.pointregister.ngo.domain.DonorGrant;
import com.pointregister.ngo.domain.ProjectHandover;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The NGO pilot's own features (Phase 9): four donors and six grants (one closed, one ended, one ending soon, the
 * others running) in US dollars, Swiss francs and cedis; the assets each paid for (boreholes and solar pumps for
 * communities, field vehicles and motorbikes, water test kits, laptops and tablets, clinic kits, office furniture), a
 * few only part-funded; the pilot's general stock spread over the running grants; the donor's approvals (approved and
 * used for a handover, approved and not yet used, refused, still awaited); a completed handover of an ended project's
 * boreholes to the district assembly and of a closed grant's office furniture to a partner, and a draft handover still
 * waiting for the donor. Once (when no donor is recorded yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoNgo {
    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final GrantService grants;
    private final DonorApprovalService approvals;
    private final HandoverService handovers;
    private final CrudService cs;

    DemoNgo(DemoOrganisations orgs, AssetService assets, GrantService grants, DonorApprovalService approvals, HandoverService handovers, CrudService cs) {
        this.orgs = orgs;
        this.assets = assets;
        this.grants = grants;
        this.approvals = approvals;
        this.handovers = handovers;
        this.cs = cs;
    }

    /** A grant of the demo and what it bought. */
    private record Grant(String key, String donor, String number, String project, String currency, long budget, LocalDate starts, LocalDate ends,
                         DonorGrant.TitleHolder holder, boolean needsApproval) {
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Ngo pilot)", "@ngo.pilot.test", 9000L + "NGO".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "donor")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " ngo");
        LocalDate today = AppTime.today();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("NGO").forEach(x -> leaf.put(x.code(), x.id())));
        List<UUID> branches = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) branches.add(d.branch.get(k));
        UUID head = branches.getFirst();
        UUID field = branches.size() > 1 ? branches.get(1) : head;

        // ---- donors and grants
        Map<String, UUID> donors = new LinkedHashMap<>();
        d.as("owner", () -> {
            donor(c, donors, "Global Water Fund", "United Kingdom", "Harriet Moss", "grants@globalwater.example");
            donor(c, donors, "Northern Light Foundation", "United States", "Daniel Okafor", "programmes@northernlight.example");
            donor(c, donors, "Sahel Health Partnership", "Switzerland", "Lea Brunner", "lea.brunner@sahelhealth.example");
            donor(c, donors, "Kassena-Nankana Community Trust", "Ghana", "Ayamga Akolgo", "trust@kncommunity.example");
        });
        List<Grant> plan = List.of(
                new Grant("bongo", "Global Water Fund", "GWF-2023-011", "Clean water for Bongo", "USD", 180000, today.minusYears(3).withDayOfMonth(1),
                        today.minusMonths(2), DonorGrant.TitleHolder.GOVERNMENT, true),
                new Grant("builsa", "Global Water Fund", "GWF-2025-014", "Boreholes for Builsa South", "USD", 240000, today.minusMonths(20).withDayOfMonth(1),
                        today.plusMonths(14), DonorGrant.TitleHolder.BENEFICIARY, true),
                new Grant("wash", "Northern Light Foundation", "NLF-2024-07", "School WASH programme", "USD", 95000, today.minusMonths(27).withDayOfMonth(1),
                        today.plusDays(45), DonorGrant.TitleHolder.ORGANISATION, true),
                new Grant("office", "Northern Light Foundation", "NLF-2022-02", "Bolgatanga office set-up", "USD", 60000, today.minusYears(5).withDayOfMonth(1),
                        today.minusYears(3), DonorGrant.TitleHolder.ORGANISATION, false),
                new Grant("clinics", "Sahel Health Partnership", "SHP-2025-03", "Mobile clinics for Talensi", "CHF", 150000,
                        today.minusMonths(23).withDayOfMonth(15), today.plusMonths(25), DonorGrant.TitleHolder.DONOR, true),
                new Grant("committees", "Kassena-Nankana Community Trust", "KNCT-2026-01", "Community water committees", "GHS", 900000,
                        today.minusMonths(10).withDayOfMonth(1), null, DonorGrant.TitleHolder.ORGANISATION, false));
        Map<String, GrantService.GrantView> made = new LinkedHashMap<>();
        d.as("owner", () -> {
            for (Grant g : plan) {
                c.run("grant", () -> made.put(g.key(), grants.createGrant(new GrantService.GrantIn(donors.get(g.donor()), g.number(), g.project(), g.currency(),
                        BigDecimal.valueOf(g.budget()), g.starts(), g.ends(), g.holder(), g.needsApproval(),
                        g.key().equals("office") ? "Closed out with the donor's final report." : null))));
            }
        });
        if (made.size() < plan.size()) {
            c.report();
            return;
        }
        Map<String, Grant> byKey = new HashMap<>();
        plan.forEach(g -> byKey.put(g.key(), g));

        // ---- what each grant bought
        Map<String, List<UUID>> bought = new HashMap<>();
        String[] bongo = {"Zorko", "Namoo", "Gowrie", "Vea", "Balungu", "Feo", "Adaboya", "Soe"};
        String[] builsa = {"Wiaga", "Fumbisi", "Kanjarga", "Sandema Kalijiisa", "Gbedema", "Kadema"};
        d.as("owner", () -> {
            for (int i = 0; i < bongo.length; i++) {
                add(c, bought, byKey.get("bongo"), leaf, field, "COMMUNITY_ASSETS", "Borehole, " + bongo[i], 9400 + i * 85,
                        attrs("beneficiary", bongo[i] + " community"), 2 + i);
            }
            for (int i = 0; i < 3; i++) {
                add(c, bought, byKey.get("bongo"), leaf, field, "FIELD_EQUIPMENT", "Solar pump " + (i + 1) + ", Bongo", 3100,
                        attrs("serial_number", "LRN-SP-" + (4410 + i), "beneficiary", bongo[i] + " community"), 6 + i);
            }
            for (int i = 0; i < builsa.length; i++) {
                add(c, bought, byKey.get("builsa"), leaf, field, "COMMUNITY_ASSETS", "Borehole, " + builsa[i], 10200 + i * 120,
                        attrs("beneficiary", builsa[i] + " community"), 3 + i * 2);
            }
            add(c, bought, byKey.get("builsa"), leaf, field, "VEHICLES", "Toyota Hilux double cab", 48500, attrs("registration_number", "UE 2140-25"), 1);
            for (int i = 0; i < 4; i++) {
                add(c, bought, byKey.get("builsa"), leaf, field, "VEHICLES", "Yamaha AG200 motorbike " + (i + 1), 4200,
                        attrs("registration_number", "M-25-UE " + (310 + i)), 2);
                add(c, bought, byKey.get("builsa"), leaf, field, "FIELD_EQUIPMENT", "Water quality test kit " + (i + 1), 1350,
                        attrs("serial_number", "WQ-" + (8800 + i)), 4);
            }
            for (int i = 0; i < 12; i++) {
                add(c, bought, byKey.get("wash"), leaf, i < 8 ? field : head, i < 8 ? "FIELD_EQUIPMENT" : "ICT",
                        i < 8 ? "Handwashing station " + (i + 1) : "Lenovo tablet " + (i - 7), i < 8 ? 640 : 380,
                        attrs("serial_number", (i < 8 ? "HW-" : "TAB-") + (5200 + i)), 3 + i);
            }
            add(c, bought, byKey.get("wash"), leaf, field, "VEHICLES", "Toyota Land Cruiser pick-up", 61000, attrs("registration_number", "UE 1876-24"), 1);
            for (int i = 0; i < 10; i++) {
                add(c, bought, byKey.get("office"), leaf, head, i < 6 ? "OFFICE_EQUIPMENT" : "ICT", i < 6 ? "Office desk and chair " + (i + 1)
                        : "HP laptop " + (i - 5), i < 6 ? 420 : 1150, attrs("serial_number", i < 6 ? null : "HP-" + (7000 + i)), 1);
            }
            for (int i = 0; i < 6; i++) {
                add(c, bought, byKey.get("clinics"), leaf, field, "MEDICAL_SUPPLIES", "Mobile clinic kit " + (i + 1), 5600,
                        attrs("serial_number", "MCK-" + (330 + i)), 2 + i);
            }
            add(c, bought, byKey.get("clinics"), leaf, field, "VEHICLES", "Toyota Land Cruiser ambulance", 72000, attrs("registration_number", "UE 2201-25"), 1);
            add(c, bought, byKey.get("clinics"), leaf, field, "MEDICAL_SUPPLIES", "Portable ultrasound", 14800, attrs("serial_number", "US-9912"), 3);
        });

        // ---- the links: all of each grant's purchases, a few part-funded; the pilot's general stock on the running grants
        d.as("owner", () -> {
            for (Grant g : plan) {
                List<UUID> ids = bought.getOrDefault(g.key(), List.of());
                if (ids.isEmpty()) continue;
                c.run("funded asset", () -> grants.link(made.get(g.key()).id(), new GrantService.LinkIn(ids, null, null, null, null)));
            }
            List<UUID> vehicles = bought.getOrDefault("builsa", List.of());
            if (!vehicles.isEmpty()) {
                // the pick-up was shared with the trust's own money
                UUID pickup = vehicles.get(builsa.length);
                c.run("part-funded asset", () -> {
                    GrantService.FundedAsset f = grants.funding(pickup);
                    grants.changeLink(f.linkId(), new GrantService.LinkChangeIn(f.version(), new BigDecimal("60"), null, null,
                            "40% from the trust's own funds", null));
                });
            }
            List<UUID> stock = cs.sql("""
                            SELECT a.id FROM asset a
                            WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.sector_code = 'NGO'
                              AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')
                              AND NOT EXISTS (SELECT 1 FROM donor_grant_asset l WHERE l.asset_id = a.id AND l.deleted_at IS NULL)
                            ORDER BY a.code""")
                    .param("org", d.org).list(r -> (UUID) r.get(0));
            String[] running = {"committees", "builsa", "clinics", "wash"};
            for (int k = 0; k < running.length; k++) {
                int from = k;
                List<UUID> share = new ArrayList<>();
                for (int i = from; i < stock.size(); i += running.length) share.add(stock.get(i));
                for (int i = 0; i < share.size(); i += 100) {
                    List<UUID> batch = share.subList(i, Math.min(share.size(), i + 100));
                    c.run("general stock on a grant", () -> grants.link(made.get(running[from]).id(), new GrantService.LinkIn(batch, null, null, null, null)));
                }
            }
        });

        // ---- the donor's approvals and the handovers
        d.as("owner", () -> {
            // the ended Bongo project: the donor approved handing the boreholes and pumps to the district assembly, and it was done
            List<UUID> bongoAssets = bought.getOrDefault("bongo", List.of());
            if (!bongoAssets.isEmpty()) {
                c.run("donor approval (approved)", () -> {
                    DonorApprovalService.ApprovalView a = approvals.request(new DonorApprovalService.RequestIn(made.get("bongo").id(),
                            DonorApproval.Purpose.HANDOVER, bongoAssets, today.minusDays(40), "End of project: hand the water points to Bongo District Assembly."));
                    approvals.decide(a.id(), new DonorApprovalService.DecisionIn(a.version(), DonorApprovalService.Outcome.APPROVED, "Harriet Moss",
                            today.minusDays(26), "GWF/GH/2025/118", "Approved with the condition that the assembly keeps the pumps serviced."));
                });
                c.run("handover (completed)", () -> {
                    HandoverService.HandoverView h = handovers.create(new HandoverService.HandoverIn(field, made.get("bongo").id(),
                            ProjectHandover.RecipientType.GOVERNMENT, "Bongo District Assembly", "District Water and Sanitation Team, 024 000 1180",
                            today.minusDays(20), "Handover at the close of the Clean water for Bongo project.",
                            bongoAssets.stream().map(id -> new HandoverService.ItemIn(id, "GOOD", null)).toList()));
                    handovers.complete(h.id(), new HandoverService.CompleteIn(h.version(), today.minusDays(18), "Hon. Alhassan Azure",
                            "District Chief Executive", "Martha Ayinbisa (DWST)", null));
                });
            }
            // the closed office grant needed no approval: its furniture went to a partner
            List<UUID> office = bought.getOrDefault("office", List.of());
            if (office.size() >= 6) {
                c.run("handover (completed)", () -> {
                    HandoverService.HandoverView h = handovers.create(new HandoverService.HandoverIn(head, made.get("office").id(),
                            ProjectHandover.RecipientType.PARTNER, "Bolgatanga Technical University, WASH unit", "wash@btu.example", null,
                            "Furniture no longer needed after the office move.",
                            office.subList(0, 6).stream().map(id -> new HandoverService.ItemIn(id, "FAIR", null)).toList()));
                    handovers.complete(h.id(), new HandoverService.CompleteIn(h.version(), today.minusMonths(7), "Dr. Esther Abugre", "Head of unit",
                            null, null));
                });
            }
            // the WASH programme's pick-up: the donor refused its sale
            List<UUID> wash = bought.getOrDefault("wash", List.of());
            if (!wash.isEmpty()) {
                UUID cruiser = wash.getLast();
                c.run("donor approval (refused)", () -> {
                    DonorApprovalService.ApprovalView a = approvals.request(new DonorApprovalService.RequestIn(made.get("wash").id(),
                            DonorApproval.Purpose.DISPOSAL, List.of(cruiser), today.minusDays(60), "Sell the pick-up before the programme ends."));
                    approvals.decide(a.id(), new DonorApprovalService.DecisionIn(a.version(), DonorApprovalService.Outcome.REFUSED, "Daniel Okafor",
                            today.minusDays(47), null, "Keep it for the follow-on programme."));
                });
                // two broken tablets: approved for disposal, not yet disposed of
                if (wash.size() >= 10) {
                    c.run("donor approval (approved)", () -> {
                        DonorApprovalService.ApprovalView a = approvals.request(new DonorApprovalService.RequestIn(made.get("wash").id(),
                                DonorApproval.Purpose.DISPOSAL, List.of(wash.get(8), wash.get(9)), today.minusDays(21), "Screens broken beyond repair."));
                        approvals.decide(a.id(), new DonorApprovalService.DecisionIn(a.version(), DonorApprovalService.Outcome.APPROVED, "Daniel Okafor",
                                today.minusDays(12), "NLF-GH-0457", null));
                    });
                }
            }
            // Builsa South: the first three boreholes are due to go to their communities, the donor not yet answered
            List<UUID> builsaAssets = bought.getOrDefault("builsa", List.of());
            if (builsaAssets.size() >= 3) {
                List<UUID> first = builsaAssets.subList(0, 3);
                c.run("donor approval (awaited)", () -> approvals.request(new DonorApprovalService.RequestIn(made.get("builsa").id(),
                        DonorApproval.Purpose.HANDOVER, first, today.minusDays(9), "Hand the first three boreholes to their water committees.")));
                c.run("handover (draft)", () -> handovers.create(new HandoverService.HandoverIn(field, made.get("builsa").id(),
                        ProjectHandover.RecipientType.COMMUNITY, "Wiaga, Fumbisi and Kanjarga water committees", "Builsa South District Assembly",
                        today.plusDays(30), "Waiting for the donor's approval.", first.stream().map(id -> new HandoverService.ItemIn(id, null, null)).toList())));
            }
        });

        // ---- the closed grant is closed
        d.as("owner", () -> c.run("closed grant", () -> {
            GrantService.GrantView g = grants.grant(made.get("office").id());
            grants.close(g.id(), new GrantService.VersionIn(g.version()));
        }));
        c.report();
    }

    private void donor(DemoVolume.Counter c, Map<String, UUID> donors, String name, String country, String contact, String email) {
        c.run("donor", () -> donors.put(name, grants.createDonor(new GrantService.DonorIn(name, country, contact, email, null, null)).id()));
    }

    /** An asset bought with the grant, during its period, in its currency, with the template's donor fields. */
    private void add(DemoVolume.Counter c, Map<String, List<UUID>> bought, Grant g, Map<String, UUID> leaf, UUID branch, String category, String name,
                     long cost, ObjectNode a, int monthsIn) {
        UUID cat = leaf.get(category);
        if (cat == null) return;
        c.run(category.toLowerCase(Locale.ROOT).replace('_', ' '), () -> {
            LocalDate day = g.starts().plusMonths(monthsIn).plusDays(Math.abs(name.hashCode()) % 20);
            LocalDate last = g.ends() != null && g.ends().isBefore(AppTime.today()) ? g.ends() : AppTime.today();
            LocalDate on = day.isAfter(last) ? last.minusDays(10) : day;
            a.put("donor", g.donor());
            a.put("grant_number", g.number());
            a.put("project_name", g.project());
            bought.computeIfAbsent(g.key(), x -> new ArrayList<>()).add(assets.create(new AssetService.NewAsset(cat, branch, null, null, null, null, name,
                    g.project(), Asset.Status.IN_USE, Asset.Condition.NEW, Asset.Condition.GOOD, on, BigDecimal.valueOf(cost), g.currency(),
                    "Savannah Supplies Ltd", "INV-NGO-" + Math.abs(name.hashCode() % 99999), on, 60, a)).id());
        });
    }

    private static ObjectNode attrs(String... kv) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) if (kv[i + 1] != null) o.put(kv[i], kv[i + 1]);
        return o;
    }
}
