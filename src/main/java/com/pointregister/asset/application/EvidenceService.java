package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.EvidenceRule;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.catalogue.domain.OrganisationSector;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.media.application.MediaService;
import com.pointregister.media.domain.Media;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * Required-evidence rules and each asset's evidence status.
 * <ul>
 *   <li>Evidence is the locked files on a ledger event. Files on the asset itself are its photos and documents, not
 *       evidence of an event.</li>
 *   <li>A rule never blocks an event (a photo is often taken after registering). The status lists, event by event,
 *       what each covering rule needs and which locked files the event has. How rules combine is in
 *       {@link EvidenceRules}.</li>
 *   <li>A rule covers events from its creation on, with the asset's sector and category as they are now.</li>
 *   <li>A disposed asset's status is {@code closed}: its evidence can no longer change, so it is never "incomplete".</li>
 *   <li>Rules of a sector the person does not reach do not exist for them (404). A rule for every sector is set only
 *       by someone who reaches them all.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class EvidenceService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EvidenceService.class);
    private final CrudService cs;
    private final AccessService access;
    private final AssetService assets;
    private final MediaService media;
    private final com.pointregister.organisation.application.BranchService branches;

    public EvidenceService(CrudService cs, AccessService access, AssetService assets, MediaService media,
                           com.pointregister.organisation.application.BranchService branches) {
        this.branches = branches;
        this.cs = cs;
        this.access = access;
        this.assets = assets;
        this.media = media;
    }

    public record RuleView(UUID id, String sectorCode, UUID categoryId, String eventType, Media.Kind kind, int minCount,
                           String description, boolean active, OffsetDateTime createdAt, long version) {
    }

    public record NewRule(String sectorCode, UUID categoryId, String eventType, Media.Kind kind, Integer minCount,
                          String description) {
    }

    /** Only the values sent change; {@code version} is the one read. */
    public record RuleChange(Long version, Media.Kind kind, Boolean anyKind, Integer minCount, String description, Boolean active) {
    }

    /** A locked file on an event, enough to show and verify it (the sha256 of its bytes). */
    public record EvidenceFile(UUID mediaId, Media.Kind kind, String fileName, String sha256, OffsetDateTime lockedAt) {
    }

    public record EventEvidence(UUID eventId, int seq, String type, OffsetDateTime occurredAt, List<EvidenceRules.Check> checks,
                                List<EvidenceFile> files, boolean complete) {
    }

    /**
     * {@code complete}: every covering rule of every event is met; {@code closed}: the asset is disposed of, so nothing
     * more can be added and it counts as complete. Only events a rule can name ({@link EvidenceRules#EVENT_TYPES}) are listed.
     */
    public record AssetEvidence(UUID assetId, boolean complete, boolean closed, List<EventEvidence> events) {
    }

    // ---- rules

    /** The rules the person can see: every-sector rules and those of reachable sectors; inactive ones too, flagged. */
    public List<RuleView> rules() {
        SectorScope scope = access.sectorScope();
        return EvidenceRule.query(cs.getEm()).whereIsNull(EvidenceRule._deletedAt).orderByAsc(EvidenceRule._eventType).list()
                .stream().filter(r -> r.getSectorCode() == null || scope.reaches(r.getSectorCode())).map(EvidenceService::view).toList();
    }

    /**
     * 400 {@code EVENT_TYPE_INVALID}, {@code MIN_COUNT_INVALID}, {@code DESCRIPTION_TOO_LONG}, {@code SECTOR_REQUIRED}
     * (a category rule names its sector), {@code SECTOR_NOT_ENABLED}; 404 {@code SECTOR_NOT_FOUND} (out of reach),
     * {@code CATEGORY_NOT_FOUND}; 403 {@code SECTOR_OUT_OF_SCOPE} for a rule of every sector by someone limited to some;
     * 409 {@code SECTOR_INACTIVE}, {@code EVIDENCE_RULE_EXISTS} (the same active rule is there already).
     */
    @Transactional
    public RuleView create(NewRule in) {
        // every check first, then the row
        String eventType = EvidenceRules.eventType(in.eventType());
        int minCount = EvidenceRules.minCount(in.minCount());
        String description = description(in.description());
        String sector = in.sectorCode() == null || in.sectorCode().isBlank() ? null : in.sectorCode().trim().toUpperCase(Locale.ROOT);
        if (sector == null && in.categoryId() != null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A category rule names the category's sector.", "SECTOR_REQUIRED");
        }
        if (sector == null) {
            requireAllSectors("sets a rule for all of them");
        } else {
            // reach first: a sector out of reach answers the same 404 whether or not it is enabled
            access.requireSector(sector);
            OrganisationSector s = OrganisationSector.query(cs.getEm()).where(OrganisationSector._sectorCode, sector)
                    .andWhereIsNull(OrganisationSector._deletedAt).execute();
            if (s == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Enable this sector first.", "SECTOR_NOT_ENABLED");
            if (!(s.getStatus() == OrganisationSector.Status.TRIAL || s.getStatus() == OrganisationSector.Status.ACTIVE)) {
                throw new ApiError(HttpStatus.CONFLICT, "This sector is not active for the organisation.", "SECTOR_INACTIVE");
            }
        }
        if (in.categoryId() != null) {
            AssetCategory c = AssetCategory.query(cs.getEm()).where(AssetCategory._id, in.categoryId())
                    .andWhereIsNull(AssetCategory._deletedAt).execute();
            if (c == null || !c.getSectorCode().equals(sector)) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
            }
        }
        String kind = in.kind() == null ? null : in.kind().name();
        requireUnique(sector, in.categoryId(), eventType, kind, null);
        EvidenceRule r = new EvidenceRule();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setSectorCode(sector);
        r.setCategoryId(in.categoryId());
        r.setEventType(eventType);
        r.setMediaKind(kind);
        r.setMinCount(minCount);
        r.setDescription(description);
        save(r);
        return view(r);
    }

    /**
     * 404 {@code EVIDENCE_RULE_NOT_FOUND}; 400 {@code VERSION_REQUIRED}, {@code MIN_COUNT_INVALID},
     * {@code DESCRIPTION_TOO_LONG}; 409 {@code VERSION_CONFLICT}, {@code EVIDENCE_RULE_EXISTS}. {@code anyKind: true}
     * drops the kind.
     */
    @Transactional
    public RuleView update(UUID id, RuleChange in) {
        EvidenceRule r = rule(id);
        if (r.getSectorCode() == null) requireAllSectors("changes a rule for all of them");
        if (in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.version() != r.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This rule was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        // every check first, then the changes
        Integer minCount = in.minCount() == null ? null : EvidenceRules.minCount(in.minCount());
        String description = in.description() == null ? null : description(in.description());
        String kind = Boolean.TRUE.equals(in.anyKind()) ? null : in.kind() != null ? in.kind().name() : r.getMediaKind();
        boolean active = in.active() != null ? in.active() : r.isActive();
        if (active) requireUnique(r.getSectorCode(), r.getCategoryId(), r.getEventType(), kind, r.getId());
        r.setMediaKind(kind);
        if (minCount != null) r.setMinCount(minCount);
        if (in.description() != null) r.setDescription(description);
        r.setActive(active);
        save(r);
        return view(r);
    }

    // ---- status

    /** Event by event (REGISTERED and UPDATED), what the covering active rules need and the event's locked files. */
    public AssetEvidence status(UUID assetId) {
        AssetService.AssetView asset = assets.get(assetId);
        boolean closed = AssetRules.gone(asset.status());
        String categoryPath = categoryPath(asset.categoryId());
        Map<UUID, String> paths = new HashMap<>();
        List<EvidenceRules.Rule> rules = new ArrayList<>();
        for (EvidenceRule r : EvidenceRule.query(cs.getEm()).where(EvidenceRule._active, true).andWhereIsNull(EvidenceRule._deletedAt).list()) {
            String path = r.getCategoryId() == null ? null : paths.computeIfAbsent(r.getCategoryId(), this::categoryPath);
            // a rule whose category was removed covers nothing any more
            if (r.getCategoryId() != null && path == null) continue;
            rules.add(new EvidenceRules.Rule(r.getId(), r.getSectorCode(), path, r.getEventType(),
                    r.getMediaKind() == null ? null : Media.Kind.valueOf(r.getMediaKind()), r.getMinCount(), r.getDescription(),
                    r.getCreatedAt()));
        }
        List<EventEvidence> events = new ArrayList<>();
        boolean complete = true;
        for (AssetService.EventView e : assets.events(asset.id())) {
            if (!EvidenceRules.eligible(e.type())) continue;
            List<EvidenceFile> files = media.listFor(AssetMediaTargets.ASSET_EVENT, e.id()).stream()
                    .filter(MediaService.MediaView::locked)
                    .map(m -> new EvidenceFile(m.id(), m.kind(), m.fileName(), m.sha256(), m.lockedAt()))
                    .toList();
            List<EvidenceRules.Check> checks = EvidenceRules.check(rules, asset.sectorCode(), categoryPath, e.type(), e.occurredAt(),
                    files.stream().map(EvidenceFile::kind).toList());
            boolean met = checks.stream().allMatch(EvidenceRules.Check::met);
            complete &= met;
            events.add(new EventEvidence(e.id(), e.seq(), e.type(), e.occurredAt(), checks, files, met));
        }
        return new AssetEvidence(asset.id(), closed || complete, closed, events);
    }

    /**
     * {@code POST /evidence}: a file attached, locked, to a ledger event that a rule can name ({@link EvidenceRules#EVENT_TYPES}). 400
     * {@code EVENT_REQUIRED}, {@code MEDIA_REQUIRED}, {@code EVENT_TYPE_INVALID}; 404 {@code EVENT_NOT_FOUND} (unknown,
     * of another organisation or on an asset out of reach); then the checks of
     * {@link AssetService#attachMedia}.
     */
    @Transactional
    public MediaService.MediaView attach(UUID eventId, UUID mediaId) {
        if (eventId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the event the evidence is for.", "EVENT_REQUIRED");
        if (mediaId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the file to attach.", "MEDIA_REQUIRED");
        var event = cs.sql("SELECT asset_id, event_type FROM asset_event WHERE id = :id AND organisation_id = :org")
                .param("id", eventId)
                .param("org", CurrentUser.organisationId())
                .first(r -> new Object[]{r.get("asset_id"), r.getString("event_type")})
                .orElseThrow(EvidenceService::eventNotFound);
        UUID assetId = (UUID) event[0];
        // an event on an asset out of reach does not exist for the caller either
        try {
            assets.get(assetId);
        } catch (ApiError e) {
            if (e.getStatus() == HttpStatus.NOT_FOUND) throw eventNotFound();
            throw e;
        }
        if (!EvidenceRules.eligible((String) event[1])) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Evidence goes on an event a rule can name, such as registration, assignment, damage or disposal.",
                    "EVENT_TYPE_INVALID");
        }
        return assets.attachMedia(assetId, eventId, mediaId, true);
    }

    // ---- assets missing evidence

    /**
     * {@code GET /evidence/missing}: a page of the reachable assets (not disposed of) with at least one event that an
     * active rule covers and whose locked files fall short, by name; optionally of one sector or branch. Each rule is
     * one query (rules are few): events of its type since its creation, on assets of its sector and category subtree,
     * with fewer locked files (of its kind) than it asks.
     */
    public com.pointregister.records.PagedResult<AssetService.AssetView> missing(org.springframework.data.domain.Pageable pageable,
                                                                                 String sector, UUID branchId) {
        String sectorCode = sector == null || sector.isBlank() ? null : sector.trim().toUpperCase(Locale.ROOT);
        if (sectorCode != null) access.requireSector(sectorCode);
        List<String> parts = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        UUID org = CurrentUser.organisationId();
        params.put("org", org);
        int i = 0;
        for (EvidenceRule r : EvidenceRule.query(cs.getEm()).where(EvidenceRule._active, true).andWhereIsNull(EvidenceRule._deletedAt).list()) {
            String path = r.getCategoryId() == null ? null : categoryPath(r.getCategoryId());
            if (r.getCategoryId() != null && path == null) continue;
            parts.add(rulePart(i++, r.getEventType(), r.getCreatedAt(), r.getSectorCode(), path, r.getMediaKind(), r.getMinCount(), params));
        }
        if (parts.isEmpty()) return new com.pointregister.records.PagedResult<>(List.of(), pageable.getPageNumber(), pageable.getPageSize(), 0, 0);
        StringBuilder sql = missingQuery(parts);
        com.pointregister.access.application.BranchScope scope = access.scope();
        if (!scope.all()) {
            List<UUID> reachable = branches.reachableIds(scope);
            sql.append(" AND a.branch_id IN (:branches)");
            params.put("branches", reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
        }
        SectorScope sectors = access.sectorScope();
        if (!sectors.all()) {
            sql.append(" AND a.sector_code IN (:sectors)");
            params.put("sectors", sectors.codes().isEmpty() ? List.of("") : List.copyOf(sectors.codes()));
        }
        if (sectorCode != null) {
            sql.append(" AND a.sector_code = :onlySector");
            params.put("onlySector", sectorCode);
        }
        if (branchId != null) {
            branches.getReachable(branchId);
            sql.append(" AND a.branch_id = :onlyBranch");
            params.put("onlyBranch", branchId);
        }
        sql.append(" ORDER BY a.name, a.id");
        var ids = com.pointregister.factory.Pagination.nativePage(cs.sql(sql.toString()).params(params), pageable, row -> (UUID) row.get("id"));
        Map<UUID, Asset> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) {
            Asset.query(cs.getEm()).whereIn(Asset._id, ids.pageResult()).list().forEach(a -> byId.put(a.getId(), a));
        }
        List<Asset> page = ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).toList();
        if (page.size() != ids.pageResult().size()) {
            // the id page and the assets loaded should always agree; a gap means the ids crossed organisations
            log.warn("Missing evidence: {} of {} asset ids on the page could not be loaded for organisation {}",
                    ids.pageResult().size() - page.size(), ids.pageResult().size(), org);
        }
        return com.pointregister.factory.Pagination.withContent(ids, assets.views(page));
    }

    // ---- helpers

    /**
     * One rule's part of {@link #missing}: the ids of assets with an event of its type since {@code since}, of its sector
     * and category subtree, with fewer locked files (of its kind) than it asks. Every table is limited to {@code :org}
     * explicitly, so the query is right whatever role it runs as; row-level security stays the guard.
     */
    static String rulePart(int i, String eventType, OffsetDateTime since, String sector, String path, String kind, int min,
                           Map<String, Object> params) {
        StringBuilder q = new StringBuilder("SELECT e.asset_id FROM asset_event e JOIN asset ra ON ra.id = e.asset_id");
        if (path != null) q.append(" JOIN asset_category rc ON rc.id = ra.category_id");
        q.append(" WHERE e.organisation_id = :org AND ra.organisation_id = :org");
        if (path != null) q.append(" AND rc.organisation_id = :org");
        q.append(" AND e.event_type = :type").append(i).append(" AND e.occurred_at >= :since").append(i);
        params.put("type" + i, eventType);
        params.put("since" + i, since);
        if (sector != null) {
            q.append(" AND ra.sector_code = :sector").append(i);
            params.put("sector" + i, sector);
        }
        if (path != null) {
            q.append(" AND rc.path <@ CAST(:path").append(i).append(" AS ltree)");
            params.put("path" + i, path);
        }
        q.append(" AND (SELECT count(*) FROM media m WHERE m.organisation_id = :org AND m.target_type = 'asset_event'")
                .append(" AND m.target_id = e.id AND m.locked AND m.deleted_at IS NULL");
        if (kind != null) {
            q.append(" AND m.kind = :kind").append(i);
            params.put("kind" + i, kind);
        }
        q.append(") < :min").append(i);
        params.put("min" + i, min);
        return q.toString();
    }

    /** The outer query of {@link #missing}: the organisation's assets still held, in any rule's part. */
    static StringBuilder missingQuery(List<String> parts) {
        return new StringBuilder("SELECT a.id FROM asset a WHERE a.organisation_id = :org AND a.deleted_at IS NULL")
                .append(" AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.id IN (")
                .append(String.join(" UNION ", parts)).append(")");
    }

    private void requireAllSectors(String what) {
        if (!access.sectorScope().all()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only someone who reaches every sector " + what + ".", "SECTOR_OUT_OF_SCOPE");
        }
    }

    /** 409 {@code EVIDENCE_RULE_EXISTS} when another active rule asks the same of the same events. */
    private void requireUnique(String sector, UUID categoryId, String eventType, String kind, UUID self) {
        long same = cs.sql("""
                        SELECT count(*) FROM evidence_rule
                        WHERE active AND deleted_at IS NULL AND event_type = :type
                          AND COALESCE(sector_code, '') = :sector AND COALESCE(media_kind, '') = :kind
                          AND COALESCE(category_id::text, '') = :category AND (CAST(:self AS uuid) IS NULL OR id <> CAST(:self AS uuid))""")
                .param("type", eventType)
                .param("sector", sector == null ? "" : sector)
                .param("kind", kind == null ? "" : kind)
                .param("category", categoryId == null ? "" : categoryId.toString())
                .param("self", self == null ? null : self.toString())
                .scalar(Long.class);
        if (same > 0) throw exists();
    }

    /** Saves and flushes; the unique index catches a duplicate that a concurrent request created meanwhile. */
    private void save(EvidenceRule r) {
        try {
            cs.save(r);
            cs.flush();
        } catch (org.hibernate.exception.ConstraintViolationException e) {
            if (e.getConstraintName() != null && e.getConstraintName().contains("uq_evidence_rule_active")) throw exists();
            throw e;
        }
    }

    private static ApiError exists() {
        return new ApiError(HttpStatus.CONFLICT, "The same rule is there already.", "EVIDENCE_RULE_EXISTS");
    }

    private static ApiError eventNotFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Event not found", "EVENT_NOT_FOUND");
    }

    /** The category's path, or null when there is none or it was removed. */
    private String categoryPath(UUID categoryId) {
        if (categoryId == null) return null;
        AssetCategory c = AssetCategory.query(cs.getEm()).where(AssetCategory._id, categoryId)
                .andWhereIsNull(AssetCategory._deletedAt).execute();
        return c == null ? null : c.getPath();
    }

    private EvidenceRule rule(UUID id) {
        EvidenceRule r = id == null ? null : EvidenceRule.query(cs.getEm()).where(EvidenceRule._id, id)
                .andWhereIsNull(EvidenceRule._deletedAt).execute();
        if (r == null || (r.getSectorCode() != null && !access.sectorScope().reaches(r.getSectorCode()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Evidence rule not found", "EVIDENCE_RULE_NOT_FOUND");
        }
        return r;
    }

    static String description(String d) {
        String v = JavaUtils.trimToNull(d);
        if (v != null && v.length() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 200 characters.", "DESCRIPTION_TOO_LONG");
        return v;
    }

    private static RuleView view(EvidenceRule r) {
        return new RuleView(r.getId(), r.getSectorCode(), r.getCategoryId(), r.getEventType(),
                r.getMediaKind() == null ? null : Media.Kind.valueOf(r.getMediaKind()), r.getMinCount(), r.getDescription(),
                r.isActive(), r.getCreatedAt(), r.getVersion());
    }
}
