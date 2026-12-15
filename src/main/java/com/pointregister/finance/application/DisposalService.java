package com.pointregister.finance.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.approval.application.ApprovalRules;
import com.pointregister.approval.application.ApprovalService;
import com.pointregister.approval.domain.ApprovalRule;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetLeaving;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.finance.domain.AssetBook;
import com.pointregister.finance.domain.Book;
import com.pointregister.finance.domain.Disposal;
import com.pointregister.finance.domain.DisposalItem;
import com.pointregister.media.application.MediaService;
import com.pointregister.notification.application.NotificationService;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The disposal workflow (Phase 7):
 * <ol>
 *   <li><b>Request</b> (DRAFT): one asset or a lot, from the asset, a work order found beyond repair, with a reason, a
 *       method, the estimated proceeds and evidence. Changed freely while a draft.</li>
 *   <li><b>Submit</b> (PENDING_APPROVAL): the approval levels (subject DISPOSAL, kind the method, value the lot's net
 *       book value) and the extra steps of the assets' sectors or asked for (board of survey, trustees, donor). From
 *       then on the disposal holds its assets: nothing moves, changes hands or leaves another way.</li>
 *   <li><b>Approved</b>: every level and every extra step done. The assets may now be moved out ("Leaving for
 *       disposal") through a movement.</li>
 *   <li><b>Execute</b> (EXECUTED): buyer, date, actual proceeds (shared by net book value or by hand), costs and
 *       evidence. Each asset is disposed of in both books ({@link FinanceLedger#dispose}), then leaves the register
 *       (DISPOSED, its code retired).</li>
 * </ol>
 * Phase 3 exits and Phase 4 transfers skip to the last step: {@link Leaving} records them as executed disposals.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class DisposalService {
    static final String COUNTER = "disposal_number";
    static final String HOLD_KIND = "DISPOSAL";
    static final String MEDIA_TARGET = "disposal";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final EnumSet<Disposal.Status> OPEN = EnumSet.of(Disposal.Status.DRAFT, Disposal.Status.PENDING_APPROVAL, Disposal.Status.APPROVED);

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final ApprovalService approvals;
    private final OrgCounters counters;
    private final FinanceLedger finance;
    private final FinanceBooks books;
    private final MediaService media;
    private final NotificationService notices;

    public DisposalService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, ApprovalService approvals,
                           OrgCounters counters, FinanceLedger finance, FinanceBooks books, MediaService media, NotificationService notices) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.approvals = approvals;
        this.counters = counters;
        this.finance = finance;
        this.books = books;
        this.media = media;
        this.notices = notices;
    }

    /** {@code reservePrice}: the least an auction or tender may accept (Act 663 s.84); a public-sector auction or tender needs one. */
    public record NewDisposal(List<UUID> assetIds, Disposal.SourceType sourceType, UUID sourceId, Disposal.Method method, String reason,
                              BigDecimal estimatedProceeds, String currency, List<String> extraSteps, List<UUID> mediaIds, BigDecimal reservePrice) {
        public NewDisposal(List<UUID> assetIds, Disposal.SourceType sourceType, UUID sourceId, Disposal.Method method, String reason,
                           BigDecimal estimatedProceeds, String currency, List<String> extraSteps, List<UUID> mediaIds) {
            this(assetIds, sourceType, sourceId, method, reason, estimatedProceeds, currency, extraSteps, mediaIds, null);
        }
    }

    /** Only the values sent change; {@code assetIds} replaces the lot. */
    public record DisposalChange(Long version, List<UUID> assetIds, Disposal.Method method, String reason, BigDecimal estimatedProceeds,
                                 String currency, List<String> extraSteps, List<UUID> mediaIds, BigDecimal reservePrice) {
        public DisposalChange(Long version, List<UUID> assetIds, Disposal.Method method, String reason, BigDecimal estimatedProceeds,
                              String currency, List<String> extraSteps, List<UUID> mediaIds) {
            this(version, assetIds, method, reason, estimatedProceeds, currency, extraSteps, mediaIds, null);
        }
    }

    public record Submit(Long version) {
    }

    /** An approval: of the current level, or, with {@code extraStep}, of that extra step (its {@code reference} required). */
    public record Approve(String note, String extraStep, String reference) {
    }

    public record Reject(String note) {
    }

    public record Cancel(String note) {
    }

    public enum Allocation { BY_NBV, MANUAL }

    public record Share(UUID assetId, BigDecimal proceeds) {
    }

    /** {@code auctioneer}: who sold at an auction or tender; {@code witnesses}: who saw a destruction or scrapping (its certificate). */
    public record Execution(Long version, String buyer, LocalDate disposalDate, BigDecimal actualProceeds, BigDecimal costs,
                            Allocation allocation, List<Share> shares, UUID movementId, List<UUID> mediaIds, String auctioneer, List<String> witnesses) {
        public Execution(Long version, String buyer, LocalDate disposalDate, BigDecimal actualProceeds, BigDecimal costs,
                         Allocation allocation, List<Share> shares, UUID movementId, List<UUID> mediaIds) {
            this(version, buyer, disposalDate, actualProceeds, costs, allocation, shares, movementId, mediaIds, null, null);
        }
    }

    public record ExtraStep(String step, boolean done, UUID confirmedByMembershipId, OffsetDateTime confirmedAt, String reference, String note) {
    }

    public record ItemView(UUID assetId, String assetCode, String assetName, UUID branchId, String sectorCode, String assetStatus,
                           BigDecimal nbv, BigDecimal proceedsShare, BigDecimal gainLoss, BigDecimal taxProceeds) {
    }

    public record DisposalView(UUID id, String number, Disposal.Status status, Disposal.SourceType sourceType, UUID sourceId, String reason,
                               Disposal.Method method, BigDecimal estimatedProceeds, BigDecimal actualProceeds, BigDecimal costs, String currency,
                               String buyer, LocalDate disposalDate, UUID movementId, List<ExtraStep> extraSteps, UUID branchId,
                               UUID requestedByMembershipId, OffsetDateTime executedAt, String cancelReason, BigDecimal totalNbv,
                               BigDecimal totalGainLoss, List<ItemView> items, OffsetDateTime createdAt, String createdBy, long version,
                               ApprovalService.State approval, BigDecimal reservePrice, String auctioneer, List<String> witnesses) {
    }

    // ---- the request

    /**
     * {@code POST /disposals}: a DRAFT. 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}, {@code METHOD_REQUIRED},
     * {@code METHOD_INVALID}, {@code REASON_REQUIRED}, {@code AMOUNT_INVALID}, {@code CURRENCY_INVALID},
     * {@code EXTRA_STEP_INVALID}, {@code SOURCE_INVALID}; 404 {@code ASSET_NOT_FOUND}; 409 {@code ASSET_DISPOSED},
     * {@code ASSET_IN_DISPOSAL}; then the checks of attaching each file.
     */
    @Transactional
    public DisposalView create(NewDisposal in) {
        List<UUID> ids = DisposalRules.assets(in.assetIds());
        Disposal.Method method = DisposalRules.method(in.method());
        String reason = DisposalRules.reason(in.reason());
        BigDecimal estimate = DisposalRules.amount(in.estimatedProceeds());
        String currency = DisposalRules.currency(in.currency());
        Set<String> asked = DisposalRules.extraSteps(in.extraSteps());
        List<AssetLedger.AssetRef> assets = checkAssets(ids, null);
        Disposal.SourceType source = in.sourceType() == null ? Disposal.SourceType.ASSET : in.sourceType();
        checkSource(source, in.sourceId(), ids);

        Disposal d = new Disposal();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(CurrentUser.organisationId());
        d.setNumber(DisposalRules.number(AppTime.today().getYear(), counters.next(CurrentUser.organisationId(), COUNTER)));
        d.setStatus(Disposal.Status.DRAFT);
        d.setSourceType(source);
        d.setSourceId(source == Disposal.SourceType.ASSET ? null : in.sourceId());
        d.setReason(reason);
        d.setMethod(method);
        d.setEstimatedProceeds(estimate);
        d.setReservePrice(DisposalRules.amount(in.reservePrice()));
        d.setCurrency(currency != null ? currency : assets.getFirst().currency() != null ? assets.getFirst().currency() : "GHS");
        d.setBranchId(commonBranch(assets));
        d.setRequestedByMembershipId(CurrentUser.membershipId());
        d.setApprovalExtra(extra(asked, null));
        cs.save(d);
        cs.flush();
        setItems(d, ids);
        attach(d, in.mediaIds());
        return view(d);
    }

    /** {@code PATCH /disposals/{id}}: a draft only (409 {@code DISPOSAL_NOT_DRAFT}); the checks of {@link #create}. */
    @Transactional
    public DisposalView update(UUID id, DisposalChange in) {
        Disposal d = locked(id, in.version());
        if (d.getStatus() != Disposal.Status.DRAFT) {
            throw new ApiError(HttpStatus.CONFLICT, "Only a draft can be changed.", "DISPOSAL_NOT_DRAFT");
        }
        if (in.assetIds() != null) {
            List<UUID> ids = DisposalRules.assets(in.assetIds());
            List<AssetLedger.AssetRef> assets = checkAssets(ids, d.getId());
            if (d.getSourceType() == Disposal.SourceType.WORK_ORDER) checkSource(d.getSourceType(), d.getSourceId(), ids);
            d.setBranchId(commonBranch(assets));
            setItems(d, ids);
        }
        if (in.method() != null) d.setMethod(DisposalRules.method(in.method()));
        if (in.reason() != null) d.setReason(DisposalRules.reason(in.reason()));
        if (in.estimatedProceeds() != null) d.setEstimatedProceeds(DisposalRules.amount(in.estimatedProceeds()));
        if (in.reservePrice() != null) d.setReservePrice(DisposalRules.amount(in.reservePrice()));
        String currency = DisposalRules.currency(in.currency());
        if (currency != null) d.setCurrency(currency);
        if (in.extraSteps() != null) d.setApprovalExtra(extra(DisposalRules.extraSteps(in.extraSteps()), null));
        cs.save(d);
        cs.flush();
        attach(d, in.mediaIds());
        return view(d);
    }

    /**
     * {@code POST /disposals/{id}/submit}: into the approval levels and extra steps; with none applying it is approved
     * at once. 400 {@code EVIDENCE_REQUIRED}; 409 {@code DISPOSAL_NOT_DRAFT}, {@code VERSION_CONFLICT}, {@code ASSET_HELD}
     * (an open movement, stock-take, exit ...), {@code ASSET_DISPOSED}.
     */
    @Transactional
    public DisposalView submit(UUID id, Submit in) {
        Disposal d = locked(id, in == null ? null : in.version());
        if (d.getStatus() != Disposal.Status.DRAFT) {
            throw new ApiError(HttpStatus.CONFLICT, "Only a draft can be submitted.", "DISPOSAL_NOT_DRAFT");
        }
        if (media.listFor(MEDIA_TARGET, d.getId()).isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Add at least one document or photo as evidence.", "EVIDENCE_REQUIRED");
        }
        List<UUID> ids = assetIds(d);
        List<AssetLedger.AssetRef> assets = checkAssets(ids, d.getId());
        // the rows locked in a stable order: an exit, movement or another disposal on them waits, then sees this hold
        for (UUID a : ids.stream().sorted().toList()) {
            AssetLedger.AssetRef ref = ledger.lockCurrent(a);
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, (ref.code() == null ? ref.name() : ref.code()) + " is held by someone: take it back first.",
                        "ASSET_IN_CUSTODY");
            }
        }
        checkAssets(ids, d.getId());
        ledger.requireFree(ids, AssetHold.Purpose.DISPOSE, HOLD_KIND, d.getId());
        // the sectors' own steps join those asked for
        Set<String> sectors = new TreeSet<>();
        assets.forEach(a -> sectors.add(a.sectorCode()));
        DisposalRules.requireReserve(d.getMethod(), sectors, d.getReservePrice());
        boolean anyMissing = assets.stream().anyMatch(a -> a.status() == Asset.Status.MISSING);
        d.setApprovalExtra(extra(DisposalRules.requiredSteps(sectors, steps(d).keySet(), d.getMethod(), anyMissing), d.getApprovalExtra()));
        d.setStatus(Disposal.Status.PENDING_APPROVAL);
        cs.save(d);
        cs.flush();
        ApprovalService.State state = approvals.open(ApprovalRule.Subject.DISPOSAL, d.getId(), d.getMethod().name(), nbv(ids));
        settle(d, state);
        return view(d);
    }

    /**
     * {@code POST /disposals/{id}/approve}: the current level, or an extra step (its reference: the board's minute, the
     * trustees' resolution, the donor's letter). 404 {@code DISPOSAL_NOT_FOUND}; 409 {@code DISPOSAL_CLOSED},
     * {@code EXTRA_STEP_DONE}, {@code SELF_APPROVAL}; 400 {@code EXTRA_STEP_INVALID}, {@code REFERENCE_REQUIRED},
     * {@code EXTRA_STEP_REQUIRED} (the levels are done: say which step); then the approval's checks.
     */
    @Transactional
    public DisposalView approve(UUID id, Approve in) {
        Disposal d = lockedAnyVersion(id);
        requirePending(d);
        String step = in == null || in.extraStep() == null || in.extraStep().isBlank() ? null : in.extraStep().strip().toUpperCase(Locale.ROOT);
        if (step != null) {
            Map<String, ExtraStep> steps = steps(d);
            if (!steps.containsKey(step)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "This disposal has no " + step + " step.", "EXTRA_STEP_INVALID");
            }
            if (steps.get(step).done()) throw new ApiError(HttpStatus.CONFLICT, "This step is done.", "EXTRA_STEP_DONE");
            if (CurrentUser.membershipId() != null && CurrentUser.membershipId().equals(d.getRequestedByMembershipId())) {
                throw new ApiError(HttpStatus.CONFLICT, "The requester cannot confirm an extra step.", "SELF_APPROVAL");
            }
            String reference = in.reference() == null ? null : in.reference().strip();
            if (reference == null || reference.isEmpty() || reference.length() > 200) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Give the reference of the decision (at most 200 characters).", "REFERENCE_REQUIRED");
            }
            ObjectNode root = (ObjectNode) JSON.readTree(d.getApprovalExtra());
            ObjectNode s = root.putObject(step);
            s.put("required", true);
            s.put("confirmedBy", CurrentUser.membershipId() == null ? null : CurrentUser.membershipId().toString());
            s.put("confirmedAt", AppTime.now().toString());
            s.put("reference", reference);
            String note = ApprovalRules.note(in.note());
            if (note != null) s.put("note", note);
            d.setApprovalExtra(root.toString());
            cs.save(d);
            cs.flush();
            settle(d, approvals.state(ApprovalRule.Subject.DISPOSAL, d.getId()));
            return view(d);
        }
        ApprovalService.State current = approvals.state(ApprovalRule.Subject.DISPOSAL, d.getId());
        if (current.outcome() == ApprovalRules.Outcome.APPROVED) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The approval levels are done: confirm the extra steps.", "EXTRA_STEP_REQUIRED");
        }
        ApprovalService.State state = approvals.decide(ApprovalRule.Subject.DISPOSAL, d.getId(), true, in == null ? null : in.note(),
                branchesOf(d), sectorsOf(d));
        settle(d, state);
        return view(d);
    }

    /** {@code POST /disposals/{id}/reject}: ends the request (a note says why). 409 {@code DISPOSAL_CLOSED}; 400 {@code NOTE_REQUIRED}. */
    @Transactional
    public DisposalView reject(UUID id, Reject in) {
        Disposal d = lockedAnyVersion(id);
        requirePending(d);
        requireNoRemoval(d);
        String note = ApprovalRules.note(in == null ? null : in.note());
        if (note == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the request is rejected.", "NOTE_REQUIRED");
        ApprovalService.State current = approvals.state(ApprovalRule.Subject.DISPOSAL, d.getId());
        if (current.outcome() == ApprovalRules.Outcome.PENDING) {
            approvals.decide(ApprovalRule.Subject.DISPOSAL, d.getId(), false, note, branchesOf(d), sectorsOf(d));
        } else {
            // the levels are done and an extra step (board, trustees, donor) says no: someone who may approve records it
            if (!access.can("DISPOSAL_APPROVE")) {
                throw new ApiError(HttpStatus.FORBIDDEN, "Only an approver can record the rejection.", "APPROVER_ROLE_REQUIRED");
            }
        }
        d.setStatus(Disposal.Status.REJECTED);
        d.setCancelReason(note.length() > 1000 ? note.substring(0, 1000) : note);
        cs.save(d);
        cs.flush();
        tell(d, "rejected", "Disposal " + d.getNumber() + " was rejected", "Disposal " + d.getNumber() + " was rejected: " + note);
        return view(d);
    }

    /**
     * {@code POST /disposals/{id}/cancel}: the requester, or someone who may approve disposals, withdraws an open
     * disposal (not one executed). 403 {@code NOT_YOUR_REQUEST}; 409 {@code DISPOSAL_CLOSED}.
     */
    @Transactional
    public DisposalView cancel(UUID id, Cancel in) {
        Disposal d = lockedAnyVersion(id);
        if (!OPEN.contains(d.getStatus())) throw closed(d);
        requireNoRemoval(d);
        if (!Objects.equals(d.getRequestedByMembershipId(), CurrentUser.membershipId()) && !access.can("DISPOSAL_APPROVE")) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the requester or an approver can cancel this disposal.", "NOT_YOUR_REQUEST");
        }
        String note = ApprovalRules.note(in == null ? null : in.note());
        if (d.getStatus() != Disposal.Status.DRAFT) approvals.cancel(ApprovalRule.Subject.DISPOSAL, d.getId());
        d.setStatus(Disposal.Status.CANCELLED);
        d.setCancelReason(note);
        cs.save(d);
        cs.flush();
        return view(d);
    }

    // ---- carrying out

    /**
     * {@code POST /disposals/{id}/execute}: carries out an approved disposal. Each asset's share of the proceeds (by net
     * book value, or by hand) and of the costs is posted in both books, then the asset leaves the register. 400
     * {@code DATE_REQUIRED}, {@code DATE_IN_FUTURE}, {@code PROCEEDS_REQUIRED}, {@code PROCEEDS_NOT_ALLOWED},
     * {@code BUYER_REQUIRED}, {@code AMOUNT_INVALID}, {@code SHARES_INVALID}, {@code EVIDENCE_REQUIRED},
     * {@code TEXT_TOO_LONG}; 404 {@code MOVEMENT_NOT_FOUND}; 409 {@code DISPOSAL_NOT_APPROVED}, {@code VERSION_CONFLICT},
     * {@code ASSET_IN_CUSTODY}, {@code ASSET_HELD} (the removal movement still open ...), {@code DISPOSAL_BEFORE_POSTED}
     * (dated before a posted run), {@code ASSET_DISPOSED}.
     */
    @Transactional
    public DisposalView execute(UUID id, Execution in) {
        Disposal d = locked(id, in.version());
        if (d.getStatus() != Disposal.Status.APPROVED) {
            throw new ApiError(HttpStatus.CONFLICT, "Only an approved disposal can be carried out.", "DISPOSAL_NOT_APPROVED");
        }
        BigDecimal proceeds = DisposalRules.amount(in.actualProceeds());
        BigDecimal costs = DisposalRules.amount(in.costs());
        String buyer = in.buyer() == null || in.buyer().isBlank() ? null : in.buyer().strip();
        if (buyer != null && buyer.length() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 200 characters.", "TEXT_TOO_LONG");
        DisposalRules.requireExecution(d.getMethod(), in.disposalDate(), AppTime.today(), proceeds, buyer);
        DisposalRules.requireAtLeastReserve(d.getMethod(), d.getReservePrice(), proceeds);
        String auctioneer = in.auctioneer() == null || in.auctioneer().isBlank() ? null : in.auctioneer().strip();
        if (auctioneer != null && auctioneer.length() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 200 characters.", "TEXT_TOO_LONG");
        List<String> witnesses = DisposalRules.witnesses(in.witnesses());
        List<UUID> evidence = in.mediaIds() == null ? List.of() : in.mediaIds().stream().filter(Objects::nonNull).distinct().toList();
        if (evidence.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Add the receipt, auction report or certificate as evidence.", "EVIDENCE_REQUIRED");
        }
        List<UUID> ids = assetIds(d);
        if (in.movementId() != null) requireMovement(in.movementId(), ids);
        UUID org = CurrentUser.organisationId();
        // the rows locked in a stable order, then nothing may hold them but this disposal
        List<UUID> ordered = ids.stream().sorted().toList();
        for (UUID a : ordered) {
            AssetLedger.AssetRef ref = ledger.lockCurrent(a);
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, (ref.code() == null ? ref.name() : ref.code()) + " is held by someone: take it back first.",
                        "ASSET_IN_CUSTODY");
            }
            if (ref.status() == Asset.Status.DISPOSED || ref.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, "An asset of the disposal has left the register already.", "ASSET_DISPOSED");
            }
        }
        ledger.requireFree(ids, AssetHold.Purpose.DISPOSE, HOLD_KIND, d.getId());
        for (UUID a : ids) books.sync(org, a);
        LinkedHashMap<UUID, BigDecimal> weights = new LinkedHashMap<>(nbvs(ids, null));
        Map<UUID, BigDecimal> shares = in.allocation() == Allocation.MANUAL
                ? DisposalRules.manual(proceeds, ids, in.shares() == null ? null : toMap(in.shares()))
                : DisposalRules.allocate(proceeds, weights);
        // costs follow the proceeds (by net book value when there are none)
        LinkedHashMap<UUID, BigDecimal> costWeights = proceeds.signum() > 0 ? new LinkedHashMap<>(shares) : weights;
        Map<UUID, BigDecimal> costShares = DisposalRules.allocate(costs == null ? BigDecimal.ZERO : costs, costWeights);

        d.setBuyer(buyer);
        d.setAuctioneer(auctioneer);
        d.setWitnesses(new ArrayList<>(witnesses));
        d.setDisposalDate(in.disposalDate());
        d.setActualProceeds(proceeds);
        d.setCosts(costs);
        d.setMovementId(in.movementId());
        for (UUID m : evidence) media.attach(m, MEDIA_TARGET, d.getId(), true);
        Map<UUID, DisposalItem> items = items(d);
        for (UUID a : ids) {
            FinanceLedger.Disposed r = finance.dispose(org, a, in.disposalDate(), shares.get(a), costShares.get(a), "DISPOSAL", d.getId(), d.getNumber());
            DisposalItem item = items.get(a);
            item.setProceedsShare(shares.get(a));
            item.setNbvAtDisposal(r.nbv());
            item.setGainLossAccounting(r.gainLoss());
            item.setTaxProceeds(r.taxProceeds());
            cs.save(item);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("disposalId", d.getId().toString());
            data.put("number", d.getNumber());
            data.put("method", d.getMethod().name());
            data.put("disposalDate", in.disposalDate().toString());
            data.put("proceeds", shares.get(a));
            ledger.apply(a, AssetEventType.DISPOSED, AssetLedger.Change.none().withStatus(Asset.Status.DISPOSED), data);
        }
        d.setStatus(Disposal.Status.EXECUTED);
        d.setExecutedAt(AppTime.now());
        cs.save(d);
        cs.flush();
        tell(d, "executed", "Disposal " + d.getNumber() + " was carried out",
                "Disposal " + d.getNumber() + " (" + ids.size() + (ids.size() == 1 ? " asset" : " assets") + ") was carried out on "
                        + in.disposalDate() + ". The assets have left the register.");
        return view(d);
    }

    // ---- the certificate

    public record Pdf(String fileName, byte[] bytes) {
    }

    /**
     * {@code GET /disposals/{id}/certificate}: the disposal certificate of an executed disposal: what left, how, to whom,
     * for what, who requested and approved it, with lines to sign. 404 {@code DISPOSAL_NOT_FOUND}; 409
     * {@code DISPOSAL_NOT_EXECUTED}.
     */
    public Pdf certificate(UUID id) {
        Disposal d = disposal(id);
        if (d.getStatus() != Disposal.Status.EXECUTED) {
            throw new ApiError(HttpStatus.CONFLICT, "The certificate is issued once the disposal is carried out.", "DISPOSAL_NOT_EXECUTED");
        }
        java.time.format.DateTimeFormatter day = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
        com.pointregister.report.application.ReportDocument.TableBuilder rows =
                new com.pointregister.report.application.ReportDocument.TableBuilder("Assets disposed of",
                        com.pointregister.report.application.ReportLayouts.DISPOSAL_CERTIFICATE);
        int n = 0;
        for (DisposalItem i : items(d).values()) {
            Asset a = cs.findById(Asset.class, i.getAssetId()).orElse(null);
            String serial = cs.sql("SELECT attributes ->> 'serial_number' FROM asset WHERE id = :id").param("id", i.getAssetId()).scalar(String.class);
            rows.row(++n, a == null ? null : a.getCode(), a == null ? null : a.getName(), serial, i.getProceedsShare());
        }
        List<com.pointregister.report.application.ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Disposal", d.getNumber()));
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Date", d.getDisposalDate() == null ? "" : day.format(d.getDisposalDate())));
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Method", label(d.getMethod().name())));
        if (d.getBuyer() != null) facts.add(new com.pointregister.report.application.ReportDocument.Fact(
                d.getMethod() == Disposal.Method.DONATION ? "Recipient" : "Buyer", d.getBuyer()));
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Proceeds",
                d.getCurrency() + " " + String.format(Locale.ENGLISH, "%,.2f", d.getActualProceeds() == null ? BigDecimal.ZERO : d.getActualProceeds())));
        if (d.getCosts() != null && d.getCosts().signum() > 0) facts.add(new com.pointregister.report.application.ReportDocument.Fact("Disposal costs",
                d.getCurrency() + " " + String.format(Locale.ENGLISH, "%,.2f", d.getCosts())));
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Reason", d.getReason()));
        facts.add(new com.pointregister.report.application.ReportDocument.Fact("Assets", String.valueOf(n)));
        List<UUID> people = new ArrayList<>();
        if (d.getRequestedByMembershipId() != null) people.add(d.getRequestedByMembershipId());
        ApprovalService.State approval = approvals.state(ApprovalRule.Subject.DISPOSAL, d.getId());
        approval.steps().forEach(st -> {
            if (st.decidedByMembershipId() != null) people.add(st.decidedByMembershipId());
        });
        Map<UUID, String> names = access.memberNames(people);
        if (d.getRequestedByMembershipId() != null && names.get(d.getRequestedByMembershipId()) != null) {
            facts.add(new com.pointregister.report.application.ReportDocument.Fact("Requested by", names.get(d.getRequestedByMembershipId())));
        }
        List<String> approvers = approval.steps().stream().filter(st -> st.decidedByMembershipId() != null)
                .map(st -> "Level " + st.level() + ": " + names.getOrDefault(st.decidedByMembershipId(), "")).toList();
        if (!approvers.isEmpty()) facts.add(new com.pointregister.report.application.ReportDocument.Fact("Approved by", String.join("; ", approvers)));
        for (ExtraStep st : steps(d).values()) {
            if (st.done()) facts.add(new com.pointregister.report.application.ReportDocument.Fact(label(st.step()), st.reference()));
        }
        if (d.getReservePrice() != null) facts.add(new com.pointregister.report.application.ReportDocument.Fact("Reserve price",
                d.getCurrency() + " " + String.format(Locale.ENGLISH, "%,.2f", d.getReservePrice())));
        if (d.getAuctioneer() != null) facts.add(new com.pointregister.report.application.ReportDocument.Fact("Auctioneer", d.getAuctioneer()));
        String org = cs.sql("SELECT name FROM organisation WHERE id = :id").param("id", d.getOrganisationId()).scalar(String.class);
        DisposalRules.Certificate kind = DisposalRules.certificate(d.getMethod());
        List<String> signatures = new ArrayList<>();
        switch (kind) {
            case SALE -> {
                // certificate of sale (Stores Regulations, Form SMM11): the auctioneer's account goes to the Auditor-General
                signatures.add("Sold by (for " + org + ")");
                if (d.getAuctioneer() != null) signatures.add("Auctioneer: " + d.getAuctioneer());
                signatures.add("Bought by: " + Objects.requireNonNullElse(d.getBuyer(), ""));
            }
            case DESTRUCTION -> {
                // certificate of destruction (Form SMM12): destroyed in the presence of the witnesses
                signatures.add("Destroyed by (for " + org + ")");
                if (d.getWitnesses().isEmpty()) signatures.add("Witness");
                d.getWitnesses().forEach(w -> signatures.add("Witness: " + w));
            }
            case GENERAL -> {
                signatures.add("Disposed of by (for " + org + ")");
                signatures.add(d.getBuyer() == null ? "Witness" : "Received by (" + d.getBuyer() + ")");
            }
        }
        com.pointregister.report.application.ReportDocument doc = new com.pointregister.report.application.ReportDocument(
                kind.title + " " + d.getNumber(), org, facts, List.of(rows.build()), null, null, true, signatures);
        return new Pdf("disposal-certificate-" + d.getNumber() + ".pdf", com.pointregister.report.application.JasperPdf.render(doc));
    }

    private static String label(String code) {
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ---- reading

    /** One disposal with its assets and approval. 404 {@code DISPOSAL_NOT_FOUND} (also when one of its assets is out of reach). */
    public DisposalView get(UUID id) {
        return view(disposal(id));
    }

    /** Disposals whose assets are all in reach, newest first; by status and method, the active branch (subtree) and sector. */
    public PagedResult<DisposalView> list(Pageable pageable, Disposal.Status status, Disposal.Method method, UUID branchId, String sector) {
        StringBuilder sql = new StringBuilder("SELECT d.id FROM disposal d WHERE d.deleted_at IS NULL");
        Map<String, Object> p = new HashMap<>();
        BranchScope scope = access.scope();
        var sectors = access.sectorScope();
        // nothing of a lot out of reach: every asset reached (branch and sector)
        StringBuilder out = new StringBuilder();
        if (!scope.all()) {
            List<UUID> reach = branches.reachableIds(scope);
            out.append(" OR a.branch_id NOT IN (:reach)");
            p.put("reach", reach.isEmpty() ? List.of(new UUID(0, 0)) : reach);
        }
        if (!sectors.all()) {
            out.append(" OR a.sector_code NOT IN (:sectors)");
            p.put("sectors", sectors.codes().isEmpty() ? List.of("") : sectors.codes());
        }
        if (!out.isEmpty()) {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM disposal_item i JOIN asset a ON a.id = i.asset_id WHERE i.disposal_id = d.id")
                    .append(" AND i.deleted_at IS NULL AND (false").append(out).append("))");
        }
        if (branchId != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM disposal_item i JOIN asset a ON a.id = i.asset_id JOIN branch b ON b.id = a.branch_id")
                    .append(" WHERE i.disposal_id = d.id AND i.deleted_at IS NULL AND b.path <@ CAST(:path AS ltree))");
            p.put("path", branches.getReachable(branchId).getPath());
        }
        if (sector != null && !sector.isBlank()) {
            String s = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(s);
            sql.append(" AND EXISTS (SELECT 1 FROM disposal_item i JOIN asset a ON a.id = i.asset_id WHERE i.disposal_id = d.id")
                    .append(" AND i.deleted_at IS NULL AND a.sector_code = :sector)");
            p.put("sector", s);
        }
        if (status != null) {
            sql.append(" AND d.status = :status");
            p.put("status", status.name());
        }
        if (method != null) {
            sql.append(" AND d.method = :method");
            p.put("method", method.name());
        }
        sql.append(" ORDER BY d.created_at DESC, d.id");
        QueryBuilder<?> q = cs.sql(sql.toString()).params(p);
        PagedResult<UUID> ids = Pagination.nativePage(q, pageable, r -> (UUID) r.get("id"));
        Map<UUID, Disposal> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) Disposal.query(cs.getEm()).whereIn(Disposal._id, ids.pageResult()).list().forEach(x -> byId.put(x.getId(), x));
        return Pagination.withContent(ids, ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).map(this::view).toList());
    }

    // ---- helpers

    /** The assets can go in a disposal: reachable, still on the register, in no other open disposal. */
    private List<AssetLedger.AssetRef> checkAssets(List<UUID> ids, UUID self) {
        List<AssetLedger.AssetRef> assets = ledger.reachable(ids);
        for (AssetLedger.AssetRef a : assets) {
            if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, (a.code() == null ? a.name() : a.code()) + " has left the register already.", "ASSET_DISPOSED");
            }
        }
        List<String> taken = cs.sql("""
                        SELECT d.number FROM disposal_item i JOIN disposal d ON d.id = i.disposal_id
                        WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND d.deleted_at IS NULL
                          AND d.status IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED') AND d.id <> :self""")
                .param("ids", ids).param("self", self == null ? new UUID(0, 0) : self).list(r -> r.getString(0));
        if (!taken.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "An asset is already in disposal " + taken.getFirst() + ".", "ASSET_IN_DISPOSAL");
        }
        return assets;
    }

    /** A work order source: one of these assets' work orders, completed and found beyond repair (400 {@code SOURCE_INVALID}). */
    private void checkSource(Disposal.SourceType source, UUID sourceId, List<UUID> ids) {
        switch (source) {
            case ASSET -> {
            }
            case WORK_ORDER -> {
                Long n = sourceId == null ? 0L : cs.sql("""
                                SELECT count(*) FROM work_order WHERE id = :id AND asset_id IN (:ids) AND beyond_repair AND deleted_at IS NULL""")
                        .param("id", sourceId).param("ids", ids).scalar(Long.class);
                if (n == null || n == 0) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "Name a work order of one of these assets that found it beyond repair.", "SOURCE_INVALID");
                }
            }
            default -> throw new ApiError(HttpStatus.BAD_REQUEST, "Exits and transfers record their disposals themselves.", "SOURCE_INVALID");
        }
    }

    private void setItems(Disposal d, List<UUID> ids) {
        Map<UUID, DisposalItem> current = items(d);
        for (DisposalItem i : current.values()) {
            if (!ids.contains(i.getAssetId())) cs.delete(i);
        }
        cs.flush();
        for (UUID a : ids) {
            if (current.containsKey(a)) continue;
            DisposalItem i = new DisposalItem();
            i.setId(JavaUtils.genId());
            i.setOrganisationId(d.getOrganisationId());
            i.setDisposalId(d.getId());
            i.setAssetId(a);
            cs.save(i);
        }
        cs.flush();
    }

    private void attach(Disposal d, List<UUID> mediaIds) {
        if (mediaIds == null) return;
        for (UUID m : mediaIds.stream().filter(Objects::nonNull).distinct().toList()) media.attach(m, MEDIA_TARGET, d.getId(), true);
    }

    /** Approved once every level and every extra step is done; then the requester and those who carry out hear of it. */
    private void settle(Disposal d, ApprovalService.State state) {
        if (state.outcome() == ApprovalRules.Outcome.REJECTED) {
            d.setStatus(Disposal.Status.REJECTED);
            cs.save(d);
            cs.flush();
            return;
        }
        if (state.outcome() != ApprovalRules.Outcome.APPROVED) return;
        if (steps(d).values().stream().anyMatch(s -> !s.done())) return;
        d.setStatus(Disposal.Status.APPROVED);
        cs.save(d);
        cs.flush();
        tell(d, "approved", "Disposal " + d.getNumber() + " is approved", "Disposal " + d.getNumber() + " is approved and can be carried out.");
    }

    /** FINANCE_DISPOSAL to the requester and to those who may carry out disposals where the assets are. */
    private void tell(Disposal d, String what, String title, String body) {
        Set<UUID> people = new LinkedHashSet<>();
        if (d.getRequestedByMembershipId() != null) people.add(d.getRequestedByMembershipId());
        if (!"rejected".equals(what)) {
            access.recipients(d.getOrganisationId(), "DISPOSAL_EXECUTE", branchesOf(d), sectorsOf(d), List.of())
                    .forEach(r -> people.add(r.membershipId()));
        }
        // only those who can open the disposal: they reach every branch of the lot (and its sectors)
        for (UUID b : branchesOf(d)) {
            if (people.isEmpty()) break;
            people.retainAll(access.inReach(d.getOrganisationId(), null, people, List.of(b), sectorsOf(d)));
        }
        if (CurrentUser.membershipId() != null) people.remove(CurrentUser.membershipId());
        if (people.isEmpty()) return;
        notices.publish(NotificationService.Event.of("FINANCE_DISPOSAL", d.getOrganisationId(), people, title, body)
                .about("disposal", d.getId(), "/disposals/" + d.getId()).branch(d.getBranchId()).once("DISPOSAL:" + d.getId() + ":" + what));
    }

    private Map<String, ExtraStep> steps(Disposal d) {
        Map<String, ExtraStep> out = new TreeMap<>();
        JsonNode root = JSON.readTree(d.getApprovalExtra() == null ? "{}" : d.getApprovalExtra());
        for (Map.Entry<String, JsonNode> e : root.properties()) {
            JsonNode s = e.getValue();
            if (!s.isObject()) continue;
            String at = text(s, "confirmedAt");
            String by = text(s, "confirmedBy");
            out.put(e.getKey(), new ExtraStep(e.getKey(), at != null, by == null ? null : UUID.fromString(by),
                    at == null ? null : OffsetDateTime.parse(at), text(s, "reference"), text(s, "note")));
        }
        return out;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    /** The extra steps as stored: those named, keeping what was already confirmed in {@code previous}. */
    private static String extra(Set<String> steps, String previous) {
        ObjectNode before = previous == null ? JSON.createObjectNode() : (ObjectNode) JSON.readTree(previous);
        ObjectNode root = JSON.createObjectNode();
        for (String s : steps) {
            JsonNode had = before.get(s);
            if (had != null && had.isObject()) root.set(s, had);
            else root.putObject(s).put("required", true);
        }
        return root.toString();
    }

    private Disposal disposal(UUID id) {
        Disposal d = id == null ? null : Disposal.query(cs.getEm()).where(Disposal._id, id).andWhereIsNull(Disposal._deletedAt).execute();
        if (d == null) throw notFound();
        List<UUID> ids = assetIds(d);
        if (!ids.isEmpty()) {
            try {
                ledger.reachable(ids);
            } catch (ApiError e) {
                throw notFound();
            }
        }
        return d;
    }

    /** The disposal with its row locked, whatever version the caller read (decisions race each other, not the editor). */
    private Disposal lockedAnyVersion(UUID id) {
        Disposal d = disposal(id);
        cs.getEm().refresh(d, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        return d;
    }

    /**
     * 409 {@code REMOVAL_IN_PROGRESS} while a "Leaving for disposal" movement of these assets is under way: it can be
     * completed only by carrying out the disposal, so withdrawing now would strand the assets.
     */
    private void requireNoRemoval(Disposal d) {
        List<UUID> ids = assetIds(d);
        if (ids.isEmpty()) return;
        List<String> open = cs.sql("""
                        SELECT DISTINCT m.number FROM movement m JOIN movement_item mi ON mi.movement_id = m.id
                        WHERE mi.asset_id IN (:ids) AND m.type = 'DISPOSAL' AND m.deleted_at IS NULL
                          AND m.status NOT IN ('REQUESTED', 'APPROVED', 'COMPLETED', 'CANCELLED')""")
                .param("ids", ids).list(r -> r.getString(0));
        if (!open.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Movement " + open.getFirst() + " is taking the assets out for disposal: carry the disposal out.",
                    "REMOVAL_IN_PROGRESS");
        }
    }

    private Disposal locked(UUID id, Long version) {
        Disposal d = disposal(id);
        cs.getEm().refresh(d, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != d.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This disposal was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        return d;
    }

    private static void requirePending(Disposal d) {
        if (d.getStatus() != Disposal.Status.PENDING_APPROVAL) throw closed(d);
    }

    private static ApiError closed(Disposal d) {
        return new ApiError(HttpStatus.CONFLICT, "This disposal is " + d.getStatus().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                "DISPOSAL_CLOSED");
    }

    static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Disposal not found", "DISPOSAL_NOT_FOUND");
    }

    private Map<UUID, DisposalItem> items(Disposal d) {
        Map<UUID, DisposalItem> out = new LinkedHashMap<>();
        DisposalItem.query(cs.getEm()).where(DisposalItem._disposalId, d.getId()).andWhereIsNull(DisposalItem._deletedAt)
                .orderByAsc(DisposalItem._createdAt).list().forEach(i -> out.put(i.getAssetId(), i));
        return out;
    }

    private List<UUID> assetIds(Disposal d) {
        return new ArrayList<>(items(d).keySet());
    }

    private List<UUID> branchesOf(Disposal d) {
        List<UUID> ids = assetIds(d);
        if (ids.isEmpty()) return List.of();
        return cs.sql("SELECT DISTINCT branch_id FROM asset WHERE id IN (:ids)").param("ids", ids).list(r -> (UUID) r.get(0));
    }

    private List<String> sectorsOf(Disposal d) {
        List<UUID> ids = assetIds(d);
        if (ids.isEmpty()) return List.of();
        return cs.sql("SELECT DISTINCT sector_code FROM asset WHERE id IN (:ids)").param("ids", ids).list(r -> r.getString(0));
    }

    private static UUID commonBranch(List<AssetLedger.AssetRef> assets) {
        Set<UUID> b = new HashSet<>();
        assets.forEach(a -> b.add(a.branchId()));
        return b.size() == 1 ? b.iterator().next() : null;
    }

    /** The lot's net book value in the accounting book (an asset with no book yet: its cost), the value the approval levels go by. */
    private BigDecimal nbv(List<UUID> ids) {
        return nbvs(ids, null).values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * The net book value of each asset in the accounting book (one with no book yet, or disposed of: its cost), read in
     * bulk; {@code assets} the lot's assets when already loaded.
     */
    private Map<UUID, BigDecimal> nbvs(List<UUID> ids, Map<UUID, Asset> assets) {
        Map<UUID, BigDecimal> out = new LinkedHashMap<>();
        if (ids.isEmpty()) return out;
        Map<UUID, Asset> byId = assets != null ? assets : assets(ids);
        Map<UUID, AssetBook> books = new HashMap<>();
        Book book = Book.query(cs.getEm()).where(Book._type, Book.Type.ACCOUNTING).andWhereIsNull(Book._deletedAt).execute();
        if (book != null) {
            AssetBook.query(cs.getEm()).whereIn(AssetBook._assetId, ids).andWhere(AssetBook._bookId, book.getId())
                    .andWhereIsNull(AssetBook._deletedAt).list().forEach(b -> books.put(b.getAssetId(), b));
        }
        for (UUID id : ids) {
            AssetBook ab = books.get(id);
            if (ab != null && ab.getStatus() != AssetBook.Status.DISPOSED && ab.getNbv() != null) {
                out.put(id, ab.getNbv());
            } else {
                Asset a = byId.get(id);
                out.put(id, a == null || a.getAcquisitionCost() == null ? BigDecimal.ZERO : a.getAcquisitionCost());
            }
        }
        return out;
    }

    private Map<UUID, Asset> assets(List<UUID> ids) {
        Map<UUID, Asset> out = new HashMap<>();
        if (!ids.isEmpty()) Asset.query(cs.getEm()).whereIn(Asset._id, ids).list().forEach(a -> out.put(a.getId(), a));
        return out;
    }

    /** The removal: a "Leaving for disposal" movement, not cancelled, of these assets only (404 {@code MOVEMENT_NOT_FOUND}). */
    private void requireMovement(UUID movementId, List<UUID> ids) {
        Object[] r = cs.sql("""
                        SELECT count(DISTINCT mi.asset_id) FILTER (WHERE mi.asset_id IN (:ids)) AS ours, count(DISTINCT mi.asset_id) AS all_items
                        FROM movement m JOIN movement_item mi ON mi.movement_id = m.id
                        WHERE m.id = :id AND m.deleted_at IS NULL AND m.type = 'DISPOSAL' AND m.status <> 'CANCELLED'""")
                .param("id", movementId).param("ids", ids).list(x -> new Object[]{x.get(0), x.get(1)}).getFirst();
        long ours = r[0] == null ? 0 : ((Number) r[0]).longValue();
        long all = r[1] == null ? 0 : ((Number) r[1]).longValue();
        if (ours == 0 || ours != all) throw new ApiError(HttpStatus.NOT_FOUND, "Movement not found", "MOVEMENT_NOT_FOUND");
    }

    private static Map<UUID, BigDecimal> toMap(List<Share> shares) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        for (Share s : shares) {
            if (s == null || s.assetId() == null || out.put(s.assetId(), s.proceeds()) != null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Give one share for each asset of the disposal.", "SHARES_INVALID");
            }
        }
        return out;
    }

    private DisposalView view(Disposal d) {
        Map<UUID, DisposalItem> items = items(d);
        List<ItemView> out = new ArrayList<>();
        BigDecimal totalNbv = BigDecimal.ZERO;
        BigDecimal totalGain = null;
        List<UUID> ids = new ArrayList<>(items.keySet());
        Map<UUID, Asset> assets = assets(ids);
        Map<UUID, BigDecimal> current = d.getStatus() == Disposal.Status.EXECUTED ? Map.of() : nbvs(ids, assets);
        for (DisposalItem i : items.values()) {
            Asset a = assets.get(i.getAssetId());
            BigDecimal nbv = i.getNbvAtDisposal() != null ? i.getNbvAtDisposal() : current.getOrDefault(i.getAssetId(), BigDecimal.ZERO);
            totalNbv = totalNbv.add(nbv);
            if (i.getGainLossAccounting() != null) totalGain = (totalGain == null ? BigDecimal.ZERO : totalGain).add(i.getGainLossAccounting());
            out.add(new ItemView(i.getAssetId(), a == null ? null : a.getCode(), a == null ? null : a.getName(), a == null ? null : a.getBranchId(),
                    a == null ? null : a.getSectorCode(), a == null ? null : a.getStatus().name(), nbv, i.getProceedsShare(),
                    i.getGainLossAccounting(), i.getTaxProceeds()));
        }
        return new DisposalView(d.getId(), d.getNumber(), d.getStatus(), d.getSourceType(), d.getSourceId(), d.getReason(), d.getMethod(),
                d.getEstimatedProceeds(), d.getActualProceeds(), d.getCosts(), d.getCurrency(), d.getBuyer(), d.getDisposalDate(), d.getMovementId(),
                List.copyOf(steps(d).values()), d.getBranchId(), d.getRequestedByMembershipId(), d.getExecutedAt(), d.getCancelReason(), totalNbv,
                totalGain, out, d.getCreatedAt(), d.getCreatedBy(), d.getVersion(), approvals.state(ApprovalRule.Subject.DISPOSAL, d.getId()),
                d.getReservePrice(), d.getAuctioneer(), List.copyOf(d.getWitnesses()));
    }

    // ---- the other roads out

    /**
     * Exits (Phase 3) and transfers (Phase 4): the asset is disposed of in both books and an executed disposal records
     * it (one per exit or transfer, its assets as items). Runs in the caller's transaction, the organisation bound
     * (the sender's, for a transfer completed by the receiver).
     */
    @Component
    static class Leaving implements AssetLeaving {
        private final CrudService cs;
        private final FinanceLedger finance;
        private final OrgCounters counters;

        Leaving(CrudService cs, FinanceLedger finance, OrgCounters counters) {
            this.cs = cs;
            this.finance = finance;
            this.counters = counters;
        }

        @Override
        @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
        public void leaving(AssetLeaving.Leaving l) {
            Disposal.SourceType source = l.source() == AssetLeaving.Source.EXIT ? Disposal.SourceType.EXIT : Disposal.SourceType.TRANSFER;
            Disposal d = Disposal.query(cs.getEm()).where(Disposal._organisationId, l.organisationId()).andWhere(Disposal._sourceType, source)
                    .andWhere(Disposal._sourceId, l.sourceId()).andWhereIsNull(Disposal._deletedAt).execute();
            BigDecimal proceeds = l.proceeds() == null ? BigDecimal.ZERO : l.proceeds();
            if (d == null) {
                d = new Disposal();
                d.setId(JavaUtils.genId());
                d.setOrganisationId(l.organisationId());
                d.setNumber(DisposalRules.number(l.date().getYear(), counters.next(l.organisationId(), COUNTER)));
                d.setStatus(Disposal.Status.EXECUTED);
                d.setSourceType(source);
                d.setSourceId(l.sourceId());
                String reason = (source == Disposal.SourceType.EXIT ? "Exit " : "Transfer ") + l.reference()
                        + (l.reason() == null || l.reason().isBlank() ? "" : ": " + l.reason());
                d.setReason(reason.length() > 2000 ? reason.substring(0, 2000) : reason);
                d.setMethod(source == Disposal.SourceType.EXIT ? DisposalRules.methodOfExit(l.kind()) : Disposal.Method.TRANSFER);
                d.setActualProceeds(BigDecimal.ZERO);
                d.setCurrency(l.currency() == null ? "GHS" : l.currency());
                String buyer = l.counterparty();
                d.setBuyer(buyer == null || buyer.isBlank() ? null : buyer.length() > 200 ? buyer.substring(0, 200) : buyer);
                d.setDisposalDate(l.date());
                // an exit's approver is of this organisation; a transfer is completed by the receiver's member, not ours
                d.setRequestedByMembershipId(source == Disposal.SourceType.EXIT
                        ? com.pointregister.utils.RequestContext.find().map(com.pointregister.utils.RequestContext::membershipId).orElse(null) : null);
                d.setExecutedAt(AppTime.now());
            }
            d.setActualProceeds(d.getActualProceeds() == null ? proceeds : d.getActualProceeds().add(proceeds));
            cs.save(d);
            cs.flush();
            FinanceLedger.Disposed r = finance.dispose(l.organisationId(), l.assetId(), l.date(), proceeds, BigDecimal.ZERO, "DISPOSAL", d.getId(),
                    d.getNumber());
            DisposalItem i = new DisposalItem();
            i.setId(JavaUtils.genId());
            i.setOrganisationId(l.organisationId());
            i.setDisposalId(d.getId());
            i.setAssetId(l.assetId());
            i.setProceedsShare(proceeds);
            i.setNbvAtDisposal(r.nbv());
            i.setGainLossAccounting(r.gainLoss());
            i.setTaxProceeds(r.taxProceeds());
            cs.save(i);
            cs.flush();
        }
    }

    /** A submitted or approved disposal holds its assets: while pending against everything, once approved against all but the move out. */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;

        Hold(CrudService cs) {
            this.cs = cs;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (assetIds.isEmpty()) return List.of();
            List<String> statuses = purpose == Purpose.MOVE ? List.of("PENDING_APPROVAL") : List.of("PENDING_APPROVAL", "APPROVED");
            return cs.sql("""
                            SELECT i.asset_id, d.id, d.number FROM disposal_item i JOIN disposal d ON d.id = i.disposal_id
                            WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND d.deleted_at IS NULL AND d.status IN (:statuses)""")
                    .param("ids", List.copyOf(assetIds)).param("statuses", statuses)
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2)));
        }
    }
}
