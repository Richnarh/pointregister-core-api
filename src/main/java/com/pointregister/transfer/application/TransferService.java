package com.pointregister.transfer.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import jakarta.persistence.LockModeType;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.media.application.MediaService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.records.PagedResult;
import com.pointregister.transfer.domain.*;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Transfers between organisations, the sender's side and what both sides read.
 * <ol>
 *   <li>A draft names the receiver (by its organisation code), the sending branch, the reason, the price, the terms
 *       and the hand-over mode; its items are assets of that branch, each with what is shared (specifications, cost,
 *       maintenance; each file).</li>
 *   <li>Submitting sends it to the sender's approvers and locks its assets (TransferHold). One or two approvers, by
 *       the settings and the value; the creator is never the only one. A decline sends it back to draft.</li>
 *   <li>The last approval sends it: each item's snapshot is taken (the receiver never reads the sender's records) and
 *       the receiver has the settings' expiry days to respond ({@link TransferReceiving}).</li>
 *   <li>The sender may cancel until acceptance, and after acceptance only by agreement with the receiver.</li>
 * </ol>
 * The receiver sees a transfer from the moment it is sent (row-level security, V41); a third organisation never
 * does (404 {@code TRANSFER_NOT_FOUND}). The hand-over and completion are the movement side's.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class TransferService {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String COUNTER = "org_transfer_number";
    static final String HOLD_KIND = "TRANSFER";
    static final String ASSET_MEDIA = "asset";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final MediaService media;
    private final OrgCounters counters;
    private final AuditService audit;
    private final TransferSettingsService settings;
    private final TransferNotifications notifications;

    public TransferService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, AssetService assets,
                           MediaService media, OrgCounters counters, AuditService audit, TransferSettingsService settings,
                           TransferNotifications notifications) {
        this.notifications = notifications;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.assets = assets;
        this.media = media;
        this.counters = counters;
        this.audit = audit;
        this.settings = settings;
    }

    // ---- requests

    public record NewTransfer(String receiverCode, UUID senderBranchId, OrgTransfer.Reason reason, String reasonNote,
                              OrgTransfer.HandoverMode handoverMode, BigDecimal price, String currency, String terms,
                              String noteToReceiver) {
    }

    /** Only the values sent change; {@code clearPrice: true} removes the price. */
    public record TransferChange(Long version, String receiverCode, OrgTransfer.Reason reason, String reasonNote,
                                 OrgTransfer.HandoverMode handoverMode, BigDecimal price, Boolean clearPrice, String currency,
                                 String terms, String noteToReceiver) {
    }

    /** A file of the asset and whether it is shared (left out: the default for its kind). */
    public record FileChoice(UUID mediaId, Boolean include) {
    }

    /** An asset of the transfer and what is shared of it (left out: the spec's defaults). */
    public record ItemIn(UUID assetId, BigDecimal priceShare, Boolean specifications, List<String> hiddenFields, Boolean cost,
                         Boolean maintenance, List<FileChoice> files) {
    }

    public record Items(Long version, List<ItemIn> items) {
    }

    public record Decision(Long version, String note) {
    }

    /** {@code agreed: true} cancels an accepted transfer (by agreement with the receiver). */
    public record Cancel(Long version, String reason, Boolean agreed) {
    }

    // ---- views

    public record Party(String name, String code) {
    }

    public record ApprovalView(OrgTransferApproval.Side side, int round, UUID membershipId, String memberName,
                               OrgTransferApproval.Decision decision, String note, OffsetDateTime decidedAt) {
    }

    public record FileView(UUID id, UUID mediaId, String kind, String label, String contentType, Long size,
                           OrgTransferFile.CopyStatus copyStatus) {
    }

    /** An item as the sender sees it (with its own asset). */
    public record SenderItem(UUID id, UUID assetId, String assetCode, String assetName, BigDecimal priceShare, JsonNode share,
                             JsonNode snapshot, OrgTransferItem.Status status, List<FileView> files, UUID targetAssetId) {
    }

    /**
     * A transfer as one side sees it. {@code side} is SENDER or RECEIVER; the sender's branch and items' assets are the
     * sender's alone, the receiver's branch the receiver's.
     */
    public record TransferView(UUID id, String number, OrgTransferApproval.Side side, OrgTransfer.Status status,
                               OrgTransfer.Reason reason, String reasonNote, OrgTransfer.HandoverMode handoverMode,
                               BigDecimal price, String currency, String terms, String noteToReceiver, String receiverNote,
                               Party sender, Party receiver, UUID senderBranchId, UUID receiverBranchId, int items,
                               int approversNeeded, List<ApprovalView> approvals, OffsetDateTime expiresAt,
                               OffsetDateTime submittedAt, OffsetDateTime sentAt, OffsetDateTime acceptedAt,
                               OffsetDateTime completedAt, OffsetDateTime closedAt, String cancelledReason, String publicCode,
                               UUID movementId, OffsetDateTime createdAt, String createdBy, long version) {
    }

    public record EventView(UUID id, String type, OffsetDateTime at, String actorName, boolean ourSide, JsonNode data) {
    }

    // ---- drafting (sender)

    /**
     * {@code POST /org-transfers}: a draft. 403 {@code ORG_NOT_VERIFIED}; 400 {@code RECEIVER_REQUIRED},
     * {@code BRANCH_REQUIRED}, {@code REASON_REQUIRED}, {@code NOTE_REQUIRED} (reason OTHER), {@code PRICE_INVALID},
     * {@code CURRENCY_INVALID}, {@code NOTE_TOO_LONG}; 404 {@code ORG_NOT_FOUND}, {@code BRANCH_NOT_FOUND}.
     */
    @Transactional
    public TransferView create(NewTransfer in) {
        settings.requireVerified();
        if (in.receiverCode() == null || in.receiverCode().isBlank()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the organisation to transfer to.", "RECEIVER_REQUIRED");
        }
        TransferSettingsService.OrgCard receiver = settings.lookup(in.receiverCode());
        if (in.senderBranchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch the assets leave from.", "BRANCH_REQUIRED");
        UUID branch = reachableBranch(in.senderBranchId());
        if (in.reason() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the assets are transferred.", "REASON_REQUIRED");
        String reasonNote = TransferRules.note(in.reasonNote(), 1000);
        if (in.reason() == OrgTransfer.Reason.OTHER && reasonNote == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Describe the reason.", "NOTE_REQUIRED");
        }
        Organisation me = cs.getById(Organisation.class, CurrentUser.organisationId());
        OrgTransfer t = new OrgTransfer();
        t.setId(JavaUtils.genId());
        t.setNumber(TransferRules.number(AppTime.today().getYear(), counters.next(me.getId(), COUNTER)));
        t.setSenderOrgId(me.getId());
        t.setSenderOrgName(me.getName());
        t.setSenderOrgCode(me.getCode());
        t.setReceiverOrgId(receiver.id());
        t.setReceiverOrgName(receiver.name());
        t.setReceiverOrgCode(receiver.code());
        t.setSenderBranchId(branch);
        t.setReason(in.reason());
        t.setReasonNote(reasonNote);
        t.setHandoverMode(in.handoverMode() == null ? OrgTransfer.HandoverMode.SCAN : in.handoverMode());
        t.setPrice(TransferRules.money(in.price()));
        if (in.currency() != null) t.setCurrency(currency(in.currency()));
        t.setTerms(TransferRules.note(in.terms(), 4000));
        t.setNoteToReceiver(TransferRules.note(in.noteToReceiver(), TransferRules.NOTE_MAX));
        t.setCreatedByMembershipId(CurrentUser.membershipId());
        cs.save(t);
        cs.flush();
        event(t, "CREATED", OrgTransferEvent.Visibility.SENDER, Map.of());
        return view(t);
    }

    /** {@code PATCH /org-transfers/{id}}: a draft (or a transfer the receiver asked to change). As {@link #create}. */
    @Transactional
    public TransferView update(UUID id, TransferChange in) {
        OrgTransfer t = mine(id, in.version());
        TransferRules.requireStatus(t.getStatus(), TransferRules.EDITABLE);
        if (in.receiverCode() != null) {
            if (t.getStatus() != OrgTransfer.Status.DRAFT) {
                throw new ApiError(HttpStatus.CONFLICT, "The receiver changes only while the transfer is a draft.", "TRANSFER_WRONG_STATUS");
            }
            // once sent, the receiver has its timeline, decisions and mapping on this transfer: start a new one instead
            if (t.getSentAt() != null) {
                throw new ApiError(HttpStatus.CONFLICT, "This transfer was sent to its receiver once. Cancel it and start a new one.",
                        "RECEIVER_LOCKED");
            }
            TransferSettingsService.OrgCard receiver = settings.lookup(in.receiverCode());
            t.setReceiverBranchId(null);
            t.setReceiverOrgId(receiver.id());
            t.setReceiverOrgName(receiver.name());
            t.setReceiverOrgCode(receiver.code());
        }
        if (in.reason() != null) t.setReason(in.reason());
        if (in.reasonNote() != null) t.setReasonNote(TransferRules.note(in.reasonNote(), 1000));
        if (t.getReason() == OrgTransfer.Reason.OTHER && t.getReasonNote() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Describe the reason.", "NOTE_REQUIRED");
        }
        if (in.handoverMode() != null) t.setHandoverMode(in.handoverMode());
        BigDecimal before = t.getPrice();
        if (in.price() != null) t.setPrice(TransferRules.money(in.price()));
        if (Boolean.TRUE.equals(in.clearPrice())) t.setPrice(null);
        if (!Objects.equals(before == null ? null : before.stripTrailingZeros(), t.getPrice() == null ? null : t.getPrice().stripTrailingZeros())) {
            resplit(t);
        }
        if (in.currency() != null) t.setCurrency(currency(in.currency()));
        if (in.terms() != null) t.setTerms(TransferRules.note(in.terms(), 4000));
        if (in.noteToReceiver() != null) t.setNoteToReceiver(TransferRules.note(in.noteToReceiver(), TransferRules.NOTE_MAX));
        cs.save(t);
        cs.flush();
        return view(t);
    }

    /**
     * {@code PUT /org-transfers/{id}/items}: the assets (replacing those before), each with its price share and what is
     * shared. 400 {@code ITEMS_REQUIRED}, {@code TOO_MANY_ITEMS}, {@code ASSET_OTHER_BRANCH} (all leave from the
     * transfer's branch), {@code PRICE_SHARES_INVALID}, {@code MEDIA_NOT_ON_ASSET}; 404 {@code ASSET_NOT_FOUND}; 409
     * {@code ASSET_NOT_TRANSFERABLE}, {@code ASSET_HELD}, {@code VERSION_CONFLICT}, {@code TRANSFER_WRONG_STATUS}.
     */
    @Transactional
    public TransferView setItems(UUID id, Items in) {
        OrgTransfer t = mine(id, in.version());
        TransferRules.requireStatus(t.getStatus(), TransferRules.EDITABLE);
        List<ItemIn> list = in.items() == null ? List.of() : in.items();
        if (list.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ITEMS_REQUIRED");
        if (list.size() > TransferRules.MAX_ITEMS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + TransferRules.MAX_ITEMS + " assets in one transfer.", "TOO_MANY_ITEMS");
        }
        // every check first
        List<AssetLedger.AssetRef> refs = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (ItemIn item : list) {
            if (item.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose an asset for each item.", "ASSET_REQUIRED");
            if (!seen.add(item.assetId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "An asset is listed twice.", "ASSET_DUPLICATE");
            }
            AssetLedger.AssetRef a = ledger.reachable(item.assetId());
            if (!a.branchId().equals(t.getSenderBranchId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, (a.code() == null ? a.name() : a.code()) + " is not at the transfer's branch.",
                        "ASSET_OTHER_BRANCH");
            }
            TransferRules.requireSendable(a.status(), a.code());
            refs.add(a);
        }
        ledger.requireFree(refs.stream().map(AssetLedger.AssetRef::id).toList(), AssetHold.Purpose.DISPOSE, HOLD_KIND, t.getId());
        Map<UUID, List<MediaService.MediaView>> filesOf = new HashMap<>();
        for (ItemIn item : list) {
            List<MediaService.MediaView> files = media.listFor(ASSET_MEDIA, item.assetId());
            filesOf.put(item.assetId(), files);
            Set<UUID> onAsset = new HashSet<>();
            files.forEach(f -> onAsset.add(f.id()));
            if (item.files() != null && item.files().stream().anyMatch(f -> f.mediaId() != null && !onAsset.contains(f.mediaId()))) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "A chosen file is not one of the asset's.", "MEDIA_NOT_ON_ASSET");
            }
        }
        List<BigDecimal> shares = list.stream().map(ItemIn::priceShare).toList();
        shares.forEach(TransferRules::money);
        TransferRules.requireShares(t.getPrice(), shares);
        List<BigDecimal> split = shares.stream().allMatch(Objects::isNull)
                ? TransferRules.splitPrice(t.getPrice(), refs.stream().map(AssetLedger.AssetRef::acquisitionCost).toList()) : shares;

        // replace the items and their files
        for (OrgTransferFile f : OrgTransferFile.query(cs.getEm()).where(OrgTransferFile._transferId, t.getId()).list()) cs.delete(f);
        for (OrgTransferItem i : OrgTransferItem.query(cs.getEm()).where(OrgTransferItem._transferId, t.getId()).list()) cs.delete(i);
        cs.flush();
        for (int n = 0; n < refs.size(); n++) {
            AssetLedger.AssetRef a = refs.get(n);
            ItemIn choice = list.get(n);
            OrgTransferItem item = new OrgTransferItem();
            item.setId(JavaUtils.genId());
            item.setTransferId(t.getId());
            item.setSourceAssetId(a.id());
            item.setPriceShare(split.get(n));
            item.setShare(JSON.writeValueAsString(shareOf(choice)));
            item.setConditionDispatch(a.currentCondition() == null ? null : a.currentCondition().name());
            cs.save(item);
            Map<UUID, Boolean> fileChoices = new HashMap<>();
            if (choice.files() != null) choice.files().forEach(f -> {
                if (f.mediaId() != null) fileChoices.put(f.mediaId(), f.include());
            });
            for (MediaService.MediaView f : filesOf.get(a.id())) {
                Boolean include = fileChoices.get(f.id());
                boolean shared = include != null ? include : TransferRules.sharedByDefault(f.kind().name(), f.fileName());
                if (!shared) continue;
                OrgTransferFile file = new OrgTransferFile();
                file.setId(JavaUtils.genId());
                file.setTransferId(t.getId());
                file.setItemId(item.getId());
                file.setSourceMediaId(f.id());
                file.setKind(f.kind().name());
                file.setLabel(f.fileName());
                file.setContentType(f.contentType());
                file.setSize(f.sizeBytes());
                file.setChecksum(f.sha256());
                cs.save(file);
            }
        }
        cs.save(t);
        cs.flush();
        return view(t);
    }

    /** A new price (or none) replaces the items' shares: split by the assets' cost, as when no share is given. */
    private void resplit(OrgTransfer t) {
        List<OrgTransferItem> items = items(t.getId());
        if (items.isEmpty()) return;
        Map<UUID, BigDecimal> costs = new HashMap<>();
        cs.sql("SELECT a.id, a.acquisition_cost FROM asset a WHERE a.id IN (:ids)")
                .param("ids", items.stream().map(OrgTransferItem::getSourceAssetId).toList())
                .list(r -> r)
                .forEach(r -> costs.put((UUID) r.get(0), (BigDecimal) r.get(1)));
        List<BigDecimal> split = TransferRules.splitPrice(t.getPrice(), items.stream().map(i -> costs.get(i.getSourceAssetId())).toList());
        for (int n = 0; n < items.size(); n++) {
            items.get(n).setPriceShare(split.get(n));
            cs.save(items.get(n));
        }
    }

    private static Map<String, Object> shareOf(ItemIn in) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("specifications", in.specifications() == null || in.specifications());
        s.put("hiddenFields", in.hiddenFields() == null ? List.of() : in.hiddenFields().stream().filter(Objects::nonNull).distinct().toList());
        s.put("cost", Boolean.TRUE.equals(in.cost()));
        s.put("maintenance", Boolean.TRUE.equals(in.maintenance()));
        return s;
    }

    // ---- submitting and approving (sender)

    /**
     * {@code POST /org-transfers/{id}/submit}: to the sender's approvers; the assets are locked from now on. 400
     * {@code ITEMS_REQUIRED}, {@code PRICE_SHARES_INVALID}; 404 {@code ORG_NOT_FOUND} (the receiver is no longer
     * verified); 409 {@code ASSET_NOT_TRANSFERABLE}, {@code ASSET_HELD}, {@code TRANSFER_WRONG_STATUS}.
     */
    @Transactional
    public TransferView submit(UUID id, Decision in) {
        OrgTransfer t = mine(id, in == null ? null : in.version());
        TransferRules.requireMove(t.getStatus(), OrgTransfer.Status.PENDING_SENDER_APPROVAL);
        settings.requireVerified();
        settings.find(t.getReceiverOrgCode()).orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND,
                "The receiving organisation can no longer receive transfers.", "ORG_NOT_FOUND"));
        List<OrgTransferItem> items = items(t.getId());
        if (items.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ITEMS_REQUIRED");
        List<UUID> assetIds = items.stream().map(OrgTransferItem::getSourceAssetId).toList();
        for (UUID a : assetIds) {
            AssetLedger.AssetRef ref = ledger.reachable(a);
            // a draft holds nothing: an asset may have moved since it was chosen
            if (!ref.branchId().equals(t.getSenderBranchId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, (ref.code() == null ? ref.name() : ref.code()) + " is no longer at the transfer's branch.",
                        "ASSET_OTHER_BRANCH");
            }
            TransferRules.requireSendable(ref.status(), ref.code());
            // the organisation leaves with the asset: whoever holds it gives it back first (TransferHold then keeps it free)
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, (ref.code() == null ? ref.name() : ref.code())
                        + " is assigned or checked out: take it back first.", "ASSET_IN_CUSTODY");
            }
        }
        ledger.requireFree(assetIds, AssetHold.Purpose.DISPOSE, HOLD_KIND, t.getId());
        TransferRules.requireShares(t.getPrice(), items.stream().map(OrgTransferItem::getPriceShare).toList());
        t.setStatus(OrgTransfer.Status.PENDING_SENDER_APPROVAL);
        t.setSubmittedAt(AppTime.now());
        cs.save(t);
        cs.flush();
        event(t, "SUBMITTED", OrgTransferEvent.Visibility.SENDER, Map.of("round", round(t) + 1));
        // the round is the number of submissions: this one now counts
        audit(t, t.getSenderOrgId(), "TRANSFER_SUBMITTED");
        return view(t);
    }

    /**
     * {@code POST /org-transfers/{id}/approve}: a sender approver's yes. The last one needed sends the transfer: the
     * snapshots are taken and the receiver's time starts. 409 {@code ALREADY_DECIDED}, {@code SELF_APPROVAL},
     * {@code TRANSFER_WRONG_STATUS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public TransferView approve(UUID id, Decision in) {
        OrgTransfer t = mine(id, in == null ? null : in.version());
        TransferRules.requireStatus(t.getStatus(), EnumSet.of(OrgTransfer.Status.PENDING_SENDER_APPROVAL));
        int round = round(t);
        int needed = approversNeeded(t);
        Set<UUID> approved = approvedIn(t.getId(), round);
        UUID me = CurrentUser.membershipId();
        TransferRules.requireApprover(approved, me, t.getCreatedByMembershipId(), needed);
        decide(t, OrgTransferApproval.Side.SENDER, round, OrgTransferApproval.Decision.APPROVED, in == null ? null : in.note());
        approved.add(me);
        if (TransferRules.approvalComplete(approved, t.getCreatedByMembershipId(), needed)) send(t);
        else event(t, "APPROVED", OrgTransferEvent.Visibility.SENDER, Map.of("approvals", approved.size(), "needed", needed));
        return view(t);
    }

    /** {@code POST /org-transfers/{id}/decline}: back to draft, with a reason (400 {@code NOTE_REQUIRED}); the assets unlock. */
    @Transactional
    public TransferView decline(UUID id, Decision in) {
        OrgTransfer t = mine(id, in == null ? null : in.version());
        TransferRules.requireMove(t.getStatus(), OrgTransfer.Status.DRAFT);
        String note = TransferRules.note(in == null ? null : in.note(), TransferRules.NOTE_MAX);
        if (note == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the transfer is declined.", "NOTE_REQUIRED");
        decide(t, OrgTransferApproval.Side.SENDER, round(t), OrgTransferApproval.Decision.DECLINED, note);
        t.setStatus(OrgTransfer.Status.DRAFT);
        cs.save(t);
        cs.flush();
        event(t, "DECLINED", OrgTransferEvent.Visibility.SENDER, Map.of("note", note));
        return view(t);
    }

    /** Sends the transfer to the receiver: snapshots, expiry, the assets' ledger. */
    private void send(OrgTransfer t) {
        OffsetDateTime now = AppTime.now();
        List<OrgTransferItem> sent = items(t.getId());
        for (OrgTransferItem item : sent) {
            AssetService.AssetView a = assets.get(item.getSourceAssetId());
            Map<String, Object> asset = new LinkedHashMap<>();
            asset.put("name", a.name());
            asset.put("categoryName", a.categoryName());
            asset.put("sectorCode", a.sectorCode());
            asset.put("code", a.code());
            asset.put("tagCode", a.tagCode());
            asset.put("currentCondition", a.currentCondition() == null ? null : a.currentCondition().name());
            asset.put("acquiredCondition", a.acquiredCondition() == null ? null : a.acquiredCondition().name());
            asset.put("acquisitionCost", a.acquisitionCost());
            asset.put("currency", a.currency());
            asset.put("acquisitionDate", a.acquisitionDate() == null ? null : a.acquisitionDate().toString());
            asset.put("supplier", a.supplier());
            Map<String, Object> attributes = new LinkedHashMap<>();
            if (a.attributes() != null) a.attributes().properties().forEach(e -> attributes.put(e.getKey(), e.getValue()));
            JsonNode share = JSON.readTree(item.getShare());
            Set<String> hidden = new HashSet<>();
            share.path("hiddenFields").forEach(n -> hidden.add(n.asString()));
            TransferRules.Share s = new TransferRules.Share(share.path("specifications").asBoolean(true), hidden,
                    share.path("cost").asBoolean(false), share.path("maintenance").asBoolean(false));
            item.setSnapshot(JSON.writeValueAsString(TransferRules.snapshot(asset, attributes, s,
                    s.maintenance() ? maintenance(a.id(), s.cost()) : List.of())));
            cs.save(item);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("transferId", t.getId().toString());
            data.put("number", t.getNumber());
            data.put("receiver", t.getReceiverOrgName());
            ledger.record(item.getSourceAssetId(), AssetEventType.TRANSFER_REQUESTED, data);
        }
        int expiry = settings.current().getExpiryDays();
        t.setStatus(OrgTransfer.Status.PENDING_RECEIVER);
        t.setSentAt(now);
        t.setExpiresAt(now.plusDays(expiry));
        t.setReceiverNote(null);
        cs.save(t);
        cs.flush();
        event(t, "SENT", OrgTransferEvent.Visibility.BOTH, Map.of("expiresAt", t.getExpiresAt().toString(), "assets", sent.size()));
        audit(t, t.getSenderOrgId(), "TRANSFER_SENT");
    }

    /** A summary of the asset's repairs, from its resolved damage reports: date, what was done, and the cost when shared. */
    private List<Map<String, Object>> maintenance(UUID assetId, boolean withCost) {
        return cs.sql("""
                        SELECT occurred_on, cause, resolution, resolved_at, cost_estimate FROM damage_report
                        WHERE asset_id = :asset AND deleted_at IS NULL AND status = 'RESOLVED' ORDER BY occurred_on""")
                .param("asset", assetId)
                .list(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("date", String.valueOf(r.get(0)));
                    m.put("cause", r.get(1));
                    m.put("work", r.get(2));
                    if (withCost) m.put("cost", r.get(4));
                    return m;
                });
    }

    /**
     * {@code POST /org-transfers/{id}/cancel}: the sender withdraws a transfer before acceptance; after acceptance only
     * with {@code agreed: true} and a reason (the receiver agreed). 400 {@code NOTE_REQUIRED}; 409
     * {@code TRANSFER_WRONG_STATUS}, {@code AGREEMENT_REQUIRED}.
     */
    @Transactional
    public TransferView cancel(UUID id, Cancel in) {
        OrgTransfer t = mine(id, in == null ? null : in.version());
        expireIfDue(t);
        TransferRules.requireMove(t.getStatus(), OrgTransfer.Status.CANCELLED);
        String reason = TransferRules.note(in == null ? null : in.reason(), 1000);
        if (t.getStatus() == OrgTransfer.Status.ACCEPTED) {
            if (in == null || !Boolean.TRUE.equals(in.agreed())) {
                throw new ApiError(HttpStatus.CONFLICT, "An accepted transfer is cancelled only by agreement with the receiver.",
                        "AGREEMENT_REQUIRED");
            }
            if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what was agreed.", "NOTE_REQUIRED");
        }
        boolean wasSent = t.getSentAt() != null;
        close(t, OrgTransfer.Status.CANCELLED);
        t.setCancelledReason(reason);
        cs.save(t);
        cs.flush();
        event(t, "CANCELLED", wasSent ? OrgTransferEvent.Visibility.BOTH : OrgTransferEvent.Visibility.SENDER,
                reason == null ? Map.of() : Map.of("reason", reason));
        closeAssets(t, "CANCELLED");
        audit(t, t.getSenderOrgId(), "TRANSFER_CANCELLED");
        return view(t);
    }

    // ---- reading (both sides)

    /** {@code GET /org-transfers?box=outbox|inbox&status=&branchId=}: newest first; a branch narrows to it and those below. */
    public PagedResult<TransferView> list(Pageable pageable, String box, OrgTransfer.Status status, UUID branchId) {
        return list(pageable, box, status, branchId, null);
    }

    /**
     * As above, with the active sector: transfers with an asset of that sector (outgoing: the sender's assets; incoming:
     * the items' snapshots, the receiver never reads the sender's assets). 404 {@code SECTOR_NOT_FOUND} out of reach.
     */
    public PagedResult<TransferView> list(Pageable pageable, String box, OrgTransfer.Status status, UUID branchId, String sector) {
        String sectorCode = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (sectorCode != null) access.requireSector(sectorCode);
        boolean inbox = "inbox".equalsIgnoreCase(box);
        UUID me = CurrentUser.organisationId();
        StringBuilder sql = new StringBuilder("SELECT t.id FROM org_transfer t WHERE t.deleted_at IS NULL AND ")
                .append(inbox ? "t.receiver_org_id = :me" : "t.sender_org_id = :me");
        Map<String, Object> p = new HashMap<>();
        p.put("me", me);
        String branchColumn = inbox ? "t.receiver_branch_id" : "t.sender_branch_id";
        BranchScope scope = access.scope();
        if (!scope.all()) {
            List<UUID> reachable = branches.reachableIds(scope);
            p.put("reach", reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
            // the receiver's members see those not yet given a branch, and those of their branches
            sql.append(inbox ? " AND (t.receiver_branch_id IS NULL OR t.receiver_branch_id IN (:reach))" : " AND t.sender_branch_id IN (:reach)");
        }
        if (inbox) {
            sql.append(" AND t.sent_at IS NOT NULL");
        } else {
            SectorScope sectors = access.sectorScope();
            if (!sectors.all()) {
                // a member limited to some sectors sees only transfers of their sectors' assets
                List<String> codes = sectors.filter(sectors.codes());
                sql.append(" AND NOT EXISTS (SELECT 1 FROM org_transfer_item i JOIN asset a ON a.id = i.source_asset_id"
                        + " WHERE i.transfer_id = t.id AND i.deleted_at IS NULL AND a.sector_code NOT IN (:sectors))");
                p.put("sectors", codes.isEmpty() ? List.of("") : codes);
            }
        }
        if (sectorCode != null) {
            sql.append(inbox
                    ? " AND EXISTS (SELECT 1 FROM org_transfer_item si WHERE si.transfer_id = t.id AND si.deleted_at IS NULL"
                    + " AND si.snapshot ->> 'sectorCode' = :sector)"
                    : " AND EXISTS (SELECT 1 FROM org_transfer_item si JOIN asset sa ON sa.id = si.source_asset_id"
                    + " WHERE si.transfer_id = t.id AND si.deleted_at IS NULL AND sa.sector_code = :sector)");
            p.put("sector", sectorCode);
        }
        if (branchId != null) {
            // incoming transfers get their branch when mapped: those without one yet show under every branch
            sql.append(" AND (").append(inbox ? "t.receiver_branch_id IS NULL OR " : "").append(branchColumn)
                    .append(" IN (SELECT b.id FROM branch b WHERE b.organisation_id = :me AND b.path <@ CAST(:branchPath AS ltree)))");
            p.put("branchPath", branches.getReachable(branchId).getPath());
        }
        if (status == OrgTransfer.Status.EXPIRED) {
            sql.append(" AND (t.status = 'EXPIRED' OR (t.status = 'PENDING_RECEIVER' AND t.expires_at <= :now))");
            p.put("now", AppTime.now());
        } else if (status == OrgTransfer.Status.PENDING_RECEIVER) {
            sql.append(" AND t.status = 'PENDING_RECEIVER' AND t.expires_at > :now");
            p.put("now", AppTime.now());
        } else if (status != null) {
            sql.append(" AND t.status = :status");
            p.put("status", status.name());
        }
        sql.append(" ORDER BY t.created_at DESC, t.id");
        PagedResult<UUID> ids = Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> (UUID) r.get(0));
        Map<UUID, OrgTransfer> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) {
            OrgTransfer.query(cs.getEm()).whereIn(OrgTransfer._id, ids.pageResult()).list().forEach(t -> byId.put(t.getId(), t));
        }
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).map(this::view).toList());
    }

    /** {@code GET /org-transfers/{id}}: the transfer as the caller's side sees it. 404 {@code TRANSFER_NOT_FOUND}. */
    public TransferView get(UUID id) {
        return view(visible(id));
    }

    /** The sender's items, with their assets and files. 404 for the receiver (it reads {@code /preview}). */
    public List<SenderItem> senderItems(UUID id) {
        OrgTransfer t = visible(id);
        if (!isSender(t)) throw notFound();
        Map<UUID, List<FileView>> files = filesByItem(t.getId());
        List<OrgTransferItem> items = items(t.getId());
        Map<UUID, AssetService.AssetView> byAsset = new HashMap<>();
        assets.views(items.stream().map(i -> cs.findById(com.pointregister.asset.domain.Asset.class, i.getSourceAssetId()).orElse(null))
                .filter(Objects::nonNull).toList()).forEach(v -> byAsset.put(v.id(), v));
        return items.stream().map(i -> {
            AssetService.AssetView a = byAsset.get(i.getSourceAssetId());
            return new SenderItem(i.getId(), i.getSourceAssetId(), a == null ? null : a.code(), a == null ? null : a.name(),
                    i.getPriceShare(), JSON.readTree(i.getShare()), JSON.readTree(i.getSnapshot()), i.getStatus(),
                    files.getOrDefault(i.getId(), List.of()), i.getTargetAssetId());
        }).toList();
    }

    /** {@code GET /org-transfers/{id}/events}: the timeline the caller's side may see, oldest first. */
    public List<EventView> events(UUID id) {
        OrgTransfer t = visible(id);
        UUID me = CurrentUser.organisationId();
        return OrgTransferEvent.query(cs.getEm()).where(OrgTransferEvent._transferId, t.getId()).orderByAsc(OrgTransferEvent._at).list()
                .stream().map(e -> new EventView(e.getId(), e.getType(), e.getAt(), e.getActorName(), me.equals(e.getActorOrgId()),
                        JSON.readTree(e.getData()))).toList();
    }

    // ---- for the receiving side and the hand-over

    /** The transfer, if the caller's organisation is one of its sides and may see it now; 404 {@code TRANSFER_NOT_FOUND}. */
    OrgTransfer visible(UUID id) {
        OrgTransfer t = id == null ? null : OrgTransfer.query(cs.getEm()).where(OrgTransfer._id, id).andWhereIsNull(OrgTransfer._deletedAt).execute();
        if (t == null) throw notFound();
        UUID me = CurrentUser.organisationId();
        if (!me.equals(t.getSenderOrgId()) && !me.equals(t.getReceiverOrgId())) throw notFound();
        if (isSender(t)) {
            if (!reachesBranch(t.getSenderBranchId()) || !reachesSectors(t)) throw notFound();
        } else {
            // the receiver sees it from the moment it is sent (never a draft, even one cancelled unsent), and a member
            // limited to some branches only when it goes to one of them (or no branch is chosen yet)
            if (t.getSentAt() == null) throw notFound();
            if (t.getReceiverBranchId() != null && !reachesBranch(t.getReceiverBranchId())) throw notFound();
        }
        return t;
    }

    /** Whether a member limited to some sectors reaches every asset of the transfer (the sender's side). */
    private boolean reachesSectors(OrgTransfer t) {
        SectorScope sectors = access.sectorScope();
        if (sectors.all()) return true;
        List<String> codes = sectors.filter(sectors.codes());
        return cs.sql("""
                        SELECT i.id FROM org_transfer_item i JOIN asset a ON a.id = i.source_asset_id
                        WHERE i.transfer_id = :t AND i.deleted_at IS NULL AND a.sector_code NOT IN (:sectors)""")
                .param("t", t.getId()).param("sectors", codes.isEmpty() ? List.of("") : codes).count() == 0;
    }

    /**
     * Locks the transfer's row for this write and checks the version read (400 {@code VERSION_REQUIRED}, 409
     * {@code VERSION_CONFLICT}); the version goes up even when only its items, approvals or mapping change, so a
     * second writer who read before this one is refused, and two approvers never both miss each other.
     */
    void lockAt(OrgTransfer t, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(t, LockModeType.PESSIMISTIC_WRITE);
        if (version != t.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This transfer was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        cs.getEm().lock(t, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
    }

    boolean isSender(OrgTransfer t) {
        return CurrentUser.organisationId().equals(t.getSenderOrgId());
    }

    List<OrgTransferItem> items(UUID transferId) {
        return OrgTransferItem.query(cs.getEm()).where(OrgTransferItem._transferId, transferId).andWhereIsNull(OrgTransferItem._deletedAt)
                .orderByAsc(OrgTransferItem._createdAt).thenByAsc(OrgTransferItem._id).list();
    }

    Map<UUID, List<FileView>> filesByItem(UUID transferId) {
        OrgTransfer t = cs.findById(OrgTransfer.class, transferId).orElseThrow(TransferService::notFound);
        boolean sender = isSender(t);
        Map<UUID, List<FileView>> out = new HashMap<>();
        OrgTransferFile.query(cs.getEm()).where(OrgTransferFile._transferId, transferId).andWhereIsNull(OrgTransferFile._deletedAt)
                .orderByAsc(OrgTransferFile._createdAt).list()
                .forEach(f -> out.computeIfAbsent(f.getItemId(), k -> new ArrayList<>()).add(new FileView(f.getId(),
                        sender ? f.getSourceMediaId() : f.getTargetMediaId(), f.getKind(), f.getLabel(),
                        f.getContentType(), f.getSize(), f.getCopyStatus())));
        return out;
    }

    /** A pending transfer past its date becomes EXPIRED (the next time either side touches it). */
    void expireIfDue(OrgTransfer t) {
        if (TransferRules.effective(t.getStatus(), t.getExpiresAt(), AppTime.now()) == OrgTransfer.Status.EXPIRED
                && t.getStatus() != OrgTransfer.Status.EXPIRED) {
            close(t, OrgTransfer.Status.EXPIRED);
            cs.save(t);
            cs.flush();
            event(t, "EXPIRED", OrgTransferEvent.Visibility.BOTH, Map.of());
            closeAssets(t, "EXPIRED");
        }
    }

    void close(OrgTransfer t, OrgTransfer.Status status) {
        t.setStatus(status);
        t.setClosedAt(AppTime.now());
    }

    /** TRANSFER_CLOSED on each asset, when the sender closes the transfer (the receiver's steps cannot write the sender's ledger). */
    void closeAssets(OrgTransfer t, String how) {
        if (!isSender(t) || t.getSentAt() == null) return;
        for (OrgTransferItem i : items(t.getId())) {
            ledger.record(i.getSourceAssetId(), AssetEventType.TRANSFER_CLOSED, Map.of("transferId", t.getId().toString(),
                    "number", t.getNumber(), "how", how));
        }
    }

    void decide(OrgTransfer t, OrgTransferApproval.Side side, int round, OrgTransferApproval.Decision decision, String note) {
        OrgTransferApproval a = new OrgTransferApproval();
        a.setId(JavaUtils.genId());
        a.setTransferId(t.getId());
        a.setSide(side);
        a.setRound(round);
        a.setMembershipId(CurrentUser.membershipId());
        a.setMemberName(access.memberNames(List.of(CurrentUser.membershipId())).get(CurrentUser.membershipId()));
        a.setDecision(decision);
        a.setNote(TransferRules.note(note, TransferRules.NOTE_MAX));
        a.setDecidedAt(AppTime.now());
        cs.save(a);
        cs.flush();
    }

    void event(OrgTransfer t, String type, OrgTransferEvent.Visibility visibility, Map<String, ?> data) {
        OrgTransferEvent e = new OrgTransferEvent();
        e.setId(JavaUtils.genId());
        e.setTransferId(t.getId());
        e.setType(type);
        e.setVisibility(visibility);
        e.setActorOrgId(CurrentUser.organisationId());
        RequestContext.find().ifPresent(ctx -> {
            e.setActorId(ctx.membershipId());
            if (ctx.membershipId() != null) e.setActorName(access.memberNames(List.of(ctx.membershipId())).get(ctx.membershipId()));
        });
        e.setAt(AppTime.now());
        e.setData(JSON.writeValueAsString(data == null ? Map.of() : data));
        cs.save(e);
        cs.flush();
        // the emails the step calls for, after it commits
        notifications.onEvent(t, type, data);
    }

    void audit(OrgTransfer t, UUID organisationId, String action) {
        audit.record(organisationId, CurrentUser.id(), action, "org_transfer", t.getId(),
                Map.of("number", t.getNumber(), "status", t.getStatus().name(), "sender", t.getSenderOrgCode(),
                        "receiver", t.getReceiverOrgCode()));
    }

    TransferView view(OrgTransfer t) {
        boolean sender = isSender(t);
        OrgTransfer.Status status = TransferRules.effective(t.getStatus(), t.getExpiresAt(), AppTime.now());
        int items = (int) OrgTransferItem.query(cs.getEm()).where(OrgTransferItem._transferId, t.getId())
                .andWhereIsNull(OrgTransferItem._deletedAt).count();
        List<ApprovalView> approvals = OrgTransferApproval.query(cs.getEm()).where(OrgTransferApproval._transferId, t.getId())
                .orderByAsc(OrgTransferApproval._decidedAt).list().stream()
                .map(a -> new ApprovalView(a.getSide(), a.getRound(), a.getMembershipId(), a.getMemberName(), a.getDecision(), a.getNote(),
                        a.getDecidedAt())).toList();
        // while the sender works on the changes asked for, the receiver sees none of the unsent terms (only its note)
        boolean hidden = !sender && status == OrgTransfer.Status.CHANGES_REQUESTED;
        return new TransferView(t.getId(), t.getNumber(), sender ? OrgTransferApproval.Side.SENDER : OrgTransferApproval.Side.RECEIVER,
                status, t.getReason(), hidden ? null : t.getReasonNote(), t.getHandoverMode(), hidden ? null : t.getPrice(),
                hidden ? null : t.getCurrency(), hidden ? null : t.getTerms(),
                hidden ? null : t.getNoteToReceiver(), t.getReceiverNote(), new Party(t.getSenderOrgName(), t.getSenderOrgCode()),
                new Party(t.getReceiverOrgName(), t.getReceiverOrgCode()), sender ? t.getSenderBranchId() : null,
                sender ? null : t.getReceiverBranchId(), hidden ? 0 : items,
                sender ? approversNeeded(t) : 0, approvals, t.getExpiresAt(), t.getSubmittedAt(), t.getSentAt(), t.getAcceptedAt(),
                t.getCompletedAt(), t.getClosedAt(), t.getCancelledReason(), t.getPublicCode(), sender ? t.getMovementId() : null,
                t.getCreatedAt(), sender ? t.getCreatedBy() : null, t.getVersion());
    }

    // ---- helpers

    private OrgTransfer mine(UUID id, Long version) {
        OrgTransfer t = visible(id);
        if (!isSender(t)) throw notFound();
        lockAt(t, version);
        return t;
    }

    /** The receiver's round: the number of times the transfer was sent (a resend after changes starts a new one). */
    int receiverRound(OrgTransfer t) {
        return (int) OrgTransferEvent.query(cs.getEm()).where(OrgTransferEvent._transferId, t.getId())
                .andWhere(OrgTransferEvent._type, "SENT").count();
    }

    /** The sender's approval round: the number of submissions so far (each submission starts one). */
    private int round(OrgTransfer t) {
        return (int) OrgTransferEvent.query(cs.getEm()).where(OrgTransferEvent._transferId, t.getId())
                .andWhere(OrgTransferEvent._type, "SUBMITTED").count();
    }

    private Set<UUID> approvedIn(UUID transferId, int round) {
        Set<UUID> out = new HashSet<>();
        OrgTransferApproval.query(cs.getEm()).where(OrgTransferApproval._transferId, transferId)
                .andWhere(OrgTransferApproval._side, OrgTransferApproval.Side.SENDER).andWhere(OrgTransferApproval._round, round)
                .andWhere(OrgTransferApproval._decision, OrgTransferApproval.Decision.APPROVED).list()
                .forEach(a -> out.add(a.getMembershipId()));
        return out;
    }

    /** One or two approvers: the settings, and the value (the price, else the assets' cost) against the threshold. */
    int approversNeeded(OrgTransfer t) {
        TransferSettings s = settings.current();
        BigDecimal value = t.getPrice();
        if (value == null) {
            value = cs.sql("SELECT coalesce(sum(a.acquisition_cost), 0) FROM org_transfer_item i JOIN asset a ON a.id = i.source_asset_id"
                    + " WHERE i.transfer_id = :t AND i.deleted_at IS NULL").param("t", t.getId()).scalar(BigDecimal.class);
        }
        return TransferRules.approversNeeded(s.getApproversRequired(), s.getApprovalThreshold(), value);
    }

    private UUID reachableBranch(UUID id) {
        try {
            return branches.getReachable(id).getId();
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        }
    }

    private boolean reachesBranch(UUID id) {
        try {
            branches.getReachable(id);
            return true;
        } catch (ApiError e) {
            return false;
        }
    }

    private static String currency(String currency) {
        String c = currency.trim().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Use a 3-letter currency code.", "CURRENCY_INVALID");
        return c;
    }

    static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Transfer not found", "TRANSFER_NOT_FOUND");
    }
}
