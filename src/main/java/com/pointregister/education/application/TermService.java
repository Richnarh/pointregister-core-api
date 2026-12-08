package com.pointregister.education.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.audit.application.AuditService;
import com.pointregister.education.domain.Pupil;
import com.pointregister.education.domain.PupilCharge;
import com.pointregister.education.domain.PupilLoan;
import com.pointregister.education.domain.Term;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Terms and their returns (TERM_RETURNS): the school terms with the day what was lent for each is due back, the return
 * desk of a term (by class: lent, back, lost, still out and late), and what pupils owe for things lost, damaged or late:
 * open, paid with a receipt, or waived with a reason.
 */
@Service
@Transactional(readOnly = true)
public class TermService {
    static final String FEATURE = "TERM_RETURNS";

    private final CrudService cs;
    private final EduScope scope;
    private final PupilService pupils;
    private final LoanService loans;
    private final AccessService access;
    private final AuditService audit;

    public TermService(CrudService cs, EduScope scope, PupilService pupils, @Lazy LoanService loans, AccessService access, AuditService audit) {
        this.audit = audit;
        this.cs = cs;
        this.scope = scope;
        this.pupils = pupils;
        this.loans = loans;
        this.access = access;
    }

    /** {@code lent}, {@code out}, {@code overdue}, {@code returned}, {@code lost}: the term's loans in reach. */
    public record TermView(UUID id, String name, LocalDate startsOn, LocalDate endsOn, LocalDate returnsDueOn, EduRules.TermState state, String note,
                           int lent, int out, int overdue, int returned, int lost, long version) {
    }

    /** {@code returnsDueOn}: the last day by default. */
    public record TermIn(String name, LocalDate startsOn, LocalDate endsOn, LocalDate returnsDueOn, String note) {
    }

    /** Only the values sent change; {@code clear} empties the note. */
    public record TermChangeIn(Long version, String name, LocalDate startsOn, LocalDate endsOn, LocalDate returnsDueOn, String note, List<String> clear) {
    }

    /** A class's returns of the term. */
    public record ClassReturns(UUID branchId, String branchName, String className, int lent, int returned, int lost, int out, int overdue) {
    }

    /** The return desk of a term: by class, what is still out (late first), and the charges of its loans by status and currency. */
    public record ReturnDesk(TermView term, List<ClassReturns> classes, List<LoanService.LoanView> outstanding, boolean truncated,
                             Map<PupilCharge.Status, Map<String, BigDecimal>> charges) {
    }

    /** What a pupil owes: {@code currency} is the asset's when not given (a charge on a loan). */
    public record ChargeIn(PupilCharge.Kind kind, BigDecimal amount, String currency, String description) {
    }

    /** A charge of its own (not made on a return): on a pupil, maybe for one of their loans. */
    public record NewChargeIn(UUID pupilId, UUID loanId, PupilCharge.Kind kind, BigDecimal amount, String currency, String description) {
    }

    public record PayIn(Long version, LocalDate paidOn, String receiptReference) {
    }

    public record WaiveIn(Long version, String reason) {
    }

    /**
     * {@code raisedOn}: the day the charge arose, the earliest it can be paid: the day its loan came back, else the day
     * it was recorded.
     */
    public record ChargeView(UUID id, UUID pupilId, String pupilName, String admissionNumber, String className, UUID branchId, String branchName,
                             UUID loanId, String loanNumber, String assetCode, String assetName, PupilCharge.Kind kind, BigDecimal amount, String currency,
                             String description, LocalDate raisedOn, PupilCharge.Status status, LocalDate paidOn, String receiptReference, String waivedReason,
                             String closedByName, OffsetDateTime closedAt, OffsetDateTime createdAt, long version) {
    }

    /** {@code open}: what is owed by currency. */
    public record ChargeList(Map<PupilCharge.Status, Integer> states, Map<String, BigDecimal> open, boolean truncated, PagedResult<ChargeView> charges) {
    }

    // ---- terms

