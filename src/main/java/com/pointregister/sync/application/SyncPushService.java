package com.pointregister.sync.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.application.EvidenceService;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.movement.application.MovementService;
import com.pointregister.stocktake.application.StocktakeService;
import com.pointregister.stocktake.domain.StocktakeScan;
import com.pointregister.sync.domain.Device;
import com.pointregister.sync.domain.SyncConflict;
import com.pointregister.transfer.application.TransferHandoverService;
import com.pointregister.transfer.application.TransferReceiving;
import com.pointregister.transfer.application.TransferService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.DeviceContext;
import com.pointregister.utils.JavaUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;

/**
 * {@code POST /sync/push}: actions recorded offline, applied in the order sent, each in a transaction of its own and
 * through the same application services as the web (permissions, branch reach, status and evidence rules are the
 * web's). Each action is kept by its idempotency key: sent again, an applied action answers {@code duplicate}; a
 * rejected one is tried again. Creates and scans never conflict; an edit of fields that also changed on the server
 * since the device read the asset keeps the server's values and opens a {@link SyncConflict} per field.
 */
@Service
public class SyncPushService {
    private static final Logger log = LoggerFactory.getLogger(SyncPushService.class);
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9._:\\-]{8,128}$");

    public enum Type {
        ASSET_CREATE, ASSET_UPDATE, EVIDENCE_ATTACH, STOCKTAKE_SCAN, MOVEMENT_DISPATCH_SCAN, MOVEMENT_RECEIVE_SCAN,
        TRANSFER_DISPATCH_SCAN, TRANSFER_RECEIVE_SCAN, CONDITION_REPORT,
        // Phase 6: maintenance
        FAULT_REPORT, METER_READING, WORK_ORDER_START, WORK_ORDER_TASKS, WORK_ORDER_COMPLETE, PART_ISSUE,
        // Phase 9 blocks: inspections, site audits and counts of biological groups
        INSPECTION_START, INSPECTION_ANSWERS, INSPECTION_COMPLETE, SITE_AUDIT, BIOLOGICAL_COUNT
    }

    public record Gps(Double lat, Double lng, Double accuracy) {
    }

    /** {@code entityId}: the asset (a new one's id, made on the device), the stock-take or the movement acted on. */
    public record Action(String type, String idempotencyKey, UUID entityId, Long baseVersion, JsonNode data,
                         OffsetDateTime occurredAt, Gps gps) {
    }

    public record Push(List<Action> actions) {
    }

    /** {@code result}: applied, duplicate, conflict or rejected. {@code data}: what the action produced, or the error's details. */
    public record ActionResult(String idempotencyKey, String type, UUID entityId, String result, Long version, String errorCode,
                               String message, List<UUID> conflictIds, Object data) {
    }

    public record PushResult(List<ActionResult> results, Map<String, Long> counts) {
    }

    private record Outcome(String result, Long version, List<UUID> conflictIds, Object data) {
        static Outcome applied(Long version, Object data) {
            return new Outcome("applied", version, List.of(), data);
        }
    }

    private final CrudService cs;
    private final AccessService access;
    private final DeviceService devices;
    private final AssetService assets;
    private final EvidenceService evidence;
    private final ConditionService condition;
    private final StocktakeService stocktakes;
    private final MovementService movements;
    private final TransferService transfers;
    private final TransferHandoverService handover;
    private final TransferReceiving receiving;
    private final TransactionTemplate tx;
    private final com.pointregister.maintenance.application.FaultRequestService faults;
    private final com.pointregister.maintenance.application.MeterReadingService meters;
    private final com.pointregister.maintenance.application.WorkOrderService workOrders;
    private final com.pointregister.maintenance.application.WorkOrderCostService costs;
    private final com.pointregister.geo.application.GeoService geo;
    private final com.pointregister.inspection.application.InspectionService inspections;
    private final com.pointregister.site.application.SiteService sites;
    private final com.pointregister.biological.application.BiologicalService biological;

    public SyncPushService(CrudService cs, AccessService access, DeviceService devices, AssetService assets, EvidenceService evidence,
                           ConditionService condition, StocktakeService stocktakes, MovementService movements,
                           TransferService transfers, TransferHandoverService handover, TransferReceiving receiving,
                           com.pointregister.maintenance.application.FaultRequestService faults,
                           com.pointregister.maintenance.application.MeterReadingService meters,
                           com.pointregister.maintenance.application.WorkOrderService workOrders,
                           com.pointregister.maintenance.application.WorkOrderCostService costs,
                           com.pointregister.geo.application.GeoService geo,
                           com.pointregister.inspection.application.InspectionService inspections,
                           com.pointregister.site.application.SiteService sites,
                           com.pointregister.biological.application.BiologicalService biological,
                           PlatformTransactionManager tm) {
        this.geo = geo;
        this.inspections = inspections;
        this.sites = sites;
        this.biological = biological;
        this.faults = faults;
        this.meters = meters;
        this.workOrders = workOrders;
        this.costs = costs;
        this.receiving = receiving;
        this.transfers = transfers;
        this.handover = handover;
        this.cs = cs;
        this.access = access;
        this.devices = devices;
        this.assets = assets;
        this.evidence = evidence;
        this.condition = condition;
        this.stocktakes = stocktakes;
        this.movements = movements;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 400 {@code ACTIONS_REQUIRED}, {@code TOO_MANY_ACTIONS}; 401 {@code DEVICE_UNKNOWN}, {@code DEVICE_REVOKED}. */
    public PushResult push(UUID deviceId, Push in, String appVersion) {
        List<Action> actions = in == null || in.actions() == null ? List.of() : in.actions();
        if (actions.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send at least one action.", "ACTIONS_REQUIRED");
        if (actions.size() > SyncRules.MAX_ACTIONS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + SyncRules.MAX_ACTIONS + " actions at a time.", "TOO_MANY_ACTIONS");
        }
        UUID device = tx.execute(s -> {
            Device d = devices.own(deviceId);
            devices.seen(d, appVersion);
            return d.getId();
        });
        List<ActionResult> results = new ArrayList<>();
        Map<String, Long> counts = new TreeMap<>();
        for (Action a : actions) {
            ActionResult r = one(device, a);
            results.add(r);
            counts.merge(r.result(), 1L, Long::sum);
        }
        return new PushResult(results, counts);
    }

    private ActionResult one(UUID deviceId, Action a) {
        if (a == null || a.idempotencyKey() == null || !KEY.matcher(a.idempotencyKey()).matches()) {
            return new ActionResult(a == null ? null : a.idempotencyKey(), a == null ? null : a.type(), a == null ? null : a.entityId(),
                    "rejected", null, "IDEMPOTENCY_KEY_INVALID", "Each action needs an idempotency key of 8 to 128 letters, digits or . _ : -",
                    List.of(), null);
        }
        // the receipt of a transfer runs in transactions of its own (receipt and completion across both organisations)
        if (Type.TRANSFER_RECEIVE_SCAN.name().equalsIgnoreCase(a.type() == null ? "" : a.type().trim())) {
            return receiveTransfer(deviceId, a);
        }
        try {
            return tx.execute(s -> apply(deviceId, a));
        } catch (ApiError e) {
            return rejected(deviceId, a, e.getDetails(), e.getMessage(), e.getData());
        } catch (RuntimeException e) {
            log.error("Sync action {} {} failed", a.type(), a.idempotencyKey(), e);
            return rejected(deviceId, a, "ACTION_FAILED", "This action could not be applied. Try again later.", null);
        }
    }

    /**
     * What claiming a key found: the earlier result when it was applied, or an earlier try still pending ({@code since}:
     * when it was claimed) — running now, or cut short.
     */
    private record Claim(ActionResult duplicate, boolean pending, OffsetDateTime since) {
    }

    /**
     * Claims the action's key, as {@code result} ({@code error} with it); a second push of the key waits here until the
     * first commits or rolls back. A key already applied answers its earlier result as a duplicate.
     */
    private Claim claim(UUID deviceId, Action a, Type type, String result, String error) {
        int claimed = cs.sql("""
                        INSERT INTO sync_action (id, organisation_id, device_id, membership_id, idempotency_key, action_type, entity_id,
                                                 occurred_at, result, error_code, created_at, created_by)
                        VALUES (:id, :org, :device, :member, :key, :type, :entity, :occurred, :result, :error, now(), :by)
                        ON CONFLICT (device_id, idempotency_key) DO NOTHING""")
                .param("id", JavaUtils.genId())
                .param("org", CurrentUser.organisationId())
                .param("device", deviceId)
                .param("member", CurrentUser.membershipId())
                .param("key", a.idempotencyKey())
                .param("type", type.name())
                .param("entity", a.entityId())
                .param("occurred", a.occurredAt())
                .param("result", result)
                .param("error", error)
                .param("by", Auditor.current())
                .update();
        if (claimed == 1) return new Claim(null, false, null);
        var before = cs.sql("SELECT result, new_version, error_code, COALESCE(updated_at, created_at) AS since FROM sync_action "
                        + "WHERE device_id = :device AND idempotency_key = :key FOR UPDATE")
                .param("device", deviceId)
                .param("key", a.idempotencyKey())
                .first(r -> new Object[]{r.getString("result"), r.getLong("new_version"), r.getString("error_code"),
                        r.getOffsetDateTime("since")});
        if (before.isPresent() && !"REJECTED".equals(before.get()[0])) {
            return new Claim(new ActionResult(a.idempotencyKey(), type.name(), a.entityId(), "duplicate", (Long) before.get()[1], null,
                    "Already applied.", List.of(), null), false, null);
        }
        boolean pending = before.isPresent() && PENDING.equals(before.get()[2]);
        return new Claim(null, pending, pending ? (OffsetDateTime) before.get()[3] : null);
    }

    /** How long a claimed receipt counts as still running; after it, a try was cut short and may be tried again. */
    static final java.time.Duration RECEIPT_RUNNING = java.time.Duration.ofMinutes(5);

    /** The error code of a receipt claimed but not yet answered (the device's connection may drop meanwhile). */
    static final String PENDING = "PENDING";

    private ActionResult apply(UUID deviceId, Action a) {
        Type type = type(a.type());
        Claim claim = claim(deviceId, a, type, "APPLIED", null);
        if (claim.duplicate() != null) return claim.duplicate();
        OffsetDateTime occurred = SyncRules.occurredAt(a.occurredAt(), AppTime.now());
        Gps gps = a.gps() == null ? new Gps(null, null, null) : a.gps();
        DeviceContext context = new DeviceContext(CurrentUser.organisationId(), deviceId, a.idempotencyKey(), occurred, gps.lat(),
                gps.lng(), gps.accuracy());
        Device device = devices.own(deviceId);
        Outcome o = context.run(() -> handle(device, type, a, occurred, gps));
        recordDone(deviceId, a, o, occurred);
        return new ActionResult(a.idempotencyKey(), type.name(), a.entityId(), o.result(), o.version(), null, null,
                o.conflictIds(), o.data());
    }

    private void recordDone(UUID deviceId, Action a, Outcome o, OffsetDateTime occurred) {
        cs.sql("""
                        UPDATE sync_action SET result = :result, occurred_at = :occurred, new_version = :version, error_code = NULL,
                               message = NULL, held = false, payload = NULL, entity_id = :entity, updated_at = now(), updated_by = :by,
                               version = version + 1
                        WHERE device_id = :device AND idempotency_key = :key""")
                .param("result", o.result().equals("conflict") ? "CONFLICT" : "APPLIED")
                .param("occurred", occurred)
                .param("version", o.version())
                .param("entity", a.entityId())
                .param("by", Auditor.current())
                .param("device", deviceId)
                .param("key", a.idempotencyKey())
                .update();
    }

    /**
     * {@code TRANSFER_RECEIVE_SCAN}: the receiver's scan in. The transfer's receipt runs in transactions of its own (its
     * completion crosses both organisations), so the key is claimed first and committed as pending, the receipt runs
     * outside any transaction of this push, and the result is recorded after.
     * <ul>
     *   <li>The same key pushed again while its receipt runs answers rejected {@code ACTION_IN_PROGRESS} (try again).</li>
     *   <li>A try cut short (pending longer than {@link #RECEIPT_RUNNING}) is checked against the transfer: when every line
     *   already holds the outcome sent (or the transfer is complete), the receipt got through and answers {@code duplicate};
     *   otherwise it runs again.</li>
     * </ul>
     */
    private ActionResult receiveTransfer(UUID deviceId, Action a) {
        Claim claim;
        try {
            claim = tx.execute(s -> {
                Claim c = claim(deviceId, a, Type.TRANSFER_RECEIVE_SCAN, "REJECTED", PENDING);
                if (c.pending() && c.since() != null && c.since().isBefore(AppTime.now().minus(RECEIPT_RUNNING))) {
                    // taking over a try that was cut short: running again from now
                    cs.sql("UPDATE sync_action SET updated_at = now() WHERE device_id = :device AND idempotency_key = :key")
                            .param("device", deviceId)
                            .param("key", a.idempotencyKey())
                            .update();
                }
                return c;
            });
        } catch (RuntimeException e) {
            log.error("Sync action {} {} failed", a.type(), a.idempotencyKey(), e);
            return rejected(deviceId, a, "ACTION_FAILED", "This action could not be applied. Try again later.", null);
        }
        if (claim.duplicate() != null) return claim.duplicate();
        if (claim.pending() && claim.since() != null && !claim.since().isBefore(AppTime.now().minus(RECEIPT_RUNNING))) {
            // not recorded: the try still running records its own result
            return new ActionResult(a.idempotencyKey(), a.type(), a.entityId(), "rejected", null, "ACTION_IN_PROGRESS",
                    "This scan is still being applied. Send it again shortly.", List.of(), null);
        }
        OffsetDateTime occurred;
        try {
            occurred = SyncRules.occurredAt(a.occurredAt(), AppTime.now());
        } catch (ApiError e) {
            return rejected(deviceId, a, e.getDetails(), e.getMessage(), e.getData());
        }
        try {
            require("TRANSFER_RECEIVE");
            UUID id = entity(a);
            Gps gps = a.gps() == null ? new Gps(null, null, null) : a.gps();
            tx.execute(s -> devices.own(deviceId));
            ObjectNode data = object(a.data());
            data.put("version", transfers.get(id).version());
            if (!data.has("latitude") && gps.lat() != null) data.put("latitude", gps.lat());
            if (!data.has("longitude") && gps.lng() != null) data.put("longitude", gps.lng());
            TransferHandoverService.Receipt receipt = read(data, TransferHandoverService.Receipt.class);
            if (claim.pending() && alreadyReceived(id, receipt)) {
                tx.executeWithoutResult(s -> recordDone(deviceId, a, Outcome.applied(null, null), occurred));
                return new ActionResult(a.idempotencyKey(), a.type(), a.entityId(), "duplicate", null, null, "Already applied.",
                        List.of(), null);
            }
            DeviceContext context = new DeviceContext(CurrentUser.organisationId(), deviceId, a.idempotencyKey(), occurred, gps.lat(),
                    gps.lng(), gps.accuracy());
            TransferService.TransferView v = context.run(() -> handover.receive(id, receipt));
            Outcome o = Outcome.applied(v.version(), Map.of("status", v.status().name()));
            tx.executeWithoutResult(s -> recordDone(deviceId, a, o, occurred));
            return new ActionResult(a.idempotencyKey(), a.type(), a.entityId(), "applied", v.version(), null, null, List.of(), o.data());
        } catch (ApiError e) {
            return rejected(deviceId, a, e.getDetails(), e.getMessage(), e.getData());
        } catch (RuntimeException e) {
            log.error("Sync action {} {} failed", a.type(), a.idempotencyKey(), e);
            return rejected(deviceId, a, "ACTION_FAILED", "This action could not be applied. Try again later.", null);
        }
    }

    /**
     * Whether the transfer already holds this receipt: complete, or every line's item (by id, or by the sender's code or
     * tag as printed) with the outcome the line sends. A line of an item not found, or with another outcome, means the
     * receipt did not get through.
     */
    private boolean alreadyReceived(UUID transferId, TransferHandoverService.Receipt receipt) {
        TransferReceiving.Preview preview = receiving.preview(transferId);
        if (preview.transfer().status() == com.pointregister.transfer.domain.OrgTransfer.Status.COMPLETED) return true;
        List<TransferHandoverService.ReceiptLine> lines = receipt.items() == null ? List.of() : receipt.items();
        if (lines.isEmpty()) return false;
        return SyncRules.allReceived(lines.stream().map(l -> new SyncRules.Line(l.itemId(), l.code(),
                        (l.outcome() == null ? TransferHandoverService.Outcome.RECEIVED : l.outcome()).name())).toList(),
                preview.items().stream().map(i -> new SyncRules.Held(i.id(), text(i.snapshot(), "externalCode"),
                        text(i.snapshot(), "externalTagCode"), i.status() == null ? null : i.status().name())).toList());
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    /** Records a rejected action (kept for review when its typed code is in use), in a transaction of its own. */
    private ActionResult rejected(UUID deviceId, Action a, String code, String message, Object data) {
        boolean held = "CODE_IN_USE".equals(code);
        try {
            tx.executeWithoutResult(s -> cs.sql("""
                            INSERT INTO sync_action (id, organisation_id, device_id, membership_id, idempotency_key, action_type, entity_id,
                                                     occurred_at, result, error_code, message, held, payload, created_at, created_by)
                            VALUES (:id, :org, :device, :member, :key, :type, :entity, :occurred, 'REJECTED', :code, :message, :held,
                                    CAST(:payload AS jsonb), now(), :by)
                            ON CONFLICT (device_id, idempotency_key) DO UPDATE
                                SET error_code = EXCLUDED.error_code, message = EXCLUDED.message, held = EXCLUDED.held,
                                    payload = EXCLUDED.payload, updated_at = now(), updated_by = EXCLUDED.created_by,
                                    version = sync_action.version + 1
                                WHERE sync_action.result = 'REJECTED'""")
                    .param("id", JavaUtils.genId())
                    .param("org", CurrentUser.organisationId())
                    .param("device", deviceId)
                    .param("member", CurrentUser.membershipId())
                    .param("key", a.idempotencyKey())
                    .param("type", a.type() == null ? "UNKNOWN" : a.type().length() > 40 ? a.type().substring(0, 40) : a.type())
                    .param("entity", a.entityId())
                    .param("occurred", a.occurredAt())
                    .param("code", code)
                    .param("message", message)
                    .param("held", held)
                    .param("payload", held ? JSON.writeValueAsString(a) : null)
                    .param("by", Auditor.current())
                    .update());
        } catch (RuntimeException e) {
            log.warn("Could not record the rejected sync action {}", a.idempotencyKey(), e);
        }
        return new ActionResult(a.idempotencyKey(), a.type(), a.entityId(), "rejected", null, code, message, List.of(), data);
    }

    // ---- the actions

    private Outcome handle(Device device, Type type, Action a, OffsetDateTime occurred, Gps gps) {
        return switch (type) {
            case ASSET_CREATE -> createAsset(device, a);
            case ASSET_UPDATE -> updateAsset(device, a);
            case EVIDENCE_ATTACH -> attach(a);
            case STOCKTAKE_SCAN -> scan(a, occurred, gps);
            case MOVEMENT_DISPATCH_SCAN -> dispatch(a, gps);
            case MOVEMENT_RECEIVE_SCAN -> receive(a, gps);
            case CONDITION_REPORT -> report(a);
            case TRANSFER_DISPATCH_SCAN -> dispatchTransfer(a, gps);
            case FAULT_REPORT -> reportFault(a);
            case METER_READING -> meterReading(a, occurred);
            case WORK_ORDER_START, WORK_ORDER_TASKS, WORK_ORDER_COMPLETE, PART_ISSUE -> work(type, a);
            case INSPECTION_START -> startInspection(a);
            case INSPECTION_ANSWERS -> answerInspection(a);
            case INSPECTION_COMPLETE -> completeInspection(a, gps, occurred);
            case SITE_AUDIT -> auditSite(a, gps, occurred);
            case BIOLOGICAL_COUNT -> countGroup(a, occurred);
            // handled before any transaction of this push (see receiveTransfer)
            case TRANSFER_RECEIVE_SCAN -> throw new IllegalStateException("TRANSFER_RECEIVE_SCAN runs on its own");
        };
    }

    /** A new asset, with the id the device gave it; a code from one of the device's blocks is checked against the block. */
    private Outcome createAsset(Device device, Action a) {
        require("ASSET_CREATE");
        UUID id = entity(a);
        // already registered by an earlier push under another key: nothing to do
        Long existing = versionIfReachable(id);
        if (existing != null) return new Outcome("duplicate", existing, List.of(), null);
        ObjectNode data = object(a.data());
        JsonNode block = data.remove("codeBlockId");
        JsonNode code = data.get("code");
        if (block != null && !block.isNull()) {
            if (code == null || code.isNull()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the code made from the block.", "CODE_REQUIRED");
            devices.useCode(device, uuid(block.asString()), code.asString());
        }
        AssetService.NewAsset in = read(data, AssetService.NewAsset.class);
        AssetService.AssetView created;
        try {
            created = assets.create(id, in);
        } catch (ApiError e) {
            if ("ASSET_CODE_TAKEN".equals(e.getDetails())) {
                throw new ApiError(HttpStatus.CONFLICT, e.getMessage() + " The registration is held for review.", "CODE_IN_USE");
            }
            throw e;
        }
        return Outcome.applied(created.version(), Map.of("code", created.code() == null ? "" : created.code()));
    }

    /**
     * An offline edit. Fields not changed on the server since {@code baseVersion} are applied; a field changed on both
     * sides keeps the server's value and opens a conflict (none when both sides hold the same value).
     */
    private Outcome updateAsset(Device device, Action a) {
        require("ASSET_EDIT");
        UUID id = entity(a);
        if (a.baseVersion() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version the device read.", "VERSION_REQUIRED");
        AssetService.Values now = assets.values(id);
        if (a.baseVersion() > now.version()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The device's version is newer than the server's.", "VERSION_INVALID");
        }
        Map<String, JsonNode> fields = SyncRules.fields(object(a.data()));
        Set<String> overlap = a.baseVersion() == now.version() ? Set.of()
                : SyncRules.overlapping(fields.keySet(), assets.changedSince(id, a.baseVersion(), device.getId()));
        Map<String, JsonNode> apply = new LinkedHashMap<>();
        Map<String, JsonNode> clash = new LinkedHashMap<>();
        for (var e : fields.entrySet()) {
            JsonNode server = JSON.valueToTree(now.values().get(e.getKey()));
            if (!overlap.contains(e.getKey())) apply.put(e.getKey(), e.getValue());
            else if (!same(server, e.getValue())) clash.put(e.getKey(), e.getValue());
        }
        long version = now.version();
        if (!apply.isEmpty()) {
            ObjectNode change = SyncRules.change(apply, version, attributes(now.values()));
            try {
                version = assets.update(id, read(change, AssetService.AssetChange.class)).version();
            } catch (ApiError e) {
                if ("ASSET_CODE_TAKEN".equals(e.getDetails())) {
                    throw new ApiError(HttpStatus.CONFLICT, e.getMessage() + " The edit is held for review.", "CODE_IN_USE");
                }
                throw e;
            }
        }
        if (clash.isEmpty()) return Outcome.applied(version, null);
        List<UUID> conflicts = new ArrayList<>();
        for (var e : clash.entrySet()) {
            SyncConflict c = new SyncConflict();
            c.setId(JavaUtils.genId());
            c.setOrganisationId(CurrentUser.organisationId());
            c.setAssetId(id);
            c.setDeviceId(device.getId());
            c.setMembershipId(CurrentUser.membershipId());
            c.setField(e.getKey());
            c.setServerValue(JSON.writeValueAsString(JSON.valueToTree(now.values().get(e.getKey()))));
            c.setDeviceValue(JSON.writeValueAsString(e.getValue()));
            c.setBaseVersion(a.baseVersion());
            cs.save(c);
            conflicts.add(c.getId());
        }
        cs.flush();
        assets.flagForSyncReview(id, () -> true);
        return new Outcome("conflict", version, conflicts, Map.of("fields", clash.keySet()));
    }

    /** A file uploaded through the media endpoints, linked to the asset or, as evidence, to one of its events. */
    private Outcome attach(Action a) {
        require("ASSET_EDIT");
        UUID assetId = entity(a);
        ObjectNode data = object(a.data());
        UUID mediaId = uuid(text(data, "mediaId"));
        String eventId = text(data, "eventId");
        String eventType = text(data, "eventType");
        if (eventId != null || eventType != null) {
            UUID event = eventId != null ? uuid(eventId) : latestEvent(assetId, eventType);
            evidence.attach(event, mediaId);
        } else {
            JsonNode lock = data.get("lock");
            assets.attachMedia(assetId, null, mediaId, lock != null && lock.asBoolean());
        }
        return Outcome.applied(assets.values(assetId).version(), null);
    }

    /** One scan or tick into an open stock-take; the action's key is its client id. */
    private Outcome scan(Action a, OffsetDateTime occurred, Gps gps) {
        if (!access.can("STOCKTAKE_COUNT") && !access.can("STOCKTAKE_MANAGE")) throw forbidden();
        UUID stocktakeId = entity(a);
        ObjectNode data = object(a.data());
        String code = text(data, "code");
        String assetId = text(data, "assetId");
        String location = text(data, "locationId");
        String method = text(data, "method");
        // the condition seen at the count (optional): an unknown one is refused, not dropped
        String conditionName = text(data, "condition");
        com.pointregister.asset.domain.Asset.Condition condition = conditionName == null ? null
                : enumOf(com.pointregister.asset.domain.Asset.Condition.class, conditionName);
        if (conditionName != null && condition == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The condition is NEW, GOOD, FAIR, POOR or BROKEN.", "CONDITION_INVALID");
        }
        StocktakeScan.Method m = method != null ? enumOf(StocktakeScan.Method.class, method) : code != null ? StocktakeScan.Method.SCAN
                : StocktakeScan.Method.TICK;
        String clientId = a.idempotencyKey().length() <= 64 ? a.idempotencyKey() : JavaUtils.sha256(a.idempotencyKey()).substring(0, 64);
        StocktakeService.ScanResult r = stocktakes.scan(stocktakeId, new StocktakeService.ScanBatch(List.of(new StocktakeService.ScanIn(
                clientId, m, code, assetId == null ? null : uuid(assetId), location == null ? null : uuid(location), occurred, condition))));
        StocktakeService.ScanOut out = r.scans().isEmpty() ? null : r.scans().getFirst();
        // where the asset was found: its position, from the phone's
        if (out != null && out.assetId() != null) seen(out.assetId(), gps, occurred);
        return Outcome.applied(null, out);
    }

    /** Records a scanned asset's position from the phone's, when the phone sent a usable one (a bad one is ignored). */
    private void seen(UUID assetId, Gps gps, OffsetDateTime occurred) {
        if (!SyncRules.usable(gps.lat(), gps.lng(), gps.accuracy())) return;
        // as of when it was seen: a position recorded later stays
        geo.seen(assetId, java.math.BigDecimal.valueOf(gps.lat()), java.math.BigDecimal.valueOf(gps.lng()),
                gps.accuracy() == null ? null : java.math.BigDecimal.valueOf(gps.accuracy()),
                com.pointregister.geo.domain.AssetPosition.Source.SCAN, occurred);
    }

    /** The phone's position into {@code data}'s lat and lng, unless the device sent either itself. */
    private static void position(ObjectNode data, Gps gps) {
        if (data.has("lat") || data.has("lng") || !SyncRules.usable(gps.lat(), gps.lng(), gps.accuracy())) return;
        data.put("lat", gps.lat());
        data.put("lng", gps.lng());
    }

    /**
     * {@code INSPECTION_START}: an inspection begun on the device, under the id it gave it ({@code entityId}); data as the
     * web's start {templateId, assetId | locationId | featureId, contextType?, contextId?}. An id already used answers
     * duplicate.
     */
    private Outcome startInspection(Action a) {
        require("INSPECTION_PERFORM");
        UUID id = entity(a);
        Long existing = inspectionVersion(id);
        if (existing != null) return new Outcome("duplicate", existing, List.of(), null);
        // an id the member cannot see (out of reach): not theirs to begin again
        if (Boolean.TRUE.equals(cs.sql("SELECT count(*) > 0 FROM inspection WHERE id = :id").param("id", id).scalar(Boolean.class))) {
            throw new ApiError(HttpStatus.CONFLICT, "This inspection id is already used. Begin it under a new id.", "ID_IN_USE");
        }
        var v = inspections.start(read(object(a.data()), com.pointregister.inspection.application.InspectionService.StartIn.class), id);
        return Outcome.applied(v.version(), Map.of("number", v.number()));
    }

    /** {@code INSPECTION_ANSWERS}: answers recorded on the device {answers: [{key, value, note, mediaIds}]}; the latest stands. */
    private Outcome answerInspection(Action a) {
        require("INSPECTION_PERFORM");
        var v = inspections.answer(entity(a), read(object(a.data()), com.pointregister.inspection.application.InspectionService.Answers.class));
        return Outcome.applied(v.version(), Map.of("passed", v.passed(), "failed", v.failed()));
    }

    /**
     * {@code INSPECTION_COMPLETE}: at the inspection's current version (finishing is not an edit that can conflict);
     * {note?}; gps fills lat and lng, and gives an inspected asset its position.
     */
    private Outcome completeInspection(Action a, Gps gps, OffsetDateTime occurred) {
        require("INSPECTION_PERFORM");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        data.put("version", inspections.get(id).version());
        position(data, gps);
        var v = inspections.complete(id, read(data, com.pointregister.inspection.application.InspectionService.Complete.class));
        // the asset's position only while it is still in the member's reach and in the register
        if (v.assetId() != null && versionIfReachable(v.assetId()) != null) seen(v.assetId(), gps, occurred);
        return Outcome.applied(v.version(), Map.of("result", v.result() == null ? "" : v.result().name(), "faultsRaised", v.faultsRaised()));
    }

    /**
     * {@code SITE_AUDIT}: an audit of the site {@code entityId} done on the device, as the web's {lines: [{assetId, found,
     * note}], note?, inspectionTemplateId?}; gps fills lat and lng. The action's key keeps it from being recorded twice.
     */
    private Outcome auditSite(Action a, Gps gps, OffsetDateTime occurred) {
        require("SITE_AUDIT");
        ObjectNode data = object(a.data());
        position(data, gps);
        // as of when it was done: what was placed after it is not judged
        var v = sites.audit(entity(a), read(data, com.pointregister.site.application.SiteService.AuditIn.class), occurred);
        return Outcome.applied(null, Map.of("auditId", v.id(), "found", v.found()));
    }

    /**
     * {@code BIOLOGICAL_COUNT}: a head count of the group {@code entityId} {counted, countedOn?, note?}; countedOn defaults
     * to the day it was counted on the device. The action's key keeps it from being recorded twice.
     */
    private Outcome countGroup(Action a, OffsetDateTime occurred) {
        require("BIOLOGICAL_MANAGE");
        ObjectNode data = object(a.data());
        if (!data.has("countedOn") && occurred != null) data.put("countedOn", occurred.toLocalDate().toString());
        var v = biological.count(entity(a), read(data, com.pointregister.biological.application.BiologicalService.CountIn.class));
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("countId", v.id());
        out.put("difference", v.difference());
        return Outcome.applied(null, out);
    }

    /** The scan out of a movement: its items as scanned, at the movement's current version (scans never conflict). */
    private Outcome dispatch(Action a, Gps gps) {
        require("MOVEMENT_DISPATCH");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        data.put("version", movements.get(id).movement().version());
        if (!data.has("latitude") && gps.lat() != null) data.put("latitude", gps.lat());
        if (!data.has("longitude") && gps.lng() != null) data.put("longitude", gps.lng());
        MovementService.MovementView v = movements.dispatch(id, read(data, MovementService.Dispatch.class));
        return Outcome.applied(v.movement().version(), Map.of("status", v.movement().status().name()));
    }

    /**
     * {@code TRANSFER_DISPATCH_SCAN}: the sender's scan out of a transfer, every item at once, at the transfer's current
     * version (scans never conflict).
     */
    private Outcome dispatchTransfer(Action a, Gps gps) {
        require("TRANSFER_DISPATCH");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        data.put("version", transfers.get(id).version());
        if (!data.has("latitude") && gps.lat() != null) data.put("latitude", gps.lat());
        if (!data.has("longitude") && gps.lng() != null) data.put("longitude", gps.lng());
        TransferService.TransferView v = handover.dispatch(id, read(data, TransferHandoverService.Dispatch.class));
        return Outcome.applied(v.version(), Map.of("status", v.status().name()));
    }

    // ---- maintenance (Phase 6): the same services as the web

    /** {@code FAULT_REPORT}: a fault on the asset {@code entityId}; data as POST /fault-requests. */
    private Outcome reportFault(Action a) {
        require("FAULT_REPORT");
        ObjectNode data = object(a.data());
        data.put("assetId", entity(a).toString());
        var v = faults.create(read(data, com.pointregister.maintenance.application.FaultRequestService.NewFault.class));
        return Outcome.applied(null, Map.of("faultRequestId", v.id(), "reference", v.reference()));
    }

    /** {@code METER_READING}: a reading of the asset {@code entityId} (source MOBILE; read when it happened on the device). */
    private Outcome meterReading(Action a, OffsetDateTime occurred) {
        require("METER_READING_ENTER");
        ObjectNode data = object(a.data());
        data.put("source", "MOBILE");
        if (!data.has("readAt") && occurred != null) data.put("readAt", occurred.toString());
        var r = meters.add(entity(a), read(data, com.pointregister.maintenance.application.MeterReadingService.ReadingIn.class));
        return Outcome.applied(null, Map.of("workOrdersCreated", r.workOrdersCreated()));
    }

    /**
     * {@code WORK_ORDER_START}, {@code WORK_ORDER_TASKS}, {@code WORK_ORDER_COMPLETE}, {@code PART_ISSUE} on the work order
     * {@code entityId}, at its current version (a step done on the device is not an edit that can conflict); data as the
     * web's start, tasks, complete and parts (an issue unless {@code action} says RETURN).
     */
    private Outcome work(Type type, Action a) {
        require("WORK_ORDER_EXECUTE");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        data.put("version", workOrders.get(id).workOrder().version());
        com.pointregister.maintenance.application.WorkOrderService.WorkOrderDetail d = switch (type) {
            case WORK_ORDER_START -> workOrders.start(id, read(data, com.pointregister.maintenance.application.WorkOrderService.Step.class));
            case WORK_ORDER_TASKS -> workOrders.tasks(id, read(data, com.pointregister.maintenance.application.WorkOrderService.TaskResults.class));
            case WORK_ORDER_COMPLETE -> workOrders.complete(id, read(data, com.pointregister.maintenance.application.WorkOrderService.Completion.class));
            case PART_ISSUE -> {
                if (!data.has("action")) data.put("action", "ISSUE");
                costs.parts(id, read(data, com.pointregister.maintenance.application.WorkOrderCostService.PartsIn.class));
                yield workOrders.get(id);
            }
            default -> throw new IllegalStateException(type.name());
        };
        return Outcome.applied(d.workOrder().version(), Map.of("status", d.workOrder().status().name()));
    }

    /** The scan in of a movement, as {@link #dispatch}. */
    private Outcome receive(Action a, Gps gps) {
        require("MOVEMENT_RECEIVE");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        data.put("version", movements.get(id).movement().version());
        if (!data.has("latitude") && gps.lat() != null) data.put("latitude", gps.lat());
        if (!data.has("longitude") && gps.lng() != null) data.put("longitude", gps.lng());
        MovementService.MovementView v = movements.receive(id, read(data, MovementService.Receipt.class));
        return Outcome.applied(v.movement().version(), Map.of("status", v.movement().status().name()));
    }

    /**
     * A condition seen on the device: a new condition and/or status, or ({@code damage}) a damage report with its
     * evidence. Applied at the asset's current version: a report states what was seen, it does not edit.
     */
    private Outcome report(Action a) {
        require("CONDITION_REPORT");
        UUID id = entity(a);
        ObjectNode data = object(a.data());
        long version = assets.values(id).version();
        JsonNode damage = data.remove("damage");
        if (damage != null && !damage.isNull()) {
            ObjectNode d = object(damage);
            d.put("version", version);
            ConditionService.DamageView v = condition.reportDamage(id, read(d, ConditionService.NewDamage.class));
            return Outcome.applied(assets.values(id).version(), Map.of("damageReportId", v.id()));
        }
        data.put("version", version);
        AssetService.AssetView v = condition.changeCondition(id, read(data, ConditionService.ConditionChange.class));
        return Outcome.applied(v.version(), null);
    }

    // ---- helpers

    /** The version of an inspection with this id, or null when there is none the member can see. */
    private Long inspectionVersion(UUID id) {
        try {
            return inspections.get(id).version();
        } catch (ApiError e) {
            if (e.getStatus() == HttpStatus.NOT_FOUND) return null;
            throw e;
        }
    }

    private Long versionIfReachable(UUID id) {
        try {
            return assets.values(id).version();
        } catch (ApiError e) {
            if ("ASSET_NOT_FOUND".equals(e.getDetails())) return null;
            throw e;
        }
    }

    private UUID latestEvent(UUID assetId, String type) {
        List<AssetService.EventView> events = assets.events(assetId);
        for (int i = events.size() - 1; i >= 0; i--) {
            if (events.get(i).type().equals(type)) return events.get(i).id();
        }
        throw new ApiError(HttpStatus.NOT_FOUND, "The asset has no " + type + " event.", "EVENT_NOT_FOUND");
    }

    private void require(String permission) {
        if (!access.can(permission)) throw forbidden();
    }

    private static ApiError forbidden() {
        return new ApiError(HttpStatus.FORBIDDEN, "Your role doesn't allow this.", "FORBIDDEN");
    }

    static Type type(String type) {
        Type t = type == null ? null : enumOf(Type.class, type);
        if (t == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown action type " + type + ".", "ACTION_TYPE_INVALID");
        return t;
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        try {
            return Enum.valueOf(type, name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static UUID entity(Action a) {
        if (a.entityId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the entityId the action is about.", "ENTITY_ID_REQUIRED");
        return a.entityId();
    }

    private static ObjectNode object(JsonNode data) {
        if (data == null || data.isNull()) return JSON.createObjectNode();
        if (!(data instanceof ObjectNode o)) throw dataInvalid("data must be an object.");
        return o.deepCopy();
    }

    private static String text(ObjectNode data, String field) {
        JsonNode v = data.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            throw dataInvalid("Not an id: " + value);
        }
    }

    private static <T> T read(JsonNode data, Class<T> type) {
        try {
            return JSON.treeToValue(data, type);
        } catch (JacksonException e) {
            throw dataInvalid(e.getOriginalMessage());
        }
    }

    private static ApiError dataInvalid(String message) {
        return new ApiError(HttpStatus.BAD_REQUEST, "The action's data is not valid: " + message, "DATA_INVALID");
    }

    /** The asset's attributes as one object, from its values ({@code attributes.<key>}). */
    private static JsonNode attributes(Map<String, Object> values) {
        ObjectNode out = JSON.createObjectNode();
        values.forEach((k, v) -> {
            if (k.startsWith("attributes.")) out.set(k.substring("attributes.".length()), JSON.valueToTree(v));
        });
        return out;
    }

    /** Whether two values are the same (numbers compared by value: 12.5 and 12.50 are one amount). */
    static boolean same(JsonNode a, JsonNode b) {
        if (a == null || a.isNull()) return b == null || b.isNull();
        if (b == null || b.isNull()) return false;
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        if (a.isString() && b.isString()) return a.asString().equals(b.asString());
        return a.equals(b);
    }
}
