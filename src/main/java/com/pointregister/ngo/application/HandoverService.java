package com.pointregister.ngo.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLeaving;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.ngo.domain.DonorGrant;
import com.pointregister.ngo.domain.ProjectHandover;
import com.pointregister.ngo.domain.ProjectHandoverItem;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.JasperPdf;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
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
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * End-of-project handover (PROJECT_HANDOVER): a project's assets given to a community, a government body, a partner or
 * a beneficiary that is not on Point Register.
 * <ul>
 *   <li><b>Draft</b>: the branch handing over, the recipient, the grant (if any) and the assets, all of that branch.
 *       From now on the handover holds its assets: they do not move or leave by another road.</li>
 *   <li><b>Completed</b>: the day and who signed for the recipient. Each asset must be with nobody (taken back first)
 *       and, if a grant paid for it under the donor's approval, approved by the donor. The books close as a donation and
 *       the assets leave the register (DISPOSED, their codes retired); the certificate is then issued.</li>
 *   <li><b>Cancelled</b>, with a reason: the assets are free again.</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class HandoverService {
    static final String FEATURE = "PROJECT_HANDOVER";
    static final String HOLD_KIND = "PROJECT_HANDOVER";
    private static final String COUNTER = "PHO";
    private static final ZoneId ZONE = ZoneId.of("Africa/Accra");

    private final CrudService cs;
    private final NgoScope scope;
    private final AssetLedger ledger;
    private final BranchService branches;
    private final GrantService grants;
    private final OrgCounters counters;
    private final AccessService access;
    private final List<AssetLeaving> leaving;

    public HandoverService(CrudService cs, NgoScope scope, AssetLedger ledger, BranchService branches, GrantService grants, OrgCounters counters,
                           AccessService access, List<AssetLeaving> leaving) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.branches = branches;
        this.grants = grants;
        this.counters = counters;
        this.access = access;
        this.leaving = leaving;
    }

    /** {@code grantId}, {@code grantNumber}: the grant that paid for the asset, if any. */
    public record ItemView(UUID id, UUID assetId, String code, String name, String category, String serialNumber, Asset.Status status,
                           Asset.Condition currentCondition, String condition, String note, boolean withSomeone, boolean needsDonorApproval,
                           UUID grantId, String grantNumber) {
    }

    /**
     * {@code items}: the assets in reach; {@code hiddenAssets}: how many more it holds out of reach (only someone who
     * reaches them all completes it). {@code ready}: a draft whose assets can all be handed over now (nobody holds them,
     * the donor approved where needed).
     */
    public record HandoverView(UUID id, String number, UUID branchId, String branchName, UUID grantId, String grantNumber, String donorName,
                               ProjectHandover.RecipientType recipientType, String recipientName, String recipientContact, LocalDate plannedOn,
                               ProjectHandover.Status status, LocalDate handedOn, String signedByName, String signedByRole, String witnessName,
                               String note, String cancelReason, String closedByName, OffsetDateTime closedAt, List<ItemView> items, int hiddenAssets,
                               boolean ready, long version) {
    }

    /** A handover in a list, without its assets. */
    public record HandoverLine(UUID id, String number, UUID branchId, String branchName, String grantNumber, ProjectHandover.RecipientType recipientType,
                               String recipientName, LocalDate plannedOn, ProjectHandover.Status status, LocalDate handedOn, int assets) {
    }

    public record HandoverList(Map<ProjectHandover.Status, Integer> states, boolean truncated, PagedResult<HandoverLine> handovers) {
    }

    /** An asset to hand over, with its condition on the day (its current one by default). */
    public record ItemIn(UUID assetId, String condition, String note) {
    }

    public record HandoverIn(UUID branchId, UUID grantId, ProjectHandover.RecipientType recipientType, String recipientName, String recipientContact,
                             LocalDate plannedOn, String note, List<ItemIn> items) {
    }

    /** Only the values sent change; {@code items} replaces the assets; {@code clear} empties grantId, recipientContact, plannedOn or note. */
    public record HandoverChangeIn(Long version, UUID grantId, ProjectHandover.RecipientType recipientType, String recipientName, String recipientContact,
                                   LocalDate plannedOn, String note, List<ItemIn> items, List<String> clear) {
    }

    /** {@code handedOn}: today by default. */
    public record CompleteIn(Long version, LocalDate handedOn, String signedByName, String signedByRole, String witnessName, String note) {
    }

    public record CancelIn(Long version, String reason) {
    }

    public record Pdf(String fileName, byte[] bytes) {
    }

    static final Set<String> CLEARABLE = Set.of("grantId", "recipientContact", "plannedOn", "note");

    // ---- reading

    /**
     * {@code GET /ngo/handovers}: newest first, with how many are in each status; by status, grant, {@code q}, the branch
     * switcher and the sector switcher (those holding assets of the sector).
     */
    public HandoverList list(ProjectHandover.Status status, UUID grantId, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Project handover");
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("h.branch_id", "NULL", true, branchId, null, p);
        String sectorCode = scope.sectorCode(sector);
        if (sectorCode != null) {
            where += " AND EXISTS (SELECT 1 FROM project_handover_item si JOIN asset sa ON sa.id = si.asset_id"
                    + " WHERE si.handover_id = h.id AND si.deleted_at IS NULL AND sa.sector_code = :switchSector)";
            p.put("switchSector", sectorCode);
        }
        String like = GrantService.like(q);
        var query = cs.sql("""
                        SELECT h.id, h.number, h.branch_id, b.name, g.number, h.recipient_type, h.recipient_name, h.planned_on, h.status, h.handed_on,
                               (SELECT count(*) FROM project_handover_item i WHERE i.handover_id = h.id AND i.deleted_at IS NULL)
                        FROM project_handover h JOIN branch b ON b.id = h.branch_id LEFT JOIN donor_grant g ON g.id = h.grant_id
                        WHERE h.organisation_id = :org AND h.deleted_at IS NULL""" + where
                        + (grantId == null ? "" : " AND h.grant_id = :grant")
                        + (like == null ? "" : " AND (lower(h.number) LIKE :q OR lower(h.recipient_name) LIKE :q OR lower(coalesce(g.number, '')) LIKE :q)")
                        + " ORDER BY h.created_at DESC LIMIT " + GrantService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (grantId != null) query.param("grant", grantId);
        if (like != null) query.param("q", like);
        List<HandoverLine> found = query.list(r -> new HandoverLine((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4),
                ProjectHandover.RecipientType.valueOf(r.getString(5)), r.getString(6), NgoScope.date(r.get(7)),
                ProjectHandover.Status.valueOf(r.getString(8)), NgoScope.date(r.get(9)), ((Number) r.get(10)).intValue()));
        // the assets in the member's sector reach are counted; a handover with none of them is left out (it cannot be opened)
        Map<UUID, Integer> inReach = inReach(found.stream().map(HandoverLine::id).toList());
        List<HandoverLine> all = found.stream().filter(h -> h.assets() == 0 || inReach.containsKey(h.id()))
                .map(h -> new HandoverLine(h.id(), h.number(), h.branchId(), h.branchName(), h.grantNumber(), h.recipientType(), h.recipientName(),
                        h.plannedOn(), h.status(), h.handedOn(), inReach.getOrDefault(h.id(), 0)))
                .toList();
        Map<ProjectHandover.Status, Integer> states = new EnumMap<>(ProjectHandover.Status.class);
        for (ProjectHandover.Status s : ProjectHandover.Status.values()) states.put(s, 0);
        all.forEach(h -> states.merge(h.status(), 1, Integer::sum));
        List<HandoverLine> shown = status == null ? all : all.stream().filter(h -> h.status() == status).toList();
        return new HandoverList(states, all.size() >= GrantService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /ngo/handovers/{id}}. 404 {@code HANDOVER_NOT_FOUND}. */
    public HandoverView get(UUID id) {
        scope.require(FEATURE, "Project handover");
        return view(entity(id));
    }

    // ---- writing

    /**
     * {@code POST /ngo/handovers}: a draft that holds its assets. 400 {@code BRANCH_REQUIRED}, {@code RECIPIENT_TYPE_REQUIRED},
     * {@code RECIPIENT_REQUIRED}, {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}, {@code TEXT_TOO_LONG}; 404
     * {@code BRANCH_NOT_FOUND}, {@code GRANT_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code BRANCH_MISMATCH},
     * {@code ASSET_NOT_AVAILABLE}, {@code ASSET_HELD}.
     */
    @Transactional
    public HandoverView create(HandoverIn in) {
        scope.require(FEATURE, "Project handover");
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch handing over.", "BRANCH_REQUIRED");
        UUID branch = branches.getReachable(in.branchId()).getId();
        DonorGrant grant = in.grantId() == null ? null : grants.grantEntity(in.grantId());
        if (in.recipientType() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say who receives the assets.", "RECIPIENT_TYPE_REQUIRED");
        String recipient = NgoRules.required(in.recipientName(), 160, "Name the recipient.", "RECIPIENT_REQUIRED");
        String contact = NgoRules.text(in.recipientContact(), 160);
        String note = NgoRules.text(in.note(), 1000);
        Map<UUID, ItemIn> items = items(in.items());
        ProjectHandover h = new ProjectHandover();
        h.setId(JavaUtils.genId());
        h.setOrganisationId(CurrentUser.organisationId());
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        h.setNumber(NgoRules.handoverNumber(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        h.setBranchId(branch);
        h.setGrantId(grant == null ? null : grant.getId());
        h.setRecipientType(in.recipientType());
        h.setRecipientName(recipient);
        h.setRecipientContact(contact);
        h.setPlannedOn(in.plannedOn());
        h.setStatus(ProjectHandover.Status.DRAFT);
        h.setNote(note);
        checkAssets(items.keySet(), branch, h.getId());
        cs.save(h);
        cs.flush();
        writeItems(h, items);
        return view(h);
    }

    /**
     * {@code PATCH /ngo/handovers/{id}}: a draft's details or assets. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED},
     * {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}, {@code TEXT_TOO_LONG}; 404 {@code HANDOVER_NOT_FOUND},
     * {@code GRANT_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code HANDOVER_NOT_DRAFT},
     * {@code BRANCH_MISMATCH}, {@code ASSET_NOT_AVAILABLE}, {@code ASSET_HELD}.
     */
    @Transactional
    public HandoverView change(UUID id, HandoverChangeIn in) {
        scope.require(FEATURE, "Project handover");
        ProjectHandover h = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        Set<String> clear = GrantService.clear(in.clear(), CLEARABLE);
        DonorGrant grant = in.grantId() == null ? null : grants.grantEntity(in.grantId());
        String recipient = NgoRules.text(in.recipientName(), 160);
        String contact = NgoRules.text(in.recipientContact(), 160);
        String note = NgoRules.text(in.note(), 1000);
        Map<UUID, ItemIn> items = in.items() == null ? null : items(in.items());
        lock(h, in.version());
        requireDraft(h);
        if (grant != null) h.setGrantId(grant.getId());
        if (in.recipientType() != null) h.setRecipientType(in.recipientType());
        if (recipient != null) h.setRecipientName(recipient);
        if (contact != null) h.setRecipientContact(contact);
        if (in.plannedOn() != null) h.setPlannedOn(in.plannedOn());
        if (note != null) h.setNote(note);
        if (clear.contains("grantId")) h.setGrantId(null);
        if (clear.contains("recipientContact")) h.setRecipientContact(null);
        if (clear.contains("plannedOn")) h.setPlannedOn(null);
        if (clear.contains("note")) h.setNote(null);
        if (items != null) checkAssets(items.keySet(), h.getBranchId(), h.getId());
        cs.save(h);
        cs.flush();
        if (items != null) {
            // a draft's list is replaced whole (the rows are unique per handover and asset)
            cs.sql("DELETE FROM project_handover_item WHERE handover_id = :h").param("h", h.getId()).update();
            cs.getEm().clear();
            h = entity(id);
            writeItems(h, items);
        }
        return view(h);
    }

    /**
     * {@code POST /ngo/handovers/{id}/complete}: the assets are handed over and leave the register. 400
     * {@code VERSION_REQUIRED}, {@code SIGNATORY_REQUIRED}, {@code DATE_IN_FUTURE}, {@code TEXT_TOO_LONG}; 404
     * {@code HANDOVER_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code HANDOVER_NOT_DRAFT}, {@code BRANCH_MISMATCH},
     * {@code ASSET_NOT_AVAILABLE}, {@code ASSET_IN_CUSTODY}, {@code ASSET_HELD} (another hold, or the donor's approval
     * not yet recorded).
     */
    @Transactional
    public HandoverView complete(UUID id, CompleteIn in) {
        scope.require(FEATURE, "Project handover");
        ProjectHandover h = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String signed = NgoRules.required(in.signedByName(), 120, "Name who signed for the recipient.", "SIGNATORY_REQUIRED");
        String role = NgoRules.text(in.signedByRole(), 120);
        String witness = NgoRules.text(in.witnessName(), 120);
        String note = NgoRules.text(in.note(), 1000);
        LocalDate today = AppTime.today();
        LocalDate on = NgoRules.notFuture(in.handedOn() == null ? today : in.handedOn(), today, "The handover");
        lock(h, in.version());
        requireDraft(h);
        List<ProjectHandoverItem> items = itemsOf(h.getId());
        List<UUID> ids = items.stream().map(ProjectHandoverItem::getAssetId).sorted().toList();
        if (ids.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ASSETS_REQUIRED");
        if (inReach(List.of(h.getId())).getOrDefault(h.getId(), 0) < ids.size()) {
            throw new ApiError(HttpStatus.CONFLICT, "Some of its assets are out of your reach: someone who reaches them all completes it.",
                    "ASSETS_OUT_OF_REACH");
        }
        // the rows locked in a stable order: an exit, movement or disposal on them waits, then sees this hold
        Map<UUID, AssetLedger.AssetRef> refs = new HashMap<>();
        for (UUID a : ids) {
            AssetLedger.AssetRef ref = ledger.lockCurrent(a);
            requireOnRegister(ref, h.getBranchId());
            requireHere(ref);
            if (ref.custodianMembershipId() != null) {
                throw new ApiError(HttpStatus.CONFLICT, GrantService.label(ref) + " is held by someone: take it back first.", "ASSET_IN_CUSTODY");
            }
            refs.put(a, ref);
        }
        ledger.requireFree(ids, AssetHold.Purpose.DISPOSE, HOLD_KIND, h.getId());
        // an item's condition on the day is the asset's current one unless one was recorded
        for (ProjectHandoverItem i : items) {
            AssetLedger.AssetRef ref = refs.get(i.getAssetId());
            if (i.getCondition() == null && ref.currentCondition() != null) {
                i.setCondition(ref.currentCondition().name());
                cs.save(i);
            }
        }
        String recipient = h.getRecipientName();
        String reason = "Project handover to " + recipient;
        for (UUID a : ids) {
            AssetLedger.AssetRef ref = refs.get(a);
            // the books close as a donation (an executed disposal) before the asset leaves
            for (AssetLeaving l : leaving) {
                l.leaving(new AssetLeaving.Leaving(h.getOrganisationId(), a, on, null, ref.currency(), AssetLeaving.Source.EXIT, h.getId(), h.getNumber(),
                        "DONATED", reason, recipient));
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("handoverId", h.getId().toString());
            data.put("number", h.getNumber());
            data.put("type", "HANDED_OVER");
            data.put("recipient", recipient);
            data.put("handedOn", on.toString());
            ledger.apply(a, AssetEventType.DISPOSED, AssetLedger.Change.none().withStatus(Asset.Status.DISPOSED), data);
        }
        h.setStatus(ProjectHandover.Status.COMPLETED);
        h.setHandedOn(on);
        h.setSignedByName(signed);
        h.setSignedByRole(role);
        h.setWitnessName(witness);
        if (note != null) h.setNote(note);
        h.setClosedByMembershipId(NgoScope.membership());
        h.setClosedAt(AppTime.now());
        cs.save(h);
        cs.flush();
        return view(h);
    }

    /**
     * {@code POST /ngo/handovers/{id}/cancel}: the assets are free again. 400 {@code VERSION_REQUIRED},
     * {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code HANDOVER_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code HANDOVER_NOT_DRAFT}.
     */
    @Transactional
    public HandoverView cancel(UUID id, CancelIn in) {
        scope.require(FEATURE, "Project handover");
        ProjectHandover h = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String reason = NgoRules.required(in.reason(), 1000, "Say why it is cancelled.", "REASON_REQUIRED");
        lock(h, in.version());
        requireDraft(h);
        h.setStatus(ProjectHandover.Status.CANCELLED);
        h.setCancelReason(reason);
        h.setClosedByMembershipId(NgoScope.membership());
        h.setClosedAt(AppTime.now());
        cs.save(h);
        cs.flush();
        return view(h);
    }

    /** {@code GET /ngo/handovers/{id}/certificate}: the handover certificate (PDF). 409 {@code HANDOVER_NOT_COMPLETED}. */
    public Pdf certificate(UUID id) {
        scope.require(FEATURE, "Project handover");
        ProjectHandover h = entity(id);
        if (h.getStatus() != ProjectHandover.Status.COMPLETED) {
            throw new ApiError(HttpStatus.CONFLICT, "The certificate is issued once the handover is completed.", "HANDOVER_NOT_COMPLETED");
        }
        HandoverView v = view(h);
        DateTimeFormatter day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
        ReportDocument.TableBuilder rows = new ReportDocument.TableBuilder("Assets handed over", ReportLayouts.NGO_HANDOVER_ITEMS);
        int n = 0;
        for (ItemView i : v.items()) rows.row(++n, i.code(), i.name(), i.serialNumber(), i.condition() == null ? "" : label(i.condition()));
        List<ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new ReportDocument.Fact("Handover", v.number()));
        facts.add(new ReportDocument.Fact("Date", day.format(v.handedOn())));
        facts.add(new ReportDocument.Fact("Handed over by", v.branchName()));
        facts.add(new ReportDocument.Fact("Recipient", v.recipientName() + " (" + label(v.recipientType().name()) + ")"));
        if (v.recipientContact() != null) facts.add(new ReportDocument.Fact("Recipient's contact", v.recipientContact()));
        if (v.grantNumber() != null) facts.add(new ReportDocument.Fact("Grant", v.grantNumber() + (v.donorName() == null ? "" : ", " + v.donorName())));
        facts.add(new ReportDocument.Fact("Signed for the recipient by", v.signedByName() + (v.signedByRole() == null ? "" : ", " + v.signedByRole())));
        if (v.witnessName() != null) facts.add(new ReportDocument.Fact("Witness", v.witnessName()));
        facts.add(new ReportDocument.Fact("Assets", String.valueOf(n)));
        if (v.note() != null) facts.add(new ReportDocument.Fact("Note", v.note()));
        String org = cs.sql("SELECT name FROM organisation WHERE id = :id").param("id", h.getOrganisationId()).scalar(String.class);
        ReportDocument doc = new ReportDocument("Handover certificate " + v.number(), org, facts, List.of(rows.build()), null, null, true,
                List.of("Handed over by (for " + org + ")", "Received by (for " + v.recipientName() + ")"));
        return new Pdf("handover-certificate-" + v.number() + ".pdf", JasperPdf.render(doc));
    }

    // ---- inside

    private Map<UUID, ItemIn> items(List<ItemIn> in) {
        List<UUID> ids = NgoRules.assets(in == null ? null : in.stream().filter(Objects::nonNull).map(ItemIn::assetId).toList());
        Map<UUID, ItemIn> out = new LinkedHashMap<>();
        for (ItemIn i : in) {
            if (i == null || i.assetId() == null || out.containsKey(i.assetId())) continue;
            out.put(i.assetId(), new ItemIn(i.assetId(), condition(i.condition()), NgoRules.text(i.note(), 500)));
        }
        if (out.size() != ids.size()) throw new IllegalStateException();
        return out;
    }

    /**
     * The assets: in reach, on the register and here, of the branch, free of other holds (this handover's aside; the
     * donor's approval may come later, before it is completed). The rows are locked in a stable order, so two drafts
     * cannot take the same asset at once.
     */
    private void checkAssets(Collection<UUID> ids, UUID branch, UUID handover) {
        for (UUID id : ids.stream().sorted().toList()) {
            AssetLedger.AssetRef a = ledger.lockCurrent(id);
            requireOnRegister(a, branch);
            requireHere(a);
        }
        ledger.requireFree(ids, AssetHold.Purpose.MOVE, HOLD_KIND, handover);
        List<AssetHold.Held> leaving = ledger.holdsOf(ids, AssetHold.Purpose.DISPOSE).stream()
                .filter(x -> !(HOLD_KIND.equals(x.kind()) && handover.equals(x.refId())) && !DonorApprovalService.HOLD_KIND.equals(x.kind()))
                .toList();
        if (!leaving.isEmpty()) {
            AssetHold.Held first = leaving.getFirst();
            throw new ApiError(HttpStatus.CONFLICT, first.message() != null ? first.message()
                    : "An asset chosen is held by " + first.kind().toLowerCase(Locale.ROOT).replace('_', ' ')
                      + (first.reference() == null ? "" : " " + first.reference()) + ".", "ASSET_HELD");
        }
        // another open handover of the same asset
        Long other = cs.sql("""
                        SELECT count(*) FROM project_handover_item i JOIN project_handover h ON h.id = i.handover_id
                        WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND h.status = 'DRAFT' AND h.deleted_at IS NULL AND h.id <> :h""")
                .param("ids", List.copyOf(ids)).param("h", handover).scalar(Long.class);
        if (other != null && other > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "An asset chosen is already in another handover.", "ASSET_HELD");
        }
    }

    private static void requireOnRegister(AssetLedger.AssetRef a, UUID branch) {
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT || a.status() == Asset.Status.IN_TRANSIT) {
            throw new ApiError(HttpStatus.CONFLICT, GrantService.label(a) + " is not on the register here.", "ASSET_NOT_AVAILABLE");
        }
        if (!a.branchId().equals(branch)) {
            throw new ApiError(HttpStatus.CONFLICT, GrantService.label(a) + " is in another branch: move it to the branch handing over first.",
                    "BRANCH_MISMATCH");
        }
    }

    /** Missing, or with a third party: it cannot be handed over from here. */
    private static void requireHere(AssetLedger.AssetRef a) {
        if (a.status() == Asset.Status.MISSING || a.status() == Asset.Status.WITH_THIRD_PARTY) {
            throw new ApiError(HttpStatus.CONFLICT, GrantService.label(a) + (a.status() == Asset.Status.MISSING ? " is missing." : " is with a third party.")
                    + " Bring it back before it is handed over.", "ASSET_AWAY");
        }
    }

    /** How many of each handover's assets the signed-in member reaches (branch and sector); handovers with none are absent. */
    private Map<UUID, Integer> inReach(List<UUID> handovers) {
        Map<UUID, Integer> out = new HashMap<>();
        if (handovers.isEmpty()) return out;
        var reach = scope.reach();
        cs.sql("""
                        SELECT i.handover_id, a.branch_id, a.sector_code FROM project_handover_item i JOIN asset a ON a.id = i.asset_id
                        WHERE i.organisation_id = :org AND i.deleted_at IS NULL AND i.handover_id IN (:ids)""")
                .param("org", CurrentUser.organisationId()).param("ids", handovers)
                .list(r -> reach.test((UUID) r.get(1), r.getString(2)) ? out.merge((UUID) r.get(0), 1, Integer::sum) : 0);
        return out;
    }

    private void writeItems(ProjectHandover h, Map<UUID, ItemIn> items) {
        for (ItemIn i : items.values()) {
            ProjectHandoverItem x = new ProjectHandoverItem();
            x.setId(JavaUtils.genId());
            x.setOrganisationId(CurrentUser.organisationId());
            x.setHandoverId(h.getId());
            x.setAssetId(i.assetId());
            x.setCondition(i.condition());
            x.setNote(i.note());
            cs.save(x);
        }
        cs.flush();
    }

    private List<ProjectHandoverItem> itemsOf(UUID handover) {
        return ProjectHandoverItem.query(cs.getEm()).where(ProjectHandoverItem._handoverId, handover).andWhereIsNull(ProjectHandoverItem._deletedAt).list();
    }

    private HandoverView view(ProjectHandover h) {
        var reach = scope.reach();
        List<ItemView> all = cs.sql("""
                        SELECT i.id, a.id, a.code, a.name, c.name, a.attributes ->> 'serial_number', a.status, a.current_condition, i.condition, i.note,
                               a.custodian_membership_id IS NOT NULL, a.branch_id, a.sector_code,
                               (SELECT l.grant_id FROM donor_grant_asset l WHERE l.asset_id = a.id AND l.deleted_at IS NULL LIMIT 1),
                               (SELECT g.number FROM donor_grant_asset l JOIN donor_grant g ON g.id = l.grant_id
                                WHERE l.asset_id = a.id AND l.deleted_at IS NULL LIMIT 1),
                               EXISTS (SELECT 1 FROM donor_grant_asset l WHERE l.asset_id = a.id AND l.deleted_at IS NULL AND l.needs_approval
                                       AND NOT EXISTS (SELECT 1 FROM donor_approval_asset x JOIN donor_approval d ON d.id = x.approval_id
                                                       WHERE x.asset_id = a.id AND d.grant_id = l.grant_id AND d.status = 'APPROVED'
                                                         AND d.deleted_at IS NULL AND x.deleted_at IS NULL))
                        FROM project_handover_item i JOIN asset a ON a.id = i.asset_id JOIN asset_category c ON c.id = a.category_id
                        WHERE i.handover_id = :h AND i.deleted_at IS NULL ORDER BY a.code NULLS LAST, a.name""")
                .param("h", h.getId())
                .list(r -> {
                    if (!reach.test((UUID) r.get(11), r.getString(12))) return null;
                    String cond = r.getString(7);
                    return new ItemView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                            Asset.Status.valueOf(r.getString(6)), cond == null ? null : Asset.Condition.valueOf(cond), r.getString(8), r.getString(9),
                            Boolean.TRUE.equals(r.get(10)), Boolean.TRUE.equals(r.get(15)), (UUID) r.get(13), r.getString(14));
                });
        int hidden = (int) all.stream().filter(Objects::isNull).count();
        List<ItemView> items = all.stream().filter(Objects::nonNull).toList();
        String branchName = cs.sql("SELECT name FROM branch WHERE id = :id").param("id", h.getBranchId()).scalar(String.class);
        DonorGrant g = h.getGrantId() == null ? null : cs.findById(DonorGrant.class, h.getGrantId()).orElse(null);
        String donor = g == null ? null : cs.sql("SELECT name FROM donor WHERE id = :id").param("id", g.getDonorId()).scalar(String.class);
        String closedBy = h.getClosedByMembershipId() == null ? null : access.memberNames(List.of(h.getClosedByMembershipId())).get(h.getClosedByMembershipId());
        boolean ready = h.getStatus() == ProjectHandover.Status.DRAFT && !items.isEmpty() && hidden == 0
                && items.stream().noneMatch(i -> i.withSomeone() || i.needsDonorApproval());
        return new HandoverView(h.getId(), h.getNumber(), h.getBranchId(), branchName, h.getGrantId(), g == null ? null : g.getNumber(), donor,
                h.getRecipientType(), h.getRecipientName(), h.getRecipientContact(), h.getPlannedOn(), h.getStatus(), h.getHandedOn(), h.getSignedByName(),
                h.getSignedByRole(), h.getWitnessName(), h.getNote(), h.getCancelReason(), closedBy, h.getClosedAt(), items, hidden, ready, h.getVersion());
    }

    /** The handover, its branch in reach and some of its assets too; 404 {@code HANDOVER_NOT_FOUND} otherwise. */
    private ProjectHandover entity(UUID id) {
        ProjectHandover h = cs.findById(ProjectHandover.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (h == null || !scope.reaches(h.getBranchId(), null) || (!itemsOf(id).isEmpty() && !inReach(List.of(id)).containsKey(id))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Handover not found", "HANDOVER_NOT_FOUND");
        }
        return h;
    }

    private static void requireDraft(ProjectHandover h) {
        if (h.getStatus() != ProjectHandover.Status.DRAFT) {
            throw new ApiError(HttpStatus.CONFLICT, "Only a draft handover can change.", "HANDOVER_NOT_DRAFT");
        }
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    /** NEW, GOOD, FAIR, POOR or BROKEN; 400 {@code CONDITION_INVALID}; null when not given. */
    private static String condition(String value) {
        if (value == null || value.isBlank()) return null;
        String c = value.strip().toUpperCase(Locale.ROOT);
        try {
            return Asset.Condition.valueOf(c).name();
        } catch (IllegalArgumentException e) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The condition is NEW, GOOD, FAIR, POOR or BROKEN.", "CONDITION_INVALID");
        }
    }

    private static String label(String code) {
        String s = code.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /**
     * A draft handover holds its assets against moving and leaving by another road; only while the organisation has
     * the feature (without it the draft cannot be cancelled, so nothing is held).
     */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;
        private final ObjectProvider<SectorFeatures> features;

        Hold(CrudService cs, ObjectProvider<SectorFeatures> features) {
            this.cs = cs;
            this.features = features;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if ((purpose != Purpose.MOVE && purpose != Purpose.DISPOSE) || assetIds == null || assetIds.isEmpty()) return List.of();
            record Row(Held held, UUID org) {
            }
            Map<UUID, Boolean> on = new HashMap<>();
            return cs.sql("""
                            SELECT i.asset_id, h.id, h.number, h.organisation_id FROM project_handover_item i JOIN project_handover h ON h.id = i.handover_id
                            WHERE i.asset_id IN (:ids) AND i.deleted_at IS NULL AND h.status = 'DRAFT' AND h.deleted_at IS NULL""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Row(new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2)), (UUID) r.get(3)))
                    .stream().filter(r -> on.computeIfAbsent(r.org(), o -> features.getObject().of(o).contains(FEATURE))).map(Row::held).toList();
        }
    }
}
