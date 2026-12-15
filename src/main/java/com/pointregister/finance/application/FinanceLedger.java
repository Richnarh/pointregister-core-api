package com.pointregister.finance.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.finance.domain.*;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/**
 * What the disposal workflow and the opening balance import ask of the books, each in the caller's transaction:
 * <ul>
 *   <li>{@link #dispose}: depreciation up to the disposal (the convention decides the month), then the accounting
 *       gain or loss (proceeds − net book value − costs) journalled, a revaluation surplus moved to retained earnings,
 *       the proceeds recorded for the tax pool, and both books closed.</li>
 *   <li>{@link #openingBalance}: an asset joining mid-life, with its accumulated depreciation to the cut-over; the first
 *       run continues from there.</li>
 *   <li>{@link #poolOpening}: a pool's written-down value at the start of a year of assessment.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class FinanceLedger {
    private final CrudService cs;
    private final AssetLedger ledger;
    private final FinanceBooks books;
    private final FinanceSettingsService settings;
    private final JournalWriter journal;
    private final TaxPoolService pools;
    private final DepreciationRunService runs;

    public FinanceLedger(CrudService cs, AssetLedger ledger, FinanceBooks books, FinanceSettingsService settings, JournalWriter journal,
                         TaxPoolService pools, DepreciationRunService runs) {
        this.cs = cs;
        this.ledger = ledger;
        this.books = books;
        this.settings = settings;
        this.journal = journal;
        this.pools = pools;
        this.runs = runs;
    }

    /** The result of a disposal in the books: the net book value at the disposal, its gain (or loss, negative), the tax proceeds. */
    public record Disposed(BigDecimal depreciationToDate, BigDecimal nbv, BigDecimal gainLoss, BigDecimal taxProceeds, boolean capitalised) {
    }

    /**
     * Disposes of an asset in both books on {@code date} for {@code proceeds} (0 for a donation or a write-off), less
     * {@code costs}. Journals: depreciation to date, then cost and accumulated depreciation out, proceeds in, the gain or
     * loss, and any revaluation surplus to retained earnings. An asset below the threshold has nothing to post. 409
     * {@code ASSET_DISPOSED} when it already was.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public Disposed dispose(UUID org, UUID assetId, LocalDate date, BigDecimal proceeds, BigDecimal costs, String sourceType, UUID sourceId,
                            String reference) {
        books.sync(org, assetId);
        AssetLedger.AssetRef a = ledger.find(assetId);
        Book acc = books.book(org, Book.Type.ACCOUNTING);
        Book tax = books.book(org, Book.Type.TAX);
        AssetBook ab = locked(assetId, acc.getId());
        AssetBook tb = locked(assetId, tax.getId());
        if (ab.getStatus() == AssetBook.Status.DISPOSED) throw new ApiError(HttpStatus.CONFLICT, "This asset was disposed of already.", "ASSET_DISPOSED");
        if (ab.getDepreciatedTo() != null && YearMonth.from(date).isBefore(YearMonth.from(ab.getDepreciatedTo()))) {
            throw new ApiError(HttpStatus.CONFLICT, "The asset is depreciated to " + YearMonth.from(ab.getDepreciatedTo())
                    + ": date the disposal in that month or later, or reverse the runs after it first.", "DISPOSAL_BEFORE_POSTED");
        }
        BigDecimal p = FinanceRules.nz(proceeds);
        BigDecimal c = FinanceRules.nz(costs);
        String ref = reference == null ? (a.code() == null ? a.name() : a.code()) : reference;
        BigDecimal depreciation = BigDecimal.ZERO;
        BigDecimal gain = BigDecimal.ZERO;
        if (ab.isCapitalised() && ab.getStatus() != AssetBook.Status.INCOMPLETE) {
            // depreciation up to the disposal
            FinanceSettings fs = settings.current(org);
            DepreciationRules.Charge ch = DepreciationRules.chargeTo(DepreciationRunService.state(ab), YearMonth.from(date), fs.getConvention(),
                    runs.units(ab), date, fs.getFyStartMonth());
            if (!ch.none() && ch.amount().signum() > 0) {
                depreciation = ch.amount();
                ab.setAccumulated(ab.getAccumulated().add(ch.amount()));
                ab.setNbv(ch.nbvAfter());
                ab.setMonthsCharged(ch.monthsChargedAfter());
                ab.setDepreciatedTo(ch.chargedTo() == null ? null : ch.chargedTo().atDay(1));
                ab.setUnitsUsed(ch.unitsUsedAfter());
                journal.write(org, "DISPOSAL_DEPRECIATION", sourceId, date, List.of(
                        JournalWriter.Line.debit(JournalWriter.Role.DEPRECIATION_EXPENSE, ch.amount(), assetId, a.categoryId(), a.branchId(), ref,
                                "Depreciation to the disposal"),
                        JournalWriter.Line.credit(JournalWriter.Role.ACCUMULATED_DEPRECIATION, ch.amount(), assetId, a.categoryId(), a.branchId(), ref,
                                "Depreciation to the disposal")));
            }
            // full year: no depreciation in the year of disposal, so what this year's posted runs charged is written back
            if (fs.getConvention() == FinanceSettings.Convention.FULL_YEAR) {
                BigDecimal back = chargedInYear(ab, DepreciationRules.yearStart(YearMonth.from(date), fs.getFyStartMonth())).min(ab.getAccumulated());
                if (back.signum() > 0) {
                    ab.setAccumulated(ab.getAccumulated().subtract(back));
                    ab.setNbv(ab.getNbv().add(back));
                    depreciation = depreciation.subtract(back);
                    journal.write(org, "DISPOSAL_DEPRECIATION", sourceId, date, List.of(
                            JournalWriter.Line.debit(JournalWriter.Role.ACCUMULATED_DEPRECIATION, back, assetId, a.categoryId(), a.branchId(), ref,
                                    "Depreciation of the year of disposal written back (full-year convention)"),
                            JournalWriter.Line.credit(JournalWriter.Role.DEPRECIATION_EXPENSE, back, assetId, a.categoryId(), a.branchId(), ref,
                                    "Depreciation of the year of disposal written back (full-year convention)")));
                }
            }
            gain = DepreciationRules.round(p.subtract(ab.getNbv()).subtract(c));
            BigDecimal written = ab.getAccumulated().add(ab.getImpairment());
            List<JournalWriter.Line> jl = new ArrayList<>();
            jl.add(JournalWriter.Line.debit(JournalWriter.Role.ACCUMULATED_DEPRECIATION, written, assetId, a.categoryId(), a.branchId(), ref, "Disposal"));
            jl.add(JournalWriter.Line.credit(JournalWriter.Role.ASSET_COST, ab.getCost(), assetId, a.categoryId(), a.branchId(), ref, "Disposal"));
            jl.add(JournalWriter.Line.debit(JournalWriter.Role.PROCEEDS_CLEARING, p.subtract(c), assetId, a.categoryId(), a.branchId(), ref,
                    "Disposal proceeds less costs"));
            // gain: a credit; loss: a debit (the writer puts a negative credit on the debit side)
            jl.add(JournalWriter.Line.credit(JournalWriter.Role.DISPOSAL_GAIN_LOSS, gain, assetId, a.categoryId(), a.branchId(), ref,
                    gain.signum() >= 0 ? "Gain on disposal" : "Loss on disposal"));
            if (ab.getRevaluationSurplus().signum() > 0) {
                jl.add(JournalWriter.Line.debit(JournalWriter.Role.REVALUATION_SURPLUS, ab.getRevaluationSurplus(), assetId, a.categoryId(), a.branchId(),
                        ref, "Revaluation surplus realised"));
                jl.add(JournalWriter.Line.credit(JournalWriter.Role.RETAINED_EARNINGS, ab.getRevaluationSurplus(), assetId, a.categoryId(), a.branchId(),
                        ref, "Revaluation surplus realised"));
            }
            journal.write(org, "DISPOSAL", sourceId, date, jl);
        }
        BigDecimal nbv = ab.getNbv();
        for (AssetBook b : List.of(ab, tb)) {
            b.setStatus(AssetBook.Status.DISPOSED);
            b.setDisposedOn(date);
            cs.save(b);
        }
        cs.flush();
        // the tax pool gets the share of the proceeds it got of the cost: the business share, and cap ÷ cost for a capped car
        BigDecimal taxProceeds = BigDecimal.ZERO;
        if (tb.isCapitalised() && tb.getPoolId() != null) {
            taxProceeds = p;
            BigDecimal cap = settings.current(org).getVehicleCostCap();
            if (tb.isNonCommercialVehicle() && tb.getGraClass() == AssetBook.GraClass.CLASS_2 && cap != null && tb.getCost() != null
                    && tb.getCost().compareTo(cap) > 0) {
                taxProceeds = DepreciationRules.round(p.multiply(cap).divide(tb.getCost(), 10, java.math.RoundingMode.HALF_UP));
            }
            taxProceeds = FinanceRules.businessShare(taxProceeds, tb.getBusinessUsePercent());
        }
        return new Disposed(depreciation, nbv, gain, taxProceeds, ab.isCapitalised());
    }

    /** What posted runs charged an asset's book in the financial year starting {@code yearStart} (catch-ups shared by month). */
    private BigDecimal chargedInYear(AssetBook ab, YearMonth yearStart) {
        return cs.sql("""
                        SELECT dl.amount, dl.months, r.year, r.month FROM depreciation_line dl JOIN depreciation_run r ON r.id = dl.run_id
                        WHERE dl.asset_book_id = :ab AND dl.deleted_at IS NULL AND r.status = 'POSTED' AND r.deleted_at IS NULL
                          AND (r.year > :y OR (r.year = :y AND r.month >= :m))""")
                .param("ab", ab.getId()).param("y", yearStart.getYear()).param("m", yearStart.getMonthValue())
                .list(r -> DepreciationRules.inYear((BigDecimal) r.get(0), ((Number) r.get(1)).intValue(),
                        YearMonth.of(((Number) r.get(2)).intValue(), ((Number) r.get(3)).intValue()), yearStart))
                .stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** An asset's opening balance in the accounting book. */
    public record Opening(BigDecimal cost, LocalDate inServiceDate, AssetBook.Method method, Integer lifeMonths, BigDecimal annualRate,
                          BigDecimal residual, BigDecimal accumulated, YearMonth lastPeriod) {
    }

    /**
     * An asset joining mid-life: its cost, method and life, and the depreciation to the cut-over ({@code lastPeriod}, the
     * last month depreciated). The next run continues from there. 400 {@code OPENING_INVALID} (net book value below 0,
     * accumulated above cost − residual); 409 {@code ALREADY_DEPRECIATED}.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void openingBalance(UUID org, UUID assetId, Opening in) {
        books.sync(org, assetId);
        Book acc = books.book(org, Book.Type.ACCOUNTING);
        AssetBook ab = locked(assetId, acc.getId());
        if (ab.getMonthsCharged() > 0 || ab.getDepreciatedTo() != null
                || ValueAdjustment.query(cs.getEm()).where(ValueAdjustment._assetBookId, ab.getId()).count() > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset is depreciated on the platform already.", "ALREADY_DEPRECIATED");
        }
        BigDecimal cost = FinanceRules.money(in.cost());
        BigDecimal residual = in.residual() == null ? BigDecimal.ZERO : FinanceRules.money(in.residual());
        BigDecimal accumulated = in.accumulated() == null ? BigDecimal.ZERO : FinanceRules.money(in.accumulated());
        if (cost == null || in.inServiceDate() == null || accumulated.compareTo(cost.subtract(residual)) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Accumulated depreciation cannot be above cost less residual value.", "OPENING_INVALID");
        }
        Map<String, Object> before = ValueAdjustmentService.snapshot(ab);
        ab.setCost(cost);
        ab.setInServiceDate(in.inServiceDate());
        if (in.method() != null && in.method() != AssetBook.Method.POOL) ab.setMethod(in.method());
        if (in.lifeMonths() != null) ab.setLifeMonths(FinanceBooks.life(in.lifeMonths()));
        if (in.annualRate() != null) ab.setAnnualRate(FinanceBooks.rate(in.annualRate()));
        ab.setResidual(residual);
        ab.setAccumulated(accumulated);
        ab.setNbv(cost.subtract(accumulated));
        ab.setShadowNbv(ab.getNbv());
        ab.setCapitalised(true);
        if (in.lastPeriod() != null) {
            FinanceSettings fs = settings.current(org);
            YearMonth first = DepreciationRules.firstMonth(in.inServiceDate(), fs.getConvention(), fs.getFyStartMonth());
            int months = in.lastPeriod().isBefore(first) ? 0 : (int) (first.until(in.lastPeriod(), java.time.temporal.ChronoUnit.MONTHS) + 1);
            ab.setMonthsCharged(months);
            ab.setDepreciatedTo(in.lastPeriod().atDay(1));
        }
        ab.setStatus(ab.getNbv().compareTo(ab.getResidual()) <= 0 && ab.getMethod() != AssetBook.Method.NONE
                ? AssetBook.Status.FULLY_DEPRECIATED : FinanceBooks.statusOf(ab, true));
        cs.save(ab);
        // the tax book's cost follows (its pool's opening value comes from poolOpening)
        Book tax = books.book(org, Book.Type.TAX);
        AssetBook tb = locked(assetId, tax.getId());
        tb.setCost(cost);
        tb.setInServiceDate(in.inServiceDate());
        tb.setCapitalised(true);
        cs.save(tb);
        ValueAdjustment v = new ValueAdjustment();
        v.setId(JavaUtils.genId());
        v.setOrganisationId(org);
        v.setAssetId(assetId);
        v.setBookId(acc.getId());
        v.setAssetBookId(ab.getId());
        v.setType(ValueAdjustment.Type.OPENING_BALANCE);
        v.setAmount(accumulated);
        v.setNewValue(ab.getNbv());
        v.setOldValues(JournalWriter.JSON.writeValueAsString(before));
        v.setNewValues(JournalWriter.JSON.writeValueAsString(ValueAdjustmentService.snapshot(ab)));
        v.setEffectiveDate(in.lastPeriod() == null ? in.inServiceDate() : in.lastPeriod().atEndOfMonth());
        v.setReason("Opening balance");
        v.setSourceType("OPENING_BALANCE");
        cs.save(v);
        cs.flush();
    }

    /** A pool's written-down value at the start of a year of assessment (from the import). */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void poolOpening(UUID org, AssetBook.GraClass graClass, String operation, int year, BigDecimal wdv) {
        pools.setOpening(org, graClass, operation, year, wdv);
    }

    private AssetBook locked(UUID asset, UUID book) {
        AssetBook ab = AssetBook.query(cs.getEm()).where(AssetBook._assetId, asset).andWhere(AssetBook._bookId, book)
                .andWhereIsNull(AssetBook._deletedAt).execute();
        if (ab == null) throw new ApiError(HttpStatus.NOT_FOUND, "This asset has no books.", "ASSET_NOT_FOUND");
        cs.getEm().refresh(ab, LockModeType.PESSIMISTIC_WRITE);
        return ab;
    }
}
