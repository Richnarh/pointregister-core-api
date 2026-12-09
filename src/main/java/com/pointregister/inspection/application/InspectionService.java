package com.pointregister.inspection.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.geo.application.GeoService;
import com.pointregister.inspection.domain.Inspection;
import com.pointregister.inspection.domain.InspectionAnswer;
import com.pointregister.inspection.domain.InspectionTemplate;
import com.pointregister.maintenance.application.FaultRequestService;
import com.pointregister.media.application.MediaService;
import com.pointregister.media.application.MediaTargets;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Inspection checklists with photos (Phase 9 shared block): checklists of items, and inspections of an asset, a
 * location or a map feature against one. An inspection copies its checklist's items when it begins, takes answers
 * (again as often as needed) with photos, and completes PASS or FAIL once every required item, and every photo asked
 * for, is there. A failed item marked {@code raiseFault} reports a fault on the asset inspected. Other blocks begin
 * inspections for their own records ({@code contextType}, {@code contextId}): a booking's check-out and return, a site
 * audit.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class InspectionService {
    static final String COUNTER = "inspection_number";
    static final String MEDIA_TARGET = "inspection";
    static final ZoneId ZONE = ZoneId.of("Africa/Accra");

    private final com.pointregister.catalogue.application.SectorFeatures features;
    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final GeoService geo;
    private final MediaService media;
    private final FaultRequestService faults;
    private final OrgCounters counters;

    public InspectionService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, GeoService geo, MediaService media,
                             FaultRequestService faults, OrgCounters counters,
            com.pointregister.catalogue.application.SectorFeatures features) {
        this.features = features;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.geo = geo;
        this.media = media;
        this.faults = faults;
        this.counters = counters;
    }

    public record ItemIn(String key, String label, String type, Boolean required, Boolean photoRequired, List<String> options,
                         List<String> failValues, String unit, BigDecimal min, BigDecimal max, Boolean raiseFault) {
    }

    /** Only the values sent change on an update; {@code version} is the one read. */
    public record TemplateIn(Long version, String name, String kind, String sectorCode, UUID categoryId, List<ItemIn> items, Boolean active,
                             Boolean clearCategory) {
    }

    public record ItemView(String key, String label, String type, boolean required, boolean photoRequired, List<String> options,
                           List<String> failValues, String unit, BigDecimal min, BigDecimal max, boolean raiseFault) {
    }

    public record TemplateView(UUID id, String name, String kind, String sectorCode, UUID categoryId, List<ItemView> items, boolean active,
                               OffsetDateTime createdAt, long version) {
    }

    /** What to inspect: one of an asset, a location or a map feature; and the record it is for (a booking, a site audit). */
    public record StartIn(UUID templateId, UUID assetId, UUID locationId, UUID featureId, String contextType, UUID contextId) {
    }

    public record AnswerIn(String key, String value, String note, List<UUID> mediaIds) {
    }

    public record Answers(List<AnswerIn> answers) {
    }

    public record Complete(Long version, String note, BigDecimal lat, BigDecimal lng) {
    }

    public record Cancel(String note) {
    }

    public record AnswerView(String key, String value, Boolean passed, String note, List<UUID> mediaIds, OffsetDateTime answeredAt,
                             UUID answeredByMembershipId) {
    }

    public record InspectionView(UUID id, String number, UUID templateId, String templateName, String kind, Inspection.SubjectType subjectType,
                                 UUID assetId, UUID locationId, UUID featureId, String subjectCode, String subjectName, UUID branchId,
                                 String branchName, String inspectorName, String sectorCode, String contextType, UUID contextId,
                                 Inspection.Status status, Inspection.Result result, int passed, int failed, int faultsRaised,
                                 List<String> missing, UUID inspectorMembershipId, OffsetDateTime startedAt, OffsetDateTime completedAt,
                                 BigDecimal lat, BigDecimal lng, String note, List<ItemView> items, List<AnswerView> answers, long version) {
    }

    // ---- checklists

    /** {@code GET /inspection-templates}: by name; of a kind, active or not. */
    public List<TemplateView> templates(String kind, Boolean active) {
        requireFeature();
        String k = kind == null || kind.isBlank() ? null : kind.strip().toUpperCase(Locale.ROOT);
        return InspectionTemplate.query(cs.getEm()).whereIsNull(InspectionTemplate._deletedAt).orderByAsc(InspectionTemplate._name).list().stream()
                .filter(t -> k == null || k.equals(t.getKind())).filter(t -> active == null || t.isActive() == active)
                .filter(t -> t.getSectorCode() == null || access.sectorScope().reaches(t.getSectorCode()))
                .map(InspectionService::view).toList();
    }

    public TemplateView template(UUID id) {
        return view(templateEntity(id));
    }

    /**
     * {@code POST /inspection-templates}. 400 {@code NAME_REQUIRED}, {@code KIND_INVALID}, {@code ITEMS_INVALID},
     * {@code TEXT_TOO_LONG}; 404 {@code SECTOR_NOT_FOUND}, {@code CATEGORY_NOT_FOUND}.
     */
    @Transactional
    public TemplateView createTemplate(TemplateIn in) {
        requireFeature();
        InspectionTemplate t = new InspectionTemplate();
        t.setId(JavaUtils.genId());
        t.setOrganisationId(CurrentUser.organisationId());
        t.setName(name(in == null ? null : in.name()));
        t.setKind(kind(in.kind()));
        t.setItems(InspectionRules.toJson(InspectionRules.items(items(in.items()))));
        sectorAndCategory(t, in);
        t.setActive(in.active() == null || in.active());
        cs.save(t);
        cs.flush();
        return view(t);
    }

    /** {@code PATCH /inspection-templates/{id}}: inspections already begun keep their copy. 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public TemplateView updateTemplate(UUID id, TemplateIn in) {
        InspectionTemplate t = templateEntity(id);
        cs.getEm().refresh(t, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        requireVersion(in == null ? null : in.version(), t.getVersion());
        if (in.name() != null) t.setName(name(in.name()));
        if (in.kind() != null) t.setKind(kind(in.kind()));
        if (in.items() != null) t.setItems(InspectionRules.toJson(InspectionRules.items(items(in.items()))));
        sectorAndCategory(t, in);
        if (in.active() != null) t.setActive(in.active());
        cs.save(t);
        cs.flush();
        return view(t);
    }

    private void sectorAndCategory(InspectionTemplate t, TemplateIn in) {
        if (in.sectorCode() != null) {
            String s = in.sectorCode().isBlank() ? null : in.sectorCode().strip().toUpperCase(Locale.ROOT);
            if (s != null) access.requireSector(s);
            t.setSectorCode(s);
        }
        if (Boolean.TRUE.equals(in.clearCategory())) {
            t.setCategoryId(null);
        } else if (in.categoryId() != null) {
            Long n = cs.sql("SELECT count(*) FROM asset_category WHERE id = :id AND deleted_at IS NULL").param("id", in.categoryId()).scalar(Long.class);
            if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
            t.setCategoryId(in.categoryId());
        }
    }

    // ---- inspections

    /**
     * {@code POST /inspections}: begins an inspection of one asset, location or map feature in reach against an
     * active checklist. 400 {@code SUBJECT_REQUIRED} (none or more than one), {@code TEMPLATE_REQUIRED},
     * {@code CONTEXT_INVALID}; 404 {@code TEMPLATE_NOT_FOUND}, {@code ASSET_NOT_FOUND}, {@code LOCATION_NOT_FOUND},
     * {@code FEATURE_NOT_FOUND}; 409 {@code TEMPLATE_INACTIVE}.
     */
    @Transactional
    public InspectionView start(StartIn in) {
        return start(in, null);
    }

    /**
     * As {@link #start(StartIn)}, under the id a device gave it offline ({@code id}; null for a new one). The caller
     * checks first that no inspection already has it.
     */
    @Transactional
    public InspectionView start(StartIn in, UUID id) {
        requireFeature();
        if (in == null || in.templateId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the checklist.", "TEMPLATE_REQUIRED");
        int subjects = (in.assetId() != null ? 1 : 0) + (in.locationId() != null ? 1 : 0) + (in.featureId() != null ? 1 : 0);
        if (subjects != 1) throw new ApiError(HttpStatus.BAD_REQUEST, "Inspect one asset, location or map feature.", "SUBJECT_REQUIRED");
        InspectionTemplate t = templateEntity(in.templateId());
        if (!t.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This checklist is no longer used.", "TEMPLATE_INACTIVE");
        String contextType = in.contextType() == null || in.contextType().isBlank() ? null : in.contextType().strip().toUpperCase(Locale.ROOT);
        if (contextType != null && !contextType.matches("^[A-Z][A-Z_]{1,39}$") || (contextType == null) != (in.contextId() == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give both the context type and its id, or neither.", "CONTEXT_INVALID");
        }
        Inspection i = new Inspection();
        i.setId(id != null ? id : JavaUtils.genId());
        i.setOrganisationId(CurrentUser.organisationId());
        if (in.assetId() != null) {
            AssetLedger.AssetRef a = ledger.reachable(in.assetId());
            i.setSubjectType(Inspection.SubjectType.ASSET);
            i.setAssetId(a.id());
            i.setBranchId(a.branchId());
            i.setSectorCode(a.sectorCode());
        } else if (in.locationId() != null) {
            UUID branch = cs.sql("SELECT branch_id FROM location WHERE id = :id AND deleted_at IS NULL").param("id", in.locationId()).scalar(UUID.class);
            if (branch == null || !reaches(branch)) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
            i.setSubjectType(Inspection.SubjectType.LOCATION);
            i.setLocationId(in.locationId());
            i.setBranchId(branch);
        } else {
            GeoService.FeatureView f = geo.feature(in.featureId());
            i.setSubjectType(Inspection.SubjectType.FEATURE);
            i.setFeatureId(f.id());
            i.setBranchId(f.branchId());
            i.setSectorCode(f.sectorCode());
        }
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        i.setNumber(InspectionRules.number(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        i.setTemplateId(t.getId());
        i.setTemplateName(t.getName());
        i.setKind(t.getKind());
        i.setItems(t.getItems());
        i.setContextType(contextType);
        i.setContextId(in.contextId());
        i.setStatus(Inspection.Status.IN_PROGRESS);
        i.setInspectorMembershipId(CurrentUser.membershipId());
        i.setStartedAt(AppTime.now());
        cs.save(i);
        cs.flush();
        return view(i);
    }

    /**
     * {@code PUT /inspections/{id}/answers}: answers recorded (an item answered again: the latest stands; photos are
     * added to its own). 400 {@code ANSWERS_REQUIRED}, {@code ITEM_UNKNOWN}, {@code ANSWER_INVALID},
     * {@code TOO_MANY_FILES}, {@code TEXT_TOO_LONG}; 404 {@code INSPECTION_NOT_FOUND}, {@code MEDIA_NOT_FOUND}; 409
     * {@code INSPECTION_CLOSED}.
     */
    @Transactional
    public InspectionView answer(UUID id, Answers in) {
        Inspection i = lockedAnyVersion(id);
        requireOpen(i);
        Map<String, AnswerIn> merged = new LinkedHashMap<>();
        for (AnswerIn a : in == null || in.answers() == null ? List.<AnswerIn>of() : in.answers()) {
            if (a == null) continue;
            AnswerIn had = merged.get(a.key());
            if (had == null) {
                merged.put(a.key(), a);
            } else {
                List<UUID> photos = new ArrayList<>(had.mediaIds() == null ? List.of() : had.mediaIds());
                if (a.mediaIds() != null) photos.addAll(a.mediaIds());
                merged.put(a.key(), new AnswerIn(a.key(), a.value() != null ? a.value() : had.value(), a.note() != null ? a.note() : had.note(), photos));
            }
        }
        List<AnswerIn> list = new ArrayList<>(merged.values());
        if (list.isEmpty() || list.size() > InspectionRules.MAX_ITEMS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Send between 1 and " + InspectionRules.MAX_ITEMS + " answers.", "ANSWERS_REQUIRED");
        }
        Map<String, InspectionRules.Item> items = new LinkedHashMap<>();
        InspectionRules.fromJson(i.getItems()).forEach(it -> items.put(it.key(), it));
        Map<String, InspectionAnswer> existing = answers(i);
        // checked before anything is written
        Map<String, Boolean> passed = new HashMap<>();
        for (AnswerIn a : list) {
            InspectionRules.Item item = items.get(a.key());
            if (item == null) throw new ApiError(HttpStatus.BAD_REQUEST, "This checklist has no item " + a.key() + ".", "ITEM_UNKNOWN");
            if (a.value() != null) passed.put(a.key(), InspectionRules.evaluate(item, a.value()));
            text(a.note(), 1000);
            InspectionAnswer had = existing.get(a.key());
            int photos = (had == null ? 0 : mediaIds(had).size()) + (a.mediaIds() == null ? 0 : (int) a.mediaIds().stream().filter(Objects::nonNull).distinct().count());
            if (photos > InspectionRules.MAX_PHOTOS) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + InspectionRules.MAX_PHOTOS + " photos an item.", "TOO_MANY_FILES");
            }
        }
        OffsetDateTime now = AppTime.now();
        for (AnswerIn a : list) {
            InspectionAnswer row = existing.get(a.key());
            if (row == null) {
                row = new InspectionAnswer();
                row.setId(JavaUtils.genId());
                row.setOrganisationId(i.getOrganisationId());
                row.setInspectionId(i.getId());
                row.setItemKey(a.key());
                existing.put(a.key(), row);
            }
            // a value not sent (photos added to an answered item) keeps the one recorded
            if (a.value() != null) {
                row.setValue(a.value().isBlank() ? null : a.value().strip());
                row.setPassed(passed.get(a.key()));
            }
            if (a.note() != null) row.setNote(text(a.note(), 1000));
            List<UUID> ids = new ArrayList<>(mediaIds(row));
            for (UUID m : a.mediaIds() == null ? List.<UUID>of() : a.mediaIds().stream().filter(Objects::nonNull).distinct().toList()) {
                if (ids.contains(m)) continue;
                media.attach(m, MEDIA_TARGET, i.getId(), true);
                ids.add(m);
            }
            row.setMediaIds(InspectionRules.JSON.writeValueAsString(ids));
            row.setAnsweredAt(now);
            row.setAnsweredByMembershipId(CurrentUser.membershipId());
            cs.save(row);
        }
        cs.flush();
        return view(i);
    }

    /**
     * {@code POST /inspections/{id}/complete}: PASS, or FAIL when an item failed; a failed item marked
     * {@code raiseFault} reports a fault on the asset inspected. 400 {@code ANSWERS_MISSING} (data: the keys still
     * needed), {@code POSITION_INVALID}; 409 {@code INSPECTION_CLOSED}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public InspectionView complete(UUID id, Complete in) {
        Inspection i = lockedAnyVersion(id);
        requireVersion(in == null ? null : in.version(), i.getVersion());
        requireOpen(i);
        List<InspectionRules.Item> items = InspectionRules.fromJson(i.getItems());
        Map<String, InspectionAnswer> rows = answers(i);
        Map<String, InspectionRules.Answer> answers = new HashMap<>();
        rows.forEach((k, r) -> answers.put(k, new InspectionRules.Answer(k, r.getValue(), r.getPassed(), mediaIds(r).size())));
        List<String> missing = InspectionRules.missing(items, answers);
        if (!missing.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Answer every required item, with the photos asked for, first.", "ANSWERS_MISSING",
                    Map.of("keys", missing));
        }
        if ((in.lat() == null) != (in.lng() == null) || in.lat() != null && (Math.abs(in.lat().doubleValue()) > 90 || Math.abs(in.lng().doubleValue()) > 180)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give a latitude and a longitude, or neither.", "POSITION_INVALID");
        }
        InspectionRules.Outcome o = InspectionRules.outcome(answers);
        String note = text(in.note(), 2000);
        int raised = 0;
        // an asset off the register, or moved out of the completer's reach since, takes no fault report from here
        AssetLedger.AssetRef asset = i.getAssetId() == null ? null
                : cs.findById(com.pointregister.asset.domain.Asset.class, i.getAssetId()).filter(x -> x.getDeletedAt() == null)
                .map(x -> ledger.find(x.getId())).orElse(null);
        if (asset != null && !EnumSet.of(com.pointregister.asset.domain.Asset.Status.DISPOSED,
                com.pointregister.asset.domain.Asset.Status.TRANSFERRED_OUT).contains(asset.status())
                && reaches(asset.branchId()) && access.sectorScope().reaches(asset.sectorCode())) {
            for (InspectionRules.Item item : items) {
                InspectionRules.Answer a = answers.get(item.key());
                if (!item.raiseFault() || a == null || !Boolean.FALSE.equals(a.passed())) continue;
                String description = "Inspection " + i.getNumber() + " (" + i.getTemplateName() + "): " + item.label() + " failed"
                        + (a.value() == null ? "" : " (" + a.value() + (item.unit() == null ? "" : " " + item.unit()) + ")")
                        + (rows.get(item.key()).getNote() == null ? "" : ". " + rows.get(item.key()).getNote());
                faults.create(new FaultRequestService.NewFault(i.getAssetId(), description.length() > 2000 ? description.substring(0, 2000) : description,
                        true, null, List.of()));
                raised++;
            }
        }
        i.setPassed(o.passed());
        i.setFailed(o.failed());
        i.setResult(o.pass() ? Inspection.Result.PASS : Inspection.Result.FAIL);
        i.setFaultsRaised(raised);
        i.setStatus(Inspection.Status.COMPLETED);
        i.setCompletedAt(AppTime.now());
        if (in.lat() != null) {
            i.setLat(in.lat().setScale(6, RoundingMode.HALF_UP));
            i.setLng(in.lng().setScale(6, RoundingMode.HALF_UP));
        }
        if (note != null) i.setNote(note);
        cs.save(i);
        cs.flush();
        return view(i);
    }

    /** {@code POST /inspections/{id}/cancel}. 409 {@code INSPECTION_CLOSED}. */
    @Transactional
    public InspectionView cancel(UUID id, Cancel in) {
        Inspection i = lockedAnyVersion(id);
        requireOpen(i);
        String note = text(in == null ? null : in.note(), 2000);
        i.setStatus(Inspection.Status.CANCELLED);
        if (note != null) i.setNote(note);
        cs.save(i);
        cs.flush();
        return view(i);
    }

    // ---- reading

    /** One inspection with its items and answers. 404 {@code INSPECTION_NOT_FOUND} (also out of reach). */
    public InspectionView get(UUID id) {
        return view(inspection(id));
    }

    /** The inspections of a record of another block (a booking, a site), newest first. */
    public List<InspectionView> forContext(String contextType, UUID contextId) {
        return Inspection.query(cs.getEm()).where(Inspection._contextType, contextType).andWhere(Inspection._contextId, contextId)
                .andWhereIsNull(Inspection._deletedAt).orderByDesc(Inspection._startedAt).list().stream()
                .filter(this::inReach).map(this::view).toList();
    }

    /**
     * {@code GET /inspections}: in reach, newest first; by status, result, kind, checklist, asset, context, the
     * active branch (subtree) and sector, and the day they began.
     */
    public PagedResult<InspectionView> list(Pageable pageable, Inspection.Status status, Inspection.Result result, String kind, UUID templateId,
                                            UUID assetId, String contextType, UUID contextId, UUID branchId, String sector, LocalDate from,
                                            LocalDate to) {
        requireFeature();
        StringBuilder sql = new StringBuilder("SELECT i.id FROM inspection i WHERE i.deleted_at IS NULL");
        Map<String, Object> p = new HashMap<>();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            sql.append(" AND i.branch_id IN (:reach)");
            p.put("reach", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
        }
        if (branchId != null) {
            sql.append(" AND i.branch_id IN (SELECT x.id FROM branch x WHERE x.organisation_id = :org AND x.path <@ CAST(:path AS ltree))");
            p.put("org", CurrentUser.organisationId());
            p.put("path", branches.getReachable(branchId).getPath());
        }
        SectorScope sectors = access.sectorScope();
        String s = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (s != null) {
            access.requireSector(s);
            sql.append(" AND (i.sector_code IS NULL OR i.sector_code = :sector)");
            p.put("sector", s);
        } else if (!sectors.all()) {
            sql.append(" AND (i.sector_code IS NULL OR i.sector_code IN (:sectors))");
            List<String> codes = sectors.filter(sectors.codes());
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
        }
        if (status != null) {
            sql.append(" AND i.status = :status");
            p.put("status", status.name());
        }
        if (result != null) {
            sql.append(" AND i.result = :result");
            p.put("result", result.name());
        }
        if (kind != null && !kind.isBlank()) {
            sql.append(" AND i.kind = :kind");
            p.put("kind", kind.strip().toUpperCase(Locale.ROOT));
        }
        if (templateId != null) {
            sql.append(" AND i.template_id = :template");
            p.put("template", templateId);
        }
        if (assetId != null) {
            sql.append(" AND i.asset_id = :asset");
            p.put("asset", assetId);
        }
        if (contextType != null && !contextType.isBlank()) {
            sql.append(" AND i.context_type = :contextType");
            p.put("contextType", contextType.strip().toUpperCase(Locale.ROOT));
        }
        if (contextId != null) {
            sql.append(" AND i.context_id = :contextId");
            p.put("contextId", contextId);
        }
        if (from != null) {
            sql.append(" AND i.started_at >= :from");
            p.put("from", from.atStartOfDay(ZONE).toOffsetDateTime());
        }
        if (to != null) {
            sql.append(" AND i.started_at < :to");
            p.put("to", to.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
        }
        sql.append(" ORDER BY i.started_at DESC, i.id");
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> (UUID) r.get(0));
        Map<UUID, Inspection> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) Inspection.query(cs.getEm()).whereIn(Inspection._id, ids.pageResult()).list().forEach(x -> byId.put(x.getId(), x));
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).map(x -> view(x, false)).toList());
    }

    /** 404 {@code FEATURE_NOT_ENABLED} unless the organisation's sectors include INSPECTIONS (rows already made stay readable). */
    private void requireFeature() {
        if (!features.enabled("INSPECTIONS")) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (Inspections).", "FEATURE_NOT_ENABLED");
        }
    }

    // ---- helpers

    private InspectionTemplate templateEntity(UUID id) {
        InspectionTemplate t = id == null ? null
                : InspectionTemplate.query(cs.getEm()).where(InspectionTemplate._id, id).andWhereIsNull(InspectionTemplate._deletedAt).execute();
        if (t == null || t.getSectorCode() != null && !access.sectorScope().reaches(t.getSectorCode())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Checklist not found", "TEMPLATE_NOT_FOUND");
        }
        return t;
    }

    private Inspection inspection(UUID id) {
        Inspection i = id == null ? null : Inspection.query(cs.getEm()).where(Inspection._id, id).andWhereIsNull(Inspection._deletedAt).execute();
        if (i == null || !inReach(i)) throw new ApiError(HttpStatus.NOT_FOUND, "Inspection not found", "INSPECTION_NOT_FOUND");
        return i;
    }

    boolean inReach(Inspection i) {
        return reaches(i.getBranchId()) && (i.getSectorCode() == null || access.sectorScope().reaches(i.getSectorCode()));
    }

    private boolean reaches(UUID branchId) {
        BranchScope s = access.scope();
        return s.all() || branches.reachableIds(s).contains(branchId);
    }

    private Inspection lockedAnyVersion(UUID id) {
        Inspection i = inspection(id);
        cs.getEm().refresh(i, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return i;
    }

    private static void requireVersion(Long given, long current) {
        if (given == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (given != current) throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
    }

    private static void requireOpen(Inspection i) {
        if (i.getStatus() != Inspection.Status.IN_PROGRESS) {
            throw new ApiError(HttpStatus.CONFLICT, "This inspection is " + i.getStatus().name().toLowerCase(Locale.ROOT) + ".", "INSPECTION_CLOSED");
        }
    }

    private Map<String, InspectionAnswer> answers(Inspection i) {
        Map<String, InspectionAnswer> out = new LinkedHashMap<>();
        InspectionAnswer.query(cs.getEm()).where(InspectionAnswer._inspectionId, i.getId()).andWhereIsNull(InspectionAnswer._deletedAt).list()
                .forEach(a -> out.put(a.getItemKey(), a));
        return out;
    }

    private static List<UUID> mediaIds(InspectionAnswer a) {
        return a.getMediaIds() == null ? List.of() : InspectionRules.JSON.readValue(a.getMediaIds(), new TypeReference<List<UUID>>() {
        });
    }

    private static List<InspectionRules.Item> items(List<ItemIn> in) {
        if (in == null) return null;
        List<InspectionRules.Item> out = new ArrayList<>();
        for (ItemIn i : in) {
            if (i == null) {
                out.add(null);
                continue;
            }
            InspectionRules.Type type;
            try {
                type = i.type() == null ? null : InspectionRules.Type.valueOf(i.type().strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Item types are CHECK, PASS_FAIL, NUMBER, TEXT, CHOICE and PHOTO.", "ITEMS_INVALID");
            }
            out.add(new InspectionRules.Item(i.key(), i.label(), type, Boolean.TRUE.equals(i.required()), Boolean.TRUE.equals(i.photoRequired()),
                    i.options(), i.failValues(), i.unit(), i.min(), i.max(), Boolean.TRUE.equals(i.raiseFault())));
        }
        return out;
    }

    private static String name(String name) {
        String n = name == null ? null : name.strip();
        if (n == null || n.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the checklist.", "NAME_REQUIRED");
        return text(n, 120);
    }

    private static String kind(String kind) {
        String k = kind == null ? "" : kind.strip().toUpperCase(Locale.ROOT);
        if (!k.matches("^[A-Z][A-Z_]{1,39}$")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The kind is a code such as ROOM, HSE, OUTLET_AUDIT or RETURN.", "KIND_INVALID");
        }
        return k;
    }

    private static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }

    private static ItemView itemView(InspectionRules.Item i) {
        return new ItemView(i.key(), i.label(), i.type().name(), i.required(), i.photoRequired(), i.options(), i.failValues(), i.unit(), i.min(),
                i.max(), i.raiseFault());
    }

    private static TemplateView view(InspectionTemplate t) {
        return new TemplateView(t.getId(), t.getName(), t.getKind(), t.getSectorCode(), t.getCategoryId(),
                InspectionRules.fromJson(t.getItems()).stream().map(InspectionService::itemView).toList(), t.isActive(), t.getCreatedAt(), t.getVersion());
    }

    private InspectionView view(Inspection i) {
        return view(i, true);
    }

    private InspectionView view(Inspection i, boolean full) {
        List<InspectionRules.Item> items = InspectionRules.fromJson(i.getItems());
        Map<String, InspectionAnswer> rows = answers(i);
        Map<String, InspectionRules.Answer> answers = new HashMap<>();
        rows.forEach((k, r) -> answers.put(k, new InspectionRules.Answer(k, r.getValue(), r.getPassed(), mediaIds(r).size())));
        List<String> missing = i.getStatus() == Inspection.Status.IN_PROGRESS ? InspectionRules.missing(items, answers) : List.of();
        List<AnswerView> answerViews = !full ? List.of() : rows.values().stream()
                .map(r -> new AnswerView(r.getItemKey(), r.getValue(), r.getPassed(), r.getNote(), mediaIds(r), r.getAnsweredAt(),
                        r.getAnsweredByMembershipId())).toList();
        String[] subject = subject(i);
        String branchName = cs.sql("SELECT name FROM branch WHERE id = :id").param("id", i.getBranchId()).scalar(String.class);
        String inspector = i.getInspectorMembershipId() == null ? null : access.memberNames(List.of(i.getInspectorMembershipId())).get(i.getInspectorMembershipId());
        return new InspectionView(i.getId(), i.getNumber(), i.getTemplateId(), i.getTemplateName(), i.getKind(), i.getSubjectType(), i.getAssetId(),
                i.getLocationId(), i.getFeatureId(), subject[0], subject[1], i.getBranchId(), branchName, inspector, i.getSectorCode(), i.getContextType(),
                i.getContextId(), i.getStatus(),
                i.getResult(), i.getPassed(), i.getFailed(), i.getFaultsRaised(), missing, i.getInspectorMembershipId(), i.getStartedAt(),
                i.getCompletedAt(), i.getLat(), i.getLng(), i.getNote(), full ? items.stream().map(InspectionService::itemView).toList() : List.of(),
                answerViews, i.getVersion());
    }

    /** The code and name of what was inspected (an asset, a location, a map feature). */
    private String[] subject(Inspection i) {
        return switch (i.getSubjectType()) {
            case ASSET -> cs.sql("SELECT code, name FROM asset WHERE id = :id").param("id", i.getAssetId())
                    .list(r -> new String[]{r.getString(0), r.getString(1)}).stream().findFirst().orElse(new String[2]);
            case LOCATION -> cs.sql("SELECT code, name FROM location WHERE id = :id").param("id", i.getLocationId())
                    .list(r -> new String[]{r.getString(0), r.getString(1)}).stream().findFirst().orElse(new String[2]);
            case FEATURE -> cs.sql("SELECT reference, name FROM map_feature WHERE id = :id").param("id", i.getFeatureId())
                    .list(r -> new String[]{r.getString(0), r.getString(1)}).stream().findFirst().orElse(new String[2]);
        };
    }

    /** An inspection's photos are seen by those who reach what it inspected. */
    @Component
    static class Photos implements MediaTargets {
        private final CrudService cs;
        private final InspectionService inspections;

        Photos(CrudService cs, @org.springframework.context.annotation.Lazy InspectionService inspections) {
            this.cs = cs;
            this.inspections = inspections;
        }

        @Override
        public Set<String> types() {
            return Set.of(MEDIA_TARGET);
        }

        @Override
        public boolean canSee(String targetType, UUID targetId) {
            if (!MEDIA_TARGET.equals(targetType)) return false;
            Inspection i = cs.findById(Inspection.class, targetId).orElse(null);
            return i != null && i.getDeletedAt() == null && inspections.inReach(i);
        }
    }
}
