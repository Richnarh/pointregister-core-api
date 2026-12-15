package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.finance.domain.*;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Monthly depreciation runs of the accounting book (the tax book is computed yearly, per pool).
 * <ol>
 *   <li>Draft (DEPRECIATION_RUN): every capitalised asset's charge up to the month (several months at once for an asset
 *       backdated into a closed month: a catch-up line). Drafting again recomputes it.</li>
 *   <li>Review (DEPRECIATION_RUN).</li>
 *   <li>Post (DEPRECIATION_POST): in order (the month before must be posted first), never with a line whose asset changed
 *       since the draft; the books move on, the month closes, the journal is written. With four-eyes posting, whoever
 *       prepared it cannot post it.</li>
 *   <li>Reverse (DEPRECIATION_POST, with a reason): only the latest posted run; the books go back, the month reopens, a
 *       reversing journal is written.</li>
 * </ol>
 * One run per book and month; posted months are never changed: events dated in them are caught up in the next run.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class DepreciationRunService {
    static final String COUNTER = "depreciation_run";

    private final CrudService cs;
    private final FinanceBooks books;
    private final FinanceSettingsService settings;
    private final OrgCounters counters;
    private final JournalWriter journal;
    private final com.pointregister.access.application.AccessService access;
    private final com.pointregister.organisation.application.BranchService branches;

    public DepreciationRunService(CrudService cs, FinanceBooks books, FinanceSettingsService settings, OrgCounters counters, JournalWriter journal,
                                  com.pointregister.access.application.AccessService access,
                                  com.pointregister.organisation.application.BranchService branches) {
        this.access = access;
        this.branches = branches;
        this.cs = cs;
        this.books = books;
        this.settings = settings;
        this.counters = counters;
        this.journal = journal;
    }

    public record NewRun(UUID bookId, Integer year, Integer month) {
    }

    public record Step(Long version, String note) {
    }

    public record RunView(UUID id, UUID bookId, int year, int month, String number, DepreciationRun.Status status, BigDecimal total,
                          int lineCount, UUID preparedByMembershipId, UUID reviewedByMembershipId, UUID postedByMembershipId,
                          OffsetDateTime preparedAt, OffsetDateTime reviewedAt, OffsetDateTime postedAt, OffsetDateTime reversedAt,
                          String reversalReason, long version) {
    }

    public record LineView(UUID id, UUID assetId, String assetCode, String assetName, UUID branchId, UUID categoryId, DepreciationLine.Kind kind,
                           int months, BigDecimal amount, BigDecimal units, BigDecimal nbvBefore, BigDecimal nbvAfter) {
    }

    public record PeriodView(UUID id, UUID bookId, int year, int month, Period.Status status, OffsetDateTime closedAt) {
    }

    // ---- reading

    /** {@code GET /depreciation-runs?bookId=&year=}: newest month first. */
    public PagedResult<RunView> list(UUID bookId, Integer year, Pageable pageable) {
        PagedResult<DepreciationRun> page = new Pagination<>(DepreciationRun.class, cs).page(pageable, q -> {
            q.whereIsNull(DepreciationRun._deletedAt);
            if (bookId != null) q.andWhere(DepreciationRun._bookId, bookId);
            if (year != null) q.andWhere(DepreciationRun._year, year);
            q.orderByDesc(DepreciationRun._year).thenByDesc(DepreciationRun._month).thenByDesc(DepreciationRun._createdAt);
        });
        return Pagination.withContent(page, page.pageResult().stream().map(DepreciationRunService::view).toList());
    }

    /** {@code GET /depreciation-runs/{id}}. 404 {@code RUN_NOT_FOUND}. */
    public RunView get(UUID id) {
        return view(run(id));
    }

    /** {@code GET /depreciation-runs/{id}/lines?kind=&branchId=}: by asset code. */
    public PagedResult<LineView> lines(UUID id, DepreciationLine.Kind kind, UUID branchId, Pageable pageable) {
        DepreciationRun r = run(id);
        StringBuilder sql = new StringBuilder("""
                SELECT l.id, l.asset_id, a.code AS asset_code, a.name AS asset_name, l.branch_id, l.category_id, l.kind, l.months, l.amount,
                       l.units, l.nbv_before, l.nbv_after
                FROM depreciation_line l JOIN asset a ON a.id = l.asset_id
                WHERE l.run_id = :run AND l.deleted_at IS NULL""");
        Map<String, Object> p = new HashMap<>();
        p.put("run", r.getId());
        if (kind != null) {
            sql.append(" AND l.kind = :kind");
            p.put("kind", kind.name());
        }
        if (branchId != null) {
            sql.append(" AND l.branch_id = :branch");
            p.put("branch", branchId);
        }
        // a member limited to some branches or sectors sees their assets' lines only
        var scope = access.scope();
        if (!scope.all()) {
            List<UUID> reach = branches.reachableIds(scope);
            sql.append(" AND l.branch_id IN (:reach)");
            p.put("reach", reach.isEmpty() ? List.of(new UUID(0, 0)) : reach);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            sql.append(" AND a.sector_code IN (:sectors)");
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
        }
        sql.append(" ORDER BY a.code NULLS LAST, a.name, l.id");
        return Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, x -> new LineView((UUID) x.get(0), (UUID) x.get(1),
                x.getString(2), x.getString(3), (UUID) x.get(4), (UUID) x.get(5), DepreciationLine.Kind.valueOf(x.getString(6)),
                ((Number) x.get(7)).intValue(), (BigDecimal) x.get(8), (BigDecimal) x.get(9), (BigDecimal) x.get(10), (BigDecimal) x.get(11)));
    }

    /** {@code GET /periods?bookId=}: newest first. */
    public List<PeriodView> periods(UUID bookId) {
        var q = Period.query(cs.getEm()).whereIsNull(Period._deletedAt);
        if (bookId != null) q.andWhere(Period._bookId, bookId);
        return q.orderByDesc(Period._year).thenByDesc(Period._month).list().stream()
                .map(p -> new PeriodView(p.getId(), p.getBookId(), p.getYear(), p.getMonth(), p.getStatus(), p.getClosedAt())).toList();
    }

    // ---- the lifecycle

    /**
     * {@code POST /depreciation-runs}: drafts (or drafts again) the month's run of the accounting book (the default).
     * 400 {@code PERIOD_REQUIRED}, {@code TAX_BOOK_YEARLY}; 409 {@code PERIOD_CLOSED}, {@code RUN_ORDER} (a later month
     * is posted), {@code RUN_POSTED}.
     */
    @Transactional
    public RunView draft(NewRun in) {
        if (in.year() == null || in.month() == null || in.month() < 1 || in.month() > 12) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the year and month.", "PERIOD_REQUIRED");
        }
        UUID org = CurrentUser.organisationId();
        Book book = in.bookId() == null ? books.book(org, Book.Type.ACCOUNTING)
                : cs.findById(Book.class, in.bookId()).filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Book not found", "BOOK_NOT_FOUND"));
        if (book.getType() == Book.Type.TAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The tax book is computed yearly, per pool.", "TAX_BOOK_YEARLY");
        }
        YearMonth month = YearMonth.of(in.year(), in.month());
        Period period = period(org, book.getId(), month);
        if (period.getStatus() == Period.Status.CLOSED) {
            throw new ApiError(HttpStatus.CONFLICT, "This month is closed.", "PERIOD_CLOSED");
        }
        DepreciationRun latest = latestPosted(book.getId());
        if (latest != null && !YearMonth.of(latest.getYear(), latest.getMonth()).isBefore(month)) {
            throw new ApiError(HttpStatus.CONFLICT, "A later month is posted already.", "RUN_ORDER");
        }
        DepreciationRun r = DepreciationRun.query(cs.getEm()).where(DepreciationRun._bookId, book.getId())
                .andWhere(DepreciationRun._year, month.getYear()).andWhere(DepreciationRun._month, month.getMonthValue())
                .andWhereNotIn(DepreciationRun._status, List.of(DepreciationRun.Status.REVERSED)).andWhereIsNull(DepreciationRun._deletedAt).execute();
        if (r != null && r.getStatus() == DepreciationRun.Status.POSTED) {
            throw new ApiError(HttpStatus.CONFLICT, "This month's run is posted.", "RUN_POSTED");
        }
        books.sync(org, null);
        if (r == null) {
            r = new DepreciationRun();
            r.setId(JavaUtils.genId());
            r.setOrganisationId(org);
            r.setBookId(book.getId());
            r.setPeriodId(period.getId());
            r.setYear(month.getYear());
            r.setMonth(month.getMonthValue());
            r.setNumber(String.format("DR-%d-%05d", month.getYear(), counters.next(org, COUNTER)));
            // the run first: its lines refer to it
            r.setPreparedByMembershipId(CurrentUser.membershipId());
            r.setPreparedAt(AppTime.now());
            cs.save(r);
            cs.flush();
        } else {
            cs.getEm().refresh(r, LockModeType.PESSIMISTIC_WRITE);
            for (DepreciationLine l : lines(r.getId())) cs.delete(l);
            cs.flush();
        }
        FinanceSettings fs = settings.current(org);
        BigDecimal total = BigDecimal.ZERO;
        int count = 0;
        Map<UUID, UUID[]> where = assetPlaces(book.getId());
        for (AssetBook ab : AssetBook.query(cs.getEm()).where(AssetBook._bookId, book.getId()).andWhere(AssetBook._capitalised, true)
                .andWhere(AssetBook._status, AssetBook.Status.ACTIVE).andWhereIsNull(AssetBook._deletedAt).list()) {
            DepreciationRules.Charge c = DepreciationRules.chargeTo(state(ab), month, fs.getConvention(), units(ab), null, fs.getFyStartMonth());
            if (c.none()) continue;
            DepreciationLine l = new DepreciationLine();
            l.setId(JavaUtils.genId());
            l.setOrganisationId(org);
            l.setRunId(r.getId());
            l.setAssetId(ab.getAssetId());
            l.setAssetBookId(ab.getId());
            UUID[] w = where.get(ab.getAssetId());
            if (w != null) {
                l.setBranchId(w[0]);
                l.setCategoryId(w[1]);
            }
            l.setKind(c.finalCharge() ? DepreciationLine.Kind.FINAL : c.months() > 1 ? DepreciationLine.Kind.CATCH_UP : DepreciationLine.Kind.REGULAR);
            l.setMonths(c.months());
            l.setAmount(c.amount());
            l.setUnits(c.units().signum() == 0 ? null : c.units());
            l.setNbvBefore(ab.getNbv());
            l.setNbvAfter(c.nbvAfter());
            l.setAssetBookVersion(ab.getVersion());
            // the value as if never impaired moves with its own charge (for the IAS 36 reversal cap)
            BigDecimal shadow = ab.getShadowNbv() == null ? ab.getNbv() : ab.getShadowNbv();
            l.setShadowBefore(shadow);
            if (ab.getImpairment().signum() > 0) {
                DepreciationRules.State s0 = state(ab);
                DepreciationRules.State ss = new DepreciationRules.State(s0.method(), s0.cost(), s0.residual(), s0.lifeMonths(), s0.annualRate(),
                        s0.totalUnits(), s0.unitsUsed(), shadow, s0.monthsCharged(), s0.inService(), s0.depreciatedTo());
                l.setShadowAfter(DepreciationRules.chargeTo(ss, month, fs.getConvention(), units(ab), null, fs.getFyStartMonth()).nbvAfter());
            } else {
                l.setShadowAfter(c.nbvAfter());
            }
            l.setDepreciatedToBefore(ab.getDepreciatedTo());
            cs.save(l);
            total = total.add(c.amount());
            count++;
        }
        r.setStatus(DepreciationRun.Status.DRAFT);
        r.setTotal(total);
        r.setLineCount(count);
        r.setPreparedByMembershipId(CurrentUser.membershipId());
        r.setPreparedAt(AppTime.now());
        r.setReviewedByMembershipId(null);
        r.setReviewedAt(null);
        cs.save(r);
        cs.flush();
        return view(r);
    }

    /** {@code POST /depreciation-runs/{id}/review}: DRAFT → REVIEWED. 409 {@code RUN_WRONG_STATUS}, {@code VERSION_CONFLICT}. */
    @Transactional
    public RunView review(UUID id, Step in) {
        DepreciationRun r = writable(id, in == null ? null : in.version());
        if (r.getStatus() != DepreciationRun.Status.DRAFT) throw wrongStatus(r);
        r.setStatus(DepreciationRun.Status.REVIEWED);
        r.setReviewedByMembershipId(CurrentUser.membershipId());
        r.setReviewedAt(AppTime.now());
        cs.save(r);
        cs.flush();
        return view(r);
    }

    /**
     * {@code POST /depreciation-runs/{id}/post}: a reviewed run is posted. 409 {@code RUN_WRONG_STATUS}, {@code RUN_ORDER}
     * (the month before is not posted), {@code FOUR_EYES} (prepared by the same person), {@code RUN_STALE} (an asset
     * changed since the draft: draft it again).
     */
    @Transactional
    public RunView post(UUID id, Step in) {
        DepreciationRun r = writable(id, in == null ? null : in.version());
        if (r.getStatus() != DepreciationRun.Status.REVIEWED) throw wrongStatus(r);
        UUID org = r.getOrganisationId();
        FinanceSettings fs = settings.current(org);
        if (fs.isFourEyes() && Objects.equals(r.getPreparedByMembershipId(), CurrentUser.membershipId())) {
            throw new ApiError(HttpStatus.CONFLICT, "Someone other than who prepared the run must post it.", "FOUR_EYES");
        }
        YearMonth month = YearMonth.of(r.getYear(), r.getMonth());
        DepreciationRun latest = latestPosted(r.getBookId());
        if (latest != null && !YearMonth.of(latest.getYear(), latest.getMonth()).equals(month.minusMonths(1))) {
            throw new ApiError(HttpStatus.CONFLICT, "Post " + month.minusMonths(1) + " first.", "RUN_ORDER");
        }
        List<DepreciationLine> lines = lines(r.getId());
        Map<UUID, AssetBook> byId = new HashMap<>();
        if (!lines.isEmpty()) {
            AssetBook.query(cs.getEm()).whereIn(AssetBook._id, lines.stream().map(DepreciationLine::getAssetBookId).toList()).list()
                    .forEach(b -> byId.put(b.getId(), b));
        }
        for (DepreciationLine l : lines) {
            AssetBook ab = byId.get(l.getAssetBookId());
            if (ab == null || ab.getVersion() != l.getAssetBookVersion()) {
                throw new ApiError(HttpStatus.CONFLICT, "An asset changed since this run was drafted: draft it again.", "RUN_STALE");
            }
        }
        List<JournalWriter.Line> jl = new ArrayList<>();
        Map<String, BigDecimal> byPlace = new LinkedHashMap<>();
        Map<String, UUID[]> places = new HashMap<>();
        for (DepreciationLine l : lines) {
            AssetBook ab = byId.get(l.getAssetBookId());
            ab.setAccumulated(ab.getAccumulated().add(l.getAmount()));
            ab.setNbv(l.getNbvAfter());
            ab.setShadowNbv(l.getShadowAfter() == null ? l.getNbvAfter() : l.getShadowAfter());
            ab.setMonthsCharged(ab.getMonthsCharged() + l.getMonths());
            ab.setDepreciatedTo(month.atDay(1));
            if (l.getUnits() != null) ab.setUnitsUsed(ab.getUnitsUsed().add(l.getUnits()));
            if (l.getKind() == DepreciationLine.Kind.FINAL) ab.setStatus(AssetBook.Status.FULLY_DEPRECIATED);
            cs.save(ab);
            // one pair of journal lines per category and branch
            String key = l.getCategoryId() + ":" + l.getBranchId();
            byPlace.merge(key, l.getAmount(), BigDecimal::add);
            places.put(key, new UUID[]{l.getCategoryId(), l.getBranchId()});
        }
        for (Map.Entry<String, BigDecimal> e : byPlace.entrySet()) {
            UUID[] pl = places.get(e.getKey());
            jl.add(JournalWriter.Line.debit(JournalWriter.Role.DEPRECIATION_EXPENSE, e.getValue(), null, pl[0], pl[1], r.getNumber(),
                    "Depreciation " + month));
            jl.add(JournalWriter.Line.credit(JournalWriter.Role.ACCUMULATED_DEPRECIATION, e.getValue(), null, pl[0], pl[1], r.getNumber(),
                    "Depreciation " + month));
        }
        journal.write(org, "RUN", r.getId(), month.atEndOfMonth(), jl);
        Period p = cs.getEm().find(Period.class, r.getPeriodId());
        p.setStatus(Period.Status.CLOSED);
        p.setClosedAt(AppTime.now());
        cs.save(p);
        r.setStatus(DepreciationRun.Status.POSTED);
        r.setPostedByMembershipId(CurrentUser.membershipId());
        r.setPostedAt(AppTime.now());
        cs.save(r);
        cs.flush();
        posted(r, month);
        return view(r);
    }

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    /**
     * depreciation.posted, for the endpoints that want it, in the posting transaction: the month, the book, the total
     * charge and the journal it wrote (its lines carry source type RUN and this run's id).
     */
    private void posted(DepreciationRun r, YearMonth month) {
        String type = com.pointregister.webhook.application.WebhookRules.DEPRECIATION_POSTED;
        if (webhooks == null || !webhooks.wants(r.getOrganisationId(), type)) return;
        Book book = cs.getEm().find(Book.class, r.getBookId());
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", r.getId());
        run.put("number", r.getNumber());
        run.put("period", month.toString());
        run.put("bookId", r.getBookId());
        run.put("bookName", book == null ? null : book.getName());
        run.put("bookType", book == null || book.getType() == null ? null : book.getType().name());
        run.put("totalCharge", r.getTotal());
        run.put("lineCount", r.getLineCount());
        run.put("postedAt", r.getPostedAt() == null ? null : r.getPostedAt().toString());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("run", run);
        data.put("journal", Map.of("sourceType", "RUN", "sourceId", r.getId(), "date", month.atEndOfMonth().toString()));
        webhooks.publish(r.getOrganisationId(), type, null, null, data);
    }

    /**
     * {@code POST /depreciation-runs/{id}/reverse}: the latest posted run is undone, with a reason (400
     * {@code REASON_REQUIRED}). 409 {@code NOT_LATEST_RUN}, {@code RUN_NOT_REVERSIBLE} (an asset changed since: a value
     * adjustment or a disposal after the posting).
     */
    @Transactional
    public RunView reverse(UUID id, Step in) {
        DepreciationRun r = writable(id, in == null ? null : in.version());
        if (r.getStatus() != DepreciationRun.Status.POSTED) throw wrongStatus(r);
        String reason = in == null || in.note() == null || in.note().isBlank() ? null : in.note().trim();
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the run is reversed.", "REASON_REQUIRED");
        DepreciationRun latest = latestPosted(r.getBookId());
        if (latest == null || !latest.getId().equals(r.getId())) {
            throw new ApiError(HttpStatus.CONFLICT, "Only the latest posted run is reversed.", "NOT_LATEST_RUN");
        }
        YearMonth month = YearMonth.of(r.getYear(), r.getMonth());
        List<DepreciationLine> lines = lines(r.getId());
        List<JournalWriter.Line> jl = new ArrayList<>();
        Map<String, BigDecimal> byPlace = new LinkedHashMap<>();
        Map<String, UUID[]> places = new HashMap<>();
        for (DepreciationLine l : lines) {
            AssetBook ab = cs.getEm().find(AssetBook.class, l.getAssetBookId(), LockModeType.PESSIMISTIC_WRITE);
            if (ab == null || ab.getStatus() == AssetBook.Status.DISPOSED || !month.atDay(1).equals(ab.getDepreciatedTo())
                    || ab.getNbv().compareTo(l.getNbvAfter()) != 0) {
                throw new ApiError(HttpStatus.CONFLICT, "An asset of this run changed since it was posted.", "RUN_NOT_REVERSIBLE");
            }
            ab.setAccumulated(ab.getAccumulated().subtract(l.getAmount()));
            ab.setNbv(l.getNbvBefore());
            ab.setShadowNbv(l.getShadowBefore() == null ? l.getNbvBefore() : l.getShadowBefore());
            ab.setMonthsCharged(Math.max(0, ab.getMonthsCharged() - l.getMonths()));
            ab.setDepreciatedTo(l.getDepreciatedToBefore());
            if (l.getUnits() != null) ab.setUnitsUsed(ab.getUnitsUsed().subtract(l.getUnits()));
            if (ab.getStatus() == AssetBook.Status.FULLY_DEPRECIATED) ab.setStatus(AssetBook.Status.ACTIVE);
            cs.save(ab);
            String key = l.getCategoryId() + ":" + l.getBranchId();
            byPlace.merge(key, l.getAmount(), BigDecimal::add);
            places.put(key, new UUID[]{l.getCategoryId(), l.getBranchId()});
        }
        for (Map.Entry<String, BigDecimal> e : byPlace.entrySet()) {
            UUID[] pl = places.get(e.getKey());
            jl.add(JournalWriter.Line.debit(JournalWriter.Role.ACCUMULATED_DEPRECIATION, e.getValue(), null, pl[0], pl[1], r.getNumber(),
                    "Reversal of depreciation " + month));
            jl.add(JournalWriter.Line.credit(JournalWriter.Role.DEPRECIATION_EXPENSE, e.getValue(), null, pl[0], pl[1], r.getNumber(),
                    "Reversal of depreciation " + month));
        }
        journal.write(r.getOrganisationId(), "RUN_REVERSAL", r.getId(), month.atEndOfMonth(), jl);
        Period p = cs.getEm().find(Period.class, r.getPeriodId());
        p.setStatus(Period.Status.OPEN);
        p.setClosedAt(null);
        cs.save(p);
        r.setStatus(DepreciationRun.Status.REVERSED);
        r.setReversedAt(AppTime.now());
        r.setReversalReason(reason.length() > 1000 ? reason.substring(0, 1000) : reason);
        cs.save(r);
        cs.flush();
        return view(r);
    }

    // ---- for the disposal side

    /** The engine's view of a book record. */
    static DepreciationRules.State state(AssetBook ab) {
        return new DepreciationRules.State(ab.getMethod(), ab.getCost(), ab.getResidual(), ab.getLifeMonths(), ab.getAnnualRate(),
                ab.getTotalUnits(), ab.getUnitsUsed(), ab.getNbv(), ab.getMonthsCharged(), ab.getInServiceDate(),
                ab.getDepreciatedTo() == null ? null : YearMonth.from(ab.getDepreciatedTo()));
    }

    /** Units used in a month from the meter readings (units of production): the last reading of the month less the one before. */
    java.util.function.Function<YearMonth, BigDecimal> units(AssetBook ab) {
        if (ab.getMethod() != AssetBook.Method.UNITS_OF_PRODUCTION || ab.getMeterFieldKey() == null) return null;
        return m -> {
            BigDecimal end = reading(ab.getAssetId(), ab.getMeterFieldKey(), m.plusMonths(1).atDay(1));
            BigDecimal start = reading(ab.getAssetId(), ab.getMeterFieldKey(), m.atDay(1));
            if (start == null) start = ab.getUnitsBase();
            // no reading before the month: the first reading is where the meter started
            if (start == null) start = firstReading(ab.getAssetId(), ab.getMeterFieldKey());
            if (end == null || start == null) return null;
            BigDecimal used = end.subtract(start);
            return used.signum() > 0 ? used : null;
        };
    }

    private BigDecimal firstReading(UUID asset, String key) {
        return cs.sql("""
                        SELECT r.value FROM meter_reading r WHERE r.asset_id = :asset AND r.field_key = :key AND r.deleted_at IS NULL
                        ORDER BY r.read_at LIMIT 1""")
                .param("asset", asset).param("key", key).list(x -> (BigDecimal) x.get(0)).stream().findFirst().orElse(null);
    }

    private BigDecimal reading(UUID asset, String key, LocalDate before) {
        return cs.sql("""
                        SELECT r.value FROM meter_reading r WHERE r.asset_id = :asset AND r.field_key = :key AND r.deleted_at IS NULL
                          AND r.read_at < :before ORDER BY r.read_at DESC LIMIT 1""")
                .param("asset", asset).param("key", key).param("before", before.atStartOfDay().atOffset(ZoneOffset.UTC))
                .list(x -> (BigDecimal) x.get(0)).stream().findFirst().orElse(null);
    }

    // ---- helpers

    private Map<UUID, UUID[]> assetPlaces(UUID bookId) {
        Map<UUID, UUID[]> out = new HashMap<>();
        cs.sql("""
                        SELECT a.id, a.branch_id, a.category_id FROM asset a JOIN asset_book ab ON ab.asset_id = a.id
                        WHERE ab.book_id = :book AND ab.deleted_at IS NULL""")
                .param("book", bookId).list(x -> new UUID[]{(UUID) x.get(0), (UUID) x.get(1), (UUID) x.get(2)})
                .forEach(x -> out.put(x[0], new UUID[]{x[1], x[2]}));
        return out;
    }

    private Period period(UUID org, UUID bookId, YearMonth m) {
        cs.sql("""
                        INSERT INTO period (id, organisation_id, book_id, year, month) VALUES (:id, :org, :book, :year, :month)
                        ON CONFLICT (organisation_id, book_id, year, month) DO NOTHING""")
                .param("id", JavaUtils.genId()).param("org", org).param("book", bookId).param("year", m.getYear())
                .param("month", m.getMonthValue()).update();
        return Period.query(cs.getEm()).where(Period._bookId, bookId).andWhere(Period._year, m.getYear())
                .andWhere(Period._month, m.getMonthValue()).execute();
    }

    private DepreciationRun latestPosted(UUID bookId) {
        return DepreciationRun.query(cs.getEm()).where(DepreciationRun._bookId, bookId).andWhere(DepreciationRun._status, DepreciationRun.Status.POSTED)
                .andWhereIsNull(DepreciationRun._deletedAt).orderByDesc(DepreciationRun._year).thenByDesc(DepreciationRun._month).limit(1).execute();
    }

    private List<DepreciationLine> lines(UUID runId) {
        return DepreciationLine.query(cs.getEm()).where(DepreciationLine._runId, runId).andWhereIsNull(DepreciationLine._deletedAt).list();
    }

    private DepreciationRun run(UUID id) {
        DepreciationRun r = id == null ? null
                : DepreciationRun.query(cs.getEm()).where(DepreciationRun._id, id).andWhereIsNull(DepreciationRun._deletedAt).execute();
        if (r == null) throw new ApiError(HttpStatus.NOT_FOUND, "Depreciation run not found", "RUN_NOT_FOUND");
        return r;
    }

    private DepreciationRun writable(UUID id, Long version) {
        DepreciationRun r = run(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(r, LockModeType.PESSIMISTIC_WRITE);
        if (version != r.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This run was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        return r;
    }

    private static ApiError wrongStatus(DepreciationRun r) {
        return new ApiError(HttpStatus.CONFLICT, "This run is " + r.getStatus().name().toLowerCase(Locale.ROOT) + ".", "RUN_WRONG_STATUS");
    }

    static RunView view(DepreciationRun r) {
        return new RunView(r.getId(), r.getBookId(), r.getYear(), r.getMonth(), r.getNumber(), r.getStatus(), r.getTotal(), r.getLineCount(),
                r.getPreparedByMembershipId(), r.getReviewedByMembershipId(), r.getPostedByMembershipId(), r.getPreparedAt(), r.getReviewedAt(),
                r.getPostedAt(), r.getReversedAt(), r.getReversalReason(), r.getVersion());
    }
}