    /** {@code GET /education/terms}: newest first, with their loans in reach (the switchers narrow them). */
    public List<TermView> terms(UUID branchId, String sector) {
        scope.require(FEATURE, "Term returns");
        return termRows(null, branchId, sector);
    }

    /** {@code GET /education/terms/{id}}. 404 {@code TERM_NOT_FOUND}. */
    public TermView term(UUID id) {
        scope.require(FEATURE, "Term returns");
        return termRows(entity(id).getId(), null, null).getFirst();
    }

    /**
     * {@code POST /education/terms}. 400 {@code NAME_REQUIRED}, {@code DATES_REQUIRED}, {@code PERIOD_INVALID},
     * {@code TEXT_TOO_LONG}; 409 {@code TERM_EXISTS}.
     */
    @Transactional
    public TermView create(TermIn in) {
        scope.require(FEATURE, "Term returns");
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the term.", "NAME_REQUIRED");
        String name = EduRules.required(in.name(), 60, "Name the term.", "NAME_REQUIRED");
        LocalDate[] d = EduRules.termDates(in.startsOn(), in.endsOn(), in.returnsDueOn());
        String note = EduRules.text(in.note(), 1000);
        requireNewName(name, null);
        Term t = new Term();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(CurrentUser.organisationId());
        t.setName(name);
        t.setStartsOn(d[0]);
        t.setEndsOn(d[1]);
        t.setReturnsDueOn(d[2]);
        t.setNote(note);
        cs.save(t);
        cs.flush();
        return termRows(t.getId(), null, null).getFirst();
    }

    /**
     * {@code PATCH /education/terms/{id}}: a new return day moves the due day of the term's loans still out that kept
     * the old one. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED}, {@code PERIOD_INVALID}, {@code TEXT_TOO_LONG};
     * 404 {@code TERM_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code TERM_EXISTS}.
     */
    @Transactional
    public TermView change(UUID id, TermChangeIn in) {
        scope.require(FEATURE, "Term returns");
        Term t = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        List<String> asked = in.clear() == null ? List.of() : in.clear();
        for (String c : asked) if (!c.equals("note")) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        String name = EduRules.text(in.name(), 60);
        String note = EduRules.text(in.note(), 1000);
        lock(t, in.version());
        LocalDate oldDue = t.getReturnsDueOn();
        LocalDate[] d = EduRules.termDates(in.startsOn() != null ? in.startsOn() : t.getStartsOn(), in.endsOn() != null ? in.endsOn() : t.getEndsOn(),
                in.returnsDueOn() != null ? in.returnsDueOn() : in.endsOn() != null && oldDue.equals(t.getEndsOn()) ? in.endsOn() : oldDue);
        if (name != null && !name.equalsIgnoreCase(t.getName())) requireNewName(name, t.getId());
        if (name != null) t.setName(name);
        t.setStartsOn(d[0]);
        t.setEndsOn(d[1]);
        t.setReturnsDueOn(d[2]);
        if (note != null) t.setNote(note);
        if (asked.contains("note")) t.setNote(null);
        cs.save(t);
        cs.flush();
        if (!d[2].equals(oldDue)) {
            // loans still out that kept the term's day follow it (a later day than the day each was lent)
            int moved = cs.sql("UPDATE edu_loan SET due_on = greatest(:due, lent_on), version = version + 1, updated_at = now() "
                            + "WHERE organisation_id = :org AND term_id = :t AND status = 'OUT' AND due_on = :old AND deleted_at IS NULL")
                    .param("due", d[2]).param("org", CurrentUser.organisationId()).param("t", t.getId()).param("old", oldDue).update();
            if (moved > 0) {
                audit.record(CurrentUser.organisationId(), CurrentUser.id(), "TERM_LOANS_DUE_MOVED", "edu_term", t.getId(),
                        Map.of("returnsDueOn", Map.of("from", oldDue.toString(), "to", d[2].toString()), "loans", moved));
            }
        }
        return termRows(t.getId(), null, null).getFirst();
    }

