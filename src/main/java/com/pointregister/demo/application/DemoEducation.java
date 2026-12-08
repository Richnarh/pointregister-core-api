package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.education.application.LoanService;
import com.pointregister.education.application.PupilService;
import com.pointregister.education.application.TermService;
import com.pointregister.education.domain.PupilCharge;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The Education pilot's own features (Phase 9): last term (ended), this term and next; 60 pupils in JHS 1 to 3 at each
 * of two schools (two who left); pupil laptops (donor-funded), tablets (GES) and textbook sets (capitation grant and
 * PTA) with their copies, subject and class; last term's loans all back (a laptop lost and paid for, one damaged and
 * waived, one late and still owed, a mathematics book lost from a class set); this term's class sets lent to every
 * class, laptops to JHS 3 with two overdue; furniture and projectors of other funding sources for the funding report.
 * Once (when no pupil is recorded yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoEducation {
    private static final String[] FIRST = {"Kwame", "Ama", "Kofi", "Akosua", "Yaw", "Abena", "Kwesi", "Efua", "Kojo", "Adwoa", "Kwabena", "Afia",
            "Fiifi", "Esi", "Nana", "Akua", "Selorm", "Dzifa", "Elikem", "Mawuli", "Ibrahim", "Fatima", "Issah", "Hawa", "Nii", "Naa", "Kekeli", "Edem"};
    private static final String[] LAST = {"Mensah", "Owusu", "Boateng", "Asante", "Agyeman", "Osei", "Quaye", "Amoah", "Tetteh", "Addo", "Ansah",
            "Darko", "Appiah", "Sarpong", "Danso", "Bonsu", "Kuffour", "Nkansah", "Adjei", "Gyamfi", "Fosu", "Acheampong", "Yeboah", "Ofori"};
    private static final String[] ADULTS = {"Comfort", "Emmanuel", "Grace", "Samuel", "Joyce", "Isaac", "Mercy", "Daniel", "Gifty", "Francis",
            "Beatrice", "Stephen", "Vida", "Joseph", "Rita", "Kwaku", "Patience", "Ebenezer", "Agnes", "Seth", "Felicia", "Prosper", "Mabel"};
    private static final String[] CLASSES = {"JHS 1", "JHS 2", "JHS 3"};
    private static final String[] SUBJECTS = {"Mathematics", "English Language", "Integrated Science"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final PupilService pupils;
    private final LoanService loans;
    private final TermService terms;

    DemoEducation(DemoOrganisations orgs, AssetService assets, PupilService pupils, LoanService loans, TermService terms) {
        this.orgs = orgs;
        this.assets = assets;
        this.pupils = pupils;
        this.loans = loans;
        this.terms = terms;
    }

    /** A school's pupils by class, and what it can lend. */
    private static final class School {
        final UUID branch;
        final String prefix;
        final Map<String, List<UUID>> byClass = new LinkedHashMap<>();
        final List<UUID> laptops = new ArrayList<>();
        final Map<String, UUID> sets = new LinkedHashMap<>();

        School(UUID branch, String prefix) {
            this.branch = branch;
            this.prefix = prefix;
        }
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Education pilot)", "@education.pilot.test", 9000L + "EDUCATION".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "edu_pupil")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " education");
        LocalDate today = AppTime.today();
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("EDUCATION").forEach(x -> leaf.put(x.code(), x.id())));
        List<School> schools = new ArrayList<>();
        schools.add(new School(d.branch.get("head"), "LA"));
        if (d.branch.get("north") != null) schools.add(new School(d.branch.get("north"), "LN"));

        // ---- terms: last term ended three weeks before this one began; next term starts three weeks after this one ends
        LocalDate starts = today.minusDays(42);
        LocalDate ends = today.plusDays(49);
        LocalDate lastStarts = starts.minusDays(112);
        LocalDate lastEnds = starts.minusDays(21);
        int y = (lastStarts.getMonthValue() >= 9 ? lastStarts.getYear() : lastStarts.getYear() - 1);
        String year = y + "/" + String.format("%02d", (y + 1) % 100);
        Map<String, TermService.TermView> term = new HashMap<>();
        d.as("owner", () -> {
            c.run("term", () -> term.put("last", terms.create(new TermService.TermIn("Term 1 " + year, lastStarts, lastEnds, lastEnds,
                    "Laptops and textbooks back on the last day."))));
            c.run("term", () -> term.put("this", terms.create(new TermService.TermIn("Term 2 " + year, starts, ends, ends.minusDays(2),
                    "Return day two days before the term ends, for the end-of-term check."))));
            c.run("term", () -> term.put("next", terms.create(new TermService.TermIn("Term 3 " + year, ends.plusDays(21), ends.plusDays(105), null, null))));
        });
        if (term.size() < 3) {
            c.report();
            return;
        }

        // ---- pupils: 20 a class at each school
        d.as("owner", () -> {
            int n = 0;
            Set<String> used = new HashSet<>();
            for (School s : schools) {
                for (String cls : CLASSES) {
                    for (int i = 0; i < 20; i++) {
                        int k = n++;
                        // no two pupils of the pilot share a name; the guardian shares the pupil's family name
                        int j = k * 13;
                        while (!used.add(FIRST[j % FIRST.length] + " " + LAST[(j / FIRST.length + j * 5) % LAST.length])) j++;
                        String family = LAST[(j / FIRST.length + j * 5) % LAST.length];
                        String name = FIRST[j % FIRST.length] + " " + family;
                        String guardian = ADULTS[(k * 7 + 3) % ADULTS.length] + " " + family;
                        String number = s.prefix + "/" + (y - (cls.charAt(4) - '1')) % 100 + "/" + String.format("%04d", k + 1);
                        c.run("pupil", () -> s.byClass.computeIfAbsent(cls, x -> new ArrayList<>()).add(pupils.create(new PupilService.PupilIn(s.branch,
                                number, name, cls, guardian, "024 " + (3100000 + k * 137) % 10000000, null)).id()));
                    }
                }
            }
        });

        // ---- what the schools lend, and what each funding source paid for
        d.as("owner", () -> {
            for (School s : schools) {
                for (int i = 0; i < 15; i++) {
                    UUID id = add(c, leaf, s.branch, "COMPUTERS", "Pupil laptop " + s.prefix + "-" + (i + 1), 4200, lastStarts.minusMonths(3),
                            attrs("funding_source", "Donor", "donor_name", "Bright Futures Education Trust", "serial_number", "LT-" + s.prefix + (3300 + i),
                                    "brand", "Lenovo", "model", "100e Chromebook", "operating_system", "ChromeOS", "ram_gb", "4", "storage_gb", "32"));
                    if (id != null) s.laptops.add(id);
                }
                for (int i = 0; i < 6; i++) {
                    add(c, leaf, s.branch, "TABLETS", "Classroom tablet " + s.prefix + "-" + (i + 1), 1900, lastStarts.minusMonths(8),
                            attrs("funding_source", "Government (GES)", "serial_number", "TB-" + s.prefix + (5100 + i), "brand", "Samsung", "model", "Galaxy Tab A9",
                                    "operating_system", "Android"));
                }
                for (String cls : CLASSES) {
                    for (int j = 0; j < SUBJECTS.length; j++) {
                        boolean pta = j == 2;
                        UUID id = add(c, leaf, s.branch, "TEXTBOOKS", SUBJECTS[j] + " textbooks, " + cls + " (" + s.prefix + ")", 24 * 95,
                                lastStarts.minusMonths(2), attrs("funding_source", pta ? "PTA" : "Capitation grant", "volumes", "24", "subject", SUBJECTS[j],
                                        "class_level", cls));
                        if (id != null) s.sets.put(cls + "|" + SUBJECTS[j], id);
                    }
                }
                add(c, leaf, s.branch, "PROJECTORS", "Classroom projector " + s.prefix, 6500, today.minusMonths(14),
                        attrs("funding_source", "School funds", "brand", "Epson"));
                for (int i = 0; i < 4; i++) {
                    add(c, leaf, s.branch, "STUDENT_FURNITURE", "Dual desk set " + s.prefix + "-" + (i + 1) + " (10 desks)", 3800, today.minusMonths(20),
                            attrs("funding_source", i < 2 ? "PTA" : "Donor", "donor_name", i < 2 ? null : "Lakeside Old Students Association",
                                    "material", "Wood", "seats", "2"));
                }
            }
        });

        // ---- last term: JHS 3 laptops and the JHS 1 mathematics set, all back by the return day
        TermService.TermView last = term.get("last");
        d.as("owner", () -> {
            for (School s : schools) {
                List<UUID> jhs3 = s.byClass.getOrDefault("JHS 3", List.of());
                List<LoanService.LoanView> out = new ArrayList<>();
                for (int i = 0; i < Math.min(10, Math.min(jhs3.size(), s.laptops.size())); i++) {
                    int k = i;
                    c.run("loan (last term)", () -> out.addAll(loans.lend(new LoanService.LendIn(jhs3.get(k), last.id(), null, lastStarts.plusDays(5),
                            "Signed for by the guardian.", List.of(new LoanService.ItemIn(s.laptops.get(k), 1))))));
                }
                for (int i = 0; i < out.size(); i++) {
                    LoanService.LoanView l = out.get(i);
                    LoanService.ReturnIn back = switch (i) {
                        case 0 -> new LoanService.ReturnIn(l.version(), lastEnds.minusDays(1), 0, null, "Lost on the way home; reported to the police.",
                                new TermService.ChargeIn(PupilCharge.Kind.LOST, new BigDecimal("1500.00"), null, "Replacement share for a lost laptop"));
                        case 1 -> new LoanService.ReturnIn(l.version(), lastEnds, null, Asset.Condition.POOR, "Cracked screen.",
                                new TermService.ChargeIn(PupilCharge.Kind.DAMAGED, new BigDecimal("450.00"), null, "Screen replacement"));
                        case 2 -> new LoanService.ReturnIn(l.version(), lastEnds.plusDays(9), null, null, "Came back after the holiday began.",
                                new TermService.ChargeIn(PupilCharge.Kind.LATE, new BigDecimal("50.00"), null, "Returned 9 days late"));
                        default -> new LoanService.ReturnIn(l.version(), lastEnds, null, Asset.Condition.GOOD, null, null);
                    };
                    c.run("return (last term)", () -> loans.giveBack(l.id(), back));
                }
                UUID maths = s.sets.get("JHS 1|Mathematics");
                if (maths != null && s.byClass.containsKey("JHS 1")) {
                    c.run("class set (last term)", () -> {
                        LoanService.ClassLendResult r = loans.lendToClass(new LoanService.ClassLendIn(s.branch, "JHS 1", maths, last.id(), null,
                                lastStarts.plusDays(3), null));
                        List<LoanService.BulkItem> items = new ArrayList<>();
                        for (int i = 1; i < r.loans().size(); i++) items.add(new LoanService.BulkItem(r.loans().get(i).id(), r.loans().get(i).version(), null, null));
                        loans.giveBackMany(new LoanService.BulkReturnIn(lastEnds, items));
                        LoanService.LoanView lost = r.loans().getFirst();
                        loans.giveBack(lost.id(), new LoanService.ReturnIn(lost.version(), lastEnds, 0, null, "Book lost.",
                                new TermService.ChargeIn(PupilCharge.Kind.LOST, new BigDecimal("95.00"), null, "Lost mathematics textbook")));
                    });
                }
            }
        });

        // ---- last term's charges: the lost laptop paid, the damage waived, the late return still owed
        d.as("owner", () -> c.run("charges settled", () -> {
            TermService.ChargeList list = terms.charges(PupilCharge.Status.OPEN, null, last.id(), null, null, null,
                    org.springframework.data.domain.PageRequest.of(0, 100));
            int n = 0;
            for (TermService.ChargeView ch : list.charges().pageResult()) {
                if (ch.kind() == PupilCharge.Kind.LOST && ch.assetName() != null && ch.assetName().startsWith("Pupil laptop")) {
                    terms.pay(ch.id(), new TermService.PayIn(ch.version(), lastEnds.plusDays(14 + n++), "RCT-" + (2041 + n)));
                } else if (ch.kind() == PupilCharge.Kind.DAMAGED) {
                    terms.waive(ch.id(), new TermService.WaiveIn(ch.version(), "The cover was faulty: the supplier replaced the screen."));
                }
            }
        }));

        // ---- this term: each class's mathematics and English sets; JHS 3 laptops, two overdue after their own early return day
        TermService.TermView now = term.get("this");
        d.as("owner", () -> {
            for (School s : schools) {
                for (String cls : CLASSES) {
                    for (String subject : List.of("Mathematics", "English Language")) {
                        UUID set = s.sets.get(cls + "|" + subject);
                        if (set == null) continue;
                        c.run("class set (this term)", () -> loans.lendToClass(new LoanService.ClassLendIn(s.branch, cls, set, now.id(), null,
                                starts.plusDays(2), null)));
                    }
                }
                List<UUID> jhs3 = s.byClass.getOrDefault("JHS 3", List.of());
                List<UUID> free = s.laptops.subList(1, s.laptops.size());
                for (int i = 0; i < Math.min(8, Math.min(jhs3.size(), free.size())); i++) {
                    int k = i;
                    LocalDate due = k < 2 ? today.minusDays(4 + k) : null;
                    c.run("loan (this term)", () -> loans.lend(new LoanService.LendIn(jhs3.get(10 + k < jhs3.size() ? 10 + k : k), now.id(), due,
                            starts.plusDays(4), due == null ? null : "For the mock exams only.", List.of(new LoanService.ItemIn(free.get(k), 1)))));
                }
            }
        });

        // ---- two pupils left (nothing out), and a charge of its own
        d.as("owner", () -> {
            School s = schools.getFirst();
            List<UUID> jhs2 = s.byClass.getOrDefault("JHS 2", List.of());
            if (!jhs2.isEmpty()) {
                UUID p = jhs2.getLast();
                c.run("charge (other)", () -> terms.create(new TermService.NewChargeIn(p, null, PupilCharge.Kind.OTHER, new BigDecimal("120.00"), "GHS",
                        "Broken classroom chair")));
            }
            for (School x : schools) {
                List<UUID> jhs1 = x.byClass.getOrDefault("JHS 1", List.of());
                if (jhs1.isEmpty()) continue;
                UUID p = jhs1.getLast();
                c.run("pupil left", () -> {
                    // their copies of this term's sets come back first
                    for (LoanService.LoanView l : loans.list(com.pointregister.education.domain.PupilLoan.Status.OUT, p, null, null, null, false, null, null,
                            null, org.springframework.data.domain.PageRequest.of(0, 50)).loans().pageResult()) {
                        loans.giveBack(l.id(), new LoanService.ReturnIn(l.version(), today.minusDays(3), null, null, "Transferred to another school.", null));
                    }
                    PupilService.PupilView v = pupils.get(p);
                    pupils.leave(p, new PupilService.LeaveIn(v.version(), today.minusDays(3)));
                });
            }
        });
        c.report();
    }

    /** An asset of the school, bought on the day given. */
    private UUID add(DemoVolume.Counter c, Map<String, UUID> leaf, UUID branch, String category, String name, long cost, LocalDate on, ObjectNode a) {
        UUID cat = leaf.get(category);
        if (cat == null) return null;
        UUID[] id = new UUID[1];
        c.run(category.toLowerCase(Locale.ROOT).replace('_', ' '), () -> id[0] = assets.create(new AssetService.NewAsset(cat, branch, null, null, null, null,
                name, null, Asset.Status.IN_USE, Asset.Condition.NEW, Asset.Condition.GOOD, on, BigDecimal.valueOf(cost), "GHS", "Lakeside School Supplies",
                "INV-EDU-" + Math.abs(name.hashCode() % 99999), on, 48, a)).id());
        return id[0];
    }

    private static ObjectNode attrs(String... kv) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] == null) continue;
            // the template's whole-number fields (memory, storage, copies, seats) are numbers
            if (kv[i + 1].matches("[0-9]{1,9}")) o.put(kv[i], Integer.parseInt(kv[i + 1]));
            else o.put(kv[i], kv[i + 1]);
        }
        return o;
    }
}
