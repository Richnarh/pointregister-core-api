package com.pointregister.education.application;

import com.pointregister.education.domain.Pupil;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The pupils of each school (a branch), who borrow laptops and textbooks (PUPIL_LOANS). Pupils are not members: an
 * admission number, a name, a class and a guardian to call. A member sees the pupils of the schools in their reach, and
 * none at all without the Education sector in their reach.
 */
@Service
@Transactional(readOnly = true)
public class PupilService {
    static final String FEATURE = LoanService.FEATURE;
    static final Set<String> CLEARABLE = Set.of("guardianName", "guardianPhone", "note");

    private final CrudService cs;
    private final EduScope scope;
    private final BranchService branches;

    public PupilService(CrudService cs, EduScope scope, BranchService branches) {
        this.cs = cs;
        this.scope = scope;
        this.branches = branches;
    }

    /** {@code loansOut}: items out now ({@code overdue} of them late); {@code owes}: open charges by currency. */
    public record PupilView(UUID id, UUID branchId, String branchName, String admissionNumber, String fullName, String className, String guardianName,
                            String guardianPhone, Pupil.Status status, LocalDate leftOn, String note, int loansOut, int overdue,
                            Map<String, BigDecimal> owes, long version) {
    }

    public record PupilList(Map<Pupil.Status, Integer> states, boolean truncated, PagedResult<PupilView> pupils) {
    }

    /** A class of a school: its pupils still there and what they have out. */
    public record ClassLine(UUID branchId, String branchName, String className, int pupils, int loansOut, int overdue) {
    }

    public record PupilIn(UUID branchId, String admissionNumber, String fullName, String className, String guardianName, String guardianPhone,
                          String note) {
    }

    /** Only the values sent change; {@code clear} empties guardianName, guardianPhone or note. A move to another school is {@code branchId}. */
    public record PupilChangeIn(Long version, UUID branchId, String admissionNumber, String fullName, String className, String guardianName,
                                String guardianPhone, String note, List<String> clear) {
    }

    /** {@code leftOn}: today by default. */
    public record LeaveIn(Long version, LocalDate leftOn) {
    }

    public record VersionIn(Long version) {
    }

