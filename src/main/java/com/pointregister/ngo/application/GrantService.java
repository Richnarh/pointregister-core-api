package com.pointregister.ngo.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.ngo.domain.Donor;
import com.pointregister.ngo.domain.DonorGrant;
import com.pointregister.ngo.domain.DonorGrantAsset;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Donors and their grants (DONOR_GRANTS): who gave the money, the grant's project, currency, asset budget and period,
 * and the assets each grant paid for with the donor's share. A grant keeps its details on the template fields of the
 * assets it paid for (donor, grant number, project, its end, the share, who holds title, whether the donor approves
 * leaving), so the register, its filters and its reminders follow. Donors and grants are the organisation's; the assets
 * listed are those in the viewer's reach. Answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not
 * include it.
 */
@Service
@Transactional(readOnly = true)
public class GrantService {
    static final String FEATURE = "DONOR_GRANTS";
    static final int MAX_ROWS = 5000;
    /** An id no row has, for "not this one" when there is none. */
    private static final UUID NONE = new UUID(0, 0);

    private final CrudService cs;
    private final NgoScope scope;
    private final AssetLedger ledger;
    private final AssetService assets;
    private final CategoryService categories;

    public GrantService(CrudService cs, NgoScope scope, AssetLedger ledger, AssetService assets, CategoryService categories) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.assets = assets;
        this.categories = categories;
    }

    public record DonorView(UUID id, String name, String country, String contactName, String contactEmail, String contactPhone, String note,
                            int grants, int activeGrants, long version) {
    }

    public record DonorIn(String name, String country, String contactName, String contactEmail, String contactPhone, String note) {
    }

    /** Only the values sent change; {@code clear} empties country, contactName, contactEmail, contactPhone or note. */
    public record DonorChangeIn(Long version, String name, String country, String contactName, String contactEmail, String contactPhone, String note,
                                List<String> clear) {
    }

    /**
     * A grant with what it paid for in reach: {@code assets} and {@code funded} (in the grant's currency; {@code
     * fundedOther} counts assets in another currency), {@code hiddenAssets} out of the viewer's reach.
     */
    public record GrantView(UUID id, UUID donorId, String donorName, String number, String projectName, String currency, BigDecimal budget,
                            LocalDate startsOn, LocalDate endsOn, DonorGrant.TitleHolder titleHolder, boolean needsApproval, DonorGrant.Status status,
                            NgoRules.GrantState state, OffsetDateTime closedAt, String note, int assets, BigDecimal funded, BigDecimal remaining,
                            int fundedOther, int hiddenAssets, long version) {
    }

    public record GrantList(Map<NgoRules.GrantState, Integer> states, boolean truncated, PagedResult<GrantView> grants) {
    }

    /** {@code needsApproval}: the donor approves before its assets leave (true by default). */
    public record GrantIn(UUID donorId, String number, String projectName, String currency, BigDecimal budget, LocalDate startsOn, LocalDate endsOn,
                          DonorGrant.TitleHolder titleHolder, Boolean needsApproval, String note) {
    }

    /** Only the values sent change; {@code clear} empties budget, endsOn or note. */
    public record GrantChangeIn(Long version, UUID donorId, String number, String projectName, String currency, BigDecimal budget, LocalDate startsOn,
                                LocalDate endsOn, DonorGrant.TitleHolder titleHolder, Boolean needsApproval, String note, List<String> clear) {
    }

    public record VersionIn(Long version) {
    }

    /**
     * An asset a grant paid for. {@code funded}: the amount recorded, else the donor's share of the cost, in the asset's
     * currency; {@code approved}: the donor has approved its leaving.
     */
    public record FundedAsset(UUID linkId, UUID grantId, String grantNumber, String donorName, String projectName, DonorGrant.TitleHolder titleHolder,
                              UUID assetId, String code, String name, String category, UUID branchId,
                              String branchName, String locationName, Asset.Status status, Asset.Condition condition, LocalDate acquiredOn,
                              BigDecimal cost, String currency, BigDecimal sharePercent, BigDecimal fundedAmount, BigDecimal funded,
                              boolean needsApproval, boolean approved, String note, long version) {
    }

    /**
     * Assets bought with the grant: {@code sharePercent} (100 by default) or, for one asset, {@code fundedAmount};
     * {@code needsApproval} as the grant's by default.
     */
    public record LinkIn(List<UUID> assetIds, BigDecimal sharePercent, BigDecimal fundedAmount, Boolean needsApproval, String note) {
    }

    /** Only the values sent change; {@code clear} empties fundedAmount or note. */
    public record LinkChangeIn(Long version, BigDecimal sharePercent, BigDecimal fundedAmount, Boolean needsApproval, String note, List<String> clear) {
    }

    static final Set<String> DONOR_CLEARABLE = Set.of("country", "contactName", "contactEmail", "contactPhone", "note");
    static final Set<String> GRANT_CLEARABLE = Set.of("budget", "endsOn", "note");
    static final Set<String> LINK_CLEARABLE = Set.of("fundedAmount", "note");

    // ---- donors

    /** {@code GET /ngo/donors}: by name; {@code q}: name, country or contact. */
    public List<DonorView> donors(String q) {
        scope.require(FEATURE, "Donor grants");
        String like = like(q);
        var query = cs.sql("""
                        SELECT d.id, d.name, d.country, d.contact_name, d.contact_email, d.contact_phone, d.note, d.version,
                               (SELECT count(*) FROM donor_grant g WHERE g.donor_id = d.id AND g.deleted_at IS NULL),
                               (SELECT count(*) FROM donor_grant g WHERE g.donor_id = d.id AND g.deleted_at IS NULL AND g.status = 'ACTIVE')
                        FROM donor d WHERE d.organisation_id = :org AND d.deleted_at IS NULL"""
                        + (like == null ? "" : " AND (lower(d.name) LIKE :q OR lower(coalesce(d.country, '')) LIKE :q OR lower(coalesce(d.contact_name, '')) LIKE :q)")
                        + " ORDER BY lower(d.name) LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        if (like != null) query.param("q", like);
        return query.list(r -> new DonorView((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                ((Number) r.get(8)).intValue(), ((Number) r.get(9)).intValue(), ((Number) r.get(7)).longValue()));
    }

    /** {@code GET /ngo/donors/{id}}. 404 {@code DONOR_NOT_FOUND}. */
    public DonorView donor(UUID id) {
        scope.require(FEATURE, "Donor grants");
        return donorView(donorEntity(id).getId());
    }

    /** {@code POST /ngo/donors}. 400 {@code NAME_REQUIRED}, {@code EMAIL_INVALID}, {@code TEXT_TOO_LONG}; 409 {@code DONOR_EXISTS}. */
    @Transactional
    public DonorView createDonor(DonorIn in) {
        scope.require(FEATURE, "Donor grants");
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Name the donor.", "NAME_REQUIRED");
        Donor d = new Donor();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(CurrentUser.organisationId());
        d.setName(NgoRules.required(in.name(), 120, "Name the donor.", "NAME_REQUIRED"));
        d.setCountry(NgoRules.text(in.country(), 60));
        d.setContactName(NgoRules.text(in.contactName(), 120));
        d.setContactEmail(email(in.contactEmail()));
        d.setContactPhone(NgoRules.text(in.contactPhone(), 30));
        d.setNote(NgoRules.text(in.note(), 1000));
        requireNewDonorName(d.getName(), null);
        cs.save(d);
        cs.flush();
        return donorView(d.getId());
    }

    /**
     * {@code PATCH /ngo/donors/{id}}. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED}, {@code EMAIL_INVALID},
     * {@code TEXT_TOO_LONG}; 404 {@code DONOR_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code DONOR_EXISTS}. A new name
     * is written on the assets its grants paid for.
     */
    @Transactional
    public DonorView changeDonor(UUID id, DonorChangeIn in) {
        scope.require(FEATURE, "Donor grants");
        Donor d = donorEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        Set<String> clear = clear(in.clear(), DONOR_CLEARABLE);
        String name = NgoRules.text(in.name(), 120);
        String country = NgoRules.text(in.country(), 60);
        String contact = NgoRules.text(in.contactName(), 120);
        String email = email(in.contactEmail());
        String phone = NgoRules.text(in.contactPhone(), 30);
        String note = NgoRules.text(in.note(), 1000);
        lock(d, in.version());
        boolean renamed = name != null && !name.equals(d.getName());
        if (renamed) {
            requireNewDonorName(name, d.getId());
            d.setName(name);
        }
        if (country != null) d.setCountry(country);
        if (contact != null) d.setContactName(contact);
        if (email != null) d.setContactEmail(email);
        if (phone != null) d.setContactPhone(phone);
        if (note != null) d.setNote(note);
        if (clear.contains("country")) d.setCountry(null);
        if (clear.contains("contactName")) d.setContactName(null);
        if (clear.contains("contactEmail")) d.setContactEmail(null);
        if (clear.contains("contactPhone")) d.setContactPhone(null);
        if (clear.contains("note")) d.setNote(null);
        cs.save(d);
        cs.flush();
        if (renamed) {
            for (DonorGrant g : DonorGrant.query(cs.getEm()).where(DonorGrant._donorId, d.getId()).andWhereIsNull(DonorGrant._deletedAt).list()) {
                keepFieldsOfGrant(g);
            }
        }
        return donorView(d.getId());
    }

    // ---- grants

    /**
     * {@code GET /ngo/grants}: soonest ending first, with how many are in each state; by donor, state and {@code q}
     * (number, project, donor). With the branch or sector switcher, only the grants that paid for assets there, their
     * counts and totals of those assets ({@code remaining} is then null: the budget is the whole grant's).
     */
    public GrantList grants(UUID donorId, NgoRules.GrantState state, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Donor grants");
        List<GrantView> all = grantRows(donorId, q, null, branchId, sector);
        Map<NgoRules.GrantState, Integer> states = new EnumMap<>(NgoRules.GrantState.class);
        for (NgoRules.GrantState s : NgoRules.GrantState.values()) states.put(s, 0);
        all.forEach(g -> states.merge(g.state(), 1, Integer::sum));
        List<GrantView> shown = state == null ? all : all.stream().filter(g -> g.state() == state).toList();
        return new GrantList(states, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /ngo/grants/{id}}. 404 {@code GRANT_NOT_FOUND}. */
    public GrantView grant(UUID id) {
        scope.require(FEATURE, "Donor grants");
        return grantView(grantEntity(id).getId());
    }

    /**
     * {@code POST /ngo/grants}. 400 {@code DONOR_REQUIRED}, {@code NUMBER_REQUIRED}, {@code PROJECT_REQUIRED},
     * {@code CURRENCY_REQUIRED}, {@code CURRENCY_INVALID}, {@code START_REQUIRED}, {@code PERIOD_INVALID},
     * {@code AMOUNT_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code DONOR_NOT_FOUND}; 409 {@code GRANT_EXISTS}.
     */
    @Transactional
    public GrantView createGrant(GrantIn in) {
        scope.require(FEATURE, "Donor grants");
        if (in == null || in.donorId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the donor.", "DONOR_REQUIRED");
        Donor donor = donorEntity(in.donorId());
        String number = NgoRules.required(in.number(), 60, "Give the grant or award number.", "NUMBER_REQUIRED");
        String project = NgoRules.required(in.projectName(), 120, "Name the project.", "PROJECT_REQUIRED");
        String currency = NgoRules.currency(in.currency());
        if (currency == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the grant's currency.", "CURRENCY_REQUIRED");
        if (in.startsOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day the grant starts.", "START_REQUIRED");
        NgoRules.period(in.startsOn(), in.endsOn());
        DonorGrant g = new DonorGrant();
        g.setId(JavaUtils.genId());
        g.setOrganisationId(CurrentUser.organisationId());
        g.setDonorId(donor.getId());
        g.setNumber(number);
        g.setProjectName(project);
        g.setCurrency(currency);
        g.setBudget(NgoRules.money(in.budget()));
        g.setStartsOn(in.startsOn());
        g.setEndsOn(in.endsOn());
        g.setTitleHolder(in.titleHolder() == null ? DonorGrant.TitleHolder.ORGANISATION : in.titleHolder());
        g.setNeedsApproval(in.needsApproval() == null || in.needsApproval());
        g.setStatus(DonorGrant.Status.ACTIVE);
        g.setNote(NgoRules.text(in.note(), 1000));
        requireNewGrantNumber(number, null);
        cs.save(g);
        cs.flush();
        return grantView(g.getId());
    }

    /**
     * {@code PATCH /ngo/grants/{id}}: the new details are written on the assets it paid for (a change of {@code
     * needsApproval} is not: each asset keeps its own). 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED},
     * {@code CURRENCY_INVALID}, {@code PERIOD_INVALID}, {@code AMOUNT_INVALID}, {@code TEXT_TOO_LONG}; 404
     * {@code GRANT_NOT_FOUND}, {@code DONOR_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code GRANT_EXISTS}.
     */
    @Transactional
    public GrantView changeGrant(UUID id, GrantChangeIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrant g = grantEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        Set<String> clear = clear(in.clear(), GRANT_CLEARABLE);
        Donor donor = in.donorId() == null ? null : donorEntity(in.donorId());
        String number = NgoRules.text(in.number(), 60);
        String project = NgoRules.text(in.projectName(), 120);
        String currency = NgoRules.currency(in.currency());
        BigDecimal budget = NgoRules.money(in.budget());
        String note = NgoRules.text(in.note(), 1000);
        lock(g, in.version());
        if (number != null && !number.equalsIgnoreCase(g.getNumber())) requireNewGrantNumber(number, g.getId());
        LocalDate starts = in.startsOn() != null ? in.startsOn() : g.getStartsOn();
        LocalDate ends = clear.contains("endsOn") ? null : in.endsOn() != null ? in.endsOn() : g.getEndsOn();
        NgoRules.period(starts, ends);
        if (donor != null) g.setDonorId(donor.getId());
        if (number != null) g.setNumber(number);
        if (project != null) g.setProjectName(project);
        if (currency != null) g.setCurrency(currency);
        if (budget != null) g.setBudget(budget);
        g.setStartsOn(starts);
        g.setEndsOn(ends);
        if (in.titleHolder() != null) g.setTitleHolder(in.titleHolder());
        if (in.needsApproval() != null) g.setNeedsApproval(in.needsApproval());
        if (note != null) g.setNote(note);
        if (clear.contains("budget")) g.setBudget(null);
        if (clear.contains("note")) g.setNote(null);
        cs.save(g);
        cs.flush();
        keepFieldsOfGrant(g);
        return grantView(g.getId());
    }

    /** {@code POST /ngo/grants/{id}/close}: no more assets join it. 409 {@code GRANT_CLOSED}, {@code VERSION_CONFLICT}. */
    @Transactional
    public GrantView close(UUID id, VersionIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrant g = grantEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        lock(g, in.version());
        if (g.getStatus() == DonorGrant.Status.CLOSED) throw new ApiError(HttpStatus.CONFLICT, "This grant is closed.", "GRANT_CLOSED");
        g.setStatus(DonorGrant.Status.CLOSED);
        g.setClosedAt(AppTime.now());
        cs.save(g);
        cs.flush();
        return grantView(g.getId());
    }

    /** {@code POST /ngo/grants/{id}/reopen}. 409 {@code GRANT_NOT_CLOSED}, {@code VERSION_CONFLICT}. */
    @Transactional
    public GrantView reopen(UUID id, VersionIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrant g = grantEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        lock(g, in.version());
        if (g.getStatus() != DonorGrant.Status.CLOSED) throw new ApiError(HttpStatus.CONFLICT, "This grant is not closed.", "GRANT_NOT_CLOSED");
        g.setStatus(DonorGrant.Status.ACTIVE);
        g.setClosedAt(null);
        cs.save(g);
        cs.flush();
        return grantView(g.getId());
    }

    // ---- the assets a grant paid for

    /** {@code GET /ngo/grants/{id}/assets}: in reach, by code; {@code q}: code or name; with the branch and sector switcher. */
    public PagedResult<FundedAsset> grantAssets(UUID grantId, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Donor grants");
        DonorGrant g = grantEntity(grantId);
        return Pagination.page(fundedRows(g.getId(), null, null, q, branchId, sector), pageable);
    }

    /**
     * {@code GET /ngo/assets/{assetId}/funding}: the grant that paid for the asset, or null. 404 {@code ASSET_NOT_FOUND}
     * out of reach.
     */
    public FundedAsset funding(UUID assetId) {
        scope.require(FEATURE, "Donor grants");
        ledger.reachable(assetId);
        List<FundedAsset> rows = fundedRows(null, assetId, null, null, null, null);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * {@code POST /ngo/grants/{id}/assets}: the grant paid for these assets (one already of this grant takes the new
     * share). 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}, {@code SHARE_INVALID}, {@code AMOUNT_INVALID},
     * {@code AMOUNT_ONE_ASSET}, {@code TEXT_TOO_LONG}; 404 {@code GRANT_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409
     * {@code GRANT_CLOSED}, {@code ASSET_NOT_AVAILABLE}, {@code ASSET_ALREADY_FUNDED}.
     */
    @Transactional
    public List<FundedAsset> link(UUID grantId, LinkIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrant g = grantEntity(grantId);
        List<UUID> ids = NgoRules.assets(in == null ? null : in.assetIds());
        BigDecimal share = NgoRules.share(in.sharePercent());
        BigDecimal amount = NgoRules.money(in.fundedAmount());
        if (amount != null && ids.size() > 1) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give an amount funded for one asset at a time.", "AMOUNT_ONE_ASSET");
        }
        String note = NgoRules.text(in.note(), 500);
        ids.forEach(ledger::reachable);
        cs.getEm().refresh(g, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (g.getStatus() == DonorGrant.Status.CLOSED) throw new ApiError(HttpStatus.CONFLICT, "This grant is closed.", "GRANT_CLOSED");
        for (UUID id : ids.stream().sorted().toList()) {
            AssetLedger.AssetRef a = ledger.lockCurrent(id);
            if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, label(a) + " has left the register.", "ASSET_NOT_AVAILABLE");
            }
            DonorGrantAsset link = linkOf(id);
            if (link != null && !link.getGrantId().equals(g.getId())) {
                DonorGrant other = cs.findById(DonorGrant.class, link.getGrantId()).orElse(null);
                throw new ApiError(HttpStatus.CONFLICT, label(a) + " was bought with grant " + (other == null ? "another grant" : other.getNumber())
                        + ": take it off that grant first.", "ASSET_ALREADY_FUNDED");
            }
            if (link == null) {
                link = new DonorGrantAsset();
                link.setId(JavaUtils.genId());
                link.setOrganisationId(CurrentUser.organisationId());
                link.setGrantId(g.getId());
                link.setAssetId(id);
                link.setSharePercent(share == null ? BigDecimal.valueOf(100).setScale(2) : share);
                link.setNeedsApproval(in.needsApproval() == null ? g.isNeedsApproval() : in.needsApproval());
            } else {
                if (share != null) link.setSharePercent(share);
                if (Boolean.FALSE.equals(in.needsApproval())) requireMayLift(link);
                if (in.needsApproval() != null) link.setNeedsApproval(in.needsApproval());
            }
            if (amount != null) link.setFundedAmount(amount);
            if (note != null) link.setNote(note);
            cs.save(link);
            cs.flush();
            keepFields(g, link);
        }
        Set<UUID> chosen = new HashSet<>(ids);
        return fundedRows(g.getId(), null, null, null, null, null).stream().filter(f -> chosen.contains(f.assetId())).toList();
    }

    /**
     * {@code PATCH /ngo/grant-assets/{id}}. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED}, {@code SHARE_INVALID},
     * {@code AMOUNT_INVALID}, {@code TEXT_TOO_LONG}; 403 {@code APPROVER_ROLE_REQUIRED} (needsApproval false); 404 {@code LINK_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public FundedAsset changeLink(UUID linkId, LinkChangeIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrantAsset link = linkEntity(linkId);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        Set<String> clear = clear(in.clear(), LINK_CLEARABLE);
        BigDecimal share = NgoRules.share(in.sharePercent());
        BigDecimal amount = NgoRules.money(in.fundedAmount());
        String note = NgoRules.text(in.note(), 500);
        ledger.lockCurrent(link.getAssetId());
        lock(link, in.version());
        if (Boolean.FALSE.equals(in.needsApproval())) requireMayLift(link);
        if (share != null) link.setSharePercent(share);
        if (amount != null) link.setFundedAmount(amount);
        if (in.needsApproval() != null) link.setNeedsApproval(in.needsApproval());
        if (note != null) link.setNote(note);
        if (clear.contains("fundedAmount")) link.setFundedAmount(null);
        if (clear.contains("note")) link.setNote(null);
        cs.save(link);
        cs.flush();
        keepFields(grantEntity(link.getGrantId()), link);
        return fundedRows(null, link.getAssetId(), null, null, null, null).getFirst();
    }

    /**
     * {@code POST /ngo/grant-assets/{id}/unlink}: the grant did not pay for it after all (its template fields are left
     * as they are). 400 {@code VERSION_REQUIRED}; 403 {@code APPROVER_ROLE_REQUIRED}; 404 {@code LINK_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public void unlink(UUID linkId, VersionIn in) {
        scope.require(FEATURE, "Donor grants");
        DonorGrantAsset link = linkEntity(linkId);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        ledger.lockCurrent(link.getAssetId());
        lock(link, in.version());
        requireMayLift(link);
        link.setDeletedAt(AppTime.now());
        cs.save(link);
        cs.flush();
    }

    /**
     * Taking the donor's approval off an asset (no longer needed, or the link removed) while none is recorded lets it
     * leave freely: only someone who may approve disposals does that. 403 {@code APPROVER_ROLE_REQUIRED}.
     */
    private void requireMayLift(DonorGrantAsset link) {
        if (!link.isNeedsApproval() || scope.can("DISPOSAL_APPROVE")) return;
        Long approved = cs.sql("""
                        SELECT count(*) FROM donor_approval_asset x JOIN donor_approval d ON d.id = x.approval_id
                        WHERE x.asset_id = :asset AND d.grant_id = :grant AND d.status = 'APPROVED' AND d.deleted_at IS NULL AND x.deleted_at IS NULL""")
                .param("asset", link.getAssetId()).param("grant", link.getGrantId()).scalar(Long.class);
        if (approved != null && approved > 0) return;
        throw new ApiError(HttpStatus.FORBIDDEN, "This asset needs the donor's approval before it leaves: only an approver of disposals can lift that.",
                "APPROVER_ROLE_REQUIRED");
    }

    // ---- shared with the reports and approvals

    /** The grant, 404 {@code GRANT_NOT_FOUND} otherwise. */
    DonorGrant grantEntity(UUID id) {
        DonorGrant g = id == null ? null : cs.findById(DonorGrant.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (g == null) throw new ApiError(HttpStatus.NOT_FOUND, "Grant not found", "GRANT_NOT_FOUND");
        return g;
    }

    /** The current link of an asset to a grant, or null. */
    DonorGrantAsset linkOf(UUID assetId) {
        return DonorGrantAsset.query(cs.getEm()).where(DonorGrantAsset._assetId, assetId).andWhereIsNull(DonorGrantAsset._deletedAt).execute();
    }

    /** The funded assets in reach: of a grant, one asset, or those of {@code grantIds}; by {@code q}, branch and sector. */
    List<FundedAsset> fundedRows(UUID grantId, UUID assetId, Collection<UUID> grantIds, String q, UUID branchId, String sector) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        String like = like(q);
        var query = cs.sql("""
                        SELECT l.id, l.grant_id, g.number, a.id, a.code, a.name, c.name, a.branch_id, b.name, lo.name, a.status, a.current_condition,
                               a.acquisition_date, a.acquisition_cost, a.currency, l.share_percent, l.funded_amount, l.needs_approval, l.note, l.version,
                               EXISTS (SELECT 1 FROM donor_approval_asset da JOIN donor_approval d ON d.id = da.approval_id
                                       WHERE da.asset_id = a.id AND d.grant_id = l.grant_id AND d.status = 'APPROVED' AND d.deleted_at IS NULL),
                               dn.name, g.project_name, g.title_holder
                        FROM donor_grant_asset l JOIN donor_grant g ON g.id = l.grant_id JOIN donor dn ON dn.id = g.donor_id
                             JOIN asset a ON a.id = l.asset_id
                             JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                             LEFT JOIN location lo ON lo.id = a.location_id
                        WHERE l.organisation_id = :org AND l.deleted_at IS NULL AND a.deleted_at IS NULL""" + where
                        + (grantId == null ? "" : " AND l.grant_id = :grant")
                        + (assetId == null ? "" : " AND l.asset_id = :asset")
                        + (grantIds == null ? "" : grantIds.isEmpty() ? " AND false" : " AND l.grant_id IN (:grants)")
                        + (like == null ? "" : " AND (lower(coalesce(a.code, '')) LIKE :q OR lower(a.name) LIKE :q)")
                        + " ORDER BY a.code NULLS LAST, a.name LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (grantId != null) query.param("grant", grantId);
        if (assetId != null) query.param("asset", assetId);
        if (grantIds != null && !grantIds.isEmpty()) query.param("grants", List.copyOf(grantIds));
        if (like != null) query.param("q", like);
        return query.list(r -> {
            BigDecimal cost = NgoScope.decimal(r.get(13));
            BigDecimal share = NgoScope.decimal(r.get(15));
            BigDecimal amount = NgoScope.decimal(r.get(16));
            String condition = r.getString(11);
            return new FundedAsset((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(21), r.getString(22),
                    DonorGrant.TitleHolder.valueOf(r.getString(23)), (UUID) r.get(3), r.getString(4), r.getString(5), r.getString(6),
                    (UUID) r.get(7), r.getString(8), r.getString(9), Asset.Status.valueOf(r.getString(10)),
                    condition == null ? null : Asset.Condition.valueOf(condition), NgoScope.date(r.get(12)), cost, r.getString(14), share, amount,
                    NgoRules.funded(amount, share, cost), Boolean.TRUE.equals(r.get(17)), Boolean.TRUE.equals(r.get(20)), r.getString(18),
                    ((Number) r.get(19)).longValue());
        });
    }

    // ---- inside

    private List<GrantView> grantRows(UUID donorId, String q, UUID only, UUID branchId, String sector) {
        String like = like(q);
        var query = cs.sql("""
                        SELECT g.id, g.donor_id, d.name, g.number, g.project_name, g.currency, g.budget, g.starts_on, g.ends_on, g.title_holder,
                               g.needs_approval, g.status, g.closed_at, g.note, g.version
                        FROM donor_grant g JOIN donor d ON d.id = g.donor_id
                        WHERE g.organisation_id = :org AND g.deleted_at IS NULL"""
                        + (only == null ? "" : " AND g.id = :only")
                        + (donorId == null ? "" : " AND g.donor_id = :donor")
                        + (like == null ? "" : " AND (lower(g.number) LIKE :q OR lower(g.project_name) LIKE :q OR lower(d.name) LIKE :q)")
                        + " ORDER BY (g.status = 'ACTIVE') DESC, g.ends_on NULLS LAST, g.number LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        if (only != null) query.param("only", only);
        if (donorId != null) query.param("donor", donorId);
        if (like != null) query.param("q", like);
        record Row(UUID id, UUID donor, String donorName, String number, String project, String currency, BigDecimal budget, LocalDate starts,
                   LocalDate ends, String holder, boolean needs, String status, OffsetDateTime closedAt, String note, long version) {
        }
        List<Row> rows = query.list(r -> new Row((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                NgoScope.decimal(r.get(6)), NgoScope.date(r.get(7)), NgoScope.date(r.get(8)), r.getString(9), Boolean.TRUE.equals(r.get(10)),
                r.getString(11), NgoScope.time(r.get(12)), r.getString(13), ((Number) r.get(14)).longValue()));
        if (rows.isEmpty()) return List.of();
        List<UUID> ids = rows.stream().map(Row::id).toList();
        // what each grant paid for in reach (summed in the database, so no row cap), and how many of its assets are out of reach
        record Sum(int assets, BigDecimal funded, int other) {
        }
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        var sums = cs.sql("""
                        SELECT l.grant_id, count(*),
                               coalesce(sum(f.amount) FILTER (WHERE a.currency = g.currency), 0),
                               count(f.amount) FILTER (WHERE a.currency IS DISTINCT FROM g.currency)
                        FROM donor_grant_asset l JOIN donor_grant g ON g.id = l.grant_id JOIN asset a ON a.id = l.asset_id
                             CROSS JOIN LATERAL (SELECT coalesce(l.funded_amount,
                                                                 round(a.acquisition_cost * coalesce(l.share_percent, 100) / 100, 2)) AS amount) f
                        WHERE l.organisation_id = :org AND l.deleted_at IS NULL AND a.deleted_at IS NULL AND l.grant_id IN (:grants)""" + where
                        + " GROUP BY l.grant_id")
                .param("org", CurrentUser.organisationId()).param("grants", ids);
        p.forEach(sums::param);
        Map<UUID, Sum> funded = new HashMap<>();
        sums.list(r -> funded.put((UUID) r.get(0), new Sum(((Number) r.get(1)).intValue(), NgoScope.decimal(r.get(2)).setScale(2, java.math.RoundingMode.HALF_UP),
                ((Number) r.get(3)).intValue())));
        Map<UUID, Integer> total = new HashMap<>();
        cs.sql("SELECT l.grant_id, count(*) FROM donor_grant_asset l JOIN asset a ON a.id = l.asset_id"
                        + " WHERE l.organisation_id = :org AND l.deleted_at IS NULL AND a.deleted_at IS NULL AND l.grant_id IN (:grants) GROUP BY l.grant_id")
                .param("org", CurrentUser.organisationId()).param("grants", ids)
                .list(r -> total.put((UUID) r.get(0), ((Number) r.get(1)).intValue()));
        Map<UUID, Integer> reached = new HashMap<>();
        boolean switched = branchId != null || (sector != null && !sector.isBlank());
        if (switched) {
            Map<String, Object> rp = new HashMap<>();
            String inReach = scope.scope(null, null, rp);
            var q2 = cs.sql("SELECT l.grant_id, count(*) FROM donor_grant_asset l JOIN asset a ON a.id = l.asset_id"
                    + " WHERE l.organisation_id = :org AND l.deleted_at IS NULL AND a.deleted_at IS NULL AND l.grant_id IN (:grants)" + inReach
                    + " GROUP BY l.grant_id").param("org", CurrentUser.organisationId()).param("grants", ids);
            rp.forEach(q2::param);
            q2.list(r -> reached.put((UUID) r.get(0), ((Number) r.get(1)).intValue()));
        } else {
            funded.forEach((k, v) -> reached.put(k, v.assets()));
        }
        LocalDate today = AppTime.today();
        Sum none = new Sum(0, BigDecimal.ZERO.setScale(2), 0);
        return rows.stream().filter(r -> !switched || funded.containsKey(r.id())).map(r -> {
            Sum of = funded.getOrDefault(r.id(), none);
            boolean closed = "CLOSED".equals(r.status());
            return new GrantView(r.id(), r.donor(), r.donorName(), r.number(), r.project(), r.currency(), r.budget(), r.starts(), r.ends(),
                    DonorGrant.TitleHolder.valueOf(r.holder()), r.needs(), DonorGrant.Status.valueOf(r.status()),
                    NgoRules.grantState(closed, r.ends(), today), r.closedAt(), r.note(), of.assets(), of.funded(),
                    r.budget() == null || switched ? null : r.budget().subtract(of.funded()), of.other(), Math.max(0, total.getOrDefault(r.id(), 0) - reached.getOrDefault(r.id(), 0)),
                    r.version());
        }).toList();
    }

    private GrantView grantView(UUID id) {
        return grantRows(null, null, id, null, null).getFirst();
    }

    private DonorView donorView(UUID id) {
        return donors(null).stream().filter(d -> d.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Donor not found", "DONOR_NOT_FOUND"));
    }

    private Donor donorEntity(UUID id) {
        Donor d = id == null ? null : cs.findById(Donor.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (d == null) throw new ApiError(HttpStatus.NOT_FOUND, "Donor not found", "DONOR_NOT_FOUND");
        return d;
    }

    /** The link, its asset in reach; 404 {@code LINK_NOT_FOUND} otherwise. */
    private DonorGrantAsset linkEntity(UUID id) {
        DonorGrantAsset l = cs.findById(DonorGrantAsset.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (l == null) throw new ApiError(HttpStatus.NOT_FOUND, "Not found", "LINK_NOT_FOUND");
        AssetLedger.AssetRef a = ledger.find(l.getAssetId());
        if (a == null || !scope.reaches(a.branchId(), a.sectorCode())) throw new ApiError(HttpStatus.NOT_FOUND, "Not found", "LINK_NOT_FOUND");
        return l;
    }

    private void requireNewDonorName(String name, UUID except) {
        Long n = cs.sql("SELECT count(*) FROM donor WHERE organisation_id = :org AND deleted_at IS NULL AND lower(btrim(name)) = lower(btrim(:name))"
                        + " AND id <> :except")
                .param("org", CurrentUser.organisationId()).param("name", name).param("except", except == null ? NONE : except).scalar(Long.class);
        if (n != null && n > 0) throw new ApiError(HttpStatus.CONFLICT, name + " is already a donor.", "DONOR_EXISTS");
    }

    private void requireNewGrantNumber(String number, UUID except) {
        Long n = cs.sql("SELECT count(*) FROM donor_grant WHERE organisation_id = :org AND deleted_at IS NULL AND lower(btrim(number)) = lower(btrim(:n))"
                        + " AND id <> :except")
                .param("org", CurrentUser.organisationId()).param("n", number).param("except", except == null ? NONE : except).scalar(Long.class);
        if (n != null && n > 0) throw new ApiError(HttpStatus.CONFLICT, "Grant " + number + " is already recorded.", "GRANT_EXISTS");
    }

    /** Writes the grant's details on each asset it paid for that the signed-in person reaches. */
    private void keepFieldsOfGrant(DonorGrant g) {
        var reach = scope.reach();
        for (DonorGrantAsset link : DonorGrantAsset.query(cs.getEm()).where(DonorGrantAsset._grantId, g.getId())
                .andWhereIsNull(DonorGrantAsset._deletedAt).list()) {
            AssetLedger.AssetRef a = ledger.find(link.getAssetId());
            if (a != null && reach.test(a.branchId(), a.sectorCode())) keepFields(g, link);
        }
    }

    /**
     * Writes the grant's details on the asset's template fields its category shows, changing only those; skipped for an
     * asset that left the register or one still missing another required value (its form asks for that first).
     */
    private void keepFields(DonorGrant g, DonorGrantAsset link) {
        AssetService.AssetView a = assets.get(link.getAssetId());
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) return;
        List<CategoryService.FieldView> fields = categories.fieldsForRecord(a.categoryId()).stream().filter(f -> !f.hidden()).toList();
        Set<String> keys = new HashSet<>();
        fields.forEach(f -> keys.add(f.key()));
        Map<String, Object> wanted = NgoRules.grantFields(donorEntity(g.getDonorId()).getName(), g.getNumber(), g.getProjectName(), g.getEndsOn(),
                link.getSharePercent(), g.getTitleHolder().name(), link.isNeedsApproval());
        wanted.keySet().retainAll(keys);
        if (wanted.isEmpty()) return;
        ObjectNode stored = a.attributes() instanceof ObjectNode o ? o : JsonNodeFactory.instance.objectNode();
        ObjectNode attrs = JsonNodeFactory.instance.objectNode();
        for (String k : keys) if (stored.has(k) && !stored.get(k).isNull()) attrs.set(k, stored.get(k).deepCopy());
        for (CategoryService.FieldView f : fields) {
            if (f.required() && !wanted.containsKey(f.key()) && (!attrs.has(f.key()) || attrs.get(f.key()).asString("").isBlank())) return;
        }
        ObjectNode before = attrs.deepCopy();
        wanted.forEach((k, v) -> {
            if (v == null) attrs.remove(k);
            else if (v instanceof BigDecimal b) attrs.put(k, b);
            else if (v instanceof Boolean b) attrs.put(k, b);
            else attrs.put(k, v.toString());
        });
        if (attrs.equals(before)) return;
        assets.update(a.id(), new AssetService.AssetChange(a.version(), null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, attrs, null));
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    static Set<String> clear(List<String> asked, Set<String> allowed) {
        Set<String> out = new HashSet<>(asked == null ? List.of() : asked);
        for (String k : out) {
            if (!allowed.contains(k)) throw new ApiError(HttpStatus.BAD_REQUEST, k + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        }
        return out;
    }

    static String like(String q) {
        return q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
    }

    static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }

    private static String email(String value) {
        String v = NgoRules.text(value, 254);
        if (v != null && !v.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That email address does not look right.", "EMAIL_INVALID");
        }
        return v;
    }
}
