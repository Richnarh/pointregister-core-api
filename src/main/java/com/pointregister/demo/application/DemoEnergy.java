package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.energy.application.CertificateService;
import com.pointregister.energy.application.EnergyRules;
import com.pointregister.energy.application.HseService;
import com.pointregister.factory.CrudService;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;

/**
 * The Energy pilot's own features (Phase 9): fuel stations at its three branches (dispensers, underground tanks),
 * LPG storage tanks, cylinders, generators, tankers, pipelines and firefighting equipment; their certificates (NPA
 * licences, EPA permits, GSA calibrations, pressure tests, fire certificates, insurance), some renewed with the old one
 * kept, some expiring or expired; two HSE checklists with rounds on the tanks (weekly, fortnightly, monthly) and four
 * months of their inspections, a few rounds left overdue; corrective actions from the failed items, most done, some
 * open and overdue; and a few raised on their own. Once (when no certificate is recorded yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoEnergy {
    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final CertificateService certificates;
    private final HseService hse;
    private final InspectionService inspections;
    private final CrudService cs;
    private final TransactionTemplate tx;

    DemoEnergy(DemoOrganisations orgs, AssetService assets, CertificateService certificates, HseService hse, InspectionService inspections,
               CrudService cs, PlatformTransactionManager transactions) {
        this.orgs = orgs;
        this.assets = assets;
        this.certificates = certificates;
        this.hse = hse;
        this.inspections = inspections;
        this.cs = cs;
        this.tx = new TransactionTemplate(transactions);
    }

    private record Item(String key, String label, String type, List<String> options, List<String> fail, String unit, String min, String max) {
        InspectionService.ItemIn in() {
            return new InspectionService.ItemIn(key, label, type, true, false, options, fail, unit, min == null ? null : new BigDecimal(min),
                    max == null ? null : new BigDecimal(max), false);
        }
    }

    private static final List<Item> FORECOURT = List.of(
            new Item("no_leaks", "No leaks or spills at the dispensers and fill points", "PASS_FAIL", null, null, null, null, null),
            new Item("extinguishers", "Fire extinguishers charged and tagged", "PASS_FAIL", null, null, null, null, null),
            new Item("earthing", "Earthing in place at the tanker bay", "PASS_FAIL", null, null, null, null, null),
            new Item("signs", "No-smoking and emergency signs in place", "CHECK", null, null, null, null, null),
            new Item("spill_kit", "Spill kit complete", "PASS_FAIL", null, null, null, null, null),
            new Item("vapour", "Vapour reading at the tank vents", "NUMBER", null, null, "% LEL", "0", "10"));
    private static final List<Item> LPG = List.of(
            new Item("valves", "Valves and hoses free of leaks (soap test)", "PASS_FAIL", null, null, null, null, null),
            new Item("pressure", "Vessel pressure", "NUMBER", null, null, "bar", "0", "15"),
            new Item("fence", "Fence, gate and lock in place", "PASS_FAIL", null, null, null, null, null),
            new Item("deluge", "Water deluge tested", "PASS_FAIL", null, null, null, null, null),
            new Item("ppe", "Signs and PPE in place", "CHECK", null, null, null, null, null));
    private static final String[] OWNERS = {"Selorm Agbeko (HSE officer)", "Dela Kpogo (station manager)", "Eyram Dzokoto (plant supervisor)"};

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Energy pilot)", "@energy.pilot.test", 9000L + "ENERGY".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "compliance_certificate")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " energy");
        Random r = d.random;
        LocalDate today = AppTime.today();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("ENERGY").forEach(x -> leaf.put(x.code(), x.id())));
        List<UUID> branches = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) branches.add(d.branch.get(k));
        String[] towns = {"Ho", "Kpando", "Aflao"};
        Map<String, List<UUID>> made = new HashMap<>();

        // ---- the assets
        d.as("owner", () -> {
            for (int b = 0; b < branches.size(); b++) {
                UUID branch = branches.get(b);
                String town = towns[b % towns.length];
                for (int i = 0; i < 4; i++) {
                    add(c, made, "DISPENSERS", leaf, branch, town + " pump " + (i + 1), attrs("manufacturer", "Tokheim", "serial_number",
                            "TQC-" + (b * 100 + 4100 + i)), 85000, 120);
                }
                for (int i = 0; i < 3; i++) {
                    add(c, made, "UNDERGROUND_TANKS", leaf, branch, town + " tank " + (i + 1) + (i == 2 ? " (diesel)" : " (petrol)"),
                            attrs("capacity", "45,000 litres", "serial_number", "UGT-" + (b * 10 + 300 + i)), 160000, 300);
                }
                for (int i = 0; i < 2; i++) {
                    add(c, made, "STORAGE_TANKS", leaf, branch, town + " LPG bullet " + (i + 1), attrs("capacity", i == 0 ? "50 tonnes" : "20 tonnes",
                            "manufacturer", "Chart Industries", "serial_number", "LPG-" + (b * 10 + 700 + i), "hazard_class", "Flammable gas"), 950000, 360);
                }
                add(c, made, "GENERATORS", leaf, branch, town + " standby genset", attrs("manufacturer", "Cummins", "capacity", b == 0 ? "500 kVA" : "150 kVA",
                        "serial_number", "CMN-" + (b + 8800), "hazard_class", "High voltage"), 420000, 180);
                add(c, made, "PIPELINES", leaf, branch, town + " LPG transfer line", attrs("serial_number", "PL-" + (b + 60), "hazard_class", "Pressure"),
                        120000, 300);
                for (int i = 0; i < 3; i++) {
                    add(c, made, "SAFETY_EQUIPMENT", leaf, branch, town + (i == 0 ? " foam trolley" : " 9 kg extinguisher " + i),
                            attrs("manufacturer", i == 0 ? "Angus Fire" : "Kidde", "serial_number", "FE-" + (b * 10 + i + 50)), i == 0 ? 18000 : 900, 60);
                }
            }
            for (int i = 0; i < 4; i++) {
                add(c, made, "TANKERS", leaf, branches.get(i % branches.size()), (i < 2 ? "LPG bobtail " : "Fuel tanker ") + (i + 1),
                        attrs("registration_number", "VR " + (2210 + i * 37) + "-2" + (i + 1), "serial_number", "VIN-" + (51000 + i)), 780000, 120);
            }
            for (int i = 0; i < 60; i++) {
                int k = i;
                add(c, made, "CYLINDERS", leaf, branches.get(k % branches.size()), (k % 3 == 0 ? "14.5 kg" : "12.5 kg") + " cylinder " + String.format("%03d", k + 1),
                        attrs("capacity", k % 3 == 0 ? "14.5 kg" : "12.5 kg", "serial_number", "CYL-" + (230000 + k * 17), "hazard_class", "Flammable gas",
                                "customer_site", k % 4 == 0 ? "Mawuli School kitchen, Ho" : null), 650, 120);
            }
        });

        // ---- certificates: some renewed with the old one kept, some expiring, some expired
        d.as("owner", () -> {
            int[] n = {0};
            certify(c, r, made.get("DISPENSERS"), EnergyRules.Kind.CALIBRATION, "Ghana Standards Authority", "GSA-CAL-", 6, n, today);
            certify(c, r, made.get("UNDERGROUND_TANKS"), EnergyRules.Kind.NPA_LICENCE, "National Petroleum Authority", "NPA/RO/", 12, n, today);
            certify(c, r, made.get("UNDERGROUND_TANKS"), EnergyRules.Kind.FIRE_CERTIFICATE, "Ghana National Fire Service", "GNFS-FC-", 12, n, today);
            certify(c, r, made.get("STORAGE_TANKS"), EnergyRules.Kind.PRESSURE_TEST, "Bureau Veritas Ghana", "BV-PT-", 24, n, today);
            certify(c, r, made.get("STORAGE_TANKS"), EnergyRules.Kind.EPA_PERMIT, "Environmental Protection Agency", "EPA-EP-", 12, n, today);
            certify(c, r, made.get("STORAGE_TANKS"), EnergyRules.Kind.NPA_LICENCE, "National Petroleum Authority", "NPA/LPG/", 12, n, today);
            certify(c, r, made.get("GENERATORS"), EnergyRules.Kind.EPA_PERMIT, "Environmental Protection Agency", "EPA-EP-", 12, n, today);
            certify(c, r, made.get("GENERATORS"), EnergyRules.Kind.INSURANCE, "Enterprise Insurance", "EIC-POL-", 12, n, today);
            certify(c, r, made.get("TANKERS"), EnergyRules.Kind.INSURANCE, "SIC Insurance", "SIC-MTR-", 12, n, today);
            certify(c, r, made.get("PIPELINES"), EnergyRules.Kind.PRESSURE_TEST, "Bureau Veritas Ghana", "BV-PT-", 24, n, today);
            certify(c, r, made.getOrDefault("CYLINDERS", List.of()).subList(0, Math.min(40, made.getOrDefault("CYLINDERS", List.of()).size())),
                    EnergyRules.Kind.PRESSURE_TEST, "Ghana Cylinder Manufacturing Company", "GCMC-RT-", 60, n, today);
            // a seal with no expiry on two pumps
            for (UUID pump : made.getOrDefault("DISPENSERS", List.of()).subList(0, Math.min(2, made.getOrDefault("DISPENSERS", List.of()).size()))) {
                c.run("certificate", () -> certificates.record(new CertificateService.RecordIn(pump, EnergyRules.Kind.OTHER, "Weights and measures seal",
                        "SEAL-" + (9000 + n[0]++), "Ghana Standards Authority", today.minusMonths(3), null, null)));
            }
        });

        // ---- HSE checklists, rounds and four months of inspections
        d.as("owner", () -> {
            UUID forecourt = template(c, "Forecourt HSE walk", FORECOURT);
            UUID lpg = template(c, "LPG storage HSE check", LPG);
            if (forecourt == null || lpg == null) return;
            List<UUID> tanks = made.getOrDefault("UNDERGROUND_TANKS", List.of());
            List<UUID> bullets = made.getOrDefault("STORAGE_TANKS", List.of());
            LocalDate start = today.minusDays(120);
            int k = 0;
            for (int i = 0; i < tanks.size(); i += 3) round(d, c, r, tanks.get(i), forecourt, FORECOURT, 30, start, k++ % 3 == 2, today);
            for (int i = 0; i < bullets.size(); i++) round(d, c, r, bullets.get(i), lpg, LPG, i % 2 == 0 ? 7 : 14, start, k++ % 4 == 3, today);
            // actions raised on their own
            String[][] own = {{"Replace the faded no-smoking signs at the forecourt", "LOW"}, {"Repair the cracked bund wall at the LPG bullets", "HIGH"},
                    {"Train the night attendants on the emergency shutdown", "MEDIUM"}, {"Fix the leaking diesel nozzle on pump 3", "CRITICAL"}};
            for (int i = 0; i < own.length; i++) {
                int j = i;
                UUID branch = branches.get(j % branches.size());
                c.run("corrective action", () -> hse.createAction(new HseService.ActionIn(null, null, branch, own[j][0], EnergyRules.Severity.valueOf(own[j][1]),
                        null, OWNERS[j % OWNERS.length], j == 3 ? today.minusDays(2) : null, null)));
            }
        });
        c.report();
    }

    private void add(DemoVolume.Counter c, Map<String, List<UUID>> made, String category, Map<String, UUID> leaf, UUID branch, String name, ObjectNode a,
                     long cost, int life) {
        UUID cat = leaf.get(category);
        if (cat == null) return;
        c.run(category.toLowerCase(Locale.ROOT).replace('_', ' '), () -> {
            LocalDate bought = AppTime.today().minusMonths(14 + Math.abs(name.hashCode()) % 60);
            made.computeIfAbsent(category, x -> new ArrayList<>()).add(assets.create(new AssetService.NewAsset(cat, branch, null, null, null, null, name,
                    "Energy estate", Asset.Status.IN_USE, Asset.Condition.GOOD, Asset.Condition.GOOD, bought, BigDecimal.valueOf(cost), "GHS",
                    "Volta Energy Supplies", "INV-NRG-" + Math.abs(name.hashCode() % 9999), bought, life, a)).id());
        });
    }

    /**
     * A certificate of each asset, valid for {@code months}: a third renewed (the old one, issued a term before, kept as
     * replaced), and the issue dates spread so some expire within 60 days and a few have expired.
     */
    private void certify(DemoVolume.Counter c, Random r, List<UUID> ids, EnergyRules.Kind kind, String issuer, String prefix, int months, int[] n,
                         LocalDate today) {
        if (ids == null) return;
        for (int i = 0; i < ids.size(); i++) {
            UUID asset = ids.get(i);
            int k = n[0]++;
            // most issued within the term; one in seven past it (expired), one in five near its end (expiring)
            LocalDate issued = k % 7 == 3 ? today.minusMonths(months).minusDays(5 + r.nextInt(40))
                    : k % 5 == 1 ? today.minusMonths(months).plusDays(5 + r.nextInt(40)) : today.minusDays(r.nextInt(Math.max(1, months * 30 - 70)));
            c.run("certificate", () -> {
                if (k % 3 == 0) {
                    LocalDate before = issued.minusMonths(months);
                    certificates.record(new CertificateService.RecordIn(asset, kind, null, prefix + (before.getYear()) + "-" + (1000 + k), issuer, before,
                            before.plusMonths(months), null));
                }
                certificates.record(new CertificateService.RecordIn(asset, kind, null, prefix + issued.getYear() + "-" + (5000 + k), issuer, issued,
                        issued.plusMonths(months), k % 9 == 4 ? "Copy filed at the head office" : null));
            });
        }
    }

    private UUID template(DemoVolume.Counter c, String name, List<Item> items) {
        UUID[] id = {null};
        c.run("HSE checklist", () -> id[0] = inspections.createTemplate(new InspectionService.TemplateIn(null, name, "HSE", "ENERGY", null,
                items.stream().map(Item::in).toList(), true, null)).id());
        return id[0];
    }

    /**
     * A round from {@code start} and its inspections every interval (a day or two late at times) up to today, or stopping
     * a few intervals early when {@code lapsed} (so it shows overdue); about one in eight answers fails, and each failure
     * raises its action (most done since, the recent ones open).
     */
    private void round(DemoContext d, DemoVolume.Counter c, Random r, UUID asset, UUID template, List<Item> items, int every, LocalDate start,
                       boolean lapsed, LocalDate today) {
        HseService.RoundView[] round = {null};
        c.run("HSE round", () -> round[0] = hse.createRound(new HseService.RoundIn(asset, null, template, null, every, start, null)));
        if (round[0] == null) return;
        LocalDate stop = lapsed ? today.minusDays(every * 2L + 3) : today.minusDays(r.nextInt(Math.max(1, every / 2)));
        for (LocalDate on = start; !on.isAfter(stop); on = on.plusDays(every + (r.nextInt(5) == 0 ? 1 + r.nextInt(2) : 0))) {
            LocalDate day = on;
            c.run("HSE inspection", () -> {
                InspectionService.InspectionView v = hse.start(round[0].id());
                List<InspectionService.AnswerIn> answers = new ArrayList<>();
                for (Item item : items) {
                    boolean fail = r.nextInt(8) == 0;
                    String value = switch (item.type()) {
                        case "CHECK" -> fail ? "false" : "true";
                        case "NUMBER" -> fail ? String.valueOf(Integer.parseInt(item.max()) + 2 + r.nextInt(4)) : String.valueOf(1 + r.nextInt(Integer.parseInt(item.max()) - 1));
                        default -> fail ? "FAIL" : "PASS";
                    };
                    answers.add(new InspectionService.AnswerIn(item.key(), value, fail ? "Found on the " + day : null, null));
                }
                v = inspections.answer(v.id(), new InspectionService.Answers(answers));
                inspections.complete(v.id(), new InspectionService.Complete(v.version(), null, null, null));
                OffsetDateTime at = day.atTime(9 + r.nextInt(6), r.nextInt(60)).atOffset(ZoneOffset.UTC);
                // never in the future: today's inspection is stamped an hour or more ago
                OffsetDateTime latest = AppTime.now().minusMinutes(60 + 40);
                OffsetDateTime when = at.isAfter(latest) ? latest : at;
                stamp(d, "UPDATE inspection SET started_at = :s, created_at = :s, completed_at = :e WHERE id = :id", "s", when, "e", when.plusMinutes(35),
                        "id", v.id());
                stamp(d, "UPDATE inspection_answer SET answered_at = :t WHERE inspection_id = :id", "t", when.plusMinutes(20), "id", v.id());
                List<HseService.ActionView> raised = hse.fromInspection(v.id(), new HseService.FromInspectionIn(null, null,
                        OWNERS[Math.abs(day.hashCode()) % OWNERS.length], day.plusDays(7)));
                // done within the week unless recent; a few left open past their date
                boolean old = day.isBefore(today.minusDays(21));
                for (HseService.ActionView a : raised) {
                    if (old && r.nextInt(6) != 0) {
                        hse.close(a.id(), new HseService.CloseIn(a.version(), HseService.Outcome.DONE, "Put right and checked"));
                        OffsetDateTime closed = when.plusDays(1 + r.nextInt(6));
                        stamp(d, "UPDATE hse_action SET created_at = :c, closed_at = :d WHERE id = :id", "c", when.plusMinutes(40), "d", closed, "id", a.id());
                    } else {
                        stamp(d, "UPDATE hse_action SET created_at = :c WHERE id = :id", "c", when.plusMinutes(40), "id", a.id());
                    }
                }
            });
        }
    }

    private void stamp(DemoContext d, String sql, Object... params) {
        system(d, () -> {
            var q = cs.sql(sql);
            for (int i = 0; i < params.length; i += 2) q = q.param((String) params[i], params[i + 1]);
            return q.update();
        });
    }

    private <T> T system(DemoContext d, Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return work.get();
        }));
    }

    private static ObjectNode attrs(String... kv) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) if (kv[i + 1] != null) o.put(kv[i], kv[i + 1]);
        return o;
    }
}
