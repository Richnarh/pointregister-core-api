package com.pointregister.ngo.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.ngo.domain.DonorApproval;
import com.pointregister.ngo.domain.DonorApprovalAsset;
import com.pointregister.ngo.domain.DonorGrant;
import com.pointregister.ngo.domain.DonorGrantAsset;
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

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * The donor's approval before grant-funded assets leave (DONOR_APPROVED_DISPOSAL). An asset a grant paid for, marked as
 * needing the donor's approval, is held against every way out of the register (an exit, a disposal, a transfer to
 * another organisation, a project handover) until an approval of its grant covering it is recorded: who at the donor
 * approved, when, and the reference of their letter. A refusal or a withdrawn request leaves it held.
 */
@Service
@Transactional(readOnly = true)
public class DonorApprovalService {
    static final String FEATURE = "DONOR_APPROVED_DISPOSAL";
    static final String HOLD_KIND = "DONOR_APPROVAL";
    private static final String COUNTER = "DAP";
    private static final ZoneId ZONE = ZoneId.of("Africa/Accra");

    private final CrudService cs;
    private final NgoScope scope;
    private final AssetLedger ledger;
    private final GrantService grants;
    private final OrgCounters counters;
    private final AccessService access;

    public DonorApprovalService(CrudService cs, NgoScope scope, AssetLedger ledger, GrantService grants, OrgCounters counters, AccessService access) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.grants = grants;
        this.counters = counters;
        this.access = access;
    }

    public record ApprovalAsset(UUID assetId, String code, String name, Asset.Status status) {
    }

    /** {@code assets}: those in reach; {@code hiddenAssets}: how many more it covers out of reach. */
    public record ApprovalView(UUID id, String number, UUID grantId, String grantNumber, String donorName, DonorApproval.Purpose purpose,
                               DonorApproval.Status status, LocalDate requestedOn, String requestNote, String approverName, LocalDate decidedOn,
                               String reference, String decisionNote, String recordedByName, OffsetDateTime recordedAt, List<ApprovalAsset> assets,
                               int hiddenAssets, long version) {
    }

    public record ApprovalList(Map<DonorApproval.Status, Integer> states, boolean truncated, PagedResult<ApprovalView> approvals) {
    }

    /** {@code requestedOn}: today by default. */
    public record RequestIn(UUID grantId, DonorApproval.Purpose purpose, List<UUID> assetIds, LocalDate requestedOn, String note) {
    }

    /** The donor's answer: who at the donor, when; {@code reference} (their letter) is needed for an approval. */
    public record DecisionIn(Long version, Outcome outcome, String approverName, LocalDate decidedOn, String reference, String note) {
    }

    public enum Outcome { APPROVED, REFUSED }

    public record WithdrawIn(Long version, String reason) {
    }

    /**
     * {@code GET /ngo/donor-approvals}: newest first, with how many are in each status; by grant, status, asset and
     * {@code q} (number, reference, approver); with the branch or sector switcher, those covering assets there.
     */
    public ApprovalList list(UUID grantId, DonorApproval.Status status, UUID assetId, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Donor-approved disposal");
        if (assetId != null) ledger.reachable(assetId);
        List<ApprovalView> all = rows(grantId, assetId, q, null, branchId, sector).stream().filter(a -> !a.assets().isEmpty()).toList();
        Map<DonorApproval.Status, Integer> states = new EnumMap<>(DonorApproval.Status.class);
        for (DonorApproval.Status s : DonorApproval.Status.values()) states.put(s, 0);
        all.forEach(a -> states.merge(a.status(), 1, Integer::sum));
        List<ApprovalView> shown = status == null ? all : all.stream().filter(a -> a.status() == status).toList();
        return new ApprovalList(states, all.size() >= GrantService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /ngo/donor-approvals/{id}}. 404 {@code APPROVAL_NOT_FOUND}. */
    public ApprovalView get(UUID id) {
        scope.require(FEATURE, "Donor-approved disposal");
        return view(entity(id).getId());
    }

    /**
     * {@code POST /ngo/donor-approvals}: ask the donor to let these assets of a grant leave. 400 {@code GRANT_REQUIRED},
     * {@code PURPOSE_REQUIRED}, {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}, {@code DATE_IN_FUTURE},
     * {@code TEXT_TOO_LONG}; 404 {@code GRANT_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code ASSET_NOT_IN_GRANT},
     * {@code ASSET_NOT_AVAILABLE}.
     */
    @Transactional
    public ApprovalView request(RequestIn in) {
        scope.require(FEATURE, "Donor-approved disposal");
        if (in == null || in.grantId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the grant.", "GRANT_REQUIRED");
        DonorGrant g = grants.grantEntity(in.grantId());
        if (in.purpose() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the assets leave for.", "PURPOSE_REQUIRED");
        List<UUID> ids = NgoRules.assets(in.assetIds());
        LocalDate today = AppTime.today();
        LocalDate on = NgoRules.notFuture(in.requestedOn() == null ? today : in.requestedOn(), today, "The request");
        String note = NgoRules.text(in.note(), 1000);
        for (UUID id : ids) {
            AssetLedger.AssetRef a = ledger.reachable(id);
            if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, GrantService.label(a) + " has left the register.", "ASSET_NOT_AVAILABLE");
            }
            DonorGrantAsset link = grants.linkOf(id);
            if (link == null || !link.getGrantId().equals(g.getId())) {
                throw new ApiError(HttpStatus.CONFLICT, GrantService.label(a) + " was not bought with grant " + g.getNumber() + ".", "ASSET_NOT_IN_GRANT");
            }
        }
        DonorApproval d = new DonorApproval();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(CurrentUser.organisationId());
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        d.setNumber(NgoRules.approvalNumber(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        d.setGrantId(g.getId());
        d.setPurpose(in.purpose());
        d.setStatus(DonorApproval.Status.REQUESTED);
        d.setRequestedOn(on);
        d.setRequestNote(note);
        cs.save(d);
        cs.flush();
        for (UUID id : ids) {
            DonorApprovalAsset x = new DonorApprovalAsset();
            x.setId(JavaUtils.genId());
            x.setOrganisationId(CurrentUser.organisationId());
            x.setApprovalId(d.getId());
            x.setAssetId(id);
            cs.save(x);
        }
        cs.flush();
        return view(d.getId());
    }

    /**
     * {@code POST /ngo/donor-approvals/{id}/decision}: record the donor's answer. 400 {@code VERSION_REQUIRED},
     * {@code OUTCOME_REQUIRED}, {@code APPROVER_REQUIRED}, {@code REFERENCE_REQUIRED}, {@code DATE_IN_FUTURE},
     * {@code DATE_BEFORE_REQUEST}, {@code TEXT_TOO_LONG}; 404 {@code APPROVAL_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code APPROVAL_DECIDED}.
     */
    @Transactional
    public ApprovalView decide(UUID id, DecisionIn in) {
        scope.require(FEATURE, "Donor-approved disposal");
        DonorApproval d = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.outcome() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say whether the donor approved.", "OUTCOME_REQUIRED");
        String approver = NgoRules.required(in.approverName(), 120, "Name who at the donor answered.", "APPROVER_REQUIRED");
        String reference = NgoRules.text(in.reference(), 100);
        if (in.outcome() == Outcome.APPROVED && reference == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the reference of the donor's letter or email.", "REFERENCE_REQUIRED");
        }
        LocalDate today = AppTime.today();
        LocalDate on = NgoRules.notFuture(in.decidedOn() == null ? today : in.decidedOn(), today, "The donor's answer");
        String note = NgoRules.text(in.note(), 1000);
        lock(d, in.version());
        if (d.getStatus() != DonorApproval.Status.REQUESTED) {
            throw new ApiError(HttpStatus.CONFLICT, "This request has been answered or withdrawn.", "APPROVAL_DECIDED");
        }
        if (on.isBefore(d.getRequestedOn())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The answer cannot come before the request.", "DATE_BEFORE_REQUEST");
        }
        d.setStatus(in.outcome() == Outcome.APPROVED ? DonorApproval.Status.APPROVED : DonorApproval.Status.REFUSED);
        d.setApproverName(approver);
        d.setDecidedOn(on);
        d.setReference(reference);
        d.setDecisionNote(note);
        d.setRecordedByMembershipId(NgoScope.membership());
        d.setRecordedAt(AppTime.now());
        cs.save(d);
        cs.flush();
        return view(d.getId());
    }

    /**
     * {@code POST /ngo/donor-approvals/{id}/withdraw}: a request no longer needed, or an approval recorded by mistake
     * (its assets are held again). 400 {@code VERSION_REQUIRED}, {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}; 404
     * {@code APPROVAL_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code APPROVAL_CLOSED}.
     */
    @Transactional
    public ApprovalView withdraw(UUID id, WithdrawIn in) {
        scope.require(FEATURE, "Donor-approved disposal");
        DonorApproval d = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String reason = NgoRules.required(in.reason(), 900, "Say why it is withdrawn.", "REASON_REQUIRED");
        lock(d, in.version());
        if (d.getStatus() != DonorApproval.Status.REQUESTED && d.getStatus() != DonorApproval.Status.APPROVED) {
            throw new ApiError(HttpStatus.CONFLICT, "This request is already closed.", "APPROVAL_CLOSED");
        }
        d.setStatus(DonorApproval.Status.WITHDRAWN);
        // the donor's own note (a condition of an approval) is kept before the reason; the column holds 1000
        String kept = d.getDecisionNote() == null ? "Withdrawn: " + reason : d.getDecisionNote() + " | Withdrawn: " + reason;
        d.setDecisionNote(kept.length() <= 1000 ? kept : kept.substring(0, 1000));
        cs.save(d);
        cs.flush();
        return view(d.getId());
    }

    // ---- inside

    private List<ApprovalView> rows(UUID grantId, UUID assetId, String q, UUID only, UUID branchId, String sector) {
        String like = GrantService.like(q);
        Map<String, Object> p = new HashMap<>();
        boolean switched = branchId != null || (sector != null && !sector.isBlank());
        String within = switched ? " AND EXISTS (SELECT 1 FROM donor_approval_asset y JOIN asset a ON a.id = y.asset_id"
                + " WHERE y.approval_id = d.id AND y.deleted_at IS NULL" + scope.scope(branchId, sector, p) + ")" : "";
        var query = cs.sql("""
                        SELECT d.id, d.number, d.grant_id, g.number, dn.name, d.purpose, d.status, d.requested_on, d.request_note, d.approver_name,
                               d.decided_on, d.reference, d.decision_note, d.recorded_by_membership_id, d.recorded_at, d.version
                        FROM donor_approval d JOIN donor_grant g ON g.id = d.grant_id JOIN donor dn ON dn.id = g.donor_id
                        WHERE d.organisation_id = :org AND d.deleted_at IS NULL"""
                        + (only == null ? "" : " AND d.id = :only")
                        + (grantId == null ? "" : " AND d.grant_id = :grant")
                        + (assetId == null ? "" : " AND EXISTS (SELECT 1 FROM donor_approval_asset x WHERE x.approval_id = d.id AND x.asset_id = :asset)")
                        + within
                        + (like == null ? "" : " AND (lower(d.number) LIKE :q OR lower(coalesce(d.reference, '')) LIKE :q"
                        + " OR lower(coalesce(d.approver_name, '')) LIKE :q OR lower(g.number) LIKE :q)")
                        + " ORDER BY d.requested_on DESC, d.number DESC LIMIT " + GrantService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (grantId != null) query.param("grant", grantId);
        if (assetId != null) query.param("asset", assetId);
        if (like != null) query.param("q", like);
        record Row(UUID id, String number, UUID grant, String grantNumber, String donor, String purpose, String status, LocalDate requested,
                   String requestNote, String approver, LocalDate decided, String reference, String decisionNote, UUID recordedBy,
                   OffsetDateTime recordedAt, long version) {
        }
        List<Row> rows = query.list(r -> new Row((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), r.getString(5),
                r.getString(6), NgoScope.date(r.get(7)), r.getString(8), r.getString(9), NgoScope.date(r.get(10)), r.getString(11), r.getString(12),
                (UUID) r.get(13), NgoScope.time(r.get(14)), ((Number) r.get(15)).longValue()));
        if (rows.isEmpty()) return List.of();
        // the assets each covers: those in reach listed, the others counted
        Map<UUID, List<ApprovalAsset>> shown = new HashMap<>();
        Map<UUID, Integer> hidden = new HashMap<>();
        var reach = scope.reach();
        cs.sql("""
                        SELECT x.approval_id, a.id, a.code, a.name, a.status, a.branch_id, a.sector_code
                        FROM donor_approval_asset x JOIN asset a ON a.id = x.asset_id
                        WHERE x.organisation_id = :org AND x.deleted_at IS NULL AND x.approval_id IN (:ids) ORDER BY a.code NULLS LAST, a.name""")
                .param("org", CurrentUser.organisationId()).param("ids", rows.stream().map(Row::id).toList())
                .list(r -> {
                    UUID approval = (UUID) r.get(0);
                    if (reach.test((UUID) r.get(5), r.getString(6))) {
                        shown.computeIfAbsent(approval, k -> new ArrayList<>()).add(new ApprovalAsset((UUID) r.get(1), r.getString(2), r.getString(3),
                                Asset.Status.valueOf(r.getString(4))));
                    } else {
                        hidden.merge(approval, 1, Integer::sum);
                    }
                    return approval;
                });
        Map<UUID, String> names = access.memberNames(rows.stream().map(Row::recordedBy).filter(Objects::nonNull).toList());
        return rows.stream().map(r -> new ApprovalView(r.id(), r.number(), r.grant(), r.grantNumber(), r.donor(), DonorApproval.Purpose.valueOf(r.purpose()),
                DonorApproval.Status.valueOf(r.status()), r.requested(), r.requestNote(), r.approver(), r.decided(), r.reference(), r.decisionNote(),
                r.recordedBy() == null ? null : names.get(r.recordedBy()), r.recordedAt(), shown.getOrDefault(r.id(), List.of()),
                hidden.getOrDefault(r.id(), 0), r.version())).toList();
    }

    private ApprovalView view(UUID id) {
        return rows(null, null, null, id, null, null).getFirst();
    }

    /** The approval; 404 {@code APPROVAL_NOT_FOUND} otherwise, or when none of its assets is in reach. */
    private DonorApproval entity(UUID id) {
        DonorApproval d = cs.findById(DonorApproval.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (d == null || rows(null, null, null, id, null, null).getFirst().assets().isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Donor approval not found", "APPROVAL_NOT_FOUND");
        }
        return d;
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    /**
     * Holds a grant-funded asset that needs the donor's approval against leaving the register (an exit, a disposal, a
     * transfer, a handover: purpose DISPOSE) until an approval of its grant covering it is recorded.
     */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;
        private final ObjectProvider<SectorFeatures> features;

        Hold(CrudService cs, ObjectProvider<SectorFeatures> features) {
            this.cs = cs;
            this.features = features;
        }

        /** Only while the organisation has the feature: without it no approval can be recorded, so nothing is held. */
        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (purpose != Purpose.DISPOSE || assetIds == null || assetIds.isEmpty()) return List.of();
            Map<UUID, Boolean> on = new HashMap<>();
            record Row(Held held, UUID org) {
            }
            return cs.sql("""
                            SELECT l.asset_id, g.id, g.number, dn.name, coalesce(a.code, a.name), l.organisation_id
                            FROM donor_grant_asset l JOIN donor_grant g ON g.id = l.grant_id JOIN donor dn ON dn.id = g.donor_id
                                 JOIN asset a ON a.id = l.asset_id
                            WHERE l.asset_id IN (:ids) AND l.deleted_at IS NULL AND l.needs_approval
                              AND NOT EXISTS (SELECT 1 FROM donor_approval_asset x JOIN donor_approval d ON d.id = x.approval_id
                                              WHERE x.asset_id = l.asset_id AND d.grant_id = l.grant_id AND d.status = 'APPROVED'
                                                AND d.deleted_at IS NULL AND x.deleted_at IS NULL)""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Row(new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2),
                            r.getString(4) + " was bought with " + r.getString(3) + "'s grant " + r.getString(2)
                                    + ": record the donor's approval before it leaves."), (UUID) r.get(5)))
                    .stream().filter(r -> on.computeIfAbsent(r.org(), o -> features.getObject().of(o).contains(FEATURE))).map(Row::held).toList();
        }
    }
}
