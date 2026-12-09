package com.pointregister.site.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.geo.application.GeoService;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.records.PagedResult;
import com.pointregister.site.domain.CustomerSite;
import com.pointregister.site.domain.SiteAudit;
import com.pointregister.site.domain.SiteAuditLine;
import com.pointregister.site.domain.SitePlacement;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Assets at third-party sites (Phase 9 shared block): customer outlets, customer sites, customer premises.
 * <ul>
 *   <li>A site belongs to a customer (a third party, optional), is served by a branch, and may sit on the map.</li>
 *   <li>Placing an asset there: it must be in use or in store, held by nobody and free of other holds; it becomes
 *       WITH_THIRD_PARTY (event SENT_TO_THIRD_PARTY) and the placement holds it until it is closed.</li>
 *   <li>Recovery: requested (a reason and a due date), then RECOVERED (back to a branch, in store, event
 *       RETURNED_FROM_THIRD_PARTY) or LOST (the asset MISSING).</li>
 *   <li>Field audits: which of the site's placed assets were found (those not listed count as not found), with an
 *       inspection of each found asset when a checklist is given (context SITE_AUDIT).</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class SiteService {
    static final String HOLD_KIND = "SITE";
    static final String CONTEXT = "SITE_AUDIT";
    private static final EnumSet<SitePlacement.Status> OPEN = EnumSet.of(SitePlacement.Status.PLACED, SitePlacement.Status.RECOVERY_REQUESTED);

    private final com.pointregister.catalogue.application.SectorFeatures features;
    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final GeoService geo;
    private final InspectionService inspections;

    public SiteService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, GeoService geo, InspectionService inspections,
            com.pointregister.catalogue.application.SectorFeatures features) {
        this.features = features;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.geo = geo;
        this.inspections = inspections;
    }

    /** Only the values sent change on an update; {@code status} CLOSED closes a site with nothing placed. */
    public record SiteIn(Long version, String code, String name, UUID thirdPartyId, UUID branchId, String sectorCode, String address,
                         String contactName, String contactPhone, BigDecimal lat, BigDecimal lng, UUID featureId, String note,
                         CustomerSite.Status status, Boolean clearThirdParty, Boolean clearPosition, Boolean clearFeature) {
    }

    public record SiteView(UUID id, String code, String name, UUID thirdPartyId, String thirdPartyName, UUID branchId, String sectorCode,
                           String address, String contactName, String contactPhone, BigDecimal lat, BigDecimal lng, UUID featureId,
                           CustomerSite.Status status, String note, long placed, OffsetDateTime lastAuditAt, List<PlacementView> placements,
                           long version) {
    }

    public record PlaceIn(List<UUID> assetIds, String agreementRef, BigDecimal deposit) {
    }

    public record PlacementView(UUID id, UUID siteId, String siteCode, String siteName, UUID assetId, String assetCode, String assetName,
                                SitePlacement.Status status, String agreementRef, BigDecimal deposit, OffsetDateTime placedAt, String recoveryReason,
                                LocalDate recoveryDue, OffsetDateTime closedAt, String outcomeNote, OffsetDateTime lastAuditAt, Boolean lastFound,
                                long version) {
    }

    public record RecoveryRequest(String reason, LocalDate dueDate) {
    }

    public enum Outcome { RECOVERED, LOST }

    /** RECOVERED: back to {@code branchId} (the site's by default) and {@code locationId}, in store; LOST: the asset is MISSING. */
    /** {@code version}: the placement's, optional; when sent and stale, 409 {@code VERSION_CONFLICT}. */
    public record Recover(Outcome outcome, UUID branchId, UUID locationId, String note, Long version) {
        public Recover(Outcome outcome, UUID branchId, UUID locationId, String note) {
            this(outcome, branchId, locationId, note, null);
        }
    }

    public record AuditLineIn(UUID assetId, Boolean found, String note) {
    }

    public record AuditIn(List<AuditLineIn> lines, BigDecimal lat, BigDecimal lng, String note, UUID inspectionTemplateId) {
    }

    public record AuditLineView(UUID placementId, UUID assetId, String assetCode, String assetName, boolean found, String note, UUID inspectionId) {
    }

    public record AuditView(UUID id, UUID siteId, OffsetDateTime auditedAt, UUID auditorMembershipId, BigDecimal lat, BigDecimal lng, int found,
                            int missing, String note, List<AuditLineView> lines) {
    }

    // ---- sites

    /** {@code GET /sites}: sites in reach, by name; by status, a search on code or name, the active branch and sector. */
    public PagedResult<SiteView> sites(Pageable pageable, String q, CustomerSite.Status status, UUID branchId, String sector) {
        requireFeature();
        StringBuilder sql = new StringBuilder("SELECT s.id FROM customer_site s WHERE s.deleted_at IS NULL AND ");
        Map<String, Object> p = new HashMap<>();
        sql.append(scope(branchId, sector, p));
        if (status != null) {
            sql.append(" AND s.status = :status");
            p.put("status", status.name());
        }
        if (q != null && !q.isBlank()) {
            sql.append(" AND (s.code ILIKE :q OR s.name ILIKE :q)");
            p.put("q", "%" + q.strip().replace("%", "").replace("_", "") + "%");
        }
        sql.append(" ORDER BY s.name, s.id");
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> (UUID) r.get(0));
        Map<UUID, CustomerSite> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) CustomerSite.query(cs.getEm()).whereIn(CustomerSite._id, ids.pageResult()).list().forEach(x -> byId.put(x.getId(), x));
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).map(x -> view(x, false)).toList());
    }

    /** One site with its open placements. 404 {@code SITE_NOT_FOUND}. */
    public SiteView site(UUID id) {
        return view(siteEntity(id), true);
    }

    /**
     * {@code POST /sites}. 400 {@code CODE_REQUIRED}, {@code NAME_REQUIRED}, {@code BRANCH_REQUIRED},
     * {@code TEXT_TOO_LONG}, {@code POSITION_INVALID}; 404 {@code BRANCH_NOT_FOUND}, {@code THIRD_PARTY_NOT_FOUND},
     * {@code FEATURE_NOT_FOUND}, {@code SECTOR_NOT_FOUND}; 409 {@code CODE_TAKEN}.
     */
    @Transactional
    public SiteView createSite(SiteIn in) {
        requireFeature();
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch that serves the site.", "BRANCH_REQUIRED");
        CustomerSite s = new CustomerSite();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        s.setStatus(CustomerSite.Status.ACTIVE);
        if (in.code() == null || in.code().isBlank()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the site a code.", "CODE_REQUIRED");
        if (in.name() == null || in.name().isBlank()) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the site.", "NAME_REQUIRED");
        apply(s, in);
        cs.save(s);
        cs.flush();
        return view(s, true);
    }

    /** {@code PATCH /sites/{id}}: the checks of {@link #createSite}; closing with assets placed: 409 {@code SITE_HAS_ASSETS}. */
    @Transactional
    public SiteView updateSite(UUID id, SiteIn in) {
        CustomerSite s = siteEntity(id);
        cs.getEm().refresh(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        requireVersion(in == null ? null : in.version(), s.getVersion());
        apply(s, in);
        if (in.status() != null && in.status() != s.getStatus()) {
            if (in.status() == CustomerSite.Status.CLOSED && countOpen(s.getId()) > 0) {
                throw new ApiError(HttpStatus.CONFLICT, "Recover the assets placed there, or write them off, first.", "SITE_HAS_ASSETS");
            }
            s.setStatus(in.status());
        }
        cs.save(s);
        cs.flush();
        return view(s, true);
    }

    private void apply(CustomerSite s, SiteIn in) {
        if (in.code() != null) {
            String code = text(in.code(), 40);
            if (code == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the site a code.", "CODE_REQUIRED");
            Long taken = cs.sql("SELECT count(*) FROM customer_site WHERE upper(code) = upper(:code) AND id <> :id AND deleted_at IS NULL")
                    .param("code", code).param("id", s.getId()).scalar(Long.class);
            if (taken != null && taken > 0) throw new ApiError(HttpStatus.CONFLICT, "Another site has the code " + code + ".", "CODE_TAKEN");
            s.setCode(code);
        }
        if (in.name() != null) {
            String name = text(in.name(), 160);
            if (name == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the site.", "NAME_REQUIRED");
            s.setName(name);
        }
        if (in.branchId() != null) s.setBranchId(branches.getReachable(in.branchId()).getId());
        if (in.sectorCode() != null) {
            String code = in.sectorCode().isBlank() ? null : in.sectorCode().strip().toUpperCase(Locale.ROOT);
            if (code != null) access.requireSector(code);
            s.setSectorCode(code);
        }
        if (Boolean.TRUE.equals(in.clearThirdParty())) s.setThirdPartyId(null);
        else if (in.thirdPartyId() != null) {
            Long n = cs.sql("SELECT count(*) FROM third_party WHERE id = :id AND deleted_at IS NULL").param("id", in.thirdPartyId()).scalar(Long.class);
            if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Third party not found", "THIRD_PARTY_NOT_FOUND");
            s.setThirdPartyId(in.thirdPartyId());
        }
        if (Boolean.TRUE.equals(in.clearFeature())) s.setFeatureId(null);
        else if (in.featureId() != null) s.setFeatureId(geo.feature(in.featureId()).id());
        if (in.address() != null) s.setAddress(text(in.address(), 300));
        if (in.contactName() != null) s.setContactName(text(in.contactName(), 120));
        if (in.contactPhone() != null) s.setContactPhone(text(in.contactPhone(), 30));
        if (in.note() != null) s.setNote(text(in.note(), 1000));
        if (Boolean.TRUE.equals(in.clearPosition())) {
            s.setLat(null);
            s.setLng(null);
        } else if (in.lat() != null || in.lng() != null) {
            BigDecimal[] p = position(in.lat(), in.lng());
            s.setLat(p[0]);
            s.setLng(p[1]);
        }
    }

    // ---- placements

    /**
     * {@code POST /sites/{id}/placements}: assets placed at an active site. 400 {@code ASSETS_REQUIRED},
     * {@code AMOUNT_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code SITE_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409
     * {@code SITE_CLOSED}, {@code ASSET_NOT_AVAILABLE} (not in use or in store), {@code ASSET_IN_CUSTODY},
     * {@code ASSET_HELD} (a movement, count, booking, another site ...).
     */
    @Transactional
    public List<PlacementView> place(UUID siteId, PlaceIn in) {
        requireFeature();
        CustomerSite s = siteEntity(siteId);
        cs.getEm().refresh(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (s.getStatus() != CustomerSite.Status.ACTIVE) throw new ApiError(HttpStatus.CONFLICT, "This site is closed.", "SITE_CLOSED");
        List<UUID> ids = in == null || in.assetIds() == null ? List.of() : in.assetIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || ids.size() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "Place between 1 and 200 assets.", "ASSETS_REQUIRED");
        String agreement = text(in.agreementRef(), 80);
        BigDecimal deposit = money(in.deposit());
        ledger.reachable(ids);
        for (UUID a : ids.stream().sorted().toList()) {
            AssetLedger.AssetRef ref = ledger.lockCurrent(a);
            if (ref.status() != Asset.Status.IN_USE && ref.status() != Asset.Status.IN_STORE) {
                throw new ApiError(HttpStatus.CONFLICT, label(ref) + " is " + ref.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                        "ASSET_NOT_AVAILABLE");
            }
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, label(ref) + " is held by someone: take it back first.", "ASSET_IN_CUSTODY");
            }
            if (s.getSectorCode() != null && !s.getSectorCode().equals(ref.sectorCode())) {
                throw new ApiError(HttpStatus.CONFLICT, label(ref) + " is not of the site's sector.", "SECTOR_MISMATCH");
            }
        }
        ledger.requireFree(ids, AssetHold.Purpose.MOVE, null, null);
        List<PlacementView> out = new ArrayList<>();
        for (UUID a : ids) {
            SitePlacement p = new SitePlacement();
            p.setId(JavaUtils.genId());
            p.setOrganisationId(s.getOrganisationId());
            p.setSiteId(s.getId());
            p.setAssetId(a);
            p.setStatus(SitePlacement.Status.PLACED);
            p.setAgreementRef(agreement);
            p.setDeposit(deposit);
            p.setPlacedAt(AppTime.now());
            p.setPlacedByMembershipId(CurrentUser.membershipId());
            cs.save(p);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("siteId", s.getId().toString());
            data.put("siteCode", s.getCode());
            data.put("siteName", s.getName());
            data.put("placementId", p.getId().toString());
            ledger.apply(a, AssetEventType.SENT_TO_THIRD_PARTY, AssetLedger.Change.none().withStatus(Asset.Status.WITH_THIRD_PARTY), data);
            out.add(view(p, s));
        }
        cs.flush();
        return out;
    }

    /** {@code POST /site-placements/{id}/recovery-request}: the asset is to come back (a reason, a due date). 409 {@code PLACEMENT_CLOSED}. */
    @Transactional
    public PlacementView requestRecovery(UUID placementId, RecoveryRequest in) {
        SitePlacement p = lockedPlacement(placementId);
        if (p.getStatus() != SitePlacement.Status.PLACED) throw closed(p);
        String reason = text(in == null ? null : in.reason(), 500);
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the asset is to come back.", "REASON_REQUIRED");
        p.setStatus(SitePlacement.Status.RECOVERY_REQUESTED);
        p.setRecoveryReason(reason);
        p.setRecoveryDue(in.dueDate());
        cs.save(p);
        cs.flush();
        return view(p, cs.findById(CustomerSite.class, p.getSiteId()).orElseThrow());
    }

    /**
     * {@code POST /site-placements/{id}/recover}: RECOVERED (back to a branch in reach, in store) or LOST (the asset
     * MISSING). 400 {@code OUTCOME_REQUIRED}, {@code LOCATION_NOT_IN_BRANCH}; 404 {@code BRANCH_NOT_FOUND},
     * {@code LOCATION_NOT_FOUND}; 409 {@code PLACEMENT_CLOSED}, {@code VERSION_CONFLICT} (a version sent and stale).
     */
    @Transactional
    public PlacementView recover(UUID placementId, Recover in) {
        SitePlacement p = lockedPlacement(placementId);
        if (in != null && in.version() != null && in.version() != p.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This placement was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (!OPEN.contains(p.getStatus())) throw closed(p);
        if (in == null || in.outcome() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say whether it came back or is lost.", "OUTCOME_REQUIRED");
        CustomerSite s = cs.findById(CustomerSite.class, p.getSiteId()).orElseThrow();
        String note = text(in.note(), 1000);
        ledger.lockCurrent(p.getAssetId());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("siteId", s.getId().toString());
        data.put("siteCode", s.getCode());
        data.put("siteName", s.getName());
        data.put("placementId", p.getId().toString());
        if (note != null) data.put("note", note);
        if (in.outcome() == Outcome.RECOVERED) {
            UUID branch = branches.getReachable(in.branchId() != null ? in.branchId() : s.getBranchId()).getId();
            UUID location = null;
            if (in.locationId() != null) {
                UUID at = cs.sql("SELECT branch_id FROM location WHERE id = :id AND deleted_at IS NULL").param("id", in.locationId()).scalar(UUID.class);
                if (at == null) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
                if (!at.equals(branch)) throw new ApiError(HttpStatus.BAD_REQUEST, "That location is in another branch.", "LOCATION_NOT_IN_BRANCH");
                location = in.locationId();
            }
            ledger.apply(p.getAssetId(), AssetEventType.RETURNED_FROM_THIRD_PARTY,
                    AssetLedger.Change.none().withStatus(Asset.Status.IN_STORE).withPlace(branch, location), data);
            p.setStatus(SitePlacement.Status.RECOVERED);
        } else {
            data.put("reason", "Not recovered from the site");
            ledger.apply(p.getAssetId(), AssetEventType.STATUS_CHANGED, AssetLedger.Change.none().withStatus(Asset.Status.MISSING), data);
            p.setStatus(SitePlacement.Status.LOST);
        }
        p.setClosedAt(AppTime.now());
        p.setClosedByMembershipId(CurrentUser.membershipId());
        p.setOutcomeNote(note);
        cs.save(p);
        cs.flush();
        return view(p, s);
    }

    /** {@code GET /site-placements}: placements in reach, by site; by status, a site, those not audited in {@code notAuditedDays}. */
    public PagedResult<PlacementView> placements(Pageable pageable, SitePlacement.Status status, UUID siteId, Integer notAuditedDays, UUID branchId,
                                                 String sector) {
        requireFeature();
        StringBuilder sql = new StringBuilder("SELECT p.id FROM site_placement p JOIN customer_site s ON s.id = p.site_id JOIN asset a ON a.id = p.asset_id"
                + " WHERE p.deleted_at IS NULL AND ");
        Map<String, Object> params = new HashMap<>();
        sql.append(scope(branchId, sector, params));
        // and the asset itself within reach
        BranchScope reachOfAssets = access.scope();
        if (!reachOfAssets.all()) sql.append(" AND a.branch_id IN (:reach)");
        SectorScope sectorsOfAssets = access.sectorScope();
        if (!sectorsOfAssets.all()) {
            sql.append(" AND a.sector_code IN (:assetSectors)");
            List<String> codes = sectorsOfAssets.filter(sectorsOfAssets.codes());
            params.put("assetSectors", codes.isEmpty() ? List.of("") : codes);
        }
        if (status != null) {
            sql.append(" AND p.status = :status");
            params.put("status", status.name());
        }
        if (siteId != null) {
            sql.append(" AND p.site_id = :site");
            params.put("site", siteId);
        }
        if (notAuditedDays != null) {
            sql.append(" AND p.status IN ('PLACED', 'RECOVERY_REQUESTED') AND (p.last_audit_at IS NULL OR p.last_audit_at < :since)");
            params.put("since", AppTime.now().minusDays(Math.max(0, notAuditedDays)));
        }
        sql.append(" ORDER BY s.name, p.placed_at, p.id");
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql(sql.toString()).params(params), pageable, r -> (UUID) r.get(0));
        Map<UUID, SitePlacement> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) SitePlacement.query(cs.getEm()).whereIn(SitePlacement._id, ids.pageResult()).list().forEach(x -> byId.put(x.getId(), x));
        Map<UUID, CustomerSite> sites = new HashMap<>();
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull)
                .map(x -> view(x, sites.computeIfAbsent(x.getSiteId(), k -> cs.findById(CustomerSite.class, k).orElseThrow()))).toList());
    }

    // ---- audits

    /**
     * {@code POST /sites/{id}/audits}: which of the site's placed assets were found; those not listed count as not
     * found. Each found asset is inspected against the checklist when one is given (context SITE_AUDIT). 400
     * {@code ITEM_UNKNOWN} (an asset not placed there), {@code POSITION_INVALID}, {@code TEXT_TOO_LONG}; 409
     * {@code NOTHING_PLACED}.
     */
    @Transactional
    public AuditView audit(UUID siteId, AuditIn in) {
        return audit(siteId, in, null);
    }

    /**
     * As {@link #audit(UUID, AuditIn)}, done at {@code doneAt} (an audit recorded offline; null: now). Placements made
     * after it are left out of the judgement, since the auditor could not have seen them; the audit and the placements
     * it judged carry its time.
     */
    @Transactional
    public AuditView audit(UUID siteId, AuditIn in, OffsetDateTime doneAt) {
        requireFeature();
        OffsetDateTime now = doneAt != null && doneAt.isBefore(AppTime.now()) ? doneAt : AppTime.now();
        CustomerSite s = siteEntity(siteId);
        cs.getEm().refresh(s, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        Map<UUID, SitePlacement> open = new LinkedHashMap<>();
        // the auditor judges only what they can see: placed assets out of their reach are left out of the audit
        SitePlacement.query(cs.getEm()).where(SitePlacement._siteId, s.getId()).andWhereIn(SitePlacement._status, new ArrayList<>(OPEN))
                .andWhereIsNull(SitePlacement._deletedAt).orderByAsc(SitePlacement._placedAt).list().stream()
                .filter(p -> !p.getPlacedAt().isAfter(now))
                .filter(p -> assetVisible(p.getAssetId())).forEach(p -> open.put(p.getAssetId(), p));
        if (open.isEmpty()) throw new ApiError(HttpStatus.CONFLICT, "Nothing you can see is placed at this site.", "NOTHING_PLACED");
        Map<UUID, AuditLineIn> given = new HashMap<>();
        for (AuditLineIn l : in == null || in.lines() == null ? List.<AuditLineIn>of() : in.lines()) {
            if (l == null || l.assetId() == null) continue;
            if (given.containsKey(l.assetId())) throw new ApiError(HttpStatus.BAD_REQUEST, "List each asset once.", "ITEM_DUPLICATE");
            if (!open.containsKey(l.assetId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "That asset is not placed at this site.", "ITEM_UNKNOWN", Map.of("assetId", l.assetId()));
            }
            text(l.note(), 500);
            given.put(l.assetId(), l);
        }
        BigDecimal[] where = in == null || in.lat() == null && in.lng() == null ? null : position(in.lat(), in.lng());
        String note = text(in == null ? null : in.note(), 1000);
        SiteAudit a = new SiteAudit();
        a.setId(JavaUtils.genId());
        a.setOrganisationId(s.getOrganisationId());
        a.setSiteId(s.getId());
        a.setAuditedAt(now);
        a.setAuditorMembershipId(CurrentUser.membershipId());
        if (where != null) {
            a.setLat(where[0]);
            a.setLng(where[1]);
        }
        a.setNote(note);
        cs.save(a);
        cs.flush();
        int found = 0;
        for (SitePlacement p : open.values()) {
            AuditLineIn l = given.get(p.getAssetId());
            boolean seen = l != null && !Boolean.FALSE.equals(l.found());
            SiteAuditLine line = new SiteAuditLine();
            line.setId(JavaUtils.genId());
            line.setOrganisationId(s.getOrganisationId());
            line.setAuditId(a.getId());
            line.setPlacementId(p.getId());
            line.setAssetId(p.getAssetId());
            line.setFound(seen);
            line.setNote(l == null ? null : text(l.note(), 500));
            if (seen && in.inspectionTemplateId() != null) {
                line.setInspectionId(inspections.start(new InspectionService.StartIn(in.inspectionTemplateId(), p.getAssetId(), null, null, CONTEXT,
                        s.getId())).id());
            }
            cs.save(line);
            // an audit recorded offline after a later one: the later one stays the placement's last
            if (p.getLastAuditAt() == null || !p.getLastAuditAt().isAfter(now)) {
                p.setLastAuditAt(now);
                p.setLastFound(seen);
                cs.save(p);
            }
            if (seen) found++;
        }
        a.setFound(found);
        a.setMissing(open.size() - found);
        cs.save(a);
        cs.flush();
        return view(a);
    }

    /** {@code GET /sites/{id}/audits}: the site's audits, newest first. 404 {@code SITE_NOT_FOUND}. */
    public List<AuditView> audits(UUID siteId) {
        CustomerSite s = siteEntity(siteId);
        return SiteAudit.query(cs.getEm()).where(SiteAudit._siteId, s.getId()).andWhereIsNull(SiteAudit._deletedAt).orderByDesc(SiteAudit._auditedAt)
                .list().stream().map(this::view).toList();
    }

    /** 404 {@code FEATURE_NOT_ENABLED} unless the organisation's sectors include THIRD_PARTY_SITES (rows already made stay readable). */
    private void requireFeature() {
        if (!features.enabled("THIRD_PARTY_SITES")) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (Customer sites).", "FEATURE_NOT_ENABLED");
        }
    }

    // ---- helpers

    private CustomerSite siteEntity(UUID id) {
        CustomerSite s = id == null ? null : CustomerSite.query(cs.getEm()).where(CustomerSite._id, id).andWhereIsNull(CustomerSite._deletedAt).execute();
        if (s == null || !inReach(s)) throw new ApiError(HttpStatus.NOT_FOUND, "Site not found", "SITE_NOT_FOUND");
        return s;
    }

    /** Whether the viewer reaches the asset (its branch and sector); views leave out what they do not. */
    private boolean assetVisible(UUID assetId) {
        Asset a = cs.findById(Asset.class, assetId).orElse(null);
        if (a == null) return false;
        BranchScope b = access.scope();
        if (!b.all() && !branches.reachableIds(b).contains(a.getBranchId())) return false;
        return access.sectorScope().reaches(a.getSectorCode());
    }

    private boolean inReach(CustomerSite s) {
        BranchScope b = access.scope();
        if (!b.all() && !branches.reachableIds(b).contains(s.getBranchId())) return false;
        return s.getSectorCode() == null || access.sectorScope().reaches(s.getSectorCode());
    }

    private SitePlacement lockedPlacement(UUID id) {
        SitePlacement p = id == null ? null : SitePlacement.query(cs.getEm()).where(SitePlacement._id, id).andWhereIsNull(SitePlacement._deletedAt).execute();
        CustomerSite s = p == null ? null : cs.findById(CustomerSite.class, p.getSiteId()).orElse(null);
        if (p == null || s == null || !inReach(s)) throw new ApiError(HttpStatus.NOT_FOUND, "Placement not found", "PLACEMENT_NOT_FOUND");
        cs.getEm().refresh(p, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return p;
    }

    /** The open placements of the site whose assets the viewer reaches. */
    private long visibleOpen(UUID siteId) {
        return SitePlacement.query(cs.getEm()).where(SitePlacement._siteId, siteId).andWhereIn(SitePlacement._status, new ArrayList<>(OPEN))
                .andWhereIsNull(SitePlacement._deletedAt).list().stream().filter(p -> assetVisible(p.getAssetId())).count();
    }

    private long countOpen(UUID siteId) {
        Long n = cs.sql("SELECT count(*) FROM site_placement WHERE site_id = :s AND status IN ('PLACED', 'RECOVERY_REQUESTED') AND deleted_at IS NULL")
                .param("s", siteId).scalar(Long.class);
        return n == null ? 0 : n;
    }

    /** The sites condition (alias s): reach, the active branch's subtree, the active sector (a site with none is everyone's). */
    private String scope(UUID branchId, String sectorIn, Map<String, Object> p) {
        List<String> w = new ArrayList<>();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            p.put("reach", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
            w.add("s.branch_id IN (:reach)");
        }
        if (branchId != null) {
            p.put("branchPath", branches.getReachable(branchId).getPath());
            p.put("scopeOrg", CurrentUser.organisationId());
            w.add("s.branch_id IN (SELECT x.id FROM branch x WHERE x.organisation_id = :scopeOrg AND x.path <@ CAST(:branchPath AS ltree))");
        }
        String sector = sectorIn == null || sectorIn.isBlank() ? null : sectorIn.strip().toUpperCase(Locale.ROOT);
        SectorScope sectors = access.sectorScope();
        if (sector != null) {
            access.requireSector(sector);
            p.put("sector", sector);
            w.add("(s.sector_code IS NULL OR s.sector_code = :sector)");
        } else if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
            w.add("(s.sector_code IS NULL OR s.sector_code IN (:sectors))");
        }
        return w.isEmpty() ? "true" : String.join(" AND ", w);
    }

    private static BigDecimal[] position(BigDecimal lat, BigDecimal lng) {
        if (lat == null || lng == null || Math.abs(lat.doubleValue()) > 90 || Math.abs(lng.doubleValue()) > 180) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give a latitude (-90 to 90) and a longitude (-180 to 180).", "POSITION_INVALID");
        }
        return new BigDecimal[]{lat.setScale(6, RoundingMode.HALF_UP), lng.setScale(6, RoundingMode.HALF_UP)};
    }

    private static BigDecimal money(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.stripTrailingZeros().scale() > 2 || v.compareTo(new BigDecimal("999999999999")) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static void requireVersion(Long given, long current) {
        if (given == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (given != current) throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
    }

    private static ApiError closed(SitePlacement p) {
        return new ApiError(HttpStatus.CONFLICT, "This placement is " + p.getStatus().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                "PLACEMENT_CLOSED");
    }

    private static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }

    private static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }

    private SiteView view(CustomerSite s, boolean withPlacements) {
        String tp = s.getThirdPartyId() == null ? null
                : cs.sql("SELECT name FROM third_party WHERE id = :id").param("id", s.getThirdPartyId()).scalar(String.class);
        List<PlacementView> placements = !withPlacements ? List.of()
                : SitePlacement.query(cs.getEm()).where(SitePlacement._siteId, s.getId()).andWhereIn(SitePlacement._status, new ArrayList<>(OPEN))
                .andWhereIsNull(SitePlacement._deletedAt).orderByAsc(SitePlacement._placedAt).list().stream()
                .filter(p -> assetVisible(p.getAssetId())).map(p -> view(p, s)).toList();
        OffsetDateTime last = cs.sql("SELECT max(audited_at) FROM site_audit WHERE site_id = :s AND deleted_at IS NULL").param("s", s.getId())
                .list(r -> Optional.ofNullable(offset(r.get(0)))).stream().findFirst().flatMap(x -> x).orElse(null);
        return new SiteView(s.getId(), s.getCode(), s.getName(), s.getThirdPartyId(), tp, s.getBranchId(), s.getSectorCode(), s.getAddress(),
                s.getContactName(), s.getContactPhone(), s.getLat(), s.getLng(), s.getFeatureId(), s.getStatus(), s.getNote(), visibleOpen(s.getId()), last,
                placements, s.getVersion());
    }

    private PlacementView view(SitePlacement p, CustomerSite s) {
        Asset a = cs.findById(Asset.class, p.getAssetId()).orElse(null);
        return new PlacementView(p.getId(), p.getSiteId(), s.getCode(), s.getName(), p.getAssetId(), a == null ? null : a.getCode(),
                a == null ? null : a.getName(), p.getStatus(), p.getAgreementRef(), p.getDeposit(), p.getPlacedAt(), p.getRecoveryReason(),
                p.getRecoveryDue(), p.getClosedAt(), p.getOutcomeNote(), p.getLastAuditAt(), p.getLastFound(), p.getVersion());
    }

    private AuditView view(SiteAudit a) {
        List<SiteAuditLine> lines = SiteAuditLine.query(cs.getEm()).where(SiteAuditLine._auditId, a.getId()).andWhereIsNull(SiteAuditLine._deletedAt).list();
        Map<UUID, Asset> assets = new HashMap<>();
        if (!lines.isEmpty()) Asset.query(cs.getEm()).whereIn(Asset._id, lines.stream().map(SiteAuditLine::getAssetId).toList()).list()
                .forEach(x -> assets.put(x.getId(), x));
        return new AuditView(a.getId(), a.getSiteId(), a.getAuditedAt(), a.getAuditorMembershipId(), a.getLat(), a.getLng(), a.getFound(), a.getMissing(),
                a.getNote(), lines.stream().filter(l -> assetVisible(l.getAssetId())).map(l -> {
            Asset x = assets.get(l.getAssetId());
            return new AuditLineView(l.getPlacementId(), l.getAssetId(), x == null ? null : x.getCode(), x == null ? null : x.getName(), l.isFound(),
                    l.getNote(), l.getInspectionId());
        }).toList());
    }

    private static OffsetDateTime offset(Object v) {
        if (v == null) return null;
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return OffsetDateTime.parse(v.toString());
    }

    /** An asset placed at a site is held against moves, custody, counts and exits until it is recovered or written off. */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;

        Hold(CrudService cs) {
            this.cs = cs;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (assetIds.isEmpty()) return List.of();
            return cs.sql("""
                            SELECT p.asset_id, p.id, s.code FROM site_placement p JOIN customer_site s ON s.id = p.site_id
                            WHERE p.asset_id IN (:ids) AND p.deleted_at IS NULL AND p.status IN ('PLACED', 'RECOVERY_REQUESTED')""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2)));
        }
    }
}
