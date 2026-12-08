package com.pointregister.education.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.education.domain.Pupil;
import com.pointregister.education.domain.PupilLoan;
import com.pointregister.education.domain.Term;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Pupil loans (PUPIL_LOANS): a school's laptops, tablets and other single assets lent to a pupil one at a time, and
 * copies of a textbook set (an asset whose volumes field counts its copies) lent to a pupil or to a whole class. A loan
 * is due back on its term's return day, or a day of its own; it comes back (in some condition, all or some copies) or
 * is lost. A single asset out on loan is held against moving, changing holder and leaving; a set with copies out is held
 * against leaving. What comes back lost or damaged may be charged to the pupil (TERM_RETURNS).
 */
@Service
@Transactional(readOnly = true)
public class LoanService {
    static final String FEATURE = "PUPIL_LOANS";
    static final String HOLD_KIND = "PUPIL_LOAN";
    static final int MAX_ROWS = 5000;
    private static final String COUNTER = "PLN";
    private static final ZoneId ZONE = ZoneId.of("Africa/Accra");

    private final CrudService cs;
    private final EduScope scope;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final CategoryService categories;
    private final PupilService pupils;
    private final TermService terms;
    private final OrgCounters counters;
    private final AccessService access;

    public LoanService(CrudService cs, EduScope scope, AssetLedger ledger, AssetService assets, CategoryService categories, PupilService pupils,
                       TermService terms, OrgCounters counters, AccessService access) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.assets = assets;
        this.categories = categories;
        this.pupils = pupils;
        this.terms = terms;
        this.counters = counters;
        this.access = access;
    }

    /**
     * {@code daysLate}: past the due day, to the day it came back or today; {@code overdue}: still out and late;
     * {@code assetCurrency}: the asset's (a charge's by default); {@code copiesLeft}: a set's copies on the shelf now (null
     * for a single asset).
     */
    public record LoanView(UUID id, String number, UUID pupilId, String pupilName, String admissionNumber, String className, UUID branchId,
                           String branchName, UUID assetId, String assetCode, String assetName, String category, boolean set,
                           String assetCurrency, Integer copiesLeft, UUID termId,
                           String termName, int quantity, LocalDate lentOn, LocalDate dueOn, PupilLoan.Status status, LocalDate returnedOn,
                           Integer returnedQuantity, String conditionBack, int daysLate, boolean overdue, String lentByName, String receivedByName,
                           String note, String returnNote, long version) {
    }

    /** {@code states}: how many in each status; {@code overdue}: still out past their due day. */
    public record LoanList(Map<PupilLoan.Status, Integer> states, int overdue, boolean truncated, PagedResult<LoanView> loans) {
    }

    /** An asset that can be lent: a single one not out, or a set with copies left ({@code copies}, {@code copiesOut}). */
    public record Loanable(UUID assetId, String code, String name, String category, UUID branchId, String branchName, Asset.Condition condition,
                           Integer copies, int copiesOut, Integer copiesLeft, String subject, String classLevel) {
    }

    /** {@code quantity}: copies of a set (1 by default; a single asset is always 1). */
    public record ItemIn(UUID assetId, Integer quantity) {
    }

    /** {@code lentOn}: today by default; {@code dueOn}: the term's return day by default. */
    public record LendIn(UUID pupilId, UUID termId, LocalDate dueOn, LocalDate lentOn, String note, List<ItemIn> items) {
    }

    /** One copy of a set to every pupil of a class still at the school; pupils who already have a copy out are skipped. */
    public record ClassLendIn(UUID branchId, String className, UUID assetId, UUID termId, LocalDate dueOn, LocalDate lentOn, String note) {
    }

    public record ClassLendResult(int lent, int skipped, List<LoanView> loans) {
    }

    /**
     * {@code returnedQuantity}: how many came back (all by default; 0 means lost); {@code condition}: the asset's
     * condition now (a single asset's is recorded on the register); {@code charge}: what the pupil owes for it.
     */
    public record ReturnIn(Long version, LocalDate returnedOn, Integer returnedQuantity, Asset.Condition condition, String note,
                           TermService.ChargeIn charge) {
    }

    /** Several loans back at once (the term's return day): each with its version, all back in the condition given. */
    public record BulkReturnIn(LocalDate returnedOn, List<BulkItem> items) {
    }

    public record BulkItem(UUID loanId, Long version, Integer returnedQuantity, Asset.Condition condition) {
    }

    // ---- reading

    /**
     * {@code GET /education/loans}: newest first; by status, pupil, asset, term, class, {@code overdue}, {@code q}
     * (number, pupil, admission number, asset code or name) and the switchers.
     */
    public LoanList list(PupilLoan.Status status, UUID pupilId, UUID assetId, UUID termId, String className, boolean overdueOnly, String q,
                         UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Pupil loans");
        if (pupilId != null) pupils.entity(pupilId);
        if (assetId != null) ledger.reachable(assetId);
        List<LoanView> all = rows(new Filter(null, pupilId, assetId, termId, className, q, branchId, sector));
        Map<PupilLoan.Status, Integer> states = new EnumMap<>(PupilLoan.Status.class);
        for (PupilLoan.Status s : PupilLoan.Status.values()) states.put(s, 0);
        all.forEach(l -> states.merge(l.status(), 1, Integer::sum));
        int overdue = (int) all.stream().filter(LoanView::overdue).count();
        List<LoanView> shown = all.stream().filter(l -> status == null || l.status() == status).filter(l -> !overdueOnly || l.overdue()).toList();
        return new LoanList(states, overdue, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /education/loans/{id}}. 404 {@code LOAN_NOT_FOUND}. */
    public LoanView get(UUID id) {
        scope.require(FEATURE, "Pupil loans");
        return view(entity(id).getId());
    }

    /**
     * {@code GET /education/loanable?branchId=&sector=&q=}: the Education assets that can be lent now (on the register,
     * not held by a member; a single one not out, a set with copies left), at most 50, sets first; with {@code branchId},
     * those of that school itself (not its sub-branches: a loan is from the pupil's own school); none when the sector
     * switcher is on another sector.
     */
    public List<Loanable> loanable(UUID branchId, String sector, String q) {
        scope.require(FEATURE, "Pupil loans");
        if (!scope.educationShown(sector)) {
            if (branchId != null) scope.scope(branchId, null, new HashMap<>());
            return List.of();
        }
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, null, p);
        String like = like(q);
        var query = cs.sql("""
                        SELECT a.id, a.code, a.name, c.name, a.branch_id, b.name, a.current_condition, a.attributes ->> 'volumes',
                               coalesce((SELECT sum(l.quantity) FROM edu_loan l WHERE l.asset_id = a.id AND l.status = 'OUT' AND l.deleted_at IS NULL), 0),
                               a.attributes ->> 'subject', a.attributes ->> 'class_level'
                        FROM asset a JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.sector_code = 'EDUCATION'
                          AND a.status IN ('IN_USE', 'IN_STORE') AND a.custodian_membership_id IS NULL""" + where
                        + (branchId == null ? "" : " AND a.branch_id = :school")
                        + (like == null ? "" : " AND (lower(coalesce(a.code, '')) LIKE :q OR lower(a.name) LIKE :q"
                        + " OR lower(coalesce(a.attributes ->> 'serial_number', '')) LIKE :q OR lower(coalesce(a.attributes ->> 'subject', '')) LIKE :q)")
                        + " ORDER BY (a.attributes ->> 'volumes' IS NULL), a.code NULLS LAST, a.name LIMIT 1000")
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (branchId != null) query.param("school", branchId);
        if (like != null) query.param("q", like);
        return query.list(r -> {
                    Integer copies = EduRules.copies(r.getString(7));
                    int out = ((Number) r.get(8)).intValue();
                    String cond = r.getString(6);
                    return new Loanable((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5),
                            cond == null ? null : Asset.Condition.valueOf(cond), copies, out, EduRules.copiesLeft(copies, out), r.getString(9),
                            r.getString(10));
                }).stream()
                .filter(l -> l.copies() == null ? l.copiesOut() == 0 : l.copiesLeft() > 0)
                .limit(50).toList();
    }

    // ---- writing

    /**
     * {@code POST /education/loans}: lend these to a pupil. 400 {@code PUPIL_REQUIRED}, {@code ITEMS_REQUIRED},
     * {@code TOO_MANY_ITEMS}, {@code QUANTITY_INVALID}, {@code DUE_DATE_REQUIRED}, {@code DUE_BEFORE_LENT},
     * {@code DATE_IN_FUTURE}, {@code TEXT_TOO_LONG}; 404 {@code PUPIL_NOT_FOUND}, {@code TERM_NOT_FOUND},
     * {@code ASSET_NOT_FOUND}; 409 {@code PUPIL_LEFT}, {@code ASSET_NOT_AVAILABLE}, {@code BRANCH_MISMATCH},
     * {@code ASSET_IN_CUSTODY}, {@code ASSET_ON_LOAN}, {@code NOT_ENOUGH_COPIES}, {@code ASSET_HELD}.
     */
    @Transactional
    public List<LoanView> lend(LendIn in) {
        scope.require(FEATURE, "Pupil loans");
        if (in == null || in.pupilId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the pupil.", "PUPIL_REQUIRED");
        Pupil pupil = pupils.entity(in.pupilId());
        Term term = in.termId() == null ? null : terms.entity(in.termId());
        List<ItemIn> items = EduRules.items(in.items(), ItemIn::assetId);
        LocalDate today = AppTime.today();
        LocalDate lentOn = EduRules.notFuture(in.lentOn() == null ? today : in.lentOn(), today, "The day it is lent");
        LocalDate due = EduRules.dueOn(in.dueOn(), term == null ? null : term.getReturnsDueOn(), lentOn);
        String note = EduRules.text(in.note(), 500);
        requireAtSchool(pupil);
        List<UUID> made = new ArrayList<>();
        // the assets locked in a stable order: a movement, exit or another loan of the same asset waits
        for (ItemIn i : items.stream().sorted(Comparator.comparing(ItemIn::assetId)).toList()) {
            made.add(lendOne(pupil, i.assetId(), i.quantity(), term, lentOn, due, note).getId());
        }
        cs.flush();
        return rows(new Filter(made, null, null, null, null, null, null, null));
    }

    /**
     * {@code POST /education/loans/class}: one copy of a set to every pupil of the class still at the school (those
     * with a copy of it out already are skipped). 400 {@code BRANCH_REQUIRED}, {@code CLASS_REQUIRED},
     * {@code ASSET_REQUIRED}, {@code DUE_DATE_REQUIRED}; 404 {@code BRANCH_NOT_FOUND}, {@code TERM_NOT_FOUND},
     * {@code ASSET_NOT_FOUND}; 409 {@code NOT_A_SET}, {@code CLASS_EMPTY}, {@code NOT_ENOUGH_COPIES},
     * {@code ASSET_NOT_AVAILABLE}, {@code BRANCH_MISMATCH}, {@code TOO_MANY_PUPILS}.
     */
    @Transactional
    public ClassLendResult lendToClass(ClassLendIn in) {
        scope.require(FEATURE, "Pupil loans");
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the school.", "BRANCH_REQUIRED");
        UUID branch = pupils.school(in.branchId());
        String className = EduRules.className(in.className());
        if (in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the textbook set.", "ASSET_REQUIRED");
        Term term = in.termId() == null ? null : terms.entity(in.termId());
        LocalDate today = AppTime.today();
        LocalDate lentOn = EduRules.notFuture(in.lentOn() == null ? today : in.lentOn(), today, "The day it is lent");
        LocalDate due = EduRules.dueOn(in.dueOn(), term == null ? null : term.getReturnsDueOn(), lentOn);
        String note = EduRules.text(in.note(), 500);
        AssetLedger.AssetRef a = ledger.lockCurrent(in.assetId());
        Integer copies = EduRules.copies(scope.attribute(a.id(), "volumes"));
        if (copies == null) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is not a set: give its number of copies first.", "NOT_A_SET");
        }
        List<Pupil> all = Pupil.query(cs.getEm()).where(Pupil._branchId, branch).andWhere(Pupil._status, Pupil.Status.ACTIVE)
                .andWhereIsNull(Pupil._deletedAt).list().stream().filter(p -> p.getClassName().equalsIgnoreCase(className)).toList();
        if (all.isEmpty()) throw new ApiError(HttpStatus.CONFLICT, "No pupil of " + className + " is at this school.", "CLASS_EMPTY");
        if (all.size() > EduRules.MAX_CLASS) {
            throw new ApiError(HttpStatus.CONFLICT, "Lend to at most " + EduRules.MAX_CLASS + " pupils at once.", "TOO_MANY_PUPILS");
        }
        Set<UUID> having = new HashSet<>(cs.sql("SELECT pupil_id FROM edu_loan WHERE asset_id = :a AND status = 'OUT' AND deleted_at IS NULL")
                .param("a", a.id()).list(r -> (UUID) r.get(0)));
        List<Pupil> to = all.stream().filter(p -> !having.contains(p.getId())).sorted(Comparator.comparing(Pupil::getFullName)).toList();
        requireLendable(a, branch);
        ledger.requireFree(List.of(a.id()), AssetHold.Purpose.CUSTODY, HOLD_KIND, null);
        int left = EduRules.copiesLeft(copies, copiesOut(a.id()));
        if (to.size() > left) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " has " + left + " copies left for " + to.size() + " pupils.", "NOT_ENOUGH_COPIES");
        }
        List<UUID> made = new ArrayList<>();
        for (Pupil p : to) made.add(newLoan(p, a, 1, term, lentOn, due, note).getId());
        cs.flush();
        return new ClassLendResult(made.size(), all.size() - to.size(), made.isEmpty() ? List.of()
                : rows(new Filter(made, null, null, null, null, null, null, null)));
    }

    /**
     * {@code POST /education/loans/{id}/return}: it came back (all, some copies, or none: lost). A single asset's
     * condition is recorded on the register; one lost is marked missing; a set's lost copies come off its count. With
     * {@code charge}, what the pupil owes for it (TERM_RETURNS). 400 {@code VERSION_REQUIRED}, {@code QUANTITY_INVALID},
     * {@code DATE_IN_FUTURE}, {@code DATE_BEFORE_LENT}, {@code TEXT_TOO_LONG}, the charge's; 404 {@code LOAN_NOT_FOUND};
     * 409 {@code VERSION_CONFLICT}, {@code LOAN_CLOSED}.
     */
    @Transactional
    public LoanView giveBack(UUID id, ReturnIn in) {
        scope.require(FEATURE, "Pupil loans");
        PupilLoan l = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String note = EduRules.text(in.note(), 500);
        if (in.charge() != null) terms.checkCharge(in.charge());
        lock(l, in.version());
        back(l, in.returnedOn(), in.returnedQuantity(), in.condition(), note);
        if (in.charge() != null) terms.charge(l, in.charge());
        cs.flush();
        return view(l.getId());
    }

    /**
     * {@code POST /education/loans/returns}: several loans back at once, each with the version read. 400
     * {@code ITEMS_REQUIRED}, {@code TOO_MANY_ITEMS}, {@code VERSION_REQUIRED}, {@code QUANTITY_INVALID},
     * {@code DATE_IN_FUTURE}, {@code DATE_BEFORE_LENT}; 404 {@code LOAN_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code LOAN_CLOSED}. All or none.
     */
    @Transactional
    public List<LoanView> giveBackMany(BulkReturnIn in) {
        scope.require(FEATURE, "Pupil loans");
        List<BulkItem> items = EduRules.items(in == null ? null : in.items(), BulkItem::loanId);
        List<PupilLoan> loans = new ArrayList<>();
        for (BulkItem i : items) loans.add(entity(i.loanId()));
        for (BulkItem i : items) {
            if (i.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read of each.", "VERSION_REQUIRED");
        }
        List<UUID> done = new ArrayList<>();
        for (int k = 0; k < items.size(); k++) {
            BulkItem i = items.get(k);
            PupilLoan l = loans.get(k);
            lock(l, i.version());
            back(l, in.returnedOn(), i.returnedQuantity(), i.condition(), null);
            done.add(l.getId());
        }
        cs.flush();
        return rows(new Filter(done, null, null, null, null, null, null, null));
    }

    // ---- shared with the terms and pupils

    /** The loan, its asset in reach; 404 {@code LOAN_NOT_FOUND} otherwise. */
    PupilLoan entity(UUID id) {
        PupilLoan l = id == null ? null : cs.findById(PupilLoan.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (l == null || rows(new Filter(List.of(id), null, null, null, null, null, null, null)).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Loan not found", "LOAN_NOT_FOUND");
        }
        return l;
    }

    /** What a filter asks for; {@code ids} only those loans. */
    record Filter(List<UUID> ids, UUID pupilId, UUID assetId, UUID termId, String className, String q, UUID branchId, String sector) {
    }

    /** The loans in reach (their asset's branch and sector), newest first, at most {@link #MAX_ROWS}. */
    List<LoanView> rows(Filter f) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(f.branchId(), f.sector(), p);
        String like = like(f.q());
        var query = cs.sql("""
                        SELECT l.id, l.number, l.pupil_id, pu.full_name, pu.admission_number, pu.class_name, a.branch_id, b.name, a.id, a.code, a.name,
                               c.name, a.attributes ->> 'volumes', l.term_id, t.name, l.quantity, l.lent_on, l.due_on, l.status, l.returned_on,
                               l.returned_quantity, l.condition_back, l.lent_by_membership_id, l.received_by_membership_id, l.note, l.return_note,
                               l.version, a.currency,
                               (SELECT coalesce(sum(o.quantity), 0) FROM edu_loan o WHERE o.asset_id = a.id AND o.status = 'OUT' AND o.deleted_at IS NULL)
                        FROM edu_loan l JOIN edu_pupil pu ON pu.id = l.pupil_id JOIN asset a ON a.id = l.asset_id
                             JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                             LEFT JOIN edu_term t ON t.id = l.term_id
                        WHERE l.organisation_id = :org AND l.deleted_at IS NULL""" + where
                        + (f.ids() == null ? "" : " AND l.id IN (:ids)")
                        + (f.pupilId() == null ? "" : " AND l.pupil_id = :pupil")
                        + (f.assetId() == null ? "" : " AND l.asset_id = :asset")
                        + (f.termId() == null ? "" : " AND l.term_id = :term")
                        + (f.className() == null || f.className().isBlank() ? "" : " AND lower(pu.class_name) = lower(:cls)")
                        + (like == null ? "" : " AND (lower(l.number) LIKE :q OR lower(pu.full_name) LIKE :q OR lower(pu.admission_number) LIKE :q"
                        + " OR lower(coalesce(a.code, '')) LIKE :q OR lower(a.name) LIKE :q)")
                        + " ORDER BY l.lent_on DESC, l.number DESC LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (f.ids() != null) query.param("ids", f.ids());
        if (f.pupilId() != null) query.param("pupil", f.pupilId());
        if (f.assetId() != null) query.param("asset", f.assetId());
        if (f.termId() != null) query.param("term", f.termId());
        if (f.className() != null && !f.className().isBlank()) query.param("cls", f.className().strip().replaceAll("\\s+", " "));
        if (like != null) query.param("q", like);
        record Row(UUID id, String number, UUID pupil, String pupilName, String admission, String cls, UUID branch, String branchName, UUID asset,
                   String code, String name, String category, Integer copies, String currency, int out, UUID term, String termName, int quantity, LocalDate lent, LocalDate due,
                   String status, LocalDate returned, Integer back, String condition, UUID lentBy, UUID receivedBy, String note, String returnNote,
                   long version) {
        }
        List<Row> rows = query.list(r -> new Row((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), r.getString(5),
                (UUID) r.get(6), r.getString(7), (UUID) r.get(8), r.getString(9), r.getString(10), r.getString(11),
                EduRules.copies(r.getString(12)), r.getString(27), ((Number) r.get(28)).intValue(), (UUID) r.get(13), r.getString(14), ((Number) r.get(15)).intValue(),
                EduScope.date(r.get(16)), EduScope.date(r.get(17)), r.getString(18), EduScope.date(r.get(19)),
                r.get(20) == null ? null : ((Number) r.get(20)).intValue(), r.getString(21), (UUID) r.get(22), (UUID) r.get(23), r.getString(24),
                r.getString(25), ((Number) r.get(26)).longValue()));
        if (rows.isEmpty()) return List.of();
        Set<UUID> people = new HashSet<>();
        rows.forEach(r -> {
            if (r.lentBy() != null) people.add(r.lentBy());
            if (r.receivedBy() != null) people.add(r.receivedBy());
        });
        Map<UUID, String> names = people.isEmpty() ? Map.of() : access.memberNames(people);
        LocalDate today = AppTime.today();
        return rows.stream().map(r -> {
            PupilLoan.Status s = PupilLoan.Status.valueOf(r.status());
            int late = EduRules.daysLate(r.due(), r.returned(), today);
            return new LoanView(r.id(), r.number(), r.pupil(), r.pupilName(), r.admission(), r.cls(), r.branch(), r.branchName(), r.asset(), r.code(),
                    r.name(), r.category(), r.copies() != null, r.currency(), EduRules.copiesLeft(r.copies(), r.out()), r.term(), r.termName(), r.quantity(), r.lent(), r.due(), s, r.returned(), r.back(), r.condition(),
                    s == PupilLoan.Status.LOST ? 0 : late, s == PupilLoan.Status.OUT && late > 0,
                    r.lentBy() == null ? null : names.get(r.lentBy()), r.receivedBy() == null ? null : names.get(r.receivedBy()), r.note(),
                    r.returnNote(), r.version());
        }).toList();
    }

    static String like(String q) {
        if (q == null || q.isBlank()) return null;
        return "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    // ---- inside

    private LoanView view(UUID id) {
        return rows(new Filter(List.of(id), null, null, null, null, null, null, null)).getFirst();
    }

    private static void requireAtSchool(Pupil p) {
        if (p.getStatus() != Pupil.Status.ACTIVE) {
            throw new ApiError(HttpStatus.CONFLICT, p.getFullName() + " has left the school.", "PUPIL_LEFT");
        }
    }

    private PupilLoan lendOne(Pupil pupil, UUID assetId, Integer quantity, Term term, LocalDate lentOn, LocalDate due, String note) {
        AssetLedger.AssetRef a = ledger.lockCurrent(assetId);
        requireLendable(a, pupil.getBranchId());
        Integer copies = EduRules.copies(scope.attribute(a.id(), "volumes"));
        if (copies == null) {
            if (a.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, label(a) + " is held by a member: take it back first.", "ASSET_IN_CUSTODY");
            }
            if (copiesOut(a.id()) > 0) throw new ApiError(HttpStatus.CONFLICT, label(a) + " is already out on loan.", "ASSET_ON_LOAN");
        }
        // an exit, a booking or a movement holding it: nothing is lent (a set's own loans hold it only against moves and disposal)
        ledger.requireFree(List.of(a.id()), AssetHold.Purpose.CUSTODY, HOLD_KIND, null);
        int q = EduRules.quantity(quantity, EduRules.copiesLeft(copies, copiesOut(a.id())), label(a));
        return newLoan(pupil, a, q, term, lentOn, due, note);
    }

    /** An Education asset of the pupil's school, on the register and here. */
    private static void requireLendable(AssetLedger.AssetRef a, UUID school) {
        if (!EduScope.SECTOR.equals(a.sectorCode())) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is not on the school register (Education).", "ASSET_NOT_AVAILABLE");
        }
        if (a.status() != Asset.Status.IN_USE && a.status() != Asset.Status.IN_STORE) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " cannot be lent now (" + a.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ").",
                    "ASSET_NOT_AVAILABLE");
        }
        if (!a.branchId().equals(school)) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " belongs to another school.", "BRANCH_MISMATCH");
        }
    }

    private PupilLoan newLoan(Pupil pupil, AssetLedger.AssetRef a, int quantity, Term term, LocalDate lentOn, LocalDate due, String note) {
        PupilLoan l = new PupilLoan();
        l.setId(JavaUtils.genId());
        l.setOrganisationId(CurrentUser.organisationId());
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        l.setNumber(EduRules.loanNumber(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        l.setPupilId(pupil.getId());
        l.setAssetId(a.id());
        l.setTermId(term == null ? null : term.getId());
        l.setQuantity(quantity);
        l.setLentOn(lentOn);
        l.setDueOn(due);
        l.setStatus(PupilLoan.Status.OUT);
        l.setLentByMembershipId(EduScope.membership());
        l.setNote(note);
        cs.save(l);
        return l;
    }

    private int copiesOut(UUID assetId) {
        Long n = cs.sql("SELECT coalesce(sum(quantity), 0) FROM edu_loan WHERE asset_id = :a AND status = 'OUT' AND deleted_at IS NULL")
                .param("a", assetId).scalar(Long.class);
        return n == null ? 0 : n.intValue();
    }

    /** Records the return of a locked loan, and what it means for the register. */
    private void back(PupilLoan l, LocalDate returnedOn, Integer returnedQuantity, Asset.Condition condition, String note) {
        if (l.getStatus() != PupilLoan.Status.OUT) throw new ApiError(HttpStatus.CONFLICT, "This loan is closed already.", "LOAN_CLOSED");
        LocalDate today = AppTime.today();
        LocalDate on = EduRules.notFuture(returnedOn == null ? today : returnedOn, today, "The return");
        if (on.isBefore(l.getLentOn())) throw new ApiError(HttpStatus.BAD_REQUEST, "It cannot come back before it was lent.", "DATE_BEFORE_LENT");
        int back = EduRules.returned(returnedQuantity, l.getQuantity());
        AssetLedger.AssetRef a = ledger.lockCurrent(l.getAssetId());
        boolean set = EduRules.copies(scope.attribute(a.id(), "volumes")) != null;
        l.setStatus(EduRules.statusAfterReturn(back));
        l.setReturnedOn(on);
        l.setReturnedQuantity(back);
        l.setConditionBack(condition == null ? null : condition.name());
        l.setReceivedByMembershipId(EduScope.membership());
        if (note != null) l.setReturnNote(note);
        cs.save(l);
        cs.flush();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("loanId", l.getId().toString());
        data.put("number", l.getNumber());
        data.put("pupilId", l.getPupilId().toString());
        boolean gone = a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT;
        if (gone) return;
        if (!set) {
            if (back == 0) {
                // a stock-take or another record holding it against edits: its count finds it missing
                if (a.status() != Asset.Status.MISSING && ledger.holdsOf(List.of(a.id()), AssetHold.Purpose.EDIT).isEmpty()) {
                    data.put("reason", "Lost by the pupil");
                    ledger.apply(a.id(), AssetEventType.STATUS_CHANGED, AssetLedger.Change.none().withStatus(Asset.Status.MISSING), data);
                }
            } else if (condition != null && condition != a.currentCondition()) {
                ledger.apply(a.id(), AssetEventType.CONDITION_CHANGED, AssetLedger.Change.none().withCondition(condition), data);
            }
        } else if (back < l.getQuantity()) {
            lostCopies(a.id(), l.getQuantity() - back);
        }
    }

    /** A set's lost copies come off its count (its volumes field); the last copies lost mark it missing. */
    private void lostCopies(UUID assetId, int lost) {
        AssetService.AssetView a = assets.get(assetId);
        Integer copies = EduRules.copies(a.attributes() == null || a.attributes().get("volumes") == null ? null : a.attributes().get("volumes").asString(""));
        if (copies == null) return;
        int left = copies - lost;
        // a stock-take or another record holding it against edits: the count and status are left for staff to correct
        if (!ledger.holdsOf(List.of(assetId), AssetHold.Purpose.EDIT).isEmpty()) return;
        if (left < 1) {
            if (a.status() != Asset.Status.MISSING) {
                ledger.apply(assetId, AssetEventType.STATUS_CHANGED, AssetLedger.Change.none().withStatus(Asset.Status.MISSING),
                        Map.of("reason", "Every copy was lost by pupils"));
            }
            return;
        }
        Set<String> keys = new HashSet<>();
        categories.fieldsForRecord(a.categoryId()).stream().filter(f -> !f.hidden()).forEach(f -> keys.add(f.key()));
        if (!keys.contains("volumes")) return;
        ObjectNode stored = a.attributes() instanceof ObjectNode o ? o : JsonNodeFactory.instance.objectNode();
        ObjectNode attrs = JsonNodeFactory.instance.objectNode();
        for (String k : keys) if (stored.has(k) && !stored.get(k).isNull()) attrs.set(k, stored.get(k).deepCopy());
        attrs.put("volumes", left);
        assets.update(a.id(), new AssetService.AssetChange(a.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    static String label(AssetLedger.AssetRef a) {
        return a.code() != null ? a.code() : a.name();
    }

    /**
     * A single asset out on loan to a pupil is held against moving, changing holder and leaving; a set with copies out
     * is held against leaving. Only while the organisation has the feature (without it nothing can be returned).
     */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;
        private final ObjectProvider<SectorFeatures> features;

        Hold(CrudService cs, ObjectProvider<SectorFeatures> features) {
            this.cs = cs;
            this.features = features;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (assetIds == null || assetIds.isEmpty()) return List.of();
            if (purpose != Purpose.MOVE && purpose != Purpose.CUSTODY && purpose != Purpose.DISPOSE) return List.of();
            record Row(UUID asset, UUID loan, String number, String pupil, boolean set, int copies, UUID org) {
            }
            List<Row> rows = cs.sql("""
                            SELECT l.asset_id, min(CAST(l.id AS text)), min(l.number), min(p.full_name), (a.attributes ->> 'volumes') IS NOT NULL,
                                   sum(l.quantity), l.organisation_id
                            FROM edu_loan l JOIN edu_pupil p ON p.id = l.pupil_id JOIN asset a ON a.id = l.asset_id
                            WHERE l.asset_id IN (:ids) AND l.status = 'OUT' AND l.deleted_at IS NULL
                            GROUP BY l.asset_id, (a.attributes ->> 'volumes') IS NOT NULL, l.organisation_id""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Row((UUID) r.get(0), UUID.fromString(r.getString(1)), r.getString(2), r.getString(3), Boolean.TRUE.equals(r.get(4)),
                            ((Number) r.get(5)).intValue(), (UUID) r.get(6)));
            Map<UUID, Boolean> on = new HashMap<>();
            return rows.stream()
                    .filter(r -> on.computeIfAbsent(r.org(), o -> features.getObject().of(o).contains(FEATURE)))
                    .filter(r -> !r.set() || purpose == Purpose.DISPOSE || purpose == Purpose.MOVE)
                    .map(r -> new Held(r.asset(), HOLD_KIND, r.loan(), r.number(), r.set()
                            ? r.copies() + (r.copies() == 1 ? " copy is" : " copies are") + " out with pupils: they come back first."
                            : "It is out on loan to " + r.pupil() + " (" + r.number() + "): record its return first."))
                    .toList();
        }
    }
}