    /**
     * {@code GET /education/pupils}: by name; by school (the branch switcher), class, status, {@code q} (name,
     * admission number, guardian's phone) and {@code withLoans} (only those with something out).
     */
    public PupilList list(UUID branchId, String sector, String className, Pupil.Status status, String q, boolean withLoans, Pageable pageable) {
        scope.require(FEATURE, "Pupil loans");
        List<PupilView> all = scope.educationShown(sector) ? rows(branchId, className, q, null) : List.of();
        Map<Pupil.Status, Integer> states = new EnumMap<>(Pupil.Status.class);
        for (Pupil.Status s : Pupil.Status.values()) states.put(s, 0);
        all.forEach(p -> states.merge(p.status(), 1, Integer::sum));
        List<PupilView> shown = all.stream().filter(p -> status == null || p.status() == status).filter(p -> !withLoans || p.loansOut() > 0).toList();
        return new PupilList(states, all.size() >= LoanService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /education/pupils/{id}}. 404 {@code PUPIL_NOT_FOUND}. */
    public PupilView get(UUID id) {
        scope.require(FEATURE, "Pupil loans");
        return view(entity(id).getId());
    }

    /** {@code GET /education/classes?branchId=}: each school's classes with pupils still there, and what they have out. */
    public List<ClassLine> classes(UUID branchId, String sector) {
        scope.require(FEATURE, "Pupil loans");
        if (!scope.educationShown(sector)) return List.of();
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("pu.branch_id", "NULL", true, branchId, null, p);
        var q = cs.sql("""
                        SELECT pu.branch_id, b.name, pu.class_name, count(DISTINCT pu.id),
                               count(l.id), count(l.id) FILTER (WHERE l.due_on < :today)
                        FROM edu_pupil pu JOIN branch b ON b.id = pu.branch_id
                             LEFT JOIN edu_loan l ON l.pupil_id = pu.id AND l.status = 'OUT' AND l.deleted_at IS NULL
                        WHERE pu.organisation_id = :org AND pu.deleted_at IS NULL AND pu.status = 'ACTIVE'""" + where
                        + " GROUP BY pu.branch_id, b.name, pu.class_name ORDER BY b.name, pu.class_name")
                .param("org", CurrentUser.organisationId()).param("today", AppTime.today());
        p.forEach(q::param);
        return q.list(r -> new ClassLine((UUID) r.get(0), r.getString(1), r.getString(2), ((Number) r.get(3)).intValue(),
                ((Number) r.get(4)).intValue(), ((Number) r.get(5)).intValue()));
    }

    /**
     * {@code POST /education/pupils}. 400 {@code BRANCH_REQUIRED}, {@code ADMISSION_NUMBER_REQUIRED},
     * {@code NAME_REQUIRED}, {@code CLASS_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code BRANCH_NOT_FOUND}; 409
     * {@code PUPIL_EXISTS}.
     */
    @Transactional
    public PupilView create(PupilIn in) {
        scope.require(FEATURE, "Pupil loans");
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the school.", "BRANCH_REQUIRED");
        UUID branch = school(in.branchId());
        String number = EduRules.required(in.admissionNumber(), 40, "Give the admission number.", "ADMISSION_NUMBER_REQUIRED");
        String name = EduRules.required(in.fullName(), 120, "Give the pupil's name.", "NAME_REQUIRED");
        String cls = EduRules.className(in.className());
        String guardian = EduRules.text(in.guardianName(), 120);
        String phone = EduRules.text(in.guardianPhone(), 30);
        String note = EduRules.text(in.note(), 1000);
        requireNewNumber(number, null);
        Pupil p = new Pupil();
        p.setId(JavaUtils.genId());
        p.setOrganisationId(CurrentUser.organisationId());
        p.setBranchId(branch);
        p.setAdmissionNumber(number);
        p.setFullName(name);
        p.setClassName(cls);
        p.setGuardianName(guardian);
        p.setGuardianPhone(phone);
        p.setStatus(Pupil.Status.ACTIVE);
        p.setNote(note);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /**
     * {@code PATCH /education/pupils/{id}}. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED},
     * {@code TEXT_TOO_LONG}, {@code CLASS_REQUIRED}; 404 {@code PUPIL_NOT_FOUND}, {@code BRANCH_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}, {@code PUPIL_EXISTS}, {@code PUPIL_HAS_LOANS} (a move to another school with things out).
     */
    @Transactional
    public PupilView change(UUID id, PupilChangeIn in) {
        scope.require(FEATURE, "Pupil loans");
        Pupil p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        Set<String> clear = clear(in.clear());
        UUID branch = in.branchId() == null ? null : school(in.branchId());
        String number = EduRules.text(in.admissionNumber(), 40);
        String name = EduRules.text(in.fullName(), 120);
        String cls = in.className() == null ? null : EduRules.className(in.className());
        String guardian = EduRules.text(in.guardianName(), 120);
        String phone = EduRules.text(in.guardianPhone(), 30);
        String note = EduRules.text(in.note(), 1000);
        lock(p, in.version());
        if (number != null && !number.equalsIgnoreCase(p.getAdmissionNumber())) requireNewNumber(number, p.getId());
        if (branch != null && !branch.equals(p.getBranchId())) {
            if (loansOut(p.getId()) > 0) {
                throw new ApiError(HttpStatus.CONFLICT, p.getFullName() + " has things out on loan: they come back before a move.", "PUPIL_HAS_LOANS");
            }
            p.setBranchId(branch);
        }
        if (number != null) p.setAdmissionNumber(number);
        if (name != null) p.setFullName(name);
        if (cls != null) p.setClassName(cls);
        if (guardian != null) p.setGuardianName(guardian);
        if (phone != null) p.setGuardianPhone(phone);
        if (note != null) p.setNote(note);
        if (clear.contains("guardianName")) p.setGuardianName(null);
        if (clear.contains("guardianPhone")) p.setGuardianPhone(null);
        if (clear.contains("note")) p.setNote(null);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /**
     * {@code POST /education/pupils/{id}/leave}: the pupil left the school; nothing can be lent to them any more. 400
     * {@code VERSION_REQUIRED}, {@code DATE_IN_FUTURE}; 404 {@code PUPIL_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code PUPIL_LEFT}, {@code PUPIL_HAS_LOANS}.
     */
    @Transactional
    public PupilView leave(UUID id, LeaveIn in) {
        scope.require(FEATURE, "Pupil loans");
        Pupil p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        LocalDate today = AppTime.today();
        LocalDate on = EduRules.notFuture(in.leftOn() == null ? today : in.leftOn(), today, "The day the pupil left");
        lock(p, in.version());
        if (p.getStatus() == Pupil.Status.LEFT) throw new ApiError(HttpStatus.CONFLICT, p.getFullName() + " has left already.", "PUPIL_LEFT");
        if (loansOut(p.getId()) > 0) {
            throw new ApiError(HttpStatus.CONFLICT, p.getFullName() + " has things out on loan: record their return or loss first.", "PUPIL_HAS_LOANS");
        }
        p.setStatus(Pupil.Status.LEFT);
        p.setLeftOn(on);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /** {@code POST /education/pupils/{id}/rejoin}: back at the school. 409 {@code PUPIL_AT_SCHOOL}. */
    @Transactional
    public PupilView rejoin(UUID id, VersionIn in) {
        scope.require(FEATURE, "Pupil loans");
        Pupil p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        lock(p, in.version());
        if (p.getStatus() == Pupil.Status.ACTIVE) throw new ApiError(HttpStatus.CONFLICT, p.getFullName() + " is at the school.", "PUPIL_AT_SCHOOL");
        p.setStatus(Pupil.Status.ACTIVE);
        p.setLeftOn(null);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    // ---- shared

    /** The pupil, their school in reach and the Education sector too; 404 {@code PUPIL_NOT_FOUND} otherwise. */
    Pupil entity(UUID id) {
        Pupil p = id == null ? null : cs.findById(Pupil.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (p == null || !scope.reaches(p.getBranchId(), EduScope.SECTOR)) throw new ApiError(HttpStatus.NOT_FOUND, "Pupil not found", "PUPIL_NOT_FOUND");
        return p;
    }

    /** A school (branch) in reach, with the Education sector in reach; 404 {@code BRANCH_NOT_FOUND} otherwise. */
    UUID school(UUID branchId) {
        UUID id = branches.getReachable(branchId).getId();
        if (!scope.reaches(id, EduScope.SECTOR)) throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        return id;
    }

    // ---- inside

    private PupilView view(UUID id) {
        return rows(null, null, null, id).getFirst();
    }

    private List<PupilView> rows(UUID branchId, String className, String q, UUID only) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("pu.branch_id", "NULL", true, branchId, null, p);
        String like = LoanService.like(q);
        var query = cs.sql("""
                        SELECT pu.id, pu.branch_id, b.name, pu.admission_number, pu.full_name, pu.class_name, pu.guardian_name, pu.guardian_phone,
                               pu.status, pu.left_on, pu.note, pu.version,
                               (SELECT count(*) FROM edu_loan l WHERE l.pupil_id = pu.id AND l.status = 'OUT' AND l.deleted_at IS NULL),
                               (SELECT count(*) FROM edu_loan l WHERE l.pupil_id = pu.id AND l.status = 'OUT' AND l.deleted_at IS NULL AND l.due_on < :today)
                        FROM edu_pupil pu JOIN branch b ON b.id = pu.branch_id
                        WHERE pu.organisation_id = :org AND pu.deleted_at IS NULL""" + where
                        + (only == null ? "" : " AND pu.id = :only")
                        + (className == null || className.isBlank() ? "" : " AND lower(pu.class_name) = lower(:cls)")
                        + (like == null ? "" : " AND (lower(pu.full_name) LIKE :q OR lower(pu.admission_number) LIKE :q"
                        + " OR lower(coalesce(pu.guardian_phone, '')) LIKE :q OR lower(coalesce(pu.guardian_name, '')) LIKE :q)")
                        + " ORDER BY pu.full_name, pu.admission_number LIMIT " + LoanService.MAX_ROWS)
                .param("org", CurrentUser.organisationId()).param("today", AppTime.today());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (className != null && !className.isBlank()) query.param("cls", className.strip().replaceAll("\\s+", " "));
        if (like != null) query.param("q", like);
        record Row(UUID id, UUID branch, String branchName, String number, String name, String cls, String guardian, String phone, String status,
                   LocalDate left, String note, long version, int out, int overdue) {
        }
        List<Row> rows = query.list(r -> new Row((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                r.getString(6), r.getString(7), r.getString(8), EduScope.date(r.get(9)), r.getString(10), ((Number) r.get(11)).longValue(),
                ((Number) r.get(12)).intValue(), ((Number) r.get(13)).intValue()));
        if (rows.isEmpty()) return List.of();
        Map<UUID, Map<String, BigDecimal>> owes = new HashMap<>();
        cs.sql("""
                        SELECT pupil_id, currency, sum(amount) FROM edu_charge
                        WHERE organisation_id = :org AND deleted_at IS NULL AND status = 'OPEN' AND pupil_id IN (:ids) GROUP BY pupil_id, currency""")
                .param("org", CurrentUser.organisationId()).param("ids", rows.stream().map(Row::id).toList())
                .list(r -> owes.computeIfAbsent((UUID) r.get(0), k -> new TreeMap<>()).put(r.getString(1), EduScope.decimal(r.get(2))));
        return rows.stream().map(r -> new PupilView(r.id(), r.branch(), r.branchName(), r.number(), r.name(), r.cls(), r.guardian(), r.phone(),
                Pupil.Status.valueOf(r.status()), r.left(), r.note(), r.out(), r.overdue(), owes.getOrDefault(r.id(), Map.of()), r.version())).toList();
    }

    private int loansOut(UUID pupil) {
        Long n = cs.sql("SELECT count(*) FROM edu_loan WHERE pupil_id = :p AND status = 'OUT' AND deleted_at IS NULL").param("p", pupil).scalar(Long.class);
        return n == null ? 0 : n.intValue();
    }

    private void requireNewNumber(String number, UUID except) {
        Long n = cs.sql("SELECT count(*) FROM edu_pupil WHERE organisation_id = :org AND deleted_at IS NULL AND lower(btrim(admission_number)) = lower(btrim(:n))"
                        + " AND id <> :except")
                .param("org", CurrentUser.organisationId()).param("n", number).param("except", except == null ? new UUID(0, 0) : except).scalar(Long.class);
        if (n != null && n > 0) throw new ApiError(HttpStatus.CONFLICT, "Admission number " + number + " is recorded already.", "PUPIL_EXISTS");
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    static Set<String> clear(List<String> asked) {
        Set<String> out = new HashSet<>(asked == null ? List.of() : asked);
        for (String c : out) {
            if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        }
        return out;
    }
}
