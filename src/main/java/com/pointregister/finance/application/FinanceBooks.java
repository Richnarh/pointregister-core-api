package com.pointregister.finance.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.finance.domain.*;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The organisation's two books and each asset's record in them. An asset on the register gets its records from its
 * category's finance defaults (method, life, residual %, GRA class, measurement): capitalised when its cost reaches
 * the threshold (below it: tracked, never depreciated), INCOMPLETE while its cost or date in service is missing. The
 * tax book holds its GRA class and pool. Until a record is first depreciated it follows the register (cost and date);
 * afterwards it changes only through value adjustments.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class FinanceBooks {
    private final CrudService cs;
    private final AccessService access;
    private final AssetLedger ledger;
    private final FinanceSettingsService settings;

    public FinanceBooks(CrudService cs, AccessService access, AssetLedger ledger, FinanceSettingsService settings) {
        this.cs = cs;
        this.access = access;
        this.ledger = ledger;
        this.settings = settings;
    }

    // ---- views and requests

    public record BookView(UUID id, Book.Type type, String name) {
    }

    public record AssetBookView(UUID id, UUID assetId, UUID bookId, Book.Type bookType, boolean capitalised, BigDecimal cost,
                                LocalDate inServiceDate, AssetBook.Method method, BigDecimal annualRate, Integer lifeMonths, BigDecimal residual,
                                String meterFieldKey, BigDecimal totalUnits, BigDecimal unitsUsed, BigDecimal accumulated, BigDecimal impairment,
                                BigDecimal nbv, int monthsCharged, LocalDate depreciatedTo, AssetBook.Measurement measurement,
                                BigDecimal revaluationSurplus, AssetBook.GraClass graClass, UUID poolId, AssetBook.Status status,
                                LocalDate disposedOn, long version, BigDecimal businessUsePercent, boolean nonCommercialVehicle) {
    }

    /**
     * Overrides before the first charge (after it: value adjustments); {@code reason} is required. Tax book only:
     * {@code businessUsePercent} (1 to 100; the share of cost and proceeds that joins the pool) and
     * {@code nonCommercialVehicle} (a car not used commercially: its cost is capped in class 2).
     */
    public record BookChange(Long version, String reason, Boolean capitalised, BigDecimal cost, LocalDate inServiceDate, AssetBook.Method method,
                             BigDecimal annualRate, Integer lifeMonths, BigDecimal residual, String meterFieldKey, BigDecimal totalUnits,
                             AssetBook.Measurement measurement, AssetBook.GraClass graClass, UUID poolId, BigDecimal businessUsePercent,
                             Boolean nonCommercialVehicle) {
        public BookChange(Long version, String reason, Boolean capitalised, BigDecimal cost, LocalDate inServiceDate, AssetBook.Method method,
                          BigDecimal annualRate, Integer lifeMonths, BigDecimal residual, String meterFieldKey, BigDecimal totalUnits,
                          AssetBook.Measurement measurement, AssetBook.GraClass graClass, UUID poolId) {
            this(version, reason, capitalised, cost, inServiceDate, method, annualRate, lifeMonths, residual, meterFieldKey, totalUnits, measurement,
                    graClass, poolId, null, null);
        }
    }

    public record CategoryDefaults(UUID categoryId, AssetBook.Method method, BigDecimal annualRate, Integer lifeMonths,
                                   BigDecimal residualPercent, String meterFieldKey, BigDecimal totalUnits, AssetBook.GraClass graClass,
                                   AssetBook.Measurement measurement, long version) {
    }

    // ---- books and pools

    /** The organisation's books, made when first needed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Book book(UUID org, Book.Type type) {
        cs.sql("""
                        INSERT INTO book (id, organisation_id, type, name) VALUES (:id, :org, :type, :name)
                        ON CONFLICT (organisation_id, type) DO NOTHING""")
                .param("id", JavaUtils.genId()).param("org", org).param("type", type.name())
                .param("name", type == Book.Type.ACCOUNTING ? "Accounting book" : "Tax book (GRA capital allowances)").update();
        return Book.query(cs.getEm()).where(Book._organisationId, org).andWhere(Book._type, type).execute();
    }

    /** A read: the books when they exist (none before the first finance write). */
    public List<BookView> books() {
        return Book.query(cs.getEm()).whereIsNull(Book._deletedAt).orderByAsc(Book._type).list().stream()
                .map(b -> new BookView(b.getId(), b.getType(), b.getName())).toList();
    }

    /** The class pool (no operation), made when first needed; null for no allowance. */
    @Transactional(propagation = Propagation.MANDATORY)
    public TaxPool pool(UUID org, AssetBook.GraClass graClass) {
        if (graClass == null || graClass == AssetBook.GraClass.NONE) return null;
        TaxPool p = TaxPool.query(cs.getEm()).where(TaxPool._graClass, graClass).andWhereIsNull(TaxPool._operation)
                .andWhereIsNull(TaxPool._deletedAt).execute();
        if (p != null) return p;
        p = new TaxPool();
        p.setId(JavaUtils.genId());
        p.setOrganisationId(org);
        p.setGraClass(graClass);
        p.setName(graClass.name().replace('_', ' '));
        cs.save(p);
        cs.flush();
        return p;
    }

    // ---- the assets' records

    /**
     * Makes or refreshes the books of the organisation's assets on the register (all of them, or one): a new asset gets
     * its records; a record never depreciated follows the register's cost and date. In the caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void sync(UUID org, UUID onlyAsset) {
        Book acc = book(org, Book.Type.ACCOUNTING);
        Book tax = book(org, Book.Type.TAX);
        FinanceSettings fs = settings.current(org);
        String one = onlyAsset == null ? "" : " AND a.id = :asset";
        var q = cs.sql("""
                SELECT a.id, a.category_id, a.acquisition_cost, coalesce(a.in_service_date, a.acquisition_date) AS in_service,
                       a.useful_life_months AS asset_life, c.useful_life_months AS category_life, a.attributes ->> 'pfm_class' AS pfm_class
                FROM asset a JOIN asset_category c ON c.id = a.category_id
                WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""" + one)
                .param("org", org);
        if (onlyAsset != null) q.param("asset", onlyAsset);
        List<Object[]> rows = q.list(r -> new Object[]{r.get(0), r.get(1), r.get(2), r.get(3), r.get(4), r.get(5), r.get(6)});
        Map<UUID, CategoryFinance> defaults = new HashMap<>();
        CategoryFinance.query(cs.getEm()).whereIsNull(CategoryFinance._deletedAt).list().forEach(d -> defaults.put(d.getCategoryId(), d));
        Map<String, AssetBook> existing = new HashMap<>();
        var eq = AssetBook.query(cs.getEm()).whereIsNull(AssetBook._deletedAt);
        if (onlyAsset != null) eq.andWhere(AssetBook._assetId, onlyAsset);
        eq.list().forEach(b -> existing.put(b.getAssetId() + ":" + b.getBookId(), b));
        for (Object[] r : rows) {
            UUID asset = (UUID) r[0];
            UUID category = (UUID) r[1];
            BigDecimal cost = r[2] == null ? null : new BigDecimal(r[2].toString());
            LocalDate inService = r[3] == null ? null : LocalDate.parse(r[3].toString());
            // boxed on purpose: an int branch in a ternary would unbox the null of "no life anywhere"
            Integer life = r[4] != null ? Integer.valueOf(((Number) r[4]).intValue())
                    : r[5] != null ? Integer.valueOf(((Number) r[5]).intValue()) : FinanceRules.pfmLifeMonths((String) r[6]);
            CategoryFinance d = defaults.get(category);
            for (Book b : List.of(acc, tax)) {
                AssetBook ab = existing.get(asset + ":" + b.getId());
                boolean fresh = ab == null;
                if (fresh) {
                    ab = new AssetBook();
                    ab.setId(JavaUtils.genId());
                    ab.setOrganisationId(org);
                    ab.setAssetId(asset);
                    ab.setBookId(b.getId());
                    if (b.getType() == Book.Type.ACCOUNTING) {
                        ab.setMethod(d == null ? AssetBook.Method.STRAIGHT_LINE : d.getMethod());
                        ab.setAnnualRate(d == null ? null : d.getAnnualRate());
                        ab.setLifeMonths(d != null && d.getLifeMonths() != null ? d.getLifeMonths() : life);
                        ab.setMeterFieldKey(d == null ? null : d.getMeterFieldKey());
                        ab.setTotalUnits(d == null ? null : d.getTotalUnits());
                        ab.setMeasurement(d == null ? AssetBook.Measurement.COST : d.getMeasurement());
                    } else {
                        ab.setMethod(AssetBook.Method.POOL);
                        AssetBook.GraClass gc = d == null ? AssetBook.GraClass.CLASS_3 : d.getGraClass();
                        ab.setGraClass(gc);
                        TaxPool pool = pool(org, gc);
                        ab.setPoolId(pool == null ? null : pool.getId());
                    }
                }
                // never depreciated: the register's cost and date still decide
                if (fresh || (ab.getMonthsCharged() == 0 && ab.getDepreciatedTo() == null && ab.getStatus() != AssetBook.Status.DISPOSED
                        && !ab.isOverridden() && !adjusted(ab.getId()))) {
                    BigDecimal c = cost == null ? BigDecimal.ZERO : cost;
                    ab.setCost(c);
                    ab.setInServiceDate(inService);
                    ab.setCapitalised(cost != null && cost.compareTo(fs.getCapThreshold()) >= 0);
                    BigDecimal residualPct = d == null ? BigDecimal.ZERO : d.getResidualPercent();
                    if (b.getType() == Book.Type.ACCOUNTING) ab.setResidual(DepreciationRules.residual(c, residualPct));
                    ab.setNbv(c);
                    ab.setShadowNbv(c);
                    ab.setAccumulated(BigDecimal.ZERO);
                    ab.setStatus(statusOf(ab, cost != null));
                    cs.save(ab);
                }
            }
        }
        cs.flush();
    }

    /** ACTIVE, or INCOMPLETE while something it needs to be depreciated is missing. */
    static AssetBook.Status statusOf(AssetBook ab, boolean hasCost) {
        if (!hasCost || ab.getInServiceDate() == null) return AssetBook.Status.INCOMPLETE;
        if (ab.getMethod() == AssetBook.Method.STRAIGHT_LINE && ab.getLifeMonths() == null) return AssetBook.Status.INCOMPLETE;
        if (ab.getMethod() == AssetBook.Method.REDUCING_BALANCE && ab.getAnnualRate() == null) return AssetBook.Status.INCOMPLETE;
        if (ab.getMethod() == AssetBook.Method.UNITS_OF_PRODUCTION && (ab.getTotalUnits() == null || ab.getMeterFieldKey() == null)) {
            return AssetBook.Status.INCOMPLETE;
        }
        return AssetBook.Status.ACTIVE;
    }

    private boolean adjusted(UUID assetBookId) {
        return ValueAdjustment.query(cs.getEm()).where(ValueAdjustment._assetBookId, assetBookId).count() > 0;
    }

    /** {@code GET /assets/{id}/books}: both books of an asset in reach (made or refreshed first). 404 {@code ASSET_NOT_FOUND}. */
    @Transactional
    public List<AssetBookView> assetBooks(UUID assetId) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        sync(CurrentUser.organisationId(), a.id());
        Map<UUID, Book.Type> types = new HashMap<>();
        Book.query(cs.getEm()).list().forEach(b -> types.put(b.getId(), b.getType()));
        return AssetBook.query(cs.getEm()).where(AssetBook._assetId, a.id()).andWhereIsNull(AssetBook._deletedAt).list().stream()
                .sorted(Comparator.comparing(b -> types.get(b.getBookId())))
                .map(b -> view(b, types.get(b.getBookId()))).toList();
    }

    /**
     * {@code PATCH /assets/{id}/books/{bookId}}: overrides with a reason (400 {@code REASON_REQUIRED}). Once depreciated
     * (or adjusted), the cost, date, method, life, residual and units change only by a value adjustment (409
     * {@code USE_VALUE_ADJUSTMENT}); the GRA class and pool may still change. 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public AssetBookView update(UUID assetId, UUID bookId, BookChange in) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        AssetBook ab = AssetBook.query(cs.getEm()).where(AssetBook._assetId, a.id()).andWhere(AssetBook._bookId, bookId)
                .andWhereIsNull(AssetBook._deletedAt).execute();
        if (ab == null) throw new ApiError(HttpStatus.NOT_FOUND, "Book not found", "BOOK_NOT_FOUND");
        if (in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(ab, LockModeType.PESSIMISTIC_WRITE);
        if (in.version() != ab.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This book was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (in.reason() == null || in.reason().isBlank()) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why it is overridden.", "REASON_REQUIRED");
        if (ab.getStatus() == AssetBook.Status.DISPOSED) throw new ApiError(HttpStatus.CONFLICT, "This asset was disposed of.", "ASSET_DISPOSED");
        boolean charged = ab.getMonthsCharged() > 0 || ab.getDepreciatedTo() != null;
        boolean adjusted = adjusted(ab.getId());
        // an adjusted book still missing what it needs (its date, life ...) may be completed, but its cost moves by adjustments
        boolean started = charged || (adjusted && ab.getStatus() != AssetBook.Status.INCOMPLETE);
        boolean valueChange = in.capitalised() != null || in.cost() != null || in.inServiceDate() != null || in.method() != null
                || in.annualRate() != null || in.lifeMonths() != null || in.residual() != null || in.totalUnits() != null || in.meterFieldKey() != null;
        if ((started && valueChange) || (adjusted && (in.cost() != null || in.capitalised() != null))) {
            throw new ApiError(HttpStatus.CONFLICT, "This book is already depreciated or adjusted: change it with a value adjustment.",
                    "USE_VALUE_ADJUSTMENT");
        }
        if (valueChange) ab.setOverridden(true);
        Book.Type type = cs.findById(Book.class, ab.getBookId()).map(Book::getType).orElseThrow();
        if (in.method() == AssetBook.Method.POOL && type == Book.Type.ACCOUNTING) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Pools are for the tax book.", "METHOD_INVALID");
        }
        if (in.capitalised() != null) ab.setCapitalised(in.capitalised());
        if (in.cost() != null) {
            ab.setCost(FinanceRules.money(in.cost()));
            ab.setNbv(ab.getCost());
            ab.setShadowNbv(ab.getCost());
        }
        if (in.inServiceDate() != null) ab.setInServiceDate(in.inServiceDate());
        if (in.method() != null) ab.setMethod(in.method());
        if (in.annualRate() != null) ab.setAnnualRate(rate(in.annualRate()));
        if (in.lifeMonths() != null) ab.setLifeMonths(life(in.lifeMonths()));
        if (in.residual() != null) ab.setResidual(residual(in.residual(), ab.getCost()));
        if (in.meterFieldKey() != null) ab.setMeterFieldKey(in.meterFieldKey().isBlank() ? null : in.meterFieldKey().trim());
        if (in.totalUnits() != null) ab.setTotalUnits(in.totalUnits().signum() > 0 ? in.totalUnits() : null);
        if (in.measurement() != null) ab.setMeasurement(in.measurement());
        if (in.graClass() != null && type == Book.Type.TAX) {
            ab.setGraClass(in.graClass());
            TaxPool pool = pool(ab.getOrganisationId(), in.graClass());
            ab.setPoolId(pool == null ? null : pool.getId());
        }
        if (in.poolId() != null && type == Book.Type.TAX) {
            TaxPool p = cs.findById(TaxPool.class, in.poolId()).filter(x -> x.getDeletedAt() == null).orElse(null);
            if (p == null || p.getGraClass() != ab.getGraClass()) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a pool of the asset's class.", "POOL_INVALID");
            }
            ab.setPoolId(p.getId());
        }
        if (type == Book.Type.TAX) {
            if (in.businessUsePercent() != null) ab.setBusinessUsePercent(FinanceRules.businessUsePercent(in.businessUsePercent()));
            if (in.nonCommercialVehicle() != null) ab.setNonCommercialVehicle(in.nonCommercialVehicle());
        } else if (in.businessUsePercent() != null || in.nonCommercialVehicle() != null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Business use and the vehicle cap are set on the tax book.", "TAX_BOOK_ONLY");
        }
        if (!started) ab.setStatus(statusOf(ab, ab.getCost() != null && (ab.getCost().signum() > 0 || !ab.isCapitalised())));
        cs.save(ab);
        cs.flush();
        return view(ab, type);
    }

    // ---- category defaults

    public List<CategoryDefaults> categoryDefaults() {
        return CategoryFinance.query(cs.getEm()).whereIsNull(CategoryFinance._deletedAt).list().stream()
                .filter(d -> access.sectorScope().all() || categorySector(d.getCategoryId()) != null).map(FinanceBooks::defaults).toList();
    }

    /**
     * {@code PUT /finance/category-defaults/{categoryId}}: the defaults new assets of the category start from (version -1
     * for the first save). 404 {@code CATEGORY_NOT_FOUND}; 400 {@code METHOD_INVALID}, {@code RATE_INVALID},
     * {@code LIFE_INVALID}, {@code RESIDUAL_INVALID}.
     */
    @Transactional
    public CategoryDefaults saveDefaults(UUID categoryId, CategoryDefaults in) {
        if (categorySector(categoryId) == null) throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
        CategoryFinance d = CategoryFinance.query(cs.getEm()).where(CategoryFinance._categoryId, categoryId)
                .andWhereIsNull(CategoryFinance._deletedAt).execute();
        long current = d == null ? -1 : d.getVersion();
        if (in.version() != current) {
            throw new ApiError(HttpStatus.CONFLICT, "These defaults were changed by someone else. Reload them and try again.", "VERSION_CONFLICT");
        }
        if (d == null) {
            d = new CategoryFinance();
            d.setId(JavaUtils.genId());
            d.setOrganisationId(CurrentUser.organisationId());
            d.setCategoryId(categoryId);
        }
        if (in.method() == AssetBook.Method.POOL) throw new ApiError(HttpStatus.BAD_REQUEST, "Pools are for the tax book.", "METHOD_INVALID");
        d.setMethod(in.method() == null ? AssetBook.Method.STRAIGHT_LINE : in.method());
        d.setAnnualRate(in.annualRate() == null ? null : rate(in.annualRate()));
        d.setLifeMonths(in.lifeMonths() == null ? null : life(in.lifeMonths()));
        BigDecimal pct = in.residualPercent() == null ? BigDecimal.ZERO : in.residualPercent();
        if (pct.signum() < 0 || pct.compareTo(BigDecimal.valueOf(100)) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The residual is 0 to under 100 %.", "RESIDUAL_INVALID");
        }
        d.setResidualPercent(pct);
        d.setMeterFieldKey(in.meterFieldKey() == null || in.meterFieldKey().isBlank() ? null : in.meterFieldKey().trim());
        d.setTotalUnits(in.totalUnits());
        d.setGraClass(in.graClass() == null ? AssetBook.GraClass.CLASS_3 : in.graClass());
        d.setMeasurement(in.measurement() == null ? AssetBook.Measurement.COST : in.measurement());
        cs.save(d);
        cs.flush();
        return defaults(d);
    }

    private String categorySector(UUID categoryId) {
        if (categoryId == null) return null;
        List<String> s = cs.sql("SELECT sector_code FROM asset_category WHERE id = :id AND deleted_at IS NULL")
                .param("id", categoryId).list(r -> r.getString(0));
        if (s.isEmpty() || !access.sectorScope().reaches(s.getFirst())) return null;
        return s.getFirst();
    }

    // ---- helpers

    static BigDecimal rate(BigDecimal r) {
        if (r.signum() <= 0 || r.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An annual rate is above 0 and at most 100 %.", "RATE_INVALID");
        }
        return r;
    }

    static Integer life(Integer months) {
        if (months < 1 || months > 1200) throw new ApiError(HttpStatus.BAD_REQUEST, "A useful life is 1 to 1200 months.", "LIFE_INVALID");
        return months;
    }

    static BigDecimal residual(BigDecimal residual, BigDecimal cost) {
        BigDecimal r = FinanceRules.money(residual);
        if (cost != null && r.compareTo(cost) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The residual value cannot be above the cost.", "RESIDUAL_INVALID");
        }
        return r;
    }

    static CategoryDefaults defaults(CategoryFinance d) {
        return new CategoryDefaults(d.getCategoryId(), d.getMethod(), d.getAnnualRate(), d.getLifeMonths(), d.getResidualPercent(),
                d.getMeterFieldKey(), d.getTotalUnits(), d.getGraClass(), d.getMeasurement(), d.getVersion());
    }

    public static AssetBookView view(AssetBook b, Book.Type type) {
        return new AssetBookView(b.getId(), b.getAssetId(), b.getBookId(), type, b.isCapitalised(), b.getCost(), b.getInServiceDate(),
                b.getMethod(), b.getAnnualRate(), b.getLifeMonths(), b.getResidual(), b.getMeterFieldKey(), b.getTotalUnits(), b.getUnitsUsed(),
                b.getAccumulated(), b.getImpairment(), b.getNbv(), b.getMonthsCharged(), b.getDepreciatedTo(), b.getMeasurement(),
                b.getRevaluationSurplus(), b.getGraClass(), b.getPoolId(), b.getStatus(), b.getDisposedOn(), b.getVersion(),
                b.getBusinessUsePercent(), b.isNonCommercialVehicle() && b.getGraClass() == AssetBook.GraClass.CLASS_2);
    }

    static OffsetDateTime now() {
        return com.pointregister.utils.AppTime.now();
    }
}