    /**
     * {@code GET /education/terms/{id}/returns?branchId=&sector=&className=}: the term's return desk. 404
     * {@code TERM_NOT_FOUND}.
     */
    public ReturnDesk returns(UUID id, UUID branchId, String sector, String className) {
        scope.require(FEATURE, "Term returns");
        Term t = entity(id);
        TermView view = termRows(t.getId(), branchId, sector).getFirst();
        List<LoanService.LoanView> all = loans.rows(new LoanService.Filter(null, null, null, t.getId(), className, null, branchId, sector));
        Map<String, ClassReturns> byClass = new TreeMap<>();
        for (LoanService.LoanView l : all) {
            String key = l.branchName() + "\u0000" + l.className();
            ClassReturns c = byClass.get(key);
            int lent = (c == null ? 0 : c.lent()) + 1;
            int back = (c == null ? 0 : c.returned()) + (l.status() == PupilLoan.Status.RETURNED ? 1 : 0);
            int lost = (c == null ? 0 : c.lost()) + (l.status() == PupilLoan.Status.LOST ? 1 : 0);
            int out = (c == null ? 0 : c.out()) + (l.status() == PupilLoan.Status.OUT ? 1 : 0);
            int late = (c == null ? 0 : c.overdue()) + (l.overdue() ? 1 : 0);
            byClass.put(key, new ClassReturns(l.branchId(), l.branchName(), l.className(), lent, back, lost, out, late));
        }
        List<LoanService.LoanView> outstanding = all.stream().filter(l -> l.status() == PupilLoan.Status.OUT)
                .sorted(Comparator.comparing(LoanService.LoanView::daysLate).reversed().thenComparing(LoanService.LoanView::className)
                        .thenComparing(LoanService.LoanView::pupilName))
                .toList();
        Map<PupilCharge.Status, Map<String, BigDecimal>> charges = new EnumMap<>(PupilCharge.Status.class);
        for (PupilCharge.Status s : PupilCharge.Status.values()) charges.put(s, new TreeMap<>());
        Set<UUID> ids = new HashSet<>();
        all.forEach(l -> ids.add(l.id()));
        if (!ids.isEmpty()) {
            cs.sql("SELECT status, currency, sum(amount) FROM edu_charge WHERE organisation_id = :org AND deleted_at IS NULL AND loan_id IN (:ids)"
                            + " GROUP BY status, currency")
                    .param("org", CurrentUser.organisationId()).param("ids", List.copyOf(ids))
                    .list(r -> charges.get(PupilCharge.Status.valueOf(r.getString(0))).put(r.getString(1), EduScope.decimal(r.get(2))));
        }
        return new ReturnDesk(view, List.copyOf(byClass.values()), outstanding.size() > 500 ? outstanding.subList(0, 500) : outstanding,
                outstanding.size() > 500 || all.size() >= LoanService.MAX_ROWS, charges);
    }

    // ---- charges

