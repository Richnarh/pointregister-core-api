package com.pointregister.demo.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.business.application.ClearanceService;
import com.pointregister.business.application.InsuranceService;
import com.pointregister.business.application.RequestService;
import com.pointregister.business.domain.ClearanceItem;
import com.pointregister.business.domain.EquipmentRequest;
import com.pointregister.business.domain.InsuranceClaim;
import com.pointregister.business.domain.InsurancePolicy;
import com.pointregister.business.domain.LeaverClearance;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The General Business pack on Ridgeview Group (Phase 9): store stock (laptops, phones, chairs, drills); equipment
 * requests from staff at every branch in every status (some overdue, some fulfilled from the store, one partly);
 * seven insurance policies (all risks, motor with last year's policy renewed, fire, electronic equipment starting
 * soon, goods in transit due for renewal, a cancelled burglary cover) with their assets and claims in every status;
 * and four leavers: one cleared with its certificate, one part way (returned, handed over, a lost phone charged), one
 * past their last day with nothing settled yet, one cancelled (contract extended).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoBusiness {
    private static final String SECTOR = "GENERAL_BUSINESS";

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final CustodyService custody;
    private final RequestService requests;
    private final InsuranceService insurance;
    private final ClearanceService clearances;

    DemoBusiness(DemoOrganisations orgs, AssetService assets, CustodyService custody, RequestService requests, InsuranceService insurance,
                 ClearanceService clearances) {
        this.orgs = orgs;
        this.assets = assets;
        this.custody = custody;
        this.requests = requests;
        this.insurance = insurance;
        this.clearances = clearances;
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "biz_request")) return;
        people(d);
        Map<String, List<UUID>> stock = stock(d);
        requests(d, stock);
        insurance(d, stock);
        clearances(d, stock);
    }

    // ---- people

    private void people(DemoContext d) {
        person(d, "sales.officer", "Akua Sarpong", "FIELD_OFFICER", "takoradi");
        person(d, "leaver.it", "Selorm Kpodo", "FIELD_OFFICER", "head");
        person(d, "leaver.sales", "Nana Yeboah", "FIELD_OFFICER", "takoradi");
        person(d, "leaver.driver", "Ato Quansah", "FIELD_OFFICER", "tema");
        person(d, "leaver.contract", "Esi Nyarko", "VIEWER", "kumasi");
    }

    private void person(DemoContext d, String key, String name, String role, String home) {
        if (d.people.containsKey(key) || d.branch.get(home) == null) return;
        orgs.person(d, key, name, role, home, Membership.BranchScope.SELECTED, List.of(), List.of());
    }

    // ---- store stock

    /** In store, held by nobody: what requests are filled from and what the leavers were given. */
    private Map<String, List<UUID>> stock(DemoContext d) {
        Map<String, List<UUID>> out = new LinkedHashMap<>();
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " store stock");
        d.as("manager", () -> {
            Map<String, UUID> leaf = new HashMap<>();
            for (CategoryService.CategoryView v : d.leaves(SECTOR)) leaf.put(v.code(), v.id());
            Object[][] kinds = {
                    {"laptop", "COMPUTERS", "Lenovo ThinkPad E14", 14, "head", 8_900, "CompuGhana"},
                    {"phone", "PHONES", "Samsung Galaxy A15", 10, "head", 2_400, "Franko Trading"},
                    {"chair", "FURNITURE", "Mesh office chair", 6, "tema", 1_150, "Office Pro Tema"},
                    {"drill", "TOOLS", "Makita cordless drill", 4, "tema", 1_600, "Tools Mart"}};
            LocalDate bought = AppTime.today().minusDays(45);
            int serial = 900;
            for (Object[] k : kinds) {
                UUID category = leaf.get((String) k[1]);
                UUID branch = d.branch.get((String) k[4]);
                if (category == null || branch == null) continue;
                for (int i = 0; i < (int) k[3]; i++) {
                    int s = serial++;
                    String name = k[2] + " " + (i + 1);
                    c.run((String) k[0], () -> out.computeIfAbsent((String) k[0], x -> new ArrayList<>()).add(assets.create(new AssetService.NewAsset(
                            category, branch, null, null, null, null, name, "Store stock for staff requests", Asset.Status.IN_STORE,
                            Asset.Condition.NEW, Asset.Condition.NEW, bought, BigDecimal.valueOf((int) k[5]).setScale(2), "GHS", (String) k[6], null,
                            bought, 48, d.attributes(SECTOR, category, s))).id()));
                }
            }
        });
        c.report();
        return out;
    }

    private static UUID take(Map<String, List<UUID>> stock, String kind) {
        List<UUID> list = stock.getOrDefault(kind, List.of());
        return list.isEmpty() ? null : stock.get(kind).removeFirst();
    }

    // ---- equipment requests

    /** Who asks, for what (category code), how many, why, days ago asked, needed in (days from asking), priority, how it ends. */
    private void requests(DemoContext d, Map<String, List<UUID>> stock) {
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " equipment requests");
        Map<String, UUID> category = new HashMap<>();
        d.as("owner", () -> {
            for (CategoryService.CategoryView v : d.leaves(SECTOR)) category.put(v.code(), v.id());
        });
        Object[][] asks = {
                {"finance", "COMPUTERS", "Laptop for the new accounts clerk", 1, "Starts on Monday", 40, 7, "URGENT", "FULFILLED:laptop"},
                {"manager", "PHONES", "Phones for the field supervisors", 2, "Supervisors use their own phones today", 35, 14, "NORMAL", "FULFILLED:phone"},
                {"tema.storekeeper", "FURNITURE", "Office chairs for the dispatch office", 3, "The old ones are broken", 30, 21, "NORMAL", "FULFILLED:chair"},
                {"tema.storekeeper", "TOOLS", "Cordless drill for shelving", 1, null, 28, 10, "LOW", "FULFILLED:drill"},
                {"admin", "COMPUTERS", "Laptop for the HR officer", 1, "Replacing a stolen laptop", 25, 5, "URGENT", "FULFILLED:laptop"},
                {"manager", "COMPUTERS", "Laptops for the audit team", 3, "Two auditors join this month", 18, 20, "NORMAL", "PARTLY:laptop"},
                {"finance", "PHONES", "Phone for the cashier", 1, null, 15, 10, "NORMAL", "FULFILLED:phone"},
                {"kumasi.officer", "COMPUTERS", "Laptop for the campus bursar", 1, "Shared laptop is too slow", 12, 30, "NORMAL", "APPROVED"},
                {"sales.officer", "PHONES", "Phone for customer calls", 1, "Calls from my own phone", 10, 14, "NORMAL", "APPROVED"},
                {"tema.storekeeper", "PRINTERS", "Label printer for the depot", 1, "Tags printed at head office take a week", 22, 30, "NORMAL", "ORDERED"},
                {"sales.officer", "OFFICE_EQUIPMENT", "Air conditioner for the Takoradi sales office", 1, "Room reaches 34 degrees", 20, 25, "URGENT", "ORDERED"},
                {"manager", "SERVERS", "Network storage for backups", 1, "Backups go to a USB drive today", 26, 45, "NORMAL", "ORDERED"},
                {"kumasi.officer", "GENERATORS", "Generator for the Kumasi campus", 1, "Power cuts most evenings", 33, 30, "NORMAL", "DECLINED"},
                {"tema.storekeeper", "VEHICLES", "Second pickup for deliveries", 1, null, 27, 60, "LOW", "DECLINED"},
                {"sales.officer", "COMPUTERS", "Tablet for showing the catalogue", 1, "Customers ask for pictures", 16, 20, "LOW", "DECLINED"},
                {"finance", "FURNITURE", "Filing cabinet", 1, "Paper files on the floor", 9, 14, "NORMAL", "CANCELLED"},
                {"kumasi.officer", "TOOLS", "Ladder for the store room", 1, null, 14, 7, "LOW", "CANCELLED"},
                {"teacher", null, "Projector for the staff room", 1, "Staff briefings", 6, 14, "NORMAL", "SUBMITTED"},
                {"kumasi.officer", "PRINTERS", "Printer for the campus office", 1, "Printing at the library now", 21, 14, "NORMAL", "SUBMITTED"},
                {"sales.officer", "FURNITURE", "Visitor chairs for the sales office", 4, null, 19, 10, "LOW", "SUBMITTED"},
                {"tema.storekeeper", "PHONES", "Phone for the night guard", 1, "To call the police", 4, 3, "URGENT", "SUBMITTED"},
                {"manager", "NETWORK", "Wi-Fi access point for the boardroom", 1, "Weak signal in meetings", 3, 21, "NORMAL", "SUBMITTED"},
                {"finance", "COMPUTERS", "Second screen for the payroll desk", 2, "Payroll needs two spreadsheets open", 2, 14, "NORMAL", "SUBMITTED"},
                {"admin", "OFFICE_EQUIPMENT", "Water dispenser for the reception", 1, null, 1, 7, "LOW", "SUBMITTED"}};
        LocalDate today = AppTime.today();
        OffsetDateTime now = AppTime.now();
        for (Object[] a : asks) {
            String who = (String) a[0];
            if (!d.people.containsKey(who)) continue;
            int daysAgo = (int) a[5];
            String outcome = (String) a[8];
            UUID cat = a[1] == null ? null : category.get((String) a[1]);
            c.run("request", () -> {
                RequestService.RequestView r = d.as(who, () -> requests.create(new RequestService.RequestIn(null, cat, (String) a[2], (int) a[3],
                        (String) a[4], today.plusDays((int) a[6]), EquipmentRequest.Priority.valueOf((String) a[7]))));
                OffsetDateTime asked = now.minusDays(daysAgo).withHour(9).plusMinutes(daysAgo * 7L % 50);
                LocalDate neededBy = asked.toLocalDate().plusDays((int) a[6]);
                orgs.stamp(d, "UPDATE biz_request SET created_at = :t, needed_by = :n WHERE id = :id", "t", asked, "n", neededBy, "id", r.id());
                long version = r.version();
                String step = outcome.contains(":") ? outcome.substring(0, outcome.indexOf(':')) : outcome;
                OffsetDateTime decided = asked.plusDays(1);
                switch (step) {
                    case "DECLINED" -> {
                        d.as("manager", () -> requests.decline(r.id(), new RequestService.Decision(version,
                                "Not in this year's budget; ask again in the next budget round")));
                        orgs.stamp(d, "UPDATE biz_request SET decided_at = :t WHERE id = :id", "t", decided, "id", r.id());
                    }
                    case "CANCELLED" -> {
                        d.as(who, () -> requests.cancel(r.id(), new RequestService.Decision(version, "Found one in the old store room")));
                        orgs.stamp(d, "UPDATE biz_request SET cancelled_at = :t WHERE id = :id", "t", decided, "id", r.id());
                    }
                    case "SUBMITTED" -> {
                    }
                    default -> {
                        RequestService.RequestView approved = d.as("manager", () -> requests.approve(r.id(), new RequestService.Decision(version,
                                "Approved")));
                        orgs.stamp(d, "UPDATE biz_request SET decided_at = :t WHERE id = :id", "t", decided, "id", r.id());
                        if ("ORDERED".equals(step)) {
                            d.as("manager", () -> requests.order(r.id(), new RequestService.OrderIn(approved.version(), decided.toLocalDate().plusDays(1),
                                    today.plusDays(10 + daysAgo % 9), "Ordered from the usual supplier")));
                        } else if ("FULFILLED".equals(step) || "PARTLY".equals(step)) {
                            String kind = outcome.substring(outcome.indexOf(':') + 1);
                            int count = "PARTLY".equals(step) ? (int) a[3] - 1 : (int) a[3];
                            List<UUID> ids = new ArrayList<>();
                            for (int i = 0; i < count; i++) {
                                UUID id = take(stock, kind);
                                if (id != null) ids.add(id);
                            }
                            if (!ids.isEmpty()) {
                                d.as("manager", () -> requests.issue(r.id(), new RequestService.IssueIn(approved.version(), ids, Asset.Condition.NEW,
                                        null)));
                                OffsetDateTime issued = decided.plusDays(2);
                                orgs.stamp(d, "UPDATE biz_request_issue SET issued_at = :t WHERE request_id = :id", "t", issued, "id", r.id());
                                orgs.stamp(d, "UPDATE biz_request SET fulfilled_at = :t WHERE id = :id AND fulfilled_at IS NOT NULL", "t", issued,
                                        "id", r.id());
                            }
                        }
                    }
                }
            });
        }
        c.report();
    }

    // ---- insurance

    private void insurance(DemoContext d, Map<String, List<UUID>> stock) {
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " insurance");
        LocalDate today = AppTime.today();
        // as they are now: the books and transfers sold or handed over some since they were created
        List<AssetService.AssetView> business = d.as("finance", () -> d.live(d.created.stream().filter(a -> SECTOR.equals(a.sectorCode())).toList(),
                a -> a.status() != Asset.Status.DISPOSED && a.status() != Asset.Status.TRANSFERRED_OUT, 5000));
        List<UUID> office = business.stream().filter(a -> !a.name().startsWith("Toyota Hilux") && !a.name().startsWith("Diesel generator")
                && !a.branchId().equals(d.branch.get("tema"))).map(AssetService.AssetView::id).toList();
        List<UUID> vehicles = business.stream().filter(a -> a.name().startsWith("Toyota Hilux")).map(AssetService.AssetView::id).toList();
        List<UUID> depot = business.stream().filter(a -> a.branchId().equals(d.branch.get("tema")) && !a.name().startsWith("Toyota Hilux"))
                .map(AssetService.AssetView::id).toList();
        List<UUID> laptops = new ArrayList<>(stock.getOrDefault("laptop", List.of()));
        d.as("finance", () -> {
            // all risks on the office assets, renewal coming up in two months
            InsuranceService.PolicyView allRisks = policy(c, "ALL-2026-0047", "Enterprise Insurance", "Marsh Ghana", InsurancePolicy.Kind.ALL_RISKS,
                    today.minusDays(300), today.plusDays(65), "2500000", "18750", "2500", "Office assets at the head office and Takoradi");
            cover(c, allRisks, first(office, 200), null);
            // last year's motor policy, expired and renewed: the renewal ends within a month
            InsuranceService.PolicyView lastYear = policy(c, "MTR/TMA/2025/087", "SIC Insurance", null, InsurancePolicy.Kind.MOTOR,
                    today.minusDays(30), today.plusDays(335), "570000", "11400", "1000", "Comprehensive cover on the depot pickups");
            cover(c, lastYear, first(vehicles, 200), new BigDecimal("285000"));
            if (lastYear != null) {
                orgs.stamp(d, "UPDATE biz_policy SET starts_on = :s, ends_on = :e WHERE id = :id", "s", today.minusDays(705), "e", today.minusDays(341),
                        "id", lastYear.id());
                c.run("renewal", () -> insurance.renew(lastYear.id(), new InsuranceService.RenewIn(insurance.policy(lastYear.id()).version(), "MTR/TMA/2026/112", null, null,
                        null, new BigDecimal("12100"), null, "Renewed with a 6% higher premium", true)));
            }
            InsuranceService.PolicyView fire = policy(c, "FP-77120", "Hollard Insurance", "Marsh Ghana", InsurancePolicy.Kind.FIRE_AND_PERILS,
                    today.minusDays(165), today.plusDays(200), "1200000", "6400", "5000", "The Tema depot and its contents");
            cover(c, fire, first(depot, 200), null);
            InsuranceService.PolicyView electronic = policy(c, "EEI-2026-3301", "Star Assurance", null, InsurancePolicy.Kind.ELECTRONIC_EQUIPMENT,
                    today.plusDays(10), today.plusDays(375), "150000", "2250", "500", "The new laptops");
            cover(c, electronic, laptops, new BigDecimal("8900"));
            policy(c, "GIT-0091", "Vanguard Assurance", null, InsurancePolicy.Kind.GOODS_IN_TRANSIT, today.minusDays(310), today.plusDays(50),
                    "300000", "3600", "1000", "Stock moving between Tema and Takoradi");
            InsuranceService.PolicyView burglary = policy(c, "BUR-5520", "Glico General", null, InsurancePolicy.Kind.BURGLARY,
                    today.minusDays(200), today.plusDays(165), "400000", "2800", "1500", null);
            if (burglary != null) {
                c.run("cancel", () -> insurance.cancelPolicy(burglary.id(), new InsuranceService.CancelIn(burglary.version(), today.minusDays(40),
                        "Theft is covered by the all risks policy now")));
            }
            // claims in every status
            if (lastYear != null && !vehicles.isEmpty()) {
                claim(c, lastYear.id(), vehicles.getFirst(), today.minusDays(420), today.minusDays(418), InsuranceClaim.Kind.ACCIDENT,
                        "Rear-ended at the Tema motorway roundabout; tailgate and bumper replaced", "TMA/MTTD/0912", "18000",
                        List.of(step(InsuranceClaim.Status.UNDER_ASSESSMENT), approve("16000"), settle("14500", today.minusDays(380))));
            }
            InsuranceService.PolicyView[] renewed = new InsuranceService.PolicyView[1];
            c.run("renewal read", () -> renewed[0] = renewalOf(lastYear));
            InsuranceService.PolicyView renewal = renewed[0];
            if (renewal != null && vehicles.size() > 1) {
                claim(c, renewal.id(), vehicles.get(1), today.minusDays(22), today.minusDays(20), InsuranceClaim.Kind.ACCIDENT,
                        "Side mirror and door dented reversing at a customer's yard", null, "6500", List.of(step(InsuranceClaim.Status.UNDER_ASSESSMENT)));
            }
            UUID laptop = named(business, office, "Dell Latitude laptop");
            UUID aircon = named(business, office, "Split air conditioner");
            UUID desk = named(business, office, "Executive desk");
            UUID reception = named(business, office, "Reception desk");
            if (allRisks != null && laptop != null && aircon != null && desk != null && reception != null) {
                claim(c, allRisks.id(), laptop, today.minusDays(60), today.minusDays(58), InsuranceClaim.Kind.THEFT,
                        "Laptop taken from a parked car at Osu", "OSU/CID/2231", "7800",
                        List.of(step(InsuranceClaim.Status.UNDER_ASSESSMENT), approve("7000")));
                claim(c, allRisks.id(), aircon, today.minusDays(90), today.minusDays(85), InsuranceClaim.Kind.DAMAGE,
                        "Compressor failed", null, "5400", List.of(step(InsuranceClaim.Status.UNDER_ASSESSMENT), reject()));
                claim(c, allRisks.id(), desk, today.minusDays(45), today.minusDays(44), InsuranceClaim.Kind.DAMAGE,
                        "Desk top cracked in the move", null, "1200", List.of(step(InsuranceClaim.Status.WITHDRAWN)));
                claim(c, allRisks.id(), reception, today.minusDays(5), today.minusDays(3), InsuranceClaim.Kind.DAMAGE,
                        "Water from a burst pipe over the weekend", null, "3100", List.of());
            }
            UUID generator = named(business, depot, "Diesel generator");
            if (fire != null && generator != null) {
                claim(c, fire.id(), generator, today.minusDays(120), today.minusDays(118), InsuranceClaim.Kind.FIRE,
                        "Electrical fire in the generator house; alternator burnt out", "TMA/FIRE/0044", "9500",
                        List.of(step(InsuranceClaim.Status.UNDER_ASSESSMENT), approve("9500"), settle("4500", today.minusDays(70))));
            }
        });
        c.report();
    }

    private InsuranceService.PolicyView policy(DemoVolume.Counter c, String number, String insurer, String broker, InsurancePolicy.Kind kind,
                                               LocalDate starts, LocalDate ends, String sum, String premium, String excess, String note) {
        InsuranceService.PolicyView[] out = new InsuranceService.PolicyView[1];
        c.run("policy", () -> out[0] = insurance.createPolicy(new InsuranceService.PolicyIn(number, insurer, broker, kind, starts, ends,
                new BigDecimal(sum), new BigDecimal(premium), new BigDecimal(excess), "GHS", note)));
        return out[0];
    }

    private void cover(DemoVolume.Counter c, InsuranceService.PolicyView p, List<UUID> ids, BigDecimal each) {
        if (p == null || ids.isEmpty()) return;
        c.run("cover", () -> insurance.addAssets(p.id(), new InsuranceService.AssetsIn(insurance.policy(p.id()).version(), ids, each)));
    }

    private InsuranceService.PolicyView renewalOf(InsuranceService.PolicyView old) {
        if (old == null) return null;
        UUID next = insurance.policy(old.id()).renewedById();
        return next == null ? null : insurance.policy(next);
    }

    private static InsuranceService.ClaimChange step(InsuranceClaim.Status to) {
        return new InsuranceService.ClaimChange(null, to, null, null, null, null, null, null, null, null);
    }

    private static InsuranceService.ClaimChange approve(String amount) {
        return new InsuranceService.ClaimChange(null, InsuranceClaim.Status.APPROVED, null, new BigDecimal(amount), null, null, "ENT-CLM-" + amount,
                null, null, null);
    }

    private static InsuranceService.ClaimChange reject() {
        return new InsuranceService.ClaimChange(null, InsuranceClaim.Status.REJECTED, null, null, null, null, null,
                "Wear and tear is not covered", null, null);
    }

    private static InsuranceService.ClaimChange settle(String amount, LocalDate on) {
        return new InsuranceService.ClaimChange(null, InsuranceClaim.Status.SETTLED, null, null, new BigDecimal(amount), on, null, null, null,
                "Paid less the excess");
    }

    private void claim(DemoVolume.Counter c, UUID policy, UUID asset, LocalDate incident, LocalDate lodged, InsuranceClaim.Kind kind, String what,
                       String policeReport, String amount, List<InsuranceService.ClaimChange> steps) {
        c.run("claim", () -> {
            InsuranceService.ClaimView v = insurance.createClaim(new InsuranceService.ClaimIn(policy, asset, incident, kind, what, policeReport,
                    new BigDecimal(amount), null, lodged, null, null));
            for (InsuranceService.ClaimChange s : steps) {
                v = insurance.updateClaim(v.id(), new InsuranceService.ClaimChange(v.version(), s.status(), s.amountClaimed(), s.approvedAmount(),
                        s.settledAmount(), s.settledOn(), s.insurerReference(), s.rejectionReason(), s.policeReport(), s.note()));
            }
        });
    }

    /** The first asset of {@code within} whose name starts so. */
    private static UUID named(List<AssetService.AssetView> all, List<UUID> within, String prefix) {
        return all.stream().filter(a -> a.name().startsWith(prefix) && within.contains(a.id())).map(AssetService.AssetView::id).findFirst().orElse(null);
    }

    private static List<UUID> first(List<UUID> ids, int n) {
        return ids.subList(0, Math.min(n, ids.size()));
    }

    // ---- leavers

    private void clearances(DemoContext d, Map<String, List<UUID>> stock) {
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " leaver clearances");
        LocalDate today = AppTime.today();
        OffsetDateTime now = AppTime.now();
        d.as("manager", () -> {
            give(c, d, "leaver.sales", take(stock, "laptop"), take(stock, "phone"));
            give(c, d, "leaver.it", take(stock, "laptop"), take(stock, "laptop"), take(stock, "phone"), take(stock, "phone"));
            give(c, d, "leaver.driver", take(stock, "phone"), take(stock, "drill"));
            give(c, d, "leaver.contract", take(stock, "laptop"));

            // cleared two months ago, with its certificate
            ClearanceService.ClearanceView sales = start(c, d, "leaver.sales", today.minusDays(60), LeaverClearance.Reason.RESIGNED,
                    "Joined a competitor; exit interview done");
            if (sales != null) {
                for (ClearanceService.ItemView i : sales.itemList()) {
                    resolve(c, sales.id(), i.assetId(), ClearanceItem.Outcome.RETURNED, Asset.Condition.GOOD, null, null, null);
                }
                c.run("complete", () -> clearances.complete(sales.id(), new ClearanceService.Decision(clearances.get(sales.id()).version(),
                        "All items back; final pay released")));
                orgs.stamp(d, "UPDATE biz_clearance SET created_at = :c, cleared_at = :t WHERE id = :id", "c", now.minusDays(66), "t", now.minusDays(59),
                        "id", sales.id());
                orgs.stamp(d, "UPDATE biz_clearance_item SET resolved_at = :t WHERE clearance_id = :id", "t", now.minusDays(60), "id", sales.id());
            }

            // leaving on Friday: a laptop back, a laptop handed over, a phone lost and charged, a phone still out
            ClearanceService.ClearanceView it = start(c, d, "leaver.it", today.plusDays(5), LeaverClearance.Reason.CONTRACT_ENDED, null);
            if (it != null && it.itemList().size() >= 3) {
                List<ClearanceService.ItemView> items = it.itemList();
                resolve(c, it.id(), items.get(0).assetId(), ClearanceItem.Outcome.RETURNED, Asset.Condition.FAIR, null, null, "Scratched lid");
                resolve(c, it.id(), items.get(1).assetId(), ClearanceItem.Outcome.REASSIGNED, Asset.Condition.GOOD,
                        d.people.containsKey("sales.officer") ? d.membership("sales.officer") : d.membership("finance"), null, "Handed to the sales officer");
                resolve(c, it.id(), items.get(2).assetId(), ClearanceItem.Outcome.LOST, null, null, new BigDecimal("1200.00"),
                        "Lost on a trotro; half the cost deducted from final pay");
                orgs.stamp(d, "UPDATE biz_clearance SET created_at = :c WHERE id = :id", "c", now.minusDays(4), "id", it.id());
            }

            // past their last day, nothing settled yet
            ClearanceService.ClearanceView driver = start(c, d, "leaver.driver", today.minusDays(3), LeaverClearance.Reason.DISMISSED,
                    "Keys and phone still with him");
            if (driver != null) {
                orgs.stamp(d, "UPDATE biz_clearance SET created_at = :c WHERE id = :id", "c", now.minusDays(9), "id", driver.id());
            }

            // contract extended: cancelled
            ClearanceService.ClearanceView contract = start(c, d, "leaver.contract", today.plusDays(20), LeaverClearance.Reason.CONTRACT_ENDED, null);
            if (contract != null) {
                c.run("cancel", () -> clearances.cancel(contract.id(), new ClearanceService.Decision(contract.version(),
                        "Contract extended by six months")));
            }
        });
        c.report();
    }

    private void give(DemoVolume.Counter c, DemoContext d, String who, UUID... ids) {
        if (!d.people.containsKey(who)) return;
        for (UUID id : ids) {
            if (id == null) continue;
            c.run("hand out", () -> custody.assign(id, new CustodyService.HandOut(d.version(id), d.membership(who), null, Asset.Condition.NEW,
                    "Issued for work", null)));
        }
    }

    private ClearanceService.ClearanceView start(DemoVolume.Counter c, DemoContext d, String who, LocalDate lastDay, LeaverClearance.Reason reason,
                                                 String note) {
        if (!d.people.containsKey(who)) return null;
        ClearanceService.ClearanceView[] out = new ClearanceService.ClearanceView[1];
        c.run("clearance", () -> out[0] = clearances.start(new ClearanceService.StartIn(d.membership(who), lastDay, reason, note)));
        return out[0];
    }

    private void resolve(DemoVolume.Counter c, UUID clearance, UUID asset, ClearanceItem.Outcome outcome, Asset.Condition condition, UUID to,
                         BigDecimal charge, String note) {
        c.run("settle", () -> clearances.resolve(clearance, asset, new ClearanceService.ResolveIn(clearances.get(clearance).version(), outcome,
                condition, to, charge, null, note)));
    }
}
