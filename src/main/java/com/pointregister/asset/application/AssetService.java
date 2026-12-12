package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.MemberService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.asset.domain.CustodyAssignment;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.FieldRules;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.catalogue.domain.OrganisationSector;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.factory.SyncCursor;
import com.pointregister.location.application.LocationService;
import com.pointregister.media.application.MediaService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The asset register. An asset is read and changed only when its branch is within reach (404 otherwise, never 403).
 * Its {@code attributes} are checked against the fields of its category ({@link FieldRules}). Every registration and
 * edit appends an event to the asset's ledger ({@code asset_event}) in the same transaction as the asset row, so the
 * history and the current state never disagree.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class AssetService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Values a PATCH may clear by naming them in {@code clear}. */
    static final Set<String> CLEARABLE = Set.of("locationId", "custodianMembershipId", "tagCode", "description", "acquiredCondition",
            "currentCondition", "acquisitionDate", "acquisitionCost", "supplier", "invoiceNumber", "inServiceDate", "usefulLifeMonths");

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final LocationService locations;
    private final MemberService members;
    private final CategoryService categories;
    private final AssetCodeService codes;
    private final MediaService media;
    private final AssetLedger ledger;
    private final com.pointregister.billing.application.BillingGuard billing;

    public AssetService(CrudService cs, AccessService access, BranchService branches, LocationService locations,
                        MemberService members, CategoryService categories, AssetCodeService codes, MediaService media,
                        AssetLedger ledger, com.pointregister.billing.application.BillingGuard billing) {
        this.ledger = ledger;
        this.billing = billing;
        this.codes = codes;
        this.media = media;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.locations = locations;
        this.members = members;
        this.categories = categories;
    }

    public record AssetView(UUID id, String sectorCode, UUID categoryId, String categoryName, UUID branchId, String branchName,
                            UUID locationId, UUID custodianMembershipId, String code, String tagCode, String name,
                            String description, Asset.Status status, Asset.Condition acquiredCondition,
                            Asset.Condition currentCondition, LocalDate acquisitionDate, BigDecimal acquisitionCost,
                            String currency, String supplier, String invoiceNumber, LocalDate inServiceDate,
                            Integer usefulLifeMonths, AssetRules.AgeBand ageBand, Asset.AcquisitionType acquisitionType,
                            JsonNode attributes,
                            OffsetDateTime createdAt, OffsetDateTime updatedAt,
                            long version, boolean syncReview) {
    }

    /** {@code branchId} may be left out when the person reaches only one open branch. */
    public record NewAsset(UUID categoryId, UUID branchId, UUID locationId, UUID custodianMembershipId, String code, String tagCode,
                           String name,
                           String description, Asset.Status status, Asset.Condition acquiredCondition,
                           Asset.Condition currentCondition, LocalDate acquisitionDate, BigDecimal acquisitionCost,
                           String currency, String supplier, String invoiceNumber, LocalDate inServiceDate,
                           Integer usefulLifeMonths, JsonNode attributes) {
    }

    /**
     * Only the values sent change; {@code clear} names values to empty (see {@link #CLEARABLE}). {@code attributes}
     * replaces the whole object. The branch is not changed here (a transfer is its own workflow).
     */
    public record AssetChange(Long version, UUID categoryId, UUID locationId, UUID custodianMembershipId, String code,
                              String tagCode, String name,
                              String description, Asset.Status status, Asset.Condition acquiredCondition,
                              Asset.Condition currentCondition, LocalDate acquisitionDate, BigDecimal acquisitionCost,
                              String supplier, String invoiceNumber, LocalDate inServiceDate, Integer usefulLifeMonths,
                              JsonNode attributes, List<String> clear) {
    }

    public record EventView(UUID id, int seq, String type, OffsetDateTime occurredAt, String actorType, UUID actorId,
                            String actorEmail, JsonNode data) {
    }

    // ---- reading

    /**
     * A page of reachable assets; {@code categoryId} includes the categories below it, {@code branchId} the branches
     * below it (the active branch, as every list). Disposed assets are archived: they are listed only with
     * {@code status=DISPOSED}.
     */
    /**
     * More of the list's filters: only the branch itself (not those below it); in one member's custody; in no one's
     * custody (when both custody filters are sent, the member wins).
     */
    public record ListFilter(boolean branchOnly, UUID custodianMembershipId, boolean noCustodian) {
        public static final ListFilter NONE = new ListFilter(false, null, false);
    }

    public PagedResult<AssetView> list(Pageable pageable, String sector, UUID categoryId, UUID branchId, Asset.Status status,
                                       String search) {
        return list(pageable, sector, categoryId, branchId, status, search, ListFilter.NONE);
    }

    public PagedResult<AssetView> list(Pageable pageable, String sector, UUID categoryId, UUID branchId, Asset.Status status,
                                       String search, ListFilter more) {
        return list(pageable, sector, categoryId, branchId, status, search, more, null);
    }

    /**
     * As above; with a {@code window} ({@code ?updatedSince=}) the same filters and reach, but the assets changed at or
     * after its time, ordered by (change time, id) and paged by cursor ({@link Pagination#sync}), of at most
     * {@code pageable}'s size; the page number and sort are not read. Disposed and transferred-out assets are listed
     * too (unless {@code status} says otherwise), so a puller sees them leave. Soft-deleted rows stay out: the view
     * cannot say that a row was deleted.
     */
    public PagedResult<AssetView> list(Pageable pageable, String sector, UUID categoryId, UUID branchId, Asset.Status status,
                                       String search, ListFilter more, SyncCursor.Window window) {
        ListFilter f = more == null ? ListFilter.NONE : more;
        BranchScope scope = access.scope();
        List<UUID> reachable = scope.all() ? null : branches.reachableIds(scope);
        // the branch and those below it (JPQL has no ltree operators: resolved to ids)
        List<UUID> branchSubtree = branchId == null ? null : f.branchOnly() ? List.of(reachableBranch(branchId).getId()) : cs.sql(
                        "SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId())
                .param("path", reachableBranch(branchId).getPath())
                .list(r -> (UUID) r.get(0));
        List<UUID> categoryIds = categoryId == null ? null : subtree(categoryId);
        com.pointregister.access.application.SectorScope sectors = access.sectorScope();
        Pagination<Asset> pagination = new Pagination<>(Asset.class, cs);
        java.util.function.Consumer<QueryBuilder<Asset>> filters = qb -> {
            qb.whereIsNull(Asset._deletedAt);
            if (reachable != null) qb.andWhereIn(Asset._branchId, reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
            if (branchSubtree != null) qb.andWhereIn(Asset._branchId, branchSubtree);
            if (sector != null && !sector.isBlank()) qb.andWhere(Asset._sectorCode, sector.trim().toUpperCase(Locale.ROOT));
            if (categoryIds != null) qb.andWhereIn(Asset._categoryId, categoryIds);
            if (f.custodianMembershipId() != null) qb.andWhere(Asset._custodianMembershipId, f.custodianMembershipId());
            else if (f.noCustodian()) qb.andWhereIsNull(Asset._custodianMembershipId);
            if (!sectors.all()) qb.andWhereIn(Asset._sectorCode, sectors.codes().isEmpty() ? List.of("") : sectors.codes());
            // disposed assets are archived: listed only when asked for by status (a changed-since list shows them leave)
            if (status != null) qb.andWhere(Asset._status, status);
            else if (window == null) qb.andWhereNotIn(Asset._status, AssetRules.GONE);
            String q = JavaUtils.trimToNull(search);
            if (q != null) {
                qb.and().begin().whereLikeIgnoreCase(Asset._name, q).orWhereLikeIgnoreCase(Asset._code, q)
                        .orWhereLikeIgnoreCase(Asset._tagCode, q).end();
            }
        };
        PagedResult<Asset> page = window != null ? pagination.sync(window, pageable.getPageSize(), filters)
                : pagination.page(pageable, qb -> {
                    filters.accept(qb);
                    if (!pageable.getSort().isSorted()) qb.orderByDesc(Asset._createdAt).thenByAsc(Asset._id);
                });
        Names names = names(page.pageResult());
        return pagination.map(page, a -> view(a, names));
    }

    public AssetView get(UUID id) {
        Asset asset = reachable(id);
        return view(asset, names(List.of(asset)));
    }

    /** The asset's history, oldest first. */
    public List<EventView> events(UUID id) {
        Asset asset = reachable(id);
        return cs.sql("""
                        SELECT id, seq, event_type, occurred_at, actor_type, actor_id, actor_email, CAST(data AS text) AS data
                        FROM asset_event WHERE asset_id = :asset ORDER BY seq""")
                .param("asset", asset.getId())
                .list(r -> new EventView((UUID) r.get("id"), r.getInt("seq"), r.getString("event_type"),
                        toOffset(r.get("occurred_at")), r.getString("actor_type"), (UUID) r.get("actor_id"),
                        r.getString("actor_email"), JSON.readTree(r.getString("data"))));
    }

    // ---- for offline edits (the sync module)

    /**
     * The asset's values as its ledger records them ({@code name}, {@code locationId}, {@code attributes.<key>} ...), and
     * its version. 404 {@code ASSET_NOT_FOUND} when out of reach.
     */
    public record Values(Map<String, Object> values, long version) {
    }

    public Values values(UUID id) {
        Asset a = reachable(id);
        return new Values(snapshot(a), a.getVersion());
    }

    /**
     * Flags the asset for review (an offline edit clashed with the server) or clears the flag. {@code review} is asked
     * once the asset's row is locked, so a conflict opened or settled at the same moment is counted. Not an edit: no
     * version, no event (the conflict and its settling are). 404 {@code ASSET_NOT_FOUND} when out of reach.
     */
    @Transactional
    public void flagForSyncReview(UUID id, java.util.function.BooleanSupplier review) {
        Asset a = reachable(id);
        cs.sql("SELECT 1 FROM asset WHERE id = :id FOR UPDATE").param("id", a.getId()).scalar(Integer.class);
        boolean flag = review.getAsBoolean();
        cs.sql("UPDATE asset SET sync_review = :review WHERE id = :id AND sync_review <> :review")
                .param("review", flag)
                .param("id", a.getId())
                .update();
    }

    /**
     * The fields (as {@link #values}) changed by events after the asset was at {@code version}, or null when that cannot
     * be told: events from before versions were recorded on them. 404 {@code ASSET_NOT_FOUND} when out of reach.
     */
    public Set<String> changedSince(UUID id, long version) {
        return changedSince(id, version, null);
    }

    /**
     * As {@link #changedSince(UUID, long)}, leaving out what {@code deviceId} itself changed (its own earlier offline
     * edits, applied before this one: they are not the server's changes).
     */
    public Set<String> changedSince(UUID id, long version, UUID deviceId) {
        Asset a = reachable(id);
        if (a.getVersion() <= version) return Set.of();
        Set<String> fields = new TreeSet<>();
        long newest = version;
        // an edit's UPDATED event is the changes themselves; the ledger's events carry them under "changes"
        for (var row : cs.sql("""
                        SELECT asset_version, data -> 'device' ->> 'deviceId' AS device_id,
                               CAST(CASE WHEN event_type = 'UPDATED' THEN data - 'device' ELSE data -> 'changes' END AS text) AS changes
                        FROM asset_event WHERE asset_id = :asset AND asset_version > :version ORDER BY seq""")
                .param("asset", a.getId())
                .param("version", version)
                .rows()) {
            newest = Math.max(newest, row.getLong("asset_version"));
            if (deviceId != null && deviceId.toString().equals(row.getString("device_id"))) continue;
            String changes = row.getString("changes");
            if (changes != null) JSON.readTree(changes).propertyNames().forEach(fields::add);
        }
        // a version reached without a recorded event (history from before Phase 4): unknown
        return newest < a.getVersion() ? null : fields;
    }

    // ---- writing

    /**
     * Registers an asset and writes its REGISTERED event. 404 {@code CATEGORY_NOT_FOUND}, {@code BRANCH_NOT_FOUND},
     * {@code LOCATION_NOT_FOUND}, {@code NOT_FOUND} (custodian); 400 {@code ATTRIBUTES_INVALID} (errors by field in
     * {@code data}), {@code BRANCH_REQUIRED}, {@code LOCATION_BRANCH_MISMATCH}, {@code CATEGORY_HIDDEN},
     * {@code CUSTODIAN_INACTIVE}; 409 {@code SECTOR_INACTIVE}, {@code BRANCH_CLOSED}, {@code LOCATION_CLOSED},
     * {@code ASSET_CODE_TAKEN}, {@code TAG_CODE_TAKEN}.
     */
    @Transactional
    public AssetView create(NewAsset in) {
        return create(JavaUtils.genId(), in);
    }

    /**
     * As {@link #create(NewAsset)}, with the id the asset gets: a UUID v7 made on a device that registered it offline
     * (400 {@code ENTITY_ID_INVALID} otherwise). 409 {@code ASSET_EXISTS} when an asset already has that id.
     */
    @Transactional
    public AssetView create(UUID id, NewAsset in) {
        if (id == null || id.version() != 7) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The asset's id must be a UUID v7.", "ENTITY_ID_INVALID");
        }
        if (cs.sql("SELECT count(*) FROM asset WHERE id = :id").param("id", id).scalar(Long.class) > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "An asset with this id already exists.", "ASSET_EXISTS");
        }
        if (in.categoryId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the asset's category.", "CATEGORY_REQUIRED");
        AssetCategory category = category(in.categoryId());
        if (category.isHidden()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This category is hidden: new assets cannot be registered in it.", "CATEGORY_HIDDEN");
        }
        requireSectorActive(category.getSectorCode());
        billing.requireRoomForAssets(CurrentUser.organisationId(), category.getSectorCode(), 1);
        Branch branch = reachableBranch(AssetRules.pickBranch(in.branchId(), openReachableBranches()));
        if (!branch.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This branch is closed.", "BRANCH_CLOSED");

        Asset a = new Asset();
        a.setId(id);
        a.setOrganisationId(CurrentUser.organisationId());
        a.setSectorCode(category.getSectorCode());
        a.setCategoryId(category.getId());
        a.setBranchId(branch.getId());
        if (in.locationId() != null) a.setLocationId(location(in.locationId(), branch.getId()));
        if (in.custodianMembershipId() != null) a.setCustodianMembershipId(custodian(in.custodianMembershipId()));
        a.setTagCode(AssetRules.code(in.tagCode()));
        a.setName(AssetRules.name(in.name()));
        a.setDescription(JavaUtils.trimToNull(in.description()));
        a.setStatus(in.status() == null ? Asset.Status.IN_USE : AssetRules.settableStatus(in.status()));
        a.setAcquiredCondition(in.acquiredCondition());
        a.setCurrentCondition(in.currentCondition() != null ? in.currentCondition() : in.acquiredCondition());
        a.setAcquisitionDate(in.acquisitionDate());
        a.setAcquisitionCost(cost(in.acquisitionCost()));
        if (in.currency() != null) a.setCurrency(currency(in.currency()));
        a.setSupplier(JavaUtils.trimToNull(in.supplier()));
        a.setInvoiceNumber(JavaUtils.trimToNull(in.invoiceNumber()));
        a.setInServiceDate(in.inServiceDate());
        a.setUsefulLifeMonths(AssetRules.usefulLife(in.usefulLifeMonths()));
        a.setAttributes(JSON.writeValueAsString(attributes(category, in.attributes())));
        requireTagFree(a.getTagCode(), null);
        save(a);
        // the registry references the asset, so the code is claimed once the row exists
        a.setCode(codes.assign(a.getId(), target(branch, category), in.code()));
        save(a);
        appendEvent(a, "REGISTERED", withoutNulls(snapshot(a)));
        return get(a.getId());
    }

    /**
     * An asset received from another organisation through a transfer: its record here, made from the shared snapshot
     * and the receiver's mapping.
     * <ul>
     *   <li>{@code code}: the code typed at acceptance (null: generated from the pattern). A typed code taken since
     *       acceptance is replaced by a generated one rather than stopping the hand-over ({@code codeReplaced}).</li>
     *   <li>{@code attributes}: the shared identity and specifications; only the category's fields are kept, and a
     *       value that does not fit its field is left out (the receiver completes them later).</li>
     *   <li>{@code location}: dropped when it has closed since acceptance.</li>
     *   <li>{@code externalScope}, {@code externalCodes}: the sender's code and tag, kept as EXTERNAL references.</li>
     * </ul>
     */
    public record TransferIn(UUID categoryId, UUID branchId, UUID locationId, String code, String name, Asset.Condition condition,
                             Asset.Condition acquiredCondition, BigDecimal acquisitionCost, String currency, String supplier,
                             JsonNode attributes, String externalScope, List<String> externalCodes, Map<String, Object> eventData) {
    }

    public record TransferredIn(UUID id, String code, boolean codeReplaced) {
    }

    /**
     * Registers an asset received through a transfer, with a TRANSFERRED_IN event (acquisition type TRANSFER_IN, acquired
     * and in service today), inside the transfer's completion (bound to the receiving organisation). No reach check:
     * the receiver's acceptance checked the branch. 404 {@code CATEGORY_NOT_FOUND}, {@code BRANCH_NOT_FOUND}; 409
     * {@code SECTOR_INACTIVE}, {@code BRANCH_CLOSED}.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public TransferredIn registerTransferIn(TransferIn in) {
        AssetCategory category = AssetCategory.query(cs.getEm()).where(AssetCategory._id, in.categoryId())
                .andWhereIsNull(AssetCategory._deletedAt).execute();
        if (category == null) throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
        requireSectorActive(category.getSectorCode());
        billing.requireRoomForAssets(CurrentUser.organisationId(), category.getSectorCode(), 1);
        Branch branch = cs.findById(Branch.class, in.branchId()).filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND"));
        if (!branch.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This branch is closed.", "BRANCH_CLOSED");
        LocalDate today = com.pointregister.utils.AppTime.today();

        Asset a = new Asset();
        a.setId(JavaUtils.genId());
        a.setOrganisationId(CurrentUser.organisationId());
        a.setSectorCode(category.getSectorCode());
        a.setCategoryId(category.getId());
        a.setBranchId(branch.getId());
        if (in.locationId() != null) {
            try {
                LocationService.LocationRef ref = locations.requireUnderBranch(in.locationId(), branch.getId());
                if (ref.active()) a.setLocationId(ref.id());
            } catch (ApiError e) {
                // the room is gone since acceptance: the asset arrives in the branch
            }
        }
        a.setName(AssetRules.name(in.name()));
        a.setStatus(Asset.Status.IN_USE);
        a.setAcquisitionType(Asset.AcquisitionType.TRANSFER_IN);
        a.setAcquiredCondition(in.acquiredCondition() != null ? in.acquiredCondition() : in.condition());
        a.setCurrentCondition(in.condition() != null ? in.condition() : in.acquiredCondition());
        a.setAcquisitionDate(today);
        a.setInServiceDate(today);
        a.setAcquisitionCost(cost(in.acquisitionCost()));
        if (in.currency() != null) a.setCurrency(currency(in.currency()));
        a.setSupplier(JavaUtils.trimToNull(in.supplier()));
        a.setAttributes(JSON.writeValueAsString(transferredAttributes(category, in.attributes())));
        save(a);
        AssetCodeService.Target target = target(branch, category);
        AssetCodeService.Plan plan = codes.plan();
        String typed = JavaUtils.trimToNull(in.code());
        boolean replaced = false;
        String code;
        try {
            code = codes.assign(plan, a.getId(), target, typed);
        } catch (ApiError e) {
            if (typed == null) throw e;
            // taken (or no longer valid) since acceptance: a generated code instead
            code = codes.assign(plan, a.getId(), target, null);
            replaced = true;
        }
        a.setCode(code);
        save(a);
        if (in.externalCodes() != null) {
            for (String external : in.externalCodes()) codes.external(a.getId(), in.externalScope(), external);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        if (in.eventData() != null) data.putAll(in.eventData());
        if (replaced) data.put("typedCode", typed);
        data.put("changes", AssetRules.diff(Map.of(), withoutNulls(snapshot(a))));
        appendEvent(a, AssetEventType.TRANSFERRED_IN.name(), data);
        return new TransferredIn(a.getId(), code, replaced);
    }

    /** The shared attributes the category has fields for, each kept only if it fits its field (none is required here). */
    private ObjectNode transferredAttributes(AssetCategory category, JsonNode values) {
        List<FieldRules.Spec> specs = categories.fieldsForRecord(category.getId()).stream()
                .filter(f -> !f.hidden())
                .map(f -> new FieldRules.Spec(f.key(), f.label(), f.type(), false, options(f.options()), f.validation()))
                .toList();
        Set<String> keys = new HashSet<>();
        specs.forEach(f -> keys.add(f.key()));
        ObjectNode candidate = JSON.createObjectNode();
        if (values != null && values.isObject()) {
            values.properties().forEach(e -> {
                if (keys.contains(e.getKey())) candidate.set(e.getKey(), e.getValue());
            });
        }
        FieldRules.Result result = FieldRules.checkValues(specs, candidate);
        if (result.valid()) return result.attributes();
        result.errors().keySet().forEach(candidate::remove);
        FieldRules.Result again = FieldRules.checkValues(specs, candidate);
        return again.valid() ? again.attributes() : JSON.createObjectNode();
    }

    /** Changes an asset and writes an UPDATED event with what changed (none when nothing did). */
    @Transactional
    public AssetView update(UUID id, AssetChange in) {
        change(id, in);
        return get(id);
    }

    /**
     * {@link #update} without reading the asset back (an update sheet changes thousands): whether anything changed.
     * Every rule of the form applies.
     */
    @Transactional
    boolean change(UUID id, AssetChange in) {
        Asset a = reachable(id);
        if (in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.version() != a.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        AssetRules.requireEditable(a);
        billing.requireWritable(a.getOrganisationId(), a.getSectorCode());
        Map<String, Object> before = snapshot(a);
        Asset.Status statusBefore = a.getStatus();
        UUID locationBefore = a.getLocationId();
        UUID custodianBefore = a.getCustodianMembershipId();
        Set<String> clear = new HashSet<>(in.clear() == null ? List.of() : in.clear());
        for (String name : clear) {
            if (!CLEARABLE.contains(name)) throw new ApiError(HttpStatus.BAD_REQUEST, name + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        }

        AssetCategory category = null;
        if (in.categoryId() != null && !in.categoryId().equals(a.getCategoryId())) {
            category = category(in.categoryId());
            if (!category.getSectorCode().equals(a.getSectorCode())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The new category must be of the asset's sector.", "CATEGORY_SECTOR_MISMATCH");
            }
            if (category.isHidden()) throw new ApiError(HttpStatus.BAD_REQUEST, "This category is hidden.", "CATEGORY_HIDDEN");
            a.setCategoryId(category.getId());
        }
        if (in.locationId() != null) a.setLocationId(location(in.locationId(), a.getBranchId()));
        if (in.custodianMembershipId() != null) a.setCustodianMembershipId(custodian(in.custodianMembershipId()));
        if (in.code() != null) {
            // the old code stays the asset's alias; the registry refuses one used by any other asset, ever
            a.setCode(codes.change(a.getId(), target(cs.getById(Branch.class, a.getBranchId()),
                    category != null ? category : category(a.getCategoryId())), in.code()));
        }
        if (in.tagCode() != null) a.setTagCode(AssetRules.code(in.tagCode()));
        if (in.name() != null) a.setName(AssetRules.name(in.name()));
        if (in.description() != null) a.setDescription(JavaUtils.trimToNull(in.description()));
        if (in.status() != null) a.setStatus(AssetRules.editStatus(statusBefore, in.status()));
        if (in.acquiredCondition() != null) a.setAcquiredCondition(in.acquiredCondition());
        if (in.currentCondition() != null) a.setCurrentCondition(in.currentCondition());
        if (in.acquisitionDate() != null) a.setAcquisitionDate(in.acquisitionDate());
        if (in.acquisitionCost() != null) a.setAcquisitionCost(cost(in.acquisitionCost()));
        if (in.supplier() != null) a.setSupplier(JavaUtils.trimToNull(in.supplier()));
        if (in.invoiceNumber() != null) a.setInvoiceNumber(JavaUtils.trimToNull(in.invoiceNumber()));
        if (in.inServiceDate() != null) a.setInServiceDate(in.inServiceDate());
        if (in.usefulLifeMonths() != null) a.setUsefulLifeMonths(AssetRules.usefulLife(in.usefulLifeMonths()));
        if (clear.contains("locationId")) a.setLocationId(null);
        if (clear.contains("custodianMembershipId")) a.setCustodianMembershipId(null);
        if (clear.contains("tagCode")) a.setTagCode(null);
        if (clear.contains("description")) a.setDescription(null);
        if (clear.contains("acquiredCondition")) a.setAcquiredCondition(null);
        if (clear.contains("currentCondition")) a.setCurrentCondition(null);
        if (clear.contains("acquisitionDate")) a.setAcquisitionDate(null);
        if (clear.contains("acquisitionCost")) a.setAcquisitionCost(null);
        if (clear.contains("supplier")) a.setSupplier(null);
        if (clear.contains("invoiceNumber")) a.setInvoiceNumber(null);
        if (clear.contains("inServiceDate")) a.setInServiceDate(null);
        if (clear.contains("usefulLifeMonths")) a.setUsefulLifeMonths(null);
        // the attributes are checked again when they or the category change
        if (in.attributes() != null || category != null) {
            JsonNode stored = JSON.readTree(a.getAttributes());
            JsonNode values = in.attributes() != null ? in.attributes() : stored;
            ObjectNode checked = attributes(category != null ? category : category(a.getCategoryId()), values);
            // the jsonb column reads back with its own spacing: write only a real change, or an edit that changes nothing
            // would still bump the version without an event
            if (!checked.equals(stored)) a.setAttributes(JSON.writeValueAsString(checked));
        }
        requireTagFree(a.getTagCode(), a.getId());
        // a change of place or status on the form must not slip past an open movement, stock-take or exit
        if (a.getStatus() != statusBefore || !Objects.equals(a.getLocationId(), locationBefore)) {
            ledger.requireFree(List.of(a.getId()), AssetHold.Purpose.EDIT, null, null);
        }
        // a holder with a custody record changes through return / check-in, which closes the record
        if (!Objects.equals(a.getCustodianMembershipId(), custodianBefore) && CustodyAssignment.query(cs.getEm())
                .where(CustodyAssignment._assetId, a.getId()).andWhereIsNull(CustodyAssignment._returnedAt)
                .andWhereIsNull(CustodyAssignment._deletedAt).count() > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset is assigned or checked out: take it back first.", "ASSET_IN_CUSTODY");
        }

        Map<String, List<Object>> changes = AssetRules.diff(before, snapshot(a));
        if (changes.isEmpty()) return false;
        save(a);
        appendEvent(a, "UPDATED", new LinkedHashMap<>(changes));
        return true;
    }

    // ---- the All sectors view

    /** One sector's assets: how many, how many per status, and their cost per currency. */
    public record SectorSummary(String sectorCode, long assets, Map<String, Long> byStatus, Map<String, BigDecimal> cost) {
    }

    /** Every reachable sector (even with no assets yet) and the totals over them all. */
    public record Summary(List<SectorSummary> sectors, SectorSummary total) {
    }

    /**
     * The All sectors view: the assets of every sector the person reaches (assets of branches they reach, not
     * removed), counted per sector and status, with their cost per currency.
     */
    public Summary summary() {
        return summary(null);
    }

    /** As above, of the assets of {@code branchId} and the branches below it (the active branch; 404 {@code BRANCH_NOT_FOUND}). */
    public Summary summary(UUID branchId) {
        return summary(branchId, null);
    }

    /** As above, of one {@code sector} only (the active sector; 404 {@code SECTOR_NOT_FOUND}); null for every reachable sector. */
    public Summary summary(UUID branchId, String sector) {
        String only = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (only != null) access.requireSector(only);
        String branchPath = branchId == null ? null : reachableBranch(branchId).getPath();
        BranchScope scope = access.scope();
        com.pointregister.access.application.SectorScope sectors = access.sectorScope();
        List<String> enabled = OrganisationSector.query(cs.getEm()).whereIsNull(OrganisationSector._deletedAt).list().stream()
                .map(OrganisationSector::getSectorCode).filter(sectors::reaches).filter(c -> only == null || c.equals(only)).sorted().toList();
        StringBuilder sql = new StringBuilder("""
                SELECT sector_code, status, currency, count(*) AS n, coalesce(sum(acquisition_cost), 0) AS cost
                FROM asset WHERE deleted_at IS NULL""");
        Map<String, Object> params = new HashMap<>();
        if (!scope.all()) {
            List<UUID> reachable = branches.reachableIds(scope);
            sql.append(" AND branch_id IN (:branches)");
            params.put("branches", reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
        }
        if (!sectors.all() || only != null) {
            sql.append(" AND sector_code IN (:sectors)");
            params.put("sectors", enabled.isEmpty() ? List.of("") : enabled);
        }
        if (branchPath != null) {
            sql.append(" AND branch_id IN (SELECT b.id FROM branch b WHERE b.organisation_id = :org AND b.path <@ CAST(:branchPath AS ltree))");
            params.put("org", CurrentUser.organisationId());
            params.put("branchPath", branchPath);
        }
        sql.append(" GROUP BY sector_code, status, currency");
        List<AssetRules.Count> counts = cs.sql(sql.toString()).params(params)
                .list(r -> new AssetRules.Count(r.getString("sector_code"), r.getString("status"), r.getString("currency"),
                        r.getLong("n"), r.getBigDecimal("cost")));
        return AssetRules.summary(enabled, counts);
    }

    // ---- for other modules

    /** These assets as the API shows them (names of their categories and branches looked up once). No reach check. */
    public List<AssetView> views(List<Asset> assets) {
        if (assets == null || assets.isEmpty()) return List.of();
        Names names = names(assets);
        return assets.stream().map(a -> view(a, names)).toList();
    }

    // ---- for labels and scan (the label module)

    /** What a label can print of an asset; {@code attributes} its fields. */
    public record LabelInfo(UUID id, String code, String tagCode, String name, String sectorCode, String categoryName,
                            String branchName, String locationName, JsonNode attributes) {
    }

    /** Most assets in one label request. */
    public static final int LABEL_MAX = 500;

    /**
     * The label data of these assets, in the order asked. 404 {@code ASSET_NOT_FOUND} when any one is unknown, removed,
     * of another organisation or out of reach (the whole request fails, so nothing is printed for an asset one cannot
     * see); 400 {@code TOO_MANY_ASSETS} past {@value #LABEL_MAX}.
     */
    public List<LabelInfo> labelInfo(List<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) return List.of();
        List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(assetIds));
        if (ids.size() > LABEL_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + LABEL_MAX + " assets at a time.", "TOO_MANY_ASSETS");
        }
        List<Asset> found = reachableAmong(ids);
        if (found.size() != ids.size()) throw notFound();
        Map<UUID, Asset> byId = new HashMap<>();
        found.forEach(a -> byId.put(a.getId(), a));
        Names names = names(found);
        Map<UUID, String> locations = new HashMap<>();
        List<UUID> locationIds = found.stream().map(Asset::getLocationId).filter(Objects::nonNull).distinct().toList();
        if (!locationIds.isEmpty()) {
            com.pointregister.location.domain.Location.query(cs.getEm()).whereIn(com.pointregister.location.domain.Location._id, locationIds)
                    .list().forEach(l -> locations.put(l.getId(), l.getName()));
        }
        return ids.stream().map(byId::get).map(a -> new LabelInfo(a.getId(), a.getCode(), a.getTagCode(), a.getName(),
                a.getSectorCode(), names.categories().get(a.getCategoryId()), names.branches().get(a.getBranchId()),
                locations.get(a.getLocationId()), a.getAttributes() == null ? null : JSON.readTree(a.getAttributes()))).toList();
    }

    /**
     * The reachable assets a scanned code stands for: its current code or a former one (alias), or a tag code. More
     * than one under sector or branch scope; empty when none is reachable (answer 404).
     */
    public List<AssetView> scan(String code) {
        if (code == null || code.isBlank()) return List.of();
        LinkedHashSet<UUID> ids = new LinkedHashSet<>(codes.resolve(code));
        Asset.query(cs.getEm()).whereIgnoreCase(Asset._tagCode, code.trim()).andWhereIsNull(Asset._deletedAt).list()
                .forEach(a -> ids.add(a.getId()));
        if (ids.isEmpty()) return List.of();
        List<Asset> found = reachableAmong(new ArrayList<>(ids));
        Names names = names(found);
        return found.stream().map(a -> view(a, names)).toList();
    }

    /** Those of the ids that exist, are not removed and whose branch is within reach. */
    private List<Asset> reachableAmong(List<UUID> ids) {
        BranchScope scope = access.scope();
        QueryBuilder<Asset> q = Asset.query(cs.getEm()).whereIn(Asset._id, ids).andWhereIsNull(Asset._deletedAt);
        com.pointregister.access.application.SectorScope sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return List.of();
            q.andWhereIn(Asset._sectorCode, sectors.codes());
        }
        if (!scope.all()) {
            List<UUID> reachable = branches.reachableIds(scope);
            if (reachable.isEmpty()) return List.of();
            q.andWhereIn(Asset._branchId, reachable);
        }
        return q.list();
    }

    // ---- media

    /** The files on the asset itself, oldest first. */
    public List<MediaService.MediaView> media(UUID assetId) {
        return media.listFor(AssetMediaTargets.ASSET, reachable(assetId).getId());
    }

    /** The files on one of the asset's events (evidence), oldest first. 404 {@code EVENT_NOT_FOUND}. */
    public List<MediaService.MediaView> eventMedia(UUID assetId, UUID eventId) {
        Asset a = reachable(assetId);
        return media.listFor(AssetMediaTargets.ASSET_EVENT, eventOf(a, eventId));
    }

    /**
     * Attaches an uploaded file to the asset, or (eventId not null) to one of its events, and records MEDIA_ATTACHED
     * in the ledger. {@code lock} makes it evidence: never changed or removed again. Attaching a file already on the
     * same record changes nothing. 404 {@code MEDIA_NOT_FOUND}, {@code EVENT_NOT_FOUND}; 409 {@code MEDIA_ATTACHED}
     * (on another record), {@code ASSET_DISPOSED}; 400 {@code MEDIA_REQUIRED}.
     */
    @Transactional
    public MediaService.MediaView attachMedia(UUID assetId, UUID eventId, UUID mediaId, boolean lock) {
        Asset a = reachable(assetId);
        AssetRules.requireEditable(a);
        if (mediaId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the file to attach.", "MEDIA_REQUIRED");
        Long size = cs.sql("SELECT size_bytes FROM media WHERE id = :id AND target_id IS NULL AND deleted_at IS NULL").param("id", mediaId)
                .scalar(Long.class);
        if (size != null) billing.requireStorage(a.getOrganisationId(), a.getSectorCode(), size);
        String type = eventId == null ? AssetMediaTargets.ASSET : AssetMediaTargets.ASSET_EVENT;
        UUID target = eventId == null ? a.getId() : eventOf(a, eventId);
        MediaService.MediaView before = media.listFor(type, target).stream().filter(m -> m.id().equals(mediaId)).findFirst().orElse(null);
        MediaService.MediaView view = media.attach(mediaId, type, target, lock);
        // a new file is MEDIA_ATTACHED; a file already there that becomes evidence now is MEDIA_LOCKED, so the
        // history shows when it was locked
        String event = before == null ? "MEDIA_ATTACHED" : !before.locked() && view.locked() ? "MEDIA_LOCKED" : null;
        if (event != null) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("mediaId", view.id().toString());
            data.put("kind", view.kind().name());
            data.put("fileName", view.fileName());
            data.put("locked", view.locked());
            if (eventId != null) data.put("eventId", eventId.toString());
            appendEvent(a, event, data);
        }
        return view;
    }

    /** The event's id when it is one of this asset's; 404 {@code EVENT_NOT_FOUND} otherwise. */
    private UUID eventOf(Asset a, UUID eventId) {
        Long n = eventId == null ? Long.valueOf(0) : cs.sql("SELECT count(*) FROM asset_event WHERE id = :id AND asset_id = :asset")
                .param("id", eventId)
                .param("asset", a.getId())
                .scalar(Long.class);
        if (n == null || n == 0) throw new ApiError(HttpStatus.NOT_FOUND, "Event not found", "EVENT_NOT_FOUND");
        return eventId;
    }

    // ---- codes

    /** The code the next asset of this category (and branch) would get; nothing is reserved. */
    public AssetCodeService.Check previewCode(UUID categoryId, UUID branchId) {
        AssetCodeService.Target t = target(categoryId, branchId);
        return new AssetCodeService.Check(codes.preview(t), true, true, null);
    }

    /**
     * Whether a typed code fits and is free for an asset of this category (and branch). With {@code assetId} (an
     * edit), the asset's own current code and aliases count as free, and its category and branch are the defaults.
     */
    public AssetCodeService.Check checkCode(String code, UUID categoryId, UUID branchId, UUID assetId) {
        if (assetId == null) return codes.check(code, target(categoryId, branchId));
        Asset a = reachable(assetId);
        AssetCategory category = category(categoryId != null ? categoryId : a.getCategoryId());
        Branch branch = reachableBranch(branchId != null ? branchId : a.getBranchId());
        return codes.check(code, target(branch, category), a.getId());
    }

    /**
     * Reserves {@code size} code numbers for assets of this category (and branch) registered offline. 404
     * {@code CATEGORY_NOT_FOUND}, {@code BRANCH_NOT_FOUND}; 400 {@code CATEGORY_REQUIRED}, {@code BRANCH_REQUIRED}.
     */
    @Transactional
    public AssetCodeService.Reserved reserveCodes(UUID categoryId, UUID branchId, int size) {
        return codes.reserve(target(categoryId, branchId), size);
    }

    /** Gives back the unused end of a reserved block (see {@link AssetCodeService#release}). */
    @Transactional
    public boolean releaseCodes(String counterName, long to, long usedUpTo) {
        return codes.release(counterName, to, usedUpTo);
    }

    private AssetCodeService.Target target(UUID categoryId, UUID branchId) {
        if (categoryId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the asset's category.", "CATEGORY_REQUIRED");
        AssetCategory category = category(categoryId);
        return target(reachableBranch(AssetRules.pickBranch(branchId, openReachableBranches())), category);
    }

    private static AssetCodeService.Target target(Branch branch, AssetCategory category) {
        String branchCode = branch.getCode() != null && !branch.getCode().isBlank() ? branch.getCode() : branch.getLabel();
        return new AssetCodeService.Target(category.getSectorCode(), branch.getId(), branchCode, category.getCode());
    }

    // ---- helpers

    private void save(Asset a) {
        try {
            cs.save(a);
            cs.flush();
        } catch (org.hibernate.exception.ConstraintViolationException e) {
            if (e.getConstraintName() != null && e.getConstraintName().contains("uq_asset_tag_code")) throw tagTaken(a.getTagCode());
            // an id of another organisation's asset (row-level security hid it from the check before)
            if (e.getConstraintName() != null && e.getConstraintName().contains("asset_pkey")) {
                throw new ApiError(HttpStatus.CONFLICT, "An asset with this id already exists.", "ASSET_EXISTS");
            }
            throw e;
        }
    }

    private void appendEvent(Asset a, String type, Map<String, ?> data) {
        ledger.append(a, type, data);
    }

    /** The asset as the ledger records it: plain values, one entry per attribute ({@code attributes.<key>}). */
    static Map<String, Object> snapshot(Asset a) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("sectorCode", a.getSectorCode());
        s.put("categoryId", str(a.getCategoryId()));
        s.put("branchId", str(a.getBranchId()));
        s.put("locationId", str(a.getLocationId()));
        s.put("custodianMembershipId", str(a.getCustodianMembershipId()));
        s.put("code", a.getCode());
        s.put("tagCode", a.getTagCode());
        s.put("name", a.getName());
        s.put("description", a.getDescription());
        s.put("status", a.getStatus() == null ? null : a.getStatus().name());
        s.put("acquiredCondition", a.getAcquiredCondition() == null ? null : a.getAcquiredCondition().name());
        s.put("currentCondition", a.getCurrentCondition() == null ? null : a.getCurrentCondition().name());
        s.put("acquisitionDate", a.getAcquisitionDate() == null ? null : a.getAcquisitionDate().toString());
        s.put("acquisitionCost", a.getAcquisitionCost());
        s.put("currency", a.getCurrency());
        s.put("supplier", a.getSupplier());
        s.put("invoiceNumber", a.getInvoiceNumber());
        s.put("inServiceDate", a.getInServiceDate() == null ? null : a.getInServiceDate().toString());
        s.put("usefulLifeMonths", a.getUsefulLifeMonths());
        JsonNode attributes = JSON.readTree(a.getAttributes() == null ? "{}" : a.getAttributes());
        for (String key : new TreeSet<>(attributes.propertyNames())) s.put("attributes." + key, attributes.get(key));
        return s;
    }

    static Map<String, Object> withoutNulls(Map<String, Object> snapshot) {
        Map<String, Object> out = new LinkedHashMap<>();
        snapshot.forEach((k, v) -> {
            if (v != null) out.put(k, v);
        });
        return out;
    }

    private ObjectNode attributes(AssetCategory category, JsonNode values) {
        List<FieldRules.Spec> specs = categories.fields(category.getSectorCode(), category.getId()).stream()
                .filter(f -> !f.hidden())
                .map(f -> new FieldRules.Spec(f.key(), f.label(), f.type(), f.required(), options(f.options()), f.validation()))
                .toList();
        FieldRules.Result result = FieldRules.checkValues(specs, values);
        if (!result.valid()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Some fields are not filled in correctly.", "ATTRIBUTES_INVALID", result.errors());
        }
        return result.attributes();
    }

    private static List<String> options(JsonNode options) {
        List<String> out = new ArrayList<>();
        if (options != null) options.forEach(o -> out.add(o.asString()));
        return out;
    }

    private Asset reachable(UUID id) {
        Asset a = Asset.query(cs.getEm()).where(Asset._id, id).andWhereIsNull(Asset._deletedAt).execute();
        if (a == null || !access.sectorScope().reaches(a.getSectorCode())) throw notFound();
        Branch branch = cs.findById(Branch.class, a.getBranchId()).orElse(null);
        if (branch == null || !access.scope().reaches(branch.getPath())) throw notFound();
        return a;
    }

    private Branch reachableBranch(UUID id) {
        Branch branch = cs.findById(Branch.class, id).orElse(null);
        if (branch == null || !access.scope().reaches(branch.getPath())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        }
        return branch;
    }

    private List<UUID> openReachableBranches() {
        BranchScope scope = access.scope();
        QueryBuilder<Branch> q = Branch.query(cs.getEm()).where(Branch._status, Branch.Status.ACTIVE).andWhereIsNull(Branch._deletedAt);
        if (!scope.all()) {
            List<UUID> ids = branches.reachableIds(scope);
            if (ids.isEmpty()) return List.of();
            q.andWhereIn(Branch._id, ids);
        }
        return q.list().stream().map(Branch::getId).toList();
    }

    private UUID location(UUID locationId, UUID branchId) {
        LocationService.LocationRef ref = locations.requireUnderBranch(locationId, branchId);
        if (!ref.active()) throw new ApiError(HttpStatus.CONFLICT, "This location is closed.", "LOCATION_CLOSED");
        return ref.id();
    }

    private UUID custodian(UUID membershipId) {
        var member = members.get(membershipId);
        if (!"ACTIVE".equals(member.status())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The custodian must be an active member.", "CUSTODIAN_INACTIVE");
        }
        return member.id();
    }

    private AssetCategory category(UUID id) {
        AssetCategory c = AssetCategory.query(cs.getEm()).where(AssetCategory._id, id).andWhereIsNull(AssetCategory._deletedAt).execute();
        if (c == null || !access.sectorScope().reaches(c.getSectorCode())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
        }
        return c;
    }

    /** The category and every category below it. */
    private List<UUID> subtree(UUID categoryId) {
        AssetCategory root = category(categoryId);
        return AssetCategory.query(cs.getEm()).where(AssetCategory._sectorCode, root.getSectorCode()).list().stream()
                .filter(c -> c.getPath().equals(root.getPath()) || c.getPath().startsWith(root.getPath() + "."))
                .map(AssetCategory::getId).toList();
    }

    private void requireSectorActive(String sectorCode) {
        OrganisationSector s = OrganisationSector.query(cs.getEm()).where(OrganisationSector._sectorCode, sectorCode)
                .andWhereIsNull(OrganisationSector._deletedAt).execute();
        if (s == null || !(s.getStatus() == OrganisationSector.Status.TRIAL || s.getStatus() == OrganisationSector.Status.ACTIVE)) {
            throw new ApiError(HttpStatus.CONFLICT, "This sector is not active for the organisation.", "SECTOR_INACTIVE");
        }
    }

    private void requireTagFree(String tag, UUID self) {
        if (tag == null) return;
        boolean taken = cs.sql("""
                        SELECT count(*) FROM asset WHERE organisation_id = :org AND lower(tag_code) = lower(:tag)
                        AND deleted_at IS NULL AND (CAST(:self AS uuid) IS NULL OR id <> CAST(:self AS uuid))""")
                .param("org", CurrentUser.organisationId())
                .param("tag", tag)
                .param("self", self == null ? null : self.toString())
                .scalar(Long.class) > 0;
        if (taken) throw tagTaken(tag);
    }

    private static ApiError tagTaken(String tag) {
        return new ApiError(HttpStatus.CONFLICT, "Another asset has the tag " + tag + ".", "TAG_CODE_TAKEN");
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
    }

    static BigDecimal cost(BigDecimal cost) {
        if (cost == null) return null;
        if (cost.signum() < 0 || cost.scale() > 2 || cost.precision() - cost.scale() > 12) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The cost is a positive amount with at most 2 decimals.", "COST_INVALID");
        }
        return cost;
    }

    static String currency(String currency) {
        String c = currency.trim().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is a 3-letter code (GHS).", "CURRENCY_INVALID");
        return c;
    }

    private static String str(UUID id) {
        return id == null ? null : id.toString();
    }

    private static OffsetDateTime toOffset(Object value) {
        if (value instanceof OffsetDateTime o) return o;
        if (value instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        if (value instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return value == null ? null : OffsetDateTime.parse(value.toString());
    }

    private record Names(Map<UUID, String> categories, Map<UUID, String> branches, Map<UUID, Integer> lives) {
    }

    private Names names(List<Asset> assets) {
        Set<UUID> categoryIds = new HashSet<>();
        Set<UUID> branchIds = new HashSet<>();
        for (Asset a : assets) {
            categoryIds.add(a.getCategoryId());
            branchIds.add(a.getBranchId());
        }
        Map<UUID, String> c = new HashMap<>();
        Map<UUID, String> b = new HashMap<>();
        Map<UUID, Integer> lives = new HashMap<>();
        if (!categoryIds.isEmpty()) {
            AssetCategory.query(cs.getEm()).whereIn(AssetCategory._id, categoryIds).list().forEach(x -> {
                c.put(x.getId(), x.getName());
                if (x.getUsefulLifeMonths() != null) lives.put(x.getId(), x.getUsefulLifeMonths());
            });
            Branch.query(cs.getEm()).whereIn(Branch._id, branchIds).list().forEach(x -> b.put(x.getId(), x.getName()));
        }
        return new Names(c, b, lives);
    }

    private static AssetView view(Asset a, Names names) {
        return new AssetView(a.getId(), a.getSectorCode(), a.getCategoryId(), names.categories().get(a.getCategoryId()), a.getBranchId(),
                names.branches().get(a.getBranchId()), a.getLocationId(), a.getCustodianMembershipId(), a.getCode(), a.getTagCode(), a.getName(),
                a.getDescription(), a.getStatus(), a.getAcquiredCondition(), a.getCurrentCondition(), a.getAcquisitionDate(),
                a.getAcquisitionCost(), a.getCurrency(), a.getSupplier(), a.getInvoiceNumber(), a.getInServiceDate(),
                a.getUsefulLifeMonths(), AssetRules.ageBand(a.getInServiceDate() != null ? a.getInServiceDate() : a.getAcquisitionDate(),
                        a.getUsefulLifeMonths() != null ? a.getUsefulLifeMonths() : names.lives().get(a.getCategoryId()),
                        com.pointregister.utils.AppTime.today()),
                a.getAcquisitionType(),
                JSON.readTree(a.getAttributes() == null ? "{}" : a.getAttributes()), a.getCreatedAt(), a.getUpdatedAt(), a.getVersion(),
                a.isSyncReview());
    }
}