    /**
     * {@code GET /education/charges}: newest first, with how many are in each status and what is owed; by status,
     * pupil, term, {@code q} (pupil, admission number, receipt) and the school switcher.
     */
    public ChargeList charges(PupilCharge.Status status, UUID pupilId, UUID termId, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Term returns");
        if (pupilId != null) pupils.entity(pupilId);
        if (termId != null) entity(termId);
        List<ChargeView> all = scope.educationShown(sector) ? chargeRows(null, pupilId, termId, q, branchId) : List.of();
        Map<PupilCharge.Status, Integer> states = new EnumMap<>(PupilCharge.Status.class);
        for (PupilCharge.Status s : PupilCharge.Status.values()) states.put(s, 0);
        Map<String, BigDecimal> open = new TreeMap<>();
        for (ChargeView c : all) {
            states.merge(c.status(), 1, Integer::sum);
            if (c.status() == PupilCharge.Status.OPEN) open.merge(c.currency(), c.amount(), BigDecimal::add);
        }
        List<ChargeView> shown = status == null ? all : all.stream().filter(c -> c.status() == status).toList();
        return new ChargeList(states, open, all.size() >= LoanService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /education/charges/{id}}. 404 {@code CHARGE_NOT_FOUND}. */
    public ChargeView charge(UUID id) {
        scope.require(FEATURE, "Term returns");
        return chargeRows(chargeEntity(id).getId(), null, null, null, null).getFirst();
    }

    /**
     * {@code POST /education/charges}: a charge of its own on a pupil (maybe for one of their loans). 400
     * {@code PUPIL_REQUIRED}, {@code KIND_REQUIRED}, {@code AMOUNT_INVALID}, {@code CURRENCY_INVALID},
     * {@code DESCRIPTION_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code PUPIL_NOT_FOUND}, {@code LOAN_NOT_FOUND}; 409
     * {@code LOAN_NOT_OF_PUPIL}.
     */
    @Transactional
    public ChargeView create(NewChargeIn in) {
        scope.require(FEATURE, "Term returns");
        if (in == null || in.pupilId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the pupil.", "PUPIL_REQUIRED");
        Pupil p = pupils.entity(in.pupilId());
        PupilLoan l = in.loanId() == null ? null : loans.entity(in.loanId());
        if (l != null && !l.getPupilId().equals(p.getId())) {
            throw new ApiError(HttpStatus.CONFLICT, "That loan is another pupil's.", "LOAN_NOT_OF_PUPIL");
        }
        ChargeIn c = new ChargeIn(in.kind(), in.amount(), in.currency(), in.description());
        checkCharge(c);
        if (l == null && (c.currency() == null || c.currency().isBlank())) EduRules.currency(null);
        return chargeRows(newCharge(p.getId(), l, c).getId(), null, null, null, null).getFirst();
    }

    /**
     * {@code POST /education/charges/{id}/pay}: paid, with the receipt, on a day from the charge's {@code raisedOn} to
     * today. 400 {@code VERSION_REQUIRED}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code CHARGE_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code CHARGE_CLOSED}.
     */
    @Transactional
    public ChargeView pay(UUID id, PayIn in) {
        scope.require(FEATURE, "Term returns");
        PupilCharge c = chargeEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        LocalDate today = AppTime.today();
        LocalDate on = EduRules.notFuture(in.paidOn() == null ? today : in.paidOn(), today, "The payment");
        LocalDate raised = chargeRows(c.getId(), null, null, null, null).getFirst().raisedOn();
        if (raised != null && on.isBefore(raised)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It cannot be paid before the charge arose (" + raised + ").", "DATE_INVALID");
        }
        String receipt = EduRules.text(in.receiptReference(), 60);
        lock(c, in.version());
        requireOpen(c);
        c.setStatus(PupilCharge.Status.PAID);
        c.setPaidOn(on);
        c.setReceiptReference(receipt);
        close(c);
        return chargeRows(c.getId(), null, null, null, null).getFirst();
    }

    /**
     * {@code POST /education/charges/{id}/waive}: not charged after all, with the reason. 400 {@code VERSION_REQUIRED},
     * {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code CHARGE_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code CHARGE_CLOSED}.
     */
    @Transactional
    public ChargeView waive(UUID id, WaiveIn in) {
        scope.require(FEATURE, "Term returns");
        PupilCharge c = chargeEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String reason = EduRules.required(in.reason(), 500, "Say why it is waived.", "REASON_REQUIRED");
        lock(c, in.version());
        requireOpen(c);
        c.setStatus(PupilCharge.Status.WAIVED);
        c.setWaivedReason(reason);
        close(c);
        return chargeRows(c.getId(), null, null, null, null).getFirst();
    }

    // ---- shared with the loans

    /** The term; 404 {@code TERM_NOT_FOUND} otherwise. */
    Term entity(UUID id) {
        Term t = id == null ? null : cs.findById(Term.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (t == null) throw new ApiError(HttpStatus.NOT_FOUND, "Term not found", "TERM_NOT_FOUND");
        return t;
    }

    /** A charge's values checked before anything changes (the feature too: charges are TERM_RETURNS). */
    void checkCharge(ChargeIn c) {
        scope.require(FEATURE, "Term returns");
        if (c.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the charge is for.", "KIND_REQUIRED");
        if (c.amount() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount.", "AMOUNT_INVALID");
        EduRules.amount(c.amount());
        if (c.currency() != null && !c.currency().isBlank()) EduRules.currency(c.currency());
        EduRules.required(c.description(), 500, "Describe the charge.", "DESCRIPTION_REQUIRED");
    }

    /** A charge on a loan's pupil, in the asset's currency unless one is given. */
    PupilCharge charge(PupilLoan l, ChargeIn c) {
        return newCharge(l.getPupilId(), l, c);
    }

    // ---- inside

    private PupilCharge newCharge(UUID pupil, PupilLoan l, ChargeIn c) {
        String currency = c.currency() != null && !c.currency().isBlank() ? EduRules.currency(c.currency())
                : EduRules.currency(cs.sql("SELECT currency FROM asset WHERE id = :id").param("id", l.getAssetId()).scalar(String.class));
        PupilCharge x = new PupilCharge();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setPupilId(pupil);
        x.setLoanId(l == null ? null : l.getId());
        x.setKind(c.kind());
        x.setAmount(EduRules.amount(c.amount()));
        x.setCurrency(currency);
        x.setDescription(EduRules.required(c.description(), 500, "Describe the charge.", "DESCRIPTION_REQUIRED"));
        x.setStatus(PupilCharge.Status.OPEN);
        cs.save(x);
        cs.flush();
        return x;
    }

    private void close(PupilCharge c) {
        c.setClosedByMembershipId(EduScope.membership());
        c.setClosedAt(AppTime.now());
        cs.save(c);
        cs.flush();
    }

    private static void requireOpen(PupilCharge c) {
        if (c.getStatus() != PupilCharge.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This charge is closed already.", "CHARGE_CLOSED");
    }

    /** The charge, its pupil in reach; 404 {@code CHARGE_NOT_FOUND} otherwise. */
    private PupilCharge chargeEntity(UUID id) {
        PupilCharge c = id == null ? null : cs.findById(PupilCharge.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        Pupil p = c == null ? null : cs.findById(Pupil.class, c.getPupilId()).orElse(null);
        if (p == null || !scope.reaches(p.getBranchId(), EduScope.SECTOR)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Charge not found", "CHARGE_NOT_FOUND");
        }
        return c;
    }

    private List<TermView> termRows(UUID only, UUID branchId, String sector) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        var q = cs.sql("""
                        SELECT t.id, t.name, t.starts_on, t.ends_on, t.returns_due_on, t.note, t.version,
                               count(x.id), count(x.id) FILTER (WHERE x.status = 'OUT'),
                               count(x.id) FILTER (WHERE x.status = 'OUT' AND x.due_on < :today),
                               count(x.id) FILTER (WHERE x.status = 'RETURNED'), count(x.id) FILTER (WHERE x.status = 'LOST')
                        FROM edu_term t
                             LEFT JOIN (SELECT l.id, l.term_id, l.status, l.due_on FROM edu_loan l JOIN asset a ON a.id = l.asset_id
                                        WHERE l.deleted_at IS NULL""" + where + """
                        ) x ON x.term_id = t.id
                        WHERE t.organisation_id = :org AND t.deleted_at IS NULL""" + (only == null ? "" : " AND t.id = :only") + """

                        GROUP BY t.id ORDER BY t.starts_on DESC, t.name""")
                .param("org", CurrentUser.organisationId()).param("today", AppTime.today());
        p.forEach(q::param);
        if (only != null) q.param("only", only);
        LocalDate today = AppTime.today();
        return q.list(r -> {
            LocalDate starts = EduScope.date(r.get(2));
            LocalDate ends = EduScope.date(r.get(3));
            return new TermView((UUID) r.get(0), r.getString(1), starts, ends, EduScope.date(r.get(4)), EduRules.termState(starts, ends, today),
                    r.getString(5), ((Number) r.get(7)).intValue(), ((Number) r.get(8)).intValue(), ((Number) r.get(9)).intValue(),
                    ((Number) r.get(10)).intValue(), ((Number) r.get(11)).intValue(), ((Number) r.get(6)).longValue());
        });
    }

    private List<ChargeView> chargeRows(UUID only, UUID pupilId, UUID termId, String q, UUID branchId) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("pu.branch_id", "NULL", true, branchId, null, p);
        String like = LoanService.like(q);
        var query = cs.sql("""
                        SELECT c.id, c.pupil_id, pu.full_name, pu.admission_number, pu.class_name, pu.branch_id, b.name, c.loan_id, l.number, a.code, a.name,
                               c.kind, c.amount, c.currency, c.description, c.status, c.paid_on, c.receipt_reference, c.waived_reason,
                               c.closed_by_membership_id, c.closed_at, c.created_at, c.version, coalesce(l.returned_on, CAST(c.created_at AS date))
                        FROM edu_charge c JOIN edu_pupil pu ON pu.id = c.pupil_id JOIN branch b ON b.id = pu.branch_id
                             LEFT JOIN edu_loan l ON l.id = c.loan_id LEFT JOIN asset a ON a.id = l.asset_id
                        WHERE c.organisation_id = :org AND c.deleted_at IS NULL""" + where
                        + (only == null ? "" : " AND c.id = :only")
                        + (pupilId == null ? "" : " AND c.pupil_id = :pupil")
                        + (termId == null ? "" : " AND l.term_id = :term")
                        + (like == null ? "" : " AND (lower(pu.full_name) LIKE :q OR lower(pu.admission_number) LIKE :q"
                        + " OR lower(coalesce(c.receipt_reference, '')) LIKE :q OR lower(coalesce(l.number, '')) LIKE :q)")
                        + " ORDER BY c.created_at DESC LIMIT " + LoanService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (pupilId != null) query.param("pupil", pupilId);
        if (termId != null) query.param("term", termId);
        if (like != null) query.param("q", like);
        record Row(ChargeView view, UUID closedBy) {
        }
        List<Row> rows = query.list(r -> new Row(new ChargeView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4),
                (UUID) r.get(5), r.getString(6), (UUID) r.get(7), r.getString(8), r.getString(9), r.getString(10),
                PupilCharge.Kind.valueOf(r.getString(11)), EduScope.decimal(r.get(12)), r.getString(13), r.getString(14), EduScope.date(r.get(23)),
                PupilCharge.Status.valueOf(r.getString(15)), EduScope.date(r.get(16)), r.getString(17), r.getString(18), null,
                EduScope.time(r.get(20)), EduScope.time(r.get(21)), ((Number) r.get(22)).longValue()), (UUID) r.get(19)));
        Set<UUID> people = new HashSet<>();
        rows.forEach(r -> {
            if (r.closedBy() != null) people.add(r.closedBy());
        });
        Map<UUID, String> names = people.isEmpty() ? Map.of() : access.memberNames(people);
        return rows.stream().map(r -> {
            ChargeView v = r.view();
            if (r.closedBy() == null) return v;
            return new ChargeView(v.id(), v.pupilId(), v.pupilName(), v.admissionNumber(), v.className(), v.branchId(), v.branchName(), v.loanId(),
                    v.loanNumber(), v.assetCode(), v.assetName(), v.kind(), v.amount(), v.currency(), v.description(), v.raisedOn(), v.status(), v.paidOn(),
                    v.receiptReference(), v.waivedReason(), names.get(r.closedBy()), v.closedAt(), v.createdAt(), v.version());
        }).toList();
    }

    private void requireNewName(String name, UUID except) {
        Long n = cs.sql("SELECT count(*) FROM edu_term WHERE organisation_id = :org AND deleted_at IS NULL AND lower(btrim(name)) = lower(btrim(:n))"
                        + " AND id <> :except")
                .param("org", CurrentUser.organisationId()).param("n", name).param("except", except == null ? new UUID(0, 0) : except).scalar(Long.class);
        if (n != null && n > 0) throw new ApiError(HttpStatus.CONFLICT, "Term " + name + " is recorded already.", "TERM_EXISTS");
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }
}
