package com.pointregister.construction.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.construction.domain.StatutoryInspection;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

/**
 * Statutory examinations and inspections (STATUTORY_INSPECTIONS): the thorough examination of cranes and lifting
 * equipment, the weekly scaffold inspection, pressure tests of compressors and receivers and electrical tests of site
 * tools, each with its result, examiner, certificate and the day the next is due (the kind's usual interval by default).
 * The latest of each kind for an asset stands: VALID, DUE_SOON, OVERDUE or FAILED; an asset whose latest is failed or
 * overdue is not fit for use and is not allocated to a project.
 */
@Service
@Transactional(readOnly = true)
public class StatutoryService {
    static final String FEATURE = "STATUTORY_INSPECTIONS";
    private static final Set<String> CLEARABLE = Set.of("inspectionBody", "certificateNumber", "defects", "note");

    private final CrudService cs;
    private final ConScope scope;
    private final AssetLedger ledger;

    public StatutoryService(CrudService cs, ConScope scope, AssetLedger ledger) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
    }

    /**
     * {@code latest}: the latest of its kind for the asset. {@code state} is that latest record's standing (VALID, DUE_SOON,
     * OVERDUE or FAILED); an older record was replaced and has none (left out of the response). {@code daysLeft}: to the
     * next due (negative: overdue).
     */
    public record StatutoryView(UUID id, UUID assetId, String assetCode, String assetName, String category, UUID branchId, String branchName,
                                StatutoryInspection.Kind kind, LocalDate inspectedOn, LocalDate nextDueOn, StatutoryInspection.Result result,
                                String inspectorName, String inspectionBody, String certificateNumber, String defects, String note, boolean latest,
                                ConRules.StatutoryState state, long daysLeft, long version) {
    }

    /** {@code states}: the latest of each kind of each asset, by state. */
    public record StatutoryList(Map<ConRules.StatutoryState, Integer> states, boolean truncated, PagedResult<StatutoryView> inspections) {
    }

    /** {@code nextDueOn}: the kind's usual interval by default; {@code defects}: needed unless it passed clean. */
    public record StatutoryIn(UUID assetId, StatutoryInspection.Kind kind, LocalDate inspectedOn, LocalDate nextDueOn, StatutoryInspection.Result result,
                              String inspectorName, String inspectionBody, String certificateNumber, String defects, String note) {
    }

    /** A correction: only what is sent changes; {@code clear} empties inspectionBody, certificateNumber, defects (a pass only) or note. */
    public record StatutoryChangeIn(Long version, LocalDate nextDueOn, StatutoryInspection.Result result, String inspectorName, String inspectionBody,
                                    String certificateNumber, String defects, String note, List<String> clear) {
    }

    /**
     * {@code GET /construction/statutory}: the latest of each kind of each asset by default ({@code all=true}: every
     * record), soonest due first; by kind, state, asset, {@code q} (asset code or name, certificate) and the switchers.
     * {@code state} and the {@code states} counts are of the latest records only (older ones have no state), also with
     * {@code all=true}.
     */
    public StatutoryList list(StatutoryInspection.Kind kind, ConRules.StatutoryState state, UUID assetId, boolean all, String q, UUID branchId,
                              String sector, Pageable pageable) {
        scope.require(FEATURE, "Statutory inspections");
        if (assetId != null) ledger.reachable(assetId);
        List<StatutoryView> rows = rows(null, kind, assetId, q, branchId, sector);
        Map<ConRules.StatutoryState, Integer> states = new EnumMap<>(ConRules.StatutoryState.class);
        for (ConRules.StatutoryState s : ConRules.StatutoryState.values()) states.put(s, 0);
        rows.stream().filter(StatutoryView::latest).forEach(v -> states.merge(v.state(), 1, Integer::sum));
        List<StatutoryView> shown = rows.stream().filter(v -> all || v.latest()).filter(v -> state == null || (v.latest() && v.state() == state))
                .sorted(Comparator.comparing((StatutoryView v) -> !v.latest()).thenComparing(StatutoryView::nextDueOn)
                        .thenComparing(v -> v.assetCode() == null ? "" : v.assetCode()))
                .toList();
        return new StatutoryList(states, rows.size() >= ProjectService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /construction/statutory/{id}}. 404 {@code INSPECTION_NOT_FOUND}. */
    public StatutoryView get(UUID id) {
        scope.require(FEATURE, "Statutory inspections");
        return rows(List.of(entity(id).getId()), null, null, null, null, null).getFirst();
    }

    /**
     * {@code POST /construction/statutory}: an examination or inspection of an asset. 400 {@code ASSET_REQUIRED},
     * {@code KIND_REQUIRED}, {@code RESULT_REQUIRED}, {@code DATES_REQUIRED}, {@code DATE_IN_FUTURE},
     * {@code NEXT_DUE_REQUIRED}, {@code DATE_INVALID}, {@code INSPECTOR_REQUIRED}, {@code DEFECTS_REQUIRED},
     * {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND}; 409 {@code ASSET_NOT_AVAILABLE}.
     */
    @Transactional
    public StatutoryView record(StatutoryIn in) {
        scope.require(FEATURE, "Statutory inspections");
        if (in == null || in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the asset.", "ASSET_REQUIRED");
        AssetLedger.AssetRef a = ledger.reachable(in.assetId());
        if (in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what kind of examination it was.", "KIND_REQUIRED");
        if (in.result() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the result.", "RESULT_REQUIRED");
        if (in.inspectedOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day it was examined.", "DATES_REQUIRED");
        LocalDate on = ConRules.notFuture(in.inspectedOn(), AppTime.today(), "The examination");
        LocalDate due = ConRules.nextDue(in.kind(), on, in.nextDueOn());
        String inspector = ConRules.required(in.inspectorName(), 120, "Name the examiner.", "INSPECTOR_REQUIRED");
        String defects = defects(in.result(), ConRules.text(in.defects(), 2000));
        if (!ConScope.SECTOR.equals(a.sectorCode())) {
            throw new ApiError(HttpStatus.CONFLICT, ProjectService.label(a) + " is not on the Construction register.", "ASSET_NOT_AVAILABLE");
        }
        StatutoryInspection s = new StatutoryInspection();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        s.setAssetId(a.id());
        s.setKind(in.kind());
        s.setInspectedOn(on);
        s.setNextDueOn(due);
        s.setResult(in.result());
        s.setInspectorName(inspector);
        s.setInspectionBody(ConRules.text(in.inspectionBody(), 160));
        s.setCertificateNumber(ConRules.text(in.certificateNumber(), 60));
        s.setDefects(defects);
        s.setNote(ConRules.text(in.note(), 1000));
        cs.save(s);
        cs.flush();
        return rows(List.of(s.getId()), null, null, null, null, null).getFirst();
    }

    /**
     * {@code PATCH /construction/statutory/{id}}: a correction. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED},
     * {@code DATE_INVALID}, {@code DEFECTS_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code INSPECTION_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}.
     */
    @Transactional
    public StatutoryView change(UUID id, StatutoryChangeIn in) {
        scope.require(FEATURE, "Statutory inspections");
        StatutoryInspection s = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        List<String> clear = in.clear() == null ? List.of() : in.clear();
        for (String c : clear) if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        String inspector = ConRules.text(in.inspectorName(), 120);
        String defectsIn = ConRules.text(in.defects(), 2000);
        cs.getEm().refresh(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (in.version() != s.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        StatutoryInspection.Result result = in.result() != null ? in.result() : s.getResult();
        // defects cleared: only a pass may have none (400 DEFECTS_REQUIRED otherwise)
        String defects = defects(result, clear.contains("defects") ? null : defectsIn != null ? defectsIn : s.getDefects());
        if (in.nextDueOn() != null) s.setNextDueOn(ConRules.nextDue(s.getKind(), s.getInspectedOn(), in.nextDueOn()));
        s.setResult(result);
        s.setDefects(defects);
        if (inspector != null) s.setInspectorName(inspector);
        if (in.inspectionBody() != null) s.setInspectionBody(ConRules.text(in.inspectionBody(), 160));
        if (in.certificateNumber() != null) s.setCertificateNumber(ConRules.text(in.certificateNumber(), 60));
        if (in.note() != null) s.setNote(ConRules.text(in.note(), 1000));
        if (clear.contains("inspectionBody")) s.setInspectionBody(null);
        if (clear.contains("certificateNumber")) s.setCertificateNumber(null);
        if (clear.contains("note")) s.setNote(null);
        cs.save(s);
        cs.flush();
        return rows(List.of(s.getId()), null, null, null, null, null).getFirst();
    }

    /**
     * Why an asset is not fit for use (its latest examination of a kind failed or is overdue), or null. Only while the
     * organisation has the feature.
     */
    String unfit(UUID assetId) {
        if (!scope.enabled(FEATURE)) return null;
        LocalDate today = AppTime.today();
        List<String> why = new ArrayList<>();
        cs.sql("""
                        SELECT DISTINCT ON (s.kind) s.kind, s.result, s.next_due_on, s.inspected_on
                        FROM con_statutory s WHERE s.asset_id = :a AND s.deleted_at IS NULL
                        ORDER BY s.kind, s.inspected_on DESC, s.created_at DESC""")
                .param("a", assetId)
                .list(r -> {
                    StatutoryInspection.Kind kind = StatutoryInspection.Kind.valueOf(r.getString(0));
                    StatutoryInspection.Result result = StatutoryInspection.Result.valueOf(r.getString(1));
                    LocalDate due = ConScope.date(r.get(2));
                    ConRules.StatutoryState st = ConRules.statutoryState(kind, result, due, today);
                    String what = kind.name().toLowerCase(Locale.ROOT).replace('_', ' ');
                    if (st == ConRules.StatutoryState.FAILED) why.add("its " + what + " of " + ConScope.date(r.get(3)) + " failed");
                    else if (st == ConRules.StatutoryState.OVERDUE) why.add("its " + what + " was due on " + due);
                    return null;
                });
        return why.isEmpty() ? null : String.join("; ", why) + ": not to be used until it passes.";
    }

    // ---- inside

    private static String defects(StatutoryInspection.Result result, String defects) {
        if (result != StatutoryInspection.Result.PASS && defects == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the defects are.", "DEFECTS_REQUIRED");
        }
        return defects;
    }

    /** The record, its asset in reach; 404 {@code INSPECTION_NOT_FOUND} otherwise. */
    private StatutoryInspection entity(UUID id) {
        StatutoryInspection s = id == null ? null : cs.findById(StatutoryInspection.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (s == null || rows(List.of(id), null, null, null, null, null).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Inspection not found", "INSPECTION_NOT_FOUND");
        }
        return s;
    }

    private List<StatutoryView> rows(List<UUID> only, StatutoryInspection.Kind kind, UUID assetId, String q, UUID branchId, String sector) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        var query = cs.sql("""
                        SELECT s.id, s.asset_id, a.code, a.name, c.name, a.branch_id, b.name, s.kind, s.inspected_on, s.next_due_on, s.result,
                               s.inspector_name, s.inspection_body, s.certificate_number, s.defects, s.note, s.version,
                               NOT EXISTS (SELECT 1 FROM con_statutory n WHERE n.asset_id = s.asset_id AND n.kind = s.kind AND n.deleted_at IS NULL
                                           AND (n.inspected_on > s.inspected_on OR (n.inspected_on = s.inspected_on AND n.created_at > s.created_at)))
                        FROM con_statutory s JOIN asset a ON a.id = s.asset_id JOIN asset_category c ON c.id = a.category_id
                             JOIN branch b ON b.id = a.branch_id
                        WHERE s.organisation_id = :org AND s.deleted_at IS NULL AND a.deleted_at IS NULL""" + where
                        + (only == null ? "" : " AND s.id IN (:only)")
                        + (kind == null ? "" : " AND s.kind = :kind")
                        + (assetId == null ? "" : " AND s.asset_id = :asset")
                        + (like == null ? "" : " AND (lower(coalesce(a.code, '')) LIKE :q OR lower(a.name) LIKE :q"
                        + " OR lower(coalesce(s.certificate_number, '')) LIKE :q)")
                        + " ORDER BY s.next_due_on, a.code LIMIT " + ProjectService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (kind != null) query.param("kind", kind.name());
        if (assetId != null) query.param("asset", assetId);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        return query.list(r -> {
            StatutoryInspection.Kind k = StatutoryInspection.Kind.valueOf(r.getString(7));
            StatutoryInspection.Result result = StatutoryInspection.Result.valueOf(r.getString(10));
            LocalDate due = ConScope.date(r.get(9));
            return new StatutoryView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), (UUID) r.get(5), r.getString(6), k,
                    ConScope.date(r.get(8)), due, result, r.getString(11), r.getString(12), r.getString(13), r.getString(14), r.getString(15),
                    Boolean.TRUE.equals(r.get(17)), Boolean.TRUE.equals(r.get(17)) ? ConRules.statutoryState(k, result, due, today) : null,
                    java.time.temporal.ChronoUnit.DAYS.between(today, due), ((Number) r.get(16)).longValue());
        });
    }
}
