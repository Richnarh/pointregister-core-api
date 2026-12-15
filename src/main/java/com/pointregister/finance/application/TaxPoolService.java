package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.finance.domain.*;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * GRA capital allowances: the tax book's assets are written down in pools, one per class (mining and petroleum: one
 * per operation). A pool's year of assessment is the organisation's financial year: opening written-down value
 * (last year's closing, or an imported opening), additions at cost, minus disposal proceeds, the allowance at the rate
 * valid at the start of the year (a versioned table), and the closing value. Proceeds above the pool show as a
 * balancing charge. A year is computed as a draft, recomputed at will, then finalised (locked). The platform
 * calculates and presents; it files nothing, and a tax adviser confirms the figures.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class TaxPoolService {
    private final CrudService cs;
    private final FinanceBooks books;
    private final FinanceSettingsService settings;

    public TaxPoolService(CrudService cs, FinanceBooks books, FinanceSettingsService settings) {
        this.cs = cs;
        this.books = books;
        this.settings = settings;
    }

    /**
     * {@code basisDays}: the days of the basis period the allowance was worked on; {@code repairs}: the year's repairs and
     * improvements, {@code repairsAdded} the part above the limit that joined the pool; {@code allowanceNote}: SMALL_POOL
     * or POOL_EMPTIED when the pool was allowed in full.
     */
    public record YearView(UUID id, int year, BigDecimal openingWdv, BigDecimal additions, BigDecimal disposalProceeds, BigDecimal allowance,
                           BigDecimal balancingCharge, BigDecimal closingWdv, boolean openingImported, TaxPoolYear.Status status,
                           OffsetDateTime computedAt, OffsetDateTime finalisedAt, long version, Integer basisDays, BigDecimal repairs,
                           BigDecimal repairsAdded, String allowanceNote) {
    }

    public record PoolView(UUID id, AssetBook.GraClass graClass, String operation, String name, BigDecimal rate, String method, long assets,
                           List<YearView> years) {
    }

    public record NewPool(AssetBook.GraClass graClass, String operation) {
    }

    /**
     * {@code basisDays}: the days of the basis period when it is not the financial year (a first or a change-over year;
     * 1 to 731; kept when not sent, a whole year at first); {@code repairs}: the year's repairs and improvements on the
     * pool's assets (kept when not sent).
     */
    public record Compute(Boolean finalise, Long version, Integer basisDays, BigDecimal repairs) {
        public Compute(Boolean finalise, Long version) {
            this(finalise, version, null, null);
        }
    }

    /** {@code GET /tax/pools}: every pool, with its rate today, the assets in it and its years (newest first). */
    public List<PoolView> pools() {
        Map<UUID, Long> counts = new HashMap<>();
        cs.sql("SELECT pool_id, count(*) AS n FROM asset_book WHERE pool_id IS NOT NULL AND deleted_at IS NULL AND status <> 'DISPOSED' GROUP BY pool_id")
                .list(r -> new Object[]{r.get(0), r.get(1)}).forEach(r -> counts.put((UUID) r[0], ((Number) r[1]).longValue()));
        LocalDate today = AppTime.today();
        return TaxPool.query(cs.getEm()).whereIsNull(TaxPool._deletedAt).orderByAsc(TaxPool._graClass).list().stream().map(p -> {
            GraClassRate rate = rate(p.getGraClass(), today);
            List<YearView> years = TaxPoolYear.query(cs.getEm()).where(TaxPoolYear._poolId, p.getId()).orderByDesc(TaxPoolYear._year).list()
                    .stream().map(TaxPoolService::view).toList();
            return new PoolView(p.getId(), p.getGraClass(), p.getOperation(), p.getName(), rate == null ? null : rate.getRate(),
                    rate == null ? null : rate.getMethod().name(), counts.getOrDefault(p.getId(), 0L), years);
        }).toList();
    }

    /** {@code POST /tax/pools}: a pool for one mining or petroleum operation (each has its own). 400 {@code POOL_INVALID}; 409 {@code POOL_EXISTS}. */
    @Transactional
    public PoolView create(NewPool in) {
        if (in.graClass() != AssetBook.GraClass.MINING && in.graClass() != AssetBook.GraClass.PETROLEUM) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Pools of their own are for mining and petroleum operations.", "POOL_INVALID");
        }
        String op = in.operation() == null ? "" : in.operation().trim();
        if (op.isEmpty() || op.length() > 120) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the operation.", "POOL_INVALID");
        boolean exists = TaxPool.query(cs.getEm()).where(TaxPool._graClass, in.graClass()).andWhere(TaxPool._operation, op)
                .andWhereIsNull(TaxPool._deletedAt).count() > 0;
        if (exists) throw new ApiError(HttpStatus.CONFLICT, "This operation has a pool already.", "POOL_EXISTS");
        TaxPool p = new TaxPool();
        p.setId(JavaUtils.genId());
        p.setOrganisationId(CurrentUser.organisationId());
        p.setGraClass(in.graClass());
        p.setOperation(op);
        p.setName(in.graClass().name() + " – " + op);
        cs.save(p);
        cs.flush();
        return pools().stream().filter(v -> v.id().equals(p.getId())).findFirst().orElseThrow();
    }

    /**
     * {@code POST /tax/pools/{id}/years/{year}}: computes the year (a draft; {@code finalise: true} locks it). 404
     * {@code POOL_NOT_FOUND}; 409 {@code YEAR_FINAL}, {@code RATE_MISSING}, {@code PREVIOUS_YEAR_DRAFT} (finalise the
     * year before first).
     */
    @Transactional
    public YearView compute(UUID poolId, int year, Compute in) {
        UUID org = CurrentUser.organisationId();
        TaxPool p = cs.findById(TaxPool.class, poolId).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Tax pool not found", "POOL_NOT_FOUND"));
        books.sync(org, null);
        FinanceSettings fs = settings.current(org);
        LocalDate start = LocalDate.of(year, fs.getFyStartMonth(), 1);
        LocalDate end = start.plusYears(1);
        GraClassRate rate = rate(p.getGraClass(), start);
        if (rate == null) throw new ApiError(HttpStatus.CONFLICT, "No GRA rate is set for this class and year.", "RATE_MISSING");
        TaxPoolYear y = row(org, p.getId(), year);
        if (y.getStatus() == TaxPoolYear.Status.FINAL) throw new ApiError(HttpStatus.CONFLICT, "This year is final.", "YEAR_FINAL");
        TaxPoolYear previous = TaxPoolYear.query(cs.getEm()).where(TaxPoolYear._poolId, p.getId()).andWhere(TaxPoolYear._year, year - 1).execute();
        boolean finalise = in != null && Boolean.TRUE.equals(in.finalise());
        if (finalise && previous != null && previous.getStatus() != TaxPoolYear.Status.FINAL) {
            throw new ApiError(HttpStatus.CONFLICT, "Finalise " + (year - 1) + " first.", "PREVIOUS_YEAR_DRAFT");
        }
        BigDecimal opening = y.isOpeningImported() ? y.getOpeningWdv() : previous != null ? previous.getClosingWdv() : BigDecimal.ZERO;
        // the cost cap is for cars not used commercially (class 2), not for trucks, buses or plant
        BigDecimal cap = p.getGraClass() == AssetBook.GraClass.CLASS_2 ? fs.getVehicleCostCap() : null;
        // the basis period sent, else the one computed before, else a whole year (365 ÷ 365, leap or not)
        int basisDays = in != null && in.basisDays() != null ? FinanceRules.basisDays(in.basisDays())
                : y.getBasisDays() != null ? y.getBasisDays() : 365;
        BigDecimal repairs = in != null && in.repairs() != null ? FinanceRules.money(in.repairs()) : y.getRepairs();
        if (repairs != null && repairs.signum() < 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Repairs are 0 or more.", "AMOUNT_INVALID");

        // the pool's assets: cost of those placed in service in the year, additions to older ones, the straight-line base
        BigDecimal additions = BigDecimal.ZERO;
        BigDecimal slAllowance = BigDecimal.ZERO;
        List<Object[]> assets = cs.sql("""
                        SELECT t.id, t.asset_id, t.cost, t.in_service_date, t.status, t.disposed_on, acc.life_months, t.accumulated,
                               t.business_use_percent, t.non_commercial_vehicle
                        FROM asset_book t
                        JOIN book tb ON tb.id = t.book_id AND tb.type = 'TAX'
                        LEFT JOIN asset_book acc ON acc.asset_id = t.asset_id AND acc.id <> t.id AND acc.deleted_at IS NULL
                        WHERE t.pool_id = :pool AND t.deleted_at IS NULL AND t.capitalised""")
                .param("pool", p.getId())
                .list(r -> new Object[]{r.get(0), r.get(1), r.get(2), r.get(3), r.get(4), r.get(5), r.get(6), r.get(7), r.get(8), r.get(9)});
        Map<UUID, BigDecimal> perAsset = new HashMap<>();
        boolean older = false;
        int remaining = 0;
        int inYear = 0;
        for (Object[] a : assets) {
            BigDecimal cost = (BigDecimal) a[2];
            BigDecimal fullCost = cost;
            boolean capped = cap != null && Boolean.TRUE.equals(a[9]);
            LocalDate inService = a[3] == null ? null : LocalDate.parse(a[3].toString());
            LocalDate disposedOn = a[5] == null ? null : LocalDate.parse(a[5].toString());
            if (inService == null || !inService.isBefore(end)) continue;
            if (disposedOn != null && disposedOn.isBefore(start)) continue;
            inYear++;
            if (disposedOn == null || !disposedOn.isBefore(end)) remaining++;
            if (capped && cost.compareTo(cap) > 0) cost = cap;
            // only the share used in the business joins the pool
            cost = FinanceRules.businessShare(cost, (BigDecimal) a[8]);
            if (!inService.isBefore(start)) {
                additions = additions.add(cost);
            } else {
                older = true;
                // older assets: what was added to them this year, as far as it fits under the cap, and the business share
                Object[] sums = cs.sql("""
                                SELECT coalesce(sum(amount) FILTER (WHERE effective_date < :end), 0) AS in_year, coalesce(sum(amount), 0) AS since
                                FROM value_adjustment
                                WHERE asset_book_id = :ab AND type = 'ADDITION' AND effective_date >= :start AND deleted_at IS NULL""")
                        .param("ab", a[0]).param("start", start).param("end", end).list(r -> new Object[]{r.get(0), r.get(1)}).getFirst();
                BigDecimal added = FinanceRules.cappedAddition(fullCost, (BigDecimal) sums[1], (BigDecimal) sums[0], capped ? cap : null);
                additions = additions.add(FinanceRules.businessShare(added, (BigDecimal) a[8]));
            }
            // straight line and useful life: each asset's allowance, never more than what is left of it (allowances of
            // finalised years are kept on its tax book)
            BigDecimal yearly = switch (rate.getMethod()) {
                case STRAIGHT_LINE -> cost.multiply(rate.getRate()).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
                case USEFUL_LIFE -> {
                    int life = a[6] == null ? 0 : ((Number) a[6]).intValue();
                    yield life > 0 ? cost.multiply(BigDecimal.valueOf(12)).divide(BigDecimal.valueOf(life), 10, RoundingMode.HALF_UP) : BigDecimal.ZERO;
                }
                case REDUCING_BALANCE -> BigDecimal.ZERO;
            };
            if (yearly.signum() > 0) {
                BigDecimal left = cost.subtract(a[7] == null ? BigDecimal.ZERO : (BigDecimal) a[7]).max(BigDecimal.ZERO);
                BigDecimal allow = DepreciationRules.round(yearly.min(left));
                perAsset.put((UUID) a[0], allow);
                slAllowance = slAllowance.add(allow);
            }
        }
        if (older && previous == null && !y.isOpeningImported()) {
            throw new ApiError(HttpStatus.CONFLICT, "Compute " + (year - 1) + " first, or import this year's opening value.", "PREVIOUS_YEAR_MISSING");
        }
        BigDecimal proceeds = cs.sql("""
                        SELECT coalesce(sum(i.tax_proceeds), 0) AS total
                        FROM disposal_item i JOIN disposal d ON d.id = i.disposal_id
                        JOIN asset_book t ON t.asset_id = i.asset_id AND t.pool_id = :pool AND t.deleted_at IS NULL
                        WHERE d.status = 'EXECUTED' AND d.deleted_at IS NULL AND i.deleted_at IS NULL
                          AND d.disposal_date >= :start AND d.disposal_date < :end""")
                .param("pool", p.getId()).param("start", start).param("end", end).scalar(BigDecimal.class);

        FinanceRules.PoolYear py = FinanceRules.poolYear(rate.getMethod(), rate.getRate(), opening, additions, proceeds, slAllowance,
                new FinanceRules.PoolExtras(basisDays, repairs, graRule("REPAIRS_LIMIT_PERCENT", start), graRule("SMALL_POOL_LIMIT", start),
                        rate.isPooled() && inYear > 0 && remaining == 0));
        y.setOpeningWdv(py.opening());
        y.setAdditions(py.additions());
        y.setDisposalProceeds(py.proceeds());
        y.setAllowance(py.allowance());
        y.setBalancingCharge(py.balancingCharge());
        y.setClosingWdv(py.closing());
        y.setBasisDays(basisDays);
        y.setRepairs(repairs == null ? BigDecimal.ZERO : repairs);
        y.setRepairsAdded(py.repairsAdded());
        y.setAllowanceNote(py.note());
        y.setComputedAt(AppTime.now());
        if (finalise) {
            // the allowance of straight-line classes is kept per asset, so a fully allowed asset gets nothing more
            BigDecimal scale = slAllowance.signum() == 0 ? BigDecimal.ZERO
                    : py.allowance().divide(slAllowance, 10, RoundingMode.HALF_UP).min(BigDecimal.ONE);
            for (Map.Entry<UUID, BigDecimal> e : perAsset.entrySet()) {
                AssetBook tb = cs.getEm().find(AssetBook.class, e.getKey(), LockModeType.PESSIMISTIC_WRITE);
                BigDecimal allow = DepreciationRules.round(e.getValue().multiply(scale));
                tb.setAccumulated(tb.getAccumulated().add(allow));
                tb.setNbv(tb.getNbv().subtract(allow));
                cs.save(tb);
            }
            y.setStatus(TaxPoolYear.Status.FINAL);
            y.setFinalisedAt(AppTime.now());
            y.setFinalisedByMembershipId(CurrentUser.membershipId());
        }
        cs.save(y);
        cs.flush();
        return view(y);
    }

    /** An opening written-down value from the opening balance import (the year it starts). In the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void setOpening(UUID org, AssetBook.GraClass graClass, String operation, int year, BigDecimal wdv) {
        TaxPool p = operation == null || operation.isBlank() ? books.pool(org, graClass)
                : TaxPool.query(cs.getEm()).where(TaxPool._graClass, graClass).andWhere(TaxPool._operation, operation.trim())
                .andWhereIsNull(TaxPool._deletedAt).execute();
        if (p == null) throw new ApiError(HttpStatus.NOT_FOUND, "Tax pool not found", "POOL_NOT_FOUND");
        TaxPoolYear y = row(org, p.getId(), year);
        if (y.getStatus() == TaxPoolYear.Status.FINAL) throw new ApiError(HttpStatus.CONFLICT, "This year is final.", "YEAR_FINAL");
        y.setOpeningWdv(FinanceRules.money(wdv));
        y.setOpeningImported(true);
        cs.save(y);
        cs.flush();
    }

    /** An amount of the Third Schedule valid on a day (gra_rule, versioned); null when none is set. */
    BigDecimal graRule(String code, LocalDate on) {
        return cs.sql("""
                        SELECT amount FROM gra_rule WHERE code = :code AND valid_from <= :on AND (valid_to IS NULL OR valid_to >= :on)
                        ORDER BY valid_from DESC LIMIT 1""")
                .param("code", code).param("on", on).scalar(BigDecimal.class);
    }

    /** The rate of a class valid on a day (the latest that started by then). */
    GraClassRate rate(AssetBook.GraClass graClass, LocalDate on) {
        return GraClassRate.query(cs.getEm()).where(GraClassRate._graClass, graClass).andWhere(GraClassRate._validFrom, "<=", on)
                .orderByDesc(GraClassRate._validFrom).list().stream()
                .filter(r -> r.getValidTo() == null || !r.getValidTo().isBefore(on)).findFirst().orElse(null);
    }

    private TaxPoolYear row(UUID org, UUID poolId, int year) {
        cs.sql("""
                        INSERT INTO tax_pool_year (id, organisation_id, pool_id, year) VALUES (:id, :org, :pool, :year)
                        ON CONFLICT (organisation_id, pool_id, year) DO NOTHING""")
                .param("id", JavaUtils.genId()).param("org", org).param("pool", poolId).param("year", year).update();
        TaxPoolYear y = TaxPoolYear.query(cs.getEm()).where(TaxPoolYear._poolId, poolId).andWhere(TaxPoolYear._year, year).execute();
        cs.getEm().refresh(y, LockModeType.PESSIMISTIC_WRITE);
        return y;
    }

    static YearView view(TaxPoolYear y) {
        return new YearView(y.getId(), y.getYear(), y.getOpeningWdv(), y.getAdditions(), y.getDisposalProceeds(), y.getAllowance(),
                y.getBalancingCharge(), y.getClosingWdv(), y.isOpeningImported(), y.getStatus(), y.getComputedAt(), y.getFinalisedAt(), y.getVersion(),
                y.getBasisDays(), y.getRepairs(), y.getRepairsAdded(), y.getAllowanceNote());
    }
}
