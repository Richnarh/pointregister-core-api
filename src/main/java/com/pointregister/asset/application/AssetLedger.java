package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.MemberService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.location.application.LocationService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.DeviceContext;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The one way other modules change an asset's place, holder, status or condition, and write to its ledger. Every
 * change locks the asset's row, checks the status transition ({@link AssetRules#TRANSITIONS}) and appends its event in
 * the caller's transaction, so the asset and its history never disagree. Holds ({@link AssetHold}) are checked with
 * {@link #requireFree}; the caller decides which hold of its own to ignore.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
public class AssetLedger {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CrudService cs;
    private final AccessService access;
    private final LocationService locations;
    private final MemberService members;
    private final List<AssetHold> holds;
    private final AssetCodeService codes;
    private final org.springframework.beans.factory.ObjectProvider<com.pointregister.billing.application.BillingGuard> billing;

    public AssetLedger(CrudService cs, AccessService access, LocationService locations, MemberService members,
                       List<AssetHold> holds, AssetCodeService codes,
                       org.springframework.beans.factory.ObjectProvider<com.pointregister.billing.application.BillingGuard> billing) {
        this.codes = codes;
        this.billing = billing;
        this.cs = cs;
        this.access = access;
        this.locations = locations;
        this.members = members;
        this.holds = List.copyOf(holds);
    }

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    /** What other modules see of an asset. */
    public record AssetRef(UUID id, String sectorCode, UUID categoryId, UUID branchId, UUID locationId,
                           UUID custodianMembershipId, String code, String name, Asset.Status status,
                           Asset.Condition currentCondition, BigDecimal acquisitionCost, String currency, long version) {
    }

    /**
     * A change of an asset. Null values are left as they are; {@code clearLocation} and {@code clearCustodian} empty
     * them. A new branch without a location clears the location (a room belongs to one branch).
     */
    public record Change(UUID branchId, UUID locationId, boolean clearLocation, UUID custodianMembershipId,
                         boolean clearCustodian, Asset.Status status, Asset.Condition condition) {
        public static Change none() {
            return new Change(null, null, false, null, false, null, null);
        }

        public Change withStatus(Asset.Status s) {
            return new Change(branchId, locationId, clearLocation, custodianMembershipId, clearCustodian, s, condition);
        }

        public Change withCondition(Asset.Condition c) {
            return new Change(branchId, locationId, clearLocation, custodianMembershipId, clearCustodian, status, c);
        }

        public Change withPlace(UUID branch, UUID location) {
            return new Change(branch, location, location == null, custodianMembershipId, clearCustodian, status, condition);
        }

        public Change withCustodian(UUID membershipId) {
            return new Change(branchId, locationId, clearLocation, membershipId, membershipId == null, status, condition);
        }
    }

    // ---- reading

    /** The asset, if it exists and its branch and sector are within reach; 404 {@code ASSET_NOT_FOUND} otherwise. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true, noRollbackFor = ApiError.class)
    public AssetRef reachable(UUID id) {
        return ref(reachableEntity(id));
    }

    /** These assets, in the order asked, each reachable as above; 404 {@code ASSET_NOT_FOUND} when any one is not. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true, noRollbackFor = ApiError.class)
    public List<AssetRef> reachable(Collection<UUID> ids) {
        List<AssetRef> out = new ArrayList<>();
        for (UUID id : new LinkedHashSet<>(ids)) out.add(reachable(id));
        return out;
    }

    /**
     * The asset, reachable as {@link #reachable(UUID)}, with its row locked until the transaction ends, and the version
     * the caller read checked (400 {@code VERSION_REQUIRED}, 409 {@code VERSION_CONFLICT}). Checks made after this
     * (holds, custody, status) cannot be raced by a second request on the same asset.
     */
    public AssetRef lock(UUID id, Long version) {
        AssetRef a = lockCurrent(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != a.version()) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        return a;
    }

    /**
     * The asset, reachable as {@link #reachable(UUID)}, with its row locked until the transaction ends, as it is now:
     * for steps acting on a record of their own (a booking, a disposal, a placement), whose assets the client did not
     * send a version of. 404 {@code ASSET_NOT_FOUND}.
     */
    public AssetRef lockCurrent(UUID id) {
        Asset a = reachableEntity(id);
        cs.getEm().refresh(a, LockModeType.PESSIMISTIC_WRITE);
        return ref(a);
    }

    /** The asset of the organisation, whatever the reach (for steps that cross branches, e.g. receiving); 404. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public AssetRef find(UUID id) {
        return ref(entity(id));
    }

    /**
     * The organisation's assets among these ids, whatever the reach, in one query; removed or unknown ids are left out
     * (no 404, which would spoil a read transaction).
     */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public List<AssetRef> findExisting(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return Asset.query(cs.getEm()).whereIn(Asset._id, List.copyOf(new LinkedHashSet<>(ids)))
                .andWhereIsNull(Asset._deletedAt).list().stream().map(AssetLedger::ref).toList();
    }

    // ---- holds

    /**
     * 409 {@code ASSET_HELD} when anything holds one of these assets against the purpose; the holds are listed in
     * {@code data}. A hold of {@code exceptKind}/{@code exceptRef} (the caller's own record) is ignored.
     */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public void requireFree(Collection<UUID> assetIds, AssetHold.Purpose purpose, String exceptKind, UUID exceptRef) {
        List<AssetHold.Held> found = holdsOf(assetIds, purpose).stream()
                .filter(h -> !(Objects.equals(h.kind(), exceptKind) && Objects.equals(h.refId(), exceptRef)))
                .toList();
        if (found.isEmpty()) return;
        AssetHold.Held first = found.getFirst();
        String what = first.kind().toLowerCase(Locale.ROOT).replace('_', ' ');
        boolean oneKind = found.stream().allMatch(h -> Objects.equals(h.kind(), first.kind()));
        long n = found.stream().map(AssetHold.Held::assetId).distinct().count();
        String assets = n == 1 ? "This asset is" : n + " of these assets are";
        String message = found.size() == 1 && first.message() != null ? first.message()
                : found.size() == 1
                ? "This asset is held by " + what + (first.reference() == null ? "" : " " + first.reference()) + " until it closes."
                // several holds of one kind (a donor's approval, a data wipe ...): say which, with the first one's own words
                : oneKind ? assets + " held by " + what + (first.message() != null ? ", for example: " + first.message() : ".")
                : assets + " held by open movements, stock-takes or exits.";
        List<Map<String, Object>> data = found.stream().map(h -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("assetId", h.assetId());
            m.put("kind", h.kind());
            m.put("refId", h.refId());
            m.put("reference", h.reference());
            return m;
        }).toList();
        throw new ApiError(HttpStatus.CONFLICT, message, "ASSET_HELD", data);
    }

    /** Every hold on these assets that blocks the purpose. */
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public List<AssetHold.Held> holdsOf(Collection<UUID> assetIds, AssetHold.Purpose purpose) {
        if (assetIds == null || assetIds.isEmpty()) return List.of();
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(assetIds));
        List<AssetHold.Held> out = new ArrayList<>();
        for (AssetHold h : holds) out.addAll(h.holds(ids, purpose));
        return out;
    }

    // ---- writing

    /**
     * Applies the change to the asset and appends an event of {@code type}. The event's data is {@code data} plus
     * {@code changes}: {@code {"field": [old, new]}} for what changed. The asset must not be disposed of (409
     * {@code ASSET_DISPOSED}) unless the change disposes of it; the status move must be allowed (409
     * {@code STATUS_TRANSITION_NOT_ALLOWED}); a new branch must exist and be open (404 {@code BRANCH_NOT_FOUND}, 409
     * {@code BRANCH_CLOSED}); a location must be open and of the asset's (new) branch (400
     * {@code LOCATION_BRANCH_MISMATCH}, 409 {@code LOCATION_CLOSED}); a custodian must be an active member (400
     * {@code CUSTODIAN_INACTIVE}). No reach or hold check: the caller has done those. Returns the event's id.
     */
    public UUID apply(UUID assetId, AssetEventType type, Change change, Map<String, ?> data) {
        Asset a = cs.getEm().find(Asset.class, assetId, LockModeType.PESSIMISTIC_WRITE);
        if (a == null || a.getDeletedAt() != null) throw notFound();
        Change c = change == null ? Change.none() : change;
        if (AssetRules.gone(a.getStatus())) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset has left the organisation and can no longer be changed.", "ASSET_DISPOSED");
        }
        // a read-only sector (its subscription ended or unpaid) takes no changes: 402 SECTOR_READ_ONLY
        billing.ifAvailable(b -> b.requireWritable(a.getOrganisationId(), a.getSectorCode()));
        Map<String, Object> before = AssetService.snapshot(a);

        if (c.branchId() != null && !c.branchId().equals(a.getBranchId())) {
            Branch branch = cs.findById(Branch.class, c.branchId()).orElse(null);
            if (branch == null || branch.getDeletedAt() != null) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
            }
            if (!branch.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This branch is closed.", "BRANCH_CLOSED");
            a.setBranchId(branch.getId());
            if (c.locationId() == null) a.setLocationId(null);
        }
        if (c.clearLocation()) a.setLocationId(null);
        if (c.locationId() != null) {
            LocationService.LocationRef ref = locations.requireUnderBranch(c.locationId(), a.getBranchId());
            if (!ref.active()) throw new ApiError(HttpStatus.CONFLICT, "This location is closed.", "LOCATION_CLOSED");
            a.setLocationId(ref.id());
        }
        if (c.clearCustodian()) a.setCustodianMembershipId(null);
        if (c.custodianMembershipId() != null) {
            var member = members.get(c.custodianMembershipId());
            if (!"ACTIVE".equals(member.status())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The custodian must be an active member.", "CUSTODIAN_INACTIVE");
            }
            a.setCustodianMembershipId(member.id());
        }
        if (c.status() != null) {
            AssetRules.requireTransition(a.getStatus(), c.status());
            a.setStatus(c.status());
            // a disposed asset's code is retired, never handed out again
            if (AssetRules.gone(c.status())) codes.retire(a.getId());
        }
        if (c.condition() != null) a.setCurrentCondition(c.condition());

        Map<String, List<Object>> changes = AssetRules.diff(before, AssetService.snapshot(a));
        if (!changes.isEmpty()) {
            cs.save(a);
            cs.flush();
        }
        Map<String, Object> eventData = new LinkedHashMap<>();
        if (data != null) eventData.putAll(data);
        if (!changes.isEmpty()) eventData.put("changes", changes);
        return append(a, type.name(), eventData);
    }

    /** Appends an event that changes nothing on the asset itself (e.g. a damage report). 409 {@code ASSET_DISPOSED}. */
    public UUID record(UUID assetId, AssetEventType type, Map<String, ?> data) {
        Asset a = entity(assetId);
        if (AssetRules.gone(a.getStatus()) && type != AssetEventType.DISPOSED && type != AssetEventType.TRANSFERRED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset has left the organisation and can no longer be changed.", "ASSET_DISPOSED");
        }
        return append(a, type.name(), data == null ? Map.of() : data);
    }

    // ---- the event writer (also used by AssetService)

    /**
     * Appends one event to the asset's ledger, numbered after its last one, and returns its id. The event keeps the
     * asset's version after the change ({@code asset_version}), so an offline edit can tell what changed since it read.
     * Applied from a device ({@link DeviceContext}), the device, when it happened there ({@code occurredAt}) and its
     * position go in the data; the event's own time stays the server's, as "as at" inventory replays events by it.
     */
    UUID append(Asset a, String type, Map<String, ?> data) {
        // the asset's row lock orders its events: two writers at once would otherwise both take the next number
        Long assetVersion = cs.sql("SELECT version FROM asset WHERE id = :asset FOR UPDATE").param("asset", a.getId()).scalar(Long.class);
        Integer last = cs.sql("SELECT max(seq) FROM asset_event WHERE asset_id = :asset").param("asset", a.getId()).scalar(Integer.class);
        boolean support = RequestContext.find().map(RequestContext::isSupport).orElse(false);
        boolean signedIn = RequestContext.find().isPresent();
        OffsetDateTime now = AppTime.now();
        // the device and its position, on the device's own organisation's events only
        DeviceContext device = DeviceContext.current().filter(d -> d.recordedBy(a.getOrganisationId())).orElse(null);
        Map<String, Object> stored = new LinkedHashMap<>(data);
        if (device != null) stored.put("device", device.describe());
        UUID id = JavaUtils.genId();
        cs.sql("""
                        INSERT INTO asset_event (id, organisation_id, asset_id, seq, event_type, occurred_at, actor_type, actor_id,
                                                 actor_email, data, asset_version, created_at, created_by)
                        VALUES (:id, :org, :asset, :seq, :type, :occurred, :actorType, CAST(:actorId AS uuid), :email,
                                CAST(:data AS jsonb), :assetVersion, :at, :email)""")
                .param("id", id)
                .param("org", a.getOrganisationId())
                .param("asset", a.getId())
                .param("seq", AssetRules.nextSeq(last))
                .param("type", type)
                .param("occurred", now)
                .param("assetVersion", assetVersion)
                .param("at", now)
                .param("actorType", !signedIn ? "SYSTEM" : support ? "PLATFORM_ADMIN" : "USER")
                .param("actorId", !signedIn || support ? null : CurrentUser.id().toString())
                .param("email", Auditor.current())
                .param("data", JSON.writeValueAsString(stored))
                .update();
        announce(a, type, data, id, assetVersion);
        return id;
    }

    /** Ledger data keys that name what caused the event, copied into a webhook's snapshot. */
    private static final List<String> CAUSES = List.of("movementId", "movementNumber", "exitId", "disposalId", "transferId",
            "workOrderId", "stocktakeId", "custodyId", "requestId", "number", "importRow", "reason");

    /**
     * Raises the webhook events of a ledger event (asset.created, updated, moved, transferred, disposed), for the endpoints of the
     * organisation that want them, in the caller's transaction. The data is a snapshot of the asset as it now is (ids
     * and names of its category, branch, location and holder, its status) and what caused the change. Also used by
     * the import, which writes its events itself.
     */
    void announce(Asset a, String type, Map<String, ?> data, UUID eventId, Long assetVersion) {
        if (webhooks == null) return;
        Map<?, ?> diff = changesOf(type, data);
        java.util.Set<String> changed = diff == null ? java.util.Set.of()
                : diff.keySet().stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
        Map<String, Object> snapshot = null;
        for (String event : com.pointregister.webhook.application.WebhookRules.eventsOf(type, changed)) {
            if (!webhooks.wants(a.getOrganisationId(), event)) continue;
            if (snapshot == null) snapshot = snapshot(a, type, data, eventId, assetVersion);
            webhooks.publish(a.getOrganisationId(), event, a.getBranchId(), a.getSectorCode(), snapshot);
        }
    }

    private Map<String, Object> snapshot(Asset a, String type, Map<String, ?> data, UUID eventId, Long assetVersion) {
        var names = cs.sql("""
                        SELECT (SELECT c.name FROM asset_category c WHERE c.id = :category) AS category,
                               (SELECT b.name FROM branch b WHERE b.id = :branch) AS branch,
                               (SELECT l.name FROM location l WHERE l.id = :location) AS location,
                               (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = :holder) AS holder""")
                .param("category", a.getCategoryId()).param("branch", a.getBranchId()).param("location", a.getLocationId())
                .param("holder", a.getCustodianMembershipId()).rows().getFirst();
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("id", a.getId());
        asset.put("code", a.getCode());
        asset.put("name", a.getName());
        asset.put("status", a.getStatus() == null ? null : a.getStatus().name());
        asset.put("sectorCode", a.getSectorCode());
        asset.put("categoryId", a.getCategoryId());
        asset.put("categoryName", names.getString("category"));
        asset.put("branchId", a.getBranchId());
        asset.put("branchName", names.getString("branch"));
        asset.put("locationId", a.getLocationId());
        asset.put("locationName", names.getString("location"));
        asset.put("holderMembershipId", a.getCustodianMembershipId());
        asset.put("holderName", names.getString("holder"));
        // the asset's version after this change: a receiver ignores an asset event older than one it has applied
        asset.put("version", assetVersion != null ? assetVersion : a.getVersion());
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("ledgerEventId", eventId);
        cause.put("ledgerEventType", type);
        if (data != null) {
            for (String k : CAUSES) {
                if (data.get(k) != null) cause.put(k, data.get(k));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset", asset);
        out.put("cause", cause);
        Map<?, ?> diff = changesOf(type, data);
        if (diff != null) out.put("changes", diff);
        return out;
    }

    /** The event's {@code {field: [old, new]}}: under "changes", or the data itself for the form's UPDATED. */
    private static Map<?, ?> changesOf(String type, Map<String, ?> data) {
        if (data == null) return null;
        if (data.get("changes") instanceof Map<?, ?> m) return m;
        return "UPDATED".equals(type) ? data : null;
    }

    // ---- helpers

    private Asset entity(UUID id) {
        Asset a = id == null ? null : Asset.query(cs.getEm()).where(Asset._id, id).andWhereIsNull(Asset._deletedAt).execute();
        if (a == null) throw notFound();
        return a;
    }

    private Asset reachableEntity(UUID id) {
        Asset a = entity(id);
        if (!access.sectorScope().reaches(a.getSectorCode())) throw notFound();
        Branch branch = cs.findById(Branch.class, a.getBranchId()).orElse(null);
        if (branch == null || !access.scope().reaches(branch.getPath())) throw notFound();
        return a;
    }

    static AssetRef ref(Asset a) {
        return new AssetRef(a.getId(), a.getSectorCode(), a.getCategoryId(), a.getBranchId(), a.getLocationId(),
                a.getCustodianMembershipId(), a.getCode(), a.getName(), a.getStatus(), a.getCurrentCondition(),
                a.getAcquisitionCost(), a.getCurrency(), a.getVersion());
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
    }
}
