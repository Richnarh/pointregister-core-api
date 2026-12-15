package com.pointregister.demo.application;

import com.pointregister.approval.application.ApprovalService;
import com.pointregister.approval.domain.ApprovalRule;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.finance.application.*;
import com.pointregister.finance.domain.*;
import com.pointregister.storage.ObjectStorage;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The books: finance settings, category defaults with their GRA classes, the general ledger mapping, opening balances
 * imported from the Excel workbook as a customer would, three months of depreciation posted (four eyes) and this
 * month's run drafted, value adjustments, disposals in every status, the GRA pools' year, and a journal export.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoFinance {
    private static final Logger log = LoggerFactory.getLogger(DemoFinance.class);

    private final DemoOrganisations orgs;
    private final FinanceSettingsService settings;
    private final FinanceBooks books;
    private final DepreciationRunService runs;
    private final ValueAdjustmentService adjustments;
    private final DisposalService disposals;
    private final TaxPoolService pools;
    private final GeneralLedgerService ledger;
    private final OpeningBalanceService openings;
    private final ApprovalService approvals;
    private final ObjectStorage storage;

    DemoFinance(DemoOrganisations orgs, FinanceSettingsService settings, FinanceBooks books, DepreciationRunService runs,
                ValueAdjustmentService adjustments, DisposalService disposals, TaxPoolService pools, GeneralLedgerService ledger,
                OpeningBalanceService openings, ApprovalService approvals, ObjectStorage storage) {
        this.orgs = orgs;
        this.settings = settings;
        this.books = books;
        this.runs = runs;
        this.adjustments = adjustments;
        this.disposals = disposals;
        this.pools = pools;
        this.ledger = ledger;
        this.openings = openings;
        this.approvals = approvals;
        this.storage = storage;
    }

    /** The month before the first run: the opening balances are to its end. */
    static YearMonth cutOver() {
        return YearMonth.from(AppTime.today()).minusMonths(4);
    }

    // ---- Ridgeview

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "depreciation_run")) {
            log.info("Demo data: {} has its books already", d.name);
            return;
        }
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " finance");
        setUp(d, c, true, List.of("EDUCATION", "GENERAL_BUSINESS"));
        d.as("finance", () -> openingBalances(d, c));
        postRuns(d, c, 3);
        d.as("finance", () -> adjust(d, c));
        disposals(d, c);
        d.as("finance", () -> {
            for (TaxPoolService.PoolView p : pools.pools()) {
                if (p.assets() == 0) continue;
                // oldest first (a year with assets from before it needs that year computed), from 2016, the first year of the
                // GRA rates (the Income Tax Act 2015); the demo's assets are younger
                for (int year = Math.max(2016, AppTime.today().getYear() - 11); year < AppTime.today().getYear(); year++) {
                    int y = year;
                    c.run("tax pool year", () -> pools.compute(p.id(), y, new TaxPoolService.Compute(false, null)));
                }
            }
            YearMonth first = cutOver().plusMonths(1);
            c.run("journal export", () -> ledger.export(new GeneralLedgerService.NewExport(first.atDay(1), first.atEndOfMonth())));
        });
        c.report();
    }

    // ---- a sector pack's pilot

    /**
     * A pilot's books: settings, its sector's category defaults and the mapping, opening balances for its older assets,
     * three posted months and a draft; so its registers show depreciation and book values. Once (the caller's guard).
     */
    void pilotBooks(DemoContext d, String sector) {
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " books");
        setUp(d, c, false, List.of(sector));
        d.as(d.people.containsKey("finance") ? "finance" : "owner", () -> openingBalances(d, c));
        postRuns(d, c, 3);
        c.report();
    }

    // ---- the load-test organisations

    /** Settings, defaults and mapping, three posted months and a draft, and a few disposals. */
    void volume(DemoContext d) {
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " finance");
        setUp(d, c, false, List.of("EDUCATION", "GENERAL_BUSINESS"));
        postRuns(d, c, 3);
        List<AssetService.AssetView> pool = cheapInUse(d, 30);
        d.as("manager", () -> {
            for (int i = 0; i + 1 < pool.size() && i < 12; i += 2) {
                List<UUID> ids = List.of(pool.get(i).id(), pool.get(i + 1).id());
                int k = i;
                c.run("disposal", () -> {
                    DisposalService.DisposalView v = disposals.create(new DisposalService.NewDisposal(ids, null, null,
                            k % 4 == 0 ? Disposal.Method.SALE : Disposal.Method.SCRAP, "Old and no longer needed", new BigDecimal("300"), "GHS",
                            null, List.of(d.document("Disposal request " + k))));
                    if (k % 6 == 4) return;
                    v = disposals.submit(v.id(), new DisposalService.Submit(v.version()));
                    settle(d, v);
                });
            }
        });
        c.report();
    }

    // ---- set-up

    private void setUp(DemoContext d, DemoVolume.Counter c, boolean ridgeview, List<String> sectorCodes) {
        d.as("owner", () -> {
            FinanceSettingsService.SettingsView now = settings.settings();
            c.run("settings", () -> settings.update(new FinanceSettingsService.SettingsChange(now.version(), FinanceSettings.Framework.IAS16, 1,
                    new BigDecimal("500"), FinanceSettings.Convention.FULL_MONTH, "GHS", true, null, null, false)));
            c.run("approval rule", () -> approvals.create(new ApprovalService.NewRule(ApprovalRule.Subject.DISPOSAL, null, new BigDecimal("10000"), 1,
                    "FINANCE", "Finance approves disposals with a net book value of GHS 10,000 or more")));
            // the defaults of every category, by the kind of asset
            Map<UUID, Long> versions = new HashMap<>();
            books.categoryDefaults().forEach(x -> versions.put(x.categoryId(), x.version()));
            for (String sector : sectorCodes) {
                List<CategoryService.CategoryView> leaves;
                try {
                    leaves = d.leaves(sector);
                } catch (RuntimeException e) {
                    continue;
                }
                for (CategoryService.CategoryView cat : leaves) {
                    DemoVolume.Profile p = DemoVolume.profile(cat.code());
                    boolean reducing = cat.code().contains("VEHICLE") || cat.code().contains("GENERATOR");
                    c.run("category defaults", () -> books.saveDefaults(cat.id(), new FinanceBooks.CategoryDefaults(cat.id(),
                            reducing ? AssetBook.Method.REDUCING_BALANCE : AssetBook.Method.STRAIGHT_LINE, reducing ? new BigDecimal("25") : null,
                            reducing ? null : p.life(), new BigDecimal(reducing ? "10" : "5"), null, null, graClass(cat.code()),
                            AssetBook.Measurement.COST, versions.getOrDefault(cat.id(), -1L))));
                }
            }
            // the chart of accounts: the default mapping, with a cost centre per branch
            Map<UUID, String> centres = new LinkedHashMap<>();
            int n = 100;
            for (UUID b : d.branch.values()) centres.put(b, "CC" + (n++));
            c.run("ledger mapping", () -> ledger.save(new GeneralLedgerService.Mapping(null, "1600", "1690", "6100", "7200", "3100", "6150", "1290",
                    "3000", "1700", "7300", centres, -1L)));
            if (ridgeview) {
                UUID vehicles = d.leaves("GENERAL_BUSINESS").stream().filter(x -> x.code().equals("VEHICLES")).map(CategoryService.CategoryView::id)
                        .findFirst().orElse(null);
                if (vehicles != null) c.run("ledger mapping", () -> ledger.save(new GeneralLedgerService.Mapping(vehicles, "1630", "1691", "6110",
                        "7200", "3100", "6150", "1290", "3000", null, null, Map.of(), -1L)));
            }
        });
    }

    static AssetBook.GraClass graClass(String code) {
        String c = code.toUpperCase(Locale.ROOT);
        if (c.contains("COMPUTER") || c.contains("TABLET") || c.contains("PHONE") || c.contains("SERVER") || c.contains("NETWORK")
                || c.contains("PRINT") || c.contains("PROJECT")) return AssetBook.GraClass.CLASS_1;
        if (c.contains("VEHICLE") || c.contains("GENERATOR") || c.contains("MACHIN") || c.contains("PLANT")) return AssetBook.GraClass.CLASS_2;
        return AssetBook.GraClass.CLASS_3;
    }

    // ---- opening balances

    /**
     * The older assets came over from the old system: their cost and depreciation to the cut-over in the Excel workbook,
     * uploaded, checked against the trial balance (off by a rounding difference, accepted with a note) and imported.
     * A second file with mistakes stays INVALID, so the report shows what a bad file looks like.
     */
    private void openingBalances(DemoContext d, DemoVolume.Counter c) {
        YearMonth cut = cutOver();
        List<AssetService.AssetView> candidates = d.created.stream()
                .filter(a -> a.code() != null && a.acquisitionCost() != null && a.inServiceDate() != null
                        && a.inServiceDate().isBefore(cut.minusMonths(6).atDay(1)))
                .sorted(Comparator.comparing(AssetService.AssetView::inServiceDate)).toList();
        // as they are now: still on the register
        List<AssetService.AssetView> older = d.live(candidates, a -> a.status() != Asset.Status.DISPOSED
                && a.status() != Asset.Status.TRANSFERRED_OUT, 60);
        if (older.isEmpty()) return;
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal cost = BigDecimal.ZERO, accumulated = BigDecimal.ZERO;
        for (AssetService.AssetView a : older) {
            int life = a.usefulLifeMonths() == null ? 60 : a.usefulLifeMonths();
            long months = Math.max(0, ChronoUnit.MONTHS.between(YearMonth.from(a.inServiceDate()), cut));
            BigDecimal residual = a.acquisitionCost().multiply(new BigDecimal("0.05")).setScale(2, RoundingMode.HALF_UP);
            BigDecimal depreciable = a.acquisitionCost().subtract(residual);
            BigDecimal acc = depreciable.multiply(BigDecimal.valueOf(Math.min(months, life))).divide(BigDecimal.valueOf(life), 2, RoundingMode.HALF_UP);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("asset_code", a.code());
            r.put("cost", a.acquisitionCost());
            r.put("in_service_date", a.inServiceDate());
            r.put("method", "STRAIGHT_LINE");
            r.put("life_months", life);
            r.put("residual", residual);
            r.put("accumulated", acc);
            r.put("last_period", cut.toString());
            rows.add(r);
            cost = cost.add(a.acquisitionCost());
            accumulated = accumulated.add(acc);
        }
        List<Map<String, Object>> poolRows = new ArrayList<>();
        int year = cut.getYear();
        Object[][] wdv = {{"CLASS_1", "84250.00"}, {"CLASS_2", "612400.00"}, {"CLASS_3", "143900.50"}};
        for (Object[] p : wdv) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("gra_class", p[0]);
            r.put("year", year);
            r.put("wdv", new BigDecimal((String) p[1]));
            poolRows.add(r);
        }
        BigDecimal trialCost = cost.add(new BigDecimal("0.40"));
        BigDecimal trialAccumulated = accumulated;
        c.run("opening balances", () -> {
            OpeningBalanceService.JobView job = upload(d, rows, poolRows, cut, trialCost, trialAccumulated, "opening-balances-" + cut + ".xlsx");
            if (job.errorCount() > 0) {
                log.warn("Demo data: the opening balance file has {} problems: {}", job.errorCount(), job.problems());
                return;
            }
            openings.commit(job.id(), new OpeningBalanceService.Commit(job.version(),
                    "GHS 0.40 rounding difference in the old system's trial balance; agreed with the auditors"));
        });
        // a file with mistakes: an unknown code, accumulated above cost, a month after the cut-over
        c.run("opening balances (a file with mistakes)", () -> {
            List<Map<String, Object>> bad = new ArrayList<>();
            Map<String, Object> unknown = new LinkedHashMap<>(rows.getFirst());
            unknown.put("asset_code", "OLD-0042");
            bad.add(unknown);
            Map<String, Object> over = new LinkedHashMap<>(rows.get(Math.min(1, rows.size() - 1)));
            over.put("accumulated", ((BigDecimal) over.get("cost")).multiply(BigDecimal.TWO));
            bad.add(over);
            Map<String, Object> late = new LinkedHashMap<>(rows.get(Math.min(2, rows.size() - 1)));
            late.put("last_period", cut.plusMonths(2).toString());
            bad.add(late);
            upload(d, bad, List.of(), cut, null, null, "opening-balances-draft.xlsx");
        });
    }

    /** Writes the rows into the template's sheets, uploads the file as the browser would and has it checked. */
    private OpeningBalanceService.JobView upload(DemoContext d, List<Map<String, Object>> assets, List<Map<String, Object>> poolRows, YearMonth cut,
                                                 BigDecimal trialCost, BigDecimal trialAccumulated, String fileName) {
        byte[] xlsx = fill(openings.template(), assets, poolRows);
        Uploads.Ticket ticket = openings.ticket(xlsx.length);
        storage.put(ObjectStorage.Bucket.PRIVATE, ticket.key(), xlsx, Uploads.XLSX);
        return openings.validate(new OpeningBalanceService.Upload(ticket.key(), fileName, cut.toString(), trialCost, trialAccumulated));
    }

    /** The template with the rows written under its keys (row 2), from row 3. */
    static byte[] fill(byte[] template, List<Map<String, Object>> assets, List<Map<String, Object>> poolRows) {
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(template)); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            write(wb.getSheet(OpeningSheet.ASSETS), assets);
            write(wb.getSheet(OpeningSheet.POOLS), poolRows);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(Sheet sheet, List<Map<String, Object>> rows) {
        Row keys = sheet.getRow(1);
        Map<String, Integer> col = new HashMap<>();
        for (Cell cell : keys) col.put(cell.getStringCellValue().trim(), cell.getColumnIndex());
        int r = 2;
        for (Map<String, Object> row : rows) {
            Row out = sheet.createRow(r++);
            row.forEach((key, value) -> {
                Integer i = col.get(key);
                if (i == null || value == null) return;
                Cell cell = out.createCell(i);
                if (value instanceof Number num) cell.setCellValue(num.doubleValue());
                else cell.setCellValue(value.toString());
            });
        }
    }

    // ---- depreciation

    /** {@code months} months posted in order (prepared by Finance, posted by an Admin: four eyes), then this month's draft. */
    private void postRuns(DemoContext d, DemoVolume.Counter c, int months) {
        String poster = d.people.containsKey("admin") ? "admin" : "owner";
        String preparer = d.people.containsKey("finance") ? "finance" : "manager";
        YearMonth first = cutOver().plusMonths(1);
        for (int i = 0; i < months; i++) {
            YearMonth m = first.plusMonths(i);
            c.run("depreciation run", () -> {
                DepreciationRunService.RunView r = d.as(preparer, () -> runs.draft(new DepreciationRunService.NewRun(null, m.getYear(), m.getMonthValue())));
                DepreciationRunService.RunView reviewed = d.as(preparer, () -> runs.review(r.id(), new DepreciationRunService.Step(r.version(), "Checked")));
                d.as(poster, () -> runs.post(reviewed.id(), new DepreciationRunService.Step(reviewed.version(), "Posted")));
            });
        }
        YearMonth draft = first.plusMonths(months);
        c.run("depreciation run (draft)", () -> d.as(preparer, () -> runs.draft(new DepreciationRunService.NewRun(null, draft.getYear(),
                draft.getMonthValue()))));
    }

    // ---- value adjustments

    private void adjust(DemoContext d, DemoVolume.Counter c) {
        List<AssetService.AssetView> inUse = d.live(d.created.stream().filter(a -> a.acquisitionCost() != null
                && a.acquisitionCost().compareTo(new BigDecimal("3000")) > 0).toList(), DemoContext::free, 4);
        if (inUse.size() < 4) return;
        LocalDate today = AppTime.today();
        // an addition: new parts that extend the asset's life
        AssetService.AssetView a1 = inUse.get(0);
        c.run("value adjustment", () -> adjustments.adjust(a1.id(), new ValueAdjustmentService.Adjustment(ValueAdjustment.Type.ADDITION,
                new BigDecimal("1800"), null, today, null, "New battery pack and screen", List.of(d.document("Invoice for the parts")), null, null,
                null, null, null)));
        // an impairment after damage, then part of it reversed
        AssetService.AssetView a2 = inUse.get(1);
        c.run("value adjustment", () -> {
            // down to the recoverable amount: the net book value less 600
            BigDecimal nbv = books.assetBooks(a2.id()).stream().filter(b -> b.bookType() == Book.Type.ACCOUNTING)
                    .map(FinanceBooks.AssetBookView::nbv).findFirst().orElseThrow();
            BigDecimal recoverable = nbv.subtract(new BigDecimal("600")).max(BigDecimal.ZERO);
            adjustments.adjust(a2.id(), new ValueAdjustmentService.Adjustment(ValueAdjustment.Type.IMPAIRMENT, null, recoverable, today,
                    "Internal review", "Water damage lowers what it can earn", List.of(d.document("Impairment review")), null, null, null, null, null));
        });
        c.run("value adjustment", () -> adjustments.adjust(a2.id(), new ValueAdjustmentService.Adjustment(ValueAdjustment.Type.IMPAIRMENT_REVERSAL,
                new BigDecimal("200"), null, today, "Internal review", "Repaired: part of the loss reversed", List.of(d.document("Repair report")),
                null, null, null, null, null)));
        // a change of estimate: a longer life
        AssetService.AssetView a3 = inUse.get(2);
        c.run("value adjustment", () -> adjustments.adjust(a3.id(), new ValueAdjustmentService.Adjustment(ValueAdjustment.Type.ESTIMATE_CHANGE,
                null, null, today, null, "Still in good condition: life extended", List.of(d.document("Condition survey")), 144, null, null, null,
                null)));
        // a revaluation of a vehicle, measured at revaluation from now on
        d.created.stream().filter(a -> a.name().startsWith("Toyota Hilux pickup 1")).findFirst().ifPresent(v -> c.run("revaluation", () -> {
            for (FinanceBooks.AssetBookView b : books.assetBooks(v.id())) {
                if (b.bookType() == Book.Type.TAX) {
                    // the pickup is also used privately one day in ten: only 90 % of it joins the tax pool
                    books.update(v.id(), b.bookId(), new FinanceBooks.BookChange(b.version(), "Used privately at weekends", null, null, null, null,
                            null, null, null, null, null, null, null, null, new BigDecimal("90"), false));
                    continue;
                }
                if (b.bookType() != Book.Type.ACCOUNTING) continue;
                books.update(v.id(), b.bookId(), new FinanceBooks.BookChange(b.version(), "Fleet measured at revaluation from this year", null, null,
                        null, null, null, null, null, null, null, AssetBook.Measurement.REVALUATION, null, null));
            }
            adjustments.adjust(v.id(), new ValueAdjustmentService.Adjustment(ValueAdjustment.Type.REVALUATION, null, new BigDecimal("265000"),
                    today, "Kwame Ofori, Ghana Institution of Surveyors", "Market value of the fleet", List.of(d.document("Valuation report")), null,
                    null, null, null, null));
        }));
    }

    // ---- disposals

    private void disposals(DemoContext d, DemoVolume.Counter c) {
        List<AssetService.AssetView> cheap = cheapInUse(d, 20);
        if (cheap.size() < 8) return;
        // executed: two old laptops sold to a staff member
        c.run("disposal (sold)", () -> {
            DisposalService.DisposalView v = d.as("manager", () -> disposals.create(new DisposalService.NewDisposal(List.of(cheap.get(0).id(),
                    cheap.get(1).id()), null, null, Disposal.Method.SALE, "Replaced; sold to staff", new BigDecimal("900"), "GHS", null,
                    List.of(d.document("Sale request")))));
            DisposalService.DisposalView submitted = d.as("manager", () -> disposals.submit(v.id(), new DisposalService.Submit(v.version())));
            DisposalService.DisposalView approved = settle(d, submitted);
            d.as("finance", () -> disposals.execute(approved.id(), new DisposalService.Execution(approved.version(), "Yaw Ofori (staff)", AppTime.today(),
                    new BigDecimal("950"), new BigDecimal("50"), null, null, null, List.of(d.document("Receipt RCPT-5531")))));
        });
        // waiting for Finance: a vehicle offered by tender against a reserve price (over the GHS 10,000 rule)
        c.run("disposal (pending)", () -> {
            // a vehicle or machine nothing holds (the first pickup waits on a movement's approval)
            AssetService.AssetView pickup = d.as("manager", () -> d.live(expensive(d), DemoContext::free, 1)).getFirst();
            DisposalService.DisposalView v = d.as("manager", () -> disposals.create(new DisposalService.NewDisposal(List.of(pickup.id()), null, null,
                    Disposal.Method.TENDER, "High mileage; replace with a new pickup", new BigDecimal("95000"), "GHS", null,
                    List.of(d.document("Valuer's estimate")), new BigDecimal("85000"))));
            d.as("manager", () -> disposals.submit(v.id(), new DisposalService.Submit(v.version())));
        });
        // approved, to be carried out: a donation
        c.run("disposal (approved)", () -> {
            DisposalService.DisposalView v = d.as("manager", () -> disposals.create(new DisposalService.NewDisposal(List.of(cheap.get(2).id(),
                    cheap.get(3).id(), cheap.get(4).id()), null, null, Disposal.Method.DONATION, "Donated to a community school", null, "GHS", null,
                    List.of(d.document("Letter from the school")))));
            DisposalService.DisposalView s = d.as("manager", () -> disposals.submit(v.id(), new DisposalService.Submit(v.version())));
            settle(d, s);
        });
        // a draft, and a rejected one
        c.run("disposal (draft)", () -> d.as("manager", () -> disposals.create(new DisposalService.NewDisposal(List.of(cheap.get(5).id()), null, null,
                Disposal.Method.SCRAP, "Broken beyond repair", null, "GHS", null, List.of(d.photo("Broken frame"))))));
        c.run("disposal (rejected)", () -> {
            // worth enough to need Finance, who says no
            List<AssetService.AssetView> big = d.as("manager", () -> d.live(expensive(d), DemoContext::free, 2));
            AssetService.AssetView asset = big.getLast();
            DisposalService.DisposalView v = d.as("manager", () -> disposals.create(new DisposalService.NewDisposal(List.of(asset.id()), null,
                    null, Disposal.Method.WRITE_OFF, "Not needed", null, "GHS", null, List.of(d.document("Request")))));
            DisposalService.DisposalView s = d.as("manager", () -> disposals.submit(v.id(), new DisposalService.Submit(v.version())));
            if (s.status() == Disposal.Status.PENDING_APPROVAL) {
                d.as("finance", () -> disposals.reject(s.id(), new DisposalService.Reject("Still useful at the Annex: move it there instead")));
            }
        });
    }

    /** Approves what is pending: the levels as Finance, then each extra step (board, trustees) as an Admin. */
    private DisposalService.DisposalView settle(DemoContext d, DisposalService.DisposalView v) {
        DisposalService.DisposalView now = v;
        for (int guard = 0; guard < 6 && now.status() == Disposal.Status.PENDING_APPROVAL; guard++) {
            UUID id = now.id();
            Optional<DisposalService.ExtraStep> step = now.extraSteps() == null ? Optional.empty()
                    : now.extraSteps().stream().filter(s -> !s.done()).findFirst();
            boolean levelsDone = now.approval() == null || now.approval().outcome() != com.pointregister.approval.application.ApprovalRules.Outcome.PENDING;
            if (levelsDone && step.isPresent()) {
                String name = step.get().step();
                now = d.as(d.people.containsKey("admin") ? "admin" : "owner",
                        () -> disposals.approve(id, new DisposalService.Approve("Minuted", name, "MIN-" + name + "-" + AppTime.today().getYear())));
            } else {
                now = d.as(d.people.containsKey("finance") ? "finance" : "owner",
                        () -> disposals.approve(id, new DisposalService.Approve("Approved", null, null)));
            }
        }
        return now;
    }

    /** Assets in use, worth little, with nobody holding them: the ones a demo may dispose of. */
    private List<AssetService.AssetView> cheapInUse(DemoContext d, int max) {
        List<AssetService.AssetView> candidates = d.created.stream().filter(a -> a.acquisitionCost() != null
                && a.acquisitionCost().compareTo(new BigDecimal("6000")) < 0).skip(d.created.size() / 3).toList();
        return d.as("manager", () -> d.live(candidates, a -> a.status() == Asset.Status.IN_USE && a.custodianMembershipId() == null, max));
    }

    /** Assets of GHS 20,000 or more, newest first (their net book value still over the approval rule), not the story's. */
    private static List<AssetService.AssetView> expensive(DemoContext d) {
        List<AssetService.AssetView> out = new ArrayList<>(d.created.stream().filter(a -> a.acquisitionCost() != null
                && a.acquisitionCost().compareTo(new BigDecimal("20000")) >= 0 && !a.name().startsWith("Toyota Hilux pickup")
                && !a.name().startsWith("Diesel generator 60 kVA")).toList());
        out.sort(Comparator.comparing(AssetService.AssetView::acquisitionDate, Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        return out;
    }
}
