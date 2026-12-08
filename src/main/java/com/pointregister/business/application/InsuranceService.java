package com.pointregister.business.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.business.domain.InsuranceClaim;
import com.pointregister.business.domain.InsurancePolicy;
import com.pointregister.business.domain.PolicyAsset;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * INSURANCE: the organisation's insurance policies (insurer, kind, period, sum insured, premium, excess), the assets
 * each covers, renewals, cancellations; the assets in reach with no cover today; claims on a covered asset, lodged,
 * assessed, approved or rejected, settled or withdrawn. A member limited to some branches or sectors sees the
 * policies covering an asset in their reach (and those covering none yet), with only those assets; changing,
 * cancelling or renewing one needs every asset it covers in reach. A claim is seen with its asset.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class InsuranceService {
    static final String FEATURE = "INSURANCE";
    private static final String NAME = "Insurance";

    /** A policy's status on {@code :today} (on {@code y}). */
    private static final String STATUS_SQL = "(CASE WHEN y.cancelled_on IS NOT NULL AND y.cancelled_on <= :today THEN 'CANCELLED'"
            + " WHEN y.ends_on < :today THEN 'EXPIRED' WHEN y.starts_on > :today THEN 'UPCOMING'"
            + " WHEN y.ends_on <= :expiring THEN 'EXPIRING' ELSE 'ACTIVE' END)";

    /** The asset {@code a} has cover on {@code :today}. */
    private static final String COVERED_SQL = "EXISTS (SELECT 1 FROM biz_policy_asset ca JOIN biz_policy cy ON cy.id = ca.policy_id"
            + " WHERE ca.asset_id = a.id AND ca.deleted_at IS NULL AND cy.deleted_at IS NULL AND cy.starts_on <= :today AND cy.ends_on >= :today"
            + " AND (cy.cancelled_on IS NULL OR cy.cancelled_on > :today))";

    private static final String OPEN_CLAIM = "('LODGED', 'UNDER_ASSESSMENT', 'APPROVED')";

    private final CrudService cs;
    private final BusinessScope scope;
    private final AssetService assets;
    private final OrgCounters counters;

    public InsuranceService(CrudService cs, BusinessScope scope, AssetService assets, OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.assets = assets;
        this.counters = counters;
    }

    // ---- views and requests

    public record PolicyIn(String policyNumber, String insurer, String broker, InsurancePolicy.Kind kind, LocalDate startsOn, LocalDate endsOn,
                           BigDecimal sumInsured, BigDecimal premium, BigDecimal excess, String currency, String note) {
    }

    /** Only the values sent change; "" empties the broker or the note. Not on a cancelled policy. */
    public record PolicyChange(Long version, String policyNumber, String insurer, String broker, InsurancePolicy.Kind kind, LocalDate startsOn,
                               LocalDate endsOn, BigDecimal sumInsured, BigDecimal premium, BigDecimal excess, String currency, String note) {
    }

    /** {@code cancelledOn} defaults to today. */
    public record CancelIn(Long version, LocalDate cancelledOn, String reason) {
    }

    /**
     * The next period's policy: {@code startsOn} defaults to the day after the old one ends, {@code endsOn} to as long
     * as the old one ran; the number, amounts and note default to the old one's. {@code carryAssets} (default true)
     * covers the same assets.
     */
    public record RenewIn(Long version, String policyNumber, LocalDate startsOn, LocalDate endsOn, BigDecimal sumInsured, BigDecimal premium,
                          BigDecimal excess, String note, Boolean carryAssets) {
    }

    /** {@code sumInsured}: each asset's own figure (else its cost counts). An asset on the policy already gets the figure. */
    public record AssetsIn(Long version, List<UUID> assetIds, BigDecimal sumInsured) {
    }

    /**
     * {@code assets}: covered assets in reach (and in the switchers in a list); {@code assetsElsewhere}: the policy's
     * other assets. {@code coveredValue}: their sums insured, else their cost in the policy's currency.
     * {@code coveredAssets} and {@code claims}: in the detail only (null in lists).
     */
    public record PolicyView(UUID id, String policyNumber, String insurer, String broker, InsurancePolicy.Kind kind, LocalDate startsOn,
                             LocalDate endsOn, BusinessRules.PolicyStatus status, long daysToExpiry, BigDecimal sumInsured, BigDecimal premium,
                             BigDecimal excess, String currency, LocalDate cancelledOn, String cancelReason, UUID renewedFromId,
                             String renewedFromNumber, UUID renewedById, String renewedByNumber, String note, int assets, int assetsElsewhere,
                             BigDecimal coveredValue, int openClaims, String createdBy, OffsetDateTime createdAt, long version,
                             List<CoveredAsset> coveredAssets, List<ClaimView> claims) {
    }

    public record CoveredAsset(UUID assetId, String code, String name, String categoryName, UUID branchId, String branchName, Asset.Status status,
                               BigDecimal acquisitionCost, String assetCurrency, BigDecimal sumInsured, OffsetDateTime addedAt) {
    }

    public record Policies(int count, Map<BusinessRules.PolicyStatus, Integer> byStatus, boolean truncated, List<PolicyView> list) {
    }

    public record ClaimIn(UUID policyId, UUID assetId, LocalDate incidentOn, InsuranceClaim.Kind kind, String description, String policeReport,
                          BigDecimal amountClaimed, String currency, LocalDate lodgedOn, String insurerReference, String note) {
    }

    /**
     * Only the values sent change; "" empties a text. {@code status}: UNDER_ASSESSMENT, APPROVED ({@code approvedAmount},
     * at most the amount claimed), REJECTED ({@code rejectionReason}), SETTLED ({@code settledAmount}, default the
     * approved amount and at most it; {@code settledOn}, default today), WITHDRAWN. {@code amountClaimed} while lodged
     * or under assessment.
     */
    public record ClaimChange(Long version, InsuranceClaim.Status status, BigDecimal amountClaimed, BigDecimal approvedAmount,
                              BigDecimal settledAmount, LocalDate settledOn, String insurerReference, String rejectionReason, String policeReport,
                              String note) {
    }

    /**
     * {@code daysOpen}: from lodging to today while open, else null. {@code excess} is in {@code policyCurrency} (the
     * policy's); the claim's amounts are in {@code currency}.
     */
    public record ClaimView(UUID id, String number, UUID policyId, String policyNumber, String insurer, BigDecimal excess, UUID assetId,
                            String assetCode, String assetName, UUID branchId, String branchName, LocalDate incidentOn, InsuranceClaim.Kind kind,
                            String description, String policeReport, BigDecimal amountClaimed, String currency, InsuranceClaim.Status status,
                            LocalDate lodgedOn, BigDecimal approvedAmount, BigDecimal settledAmount, LocalDate settledOn, String insurerReference,
                            String rejectionReason, String note, Integer daysOpen, String createdBy, OffsetDateTime createdAt, long version,
                            String policyCurrency) {
    }

    /** Of every status (the other filters kept): counts, and amounts by currency claimed on open claims and settled. */
    public record Claims(int count, Map<InsuranceClaim.Status, Integer> byStatus, int open, Map<String, BigDecimal> openClaimedByCurrency,
                         Map<String, BigDecimal> settledByCurrency, boolean truncated, List<ClaimView> list) {
    }

    public record PolicyBrief(UUID id, String policyNumber, String insurer, InsurancePolicy.Kind kind, LocalDate endsOn, long daysToExpiry,
                              BusinessRules.PolicyStatus status, boolean renewed, BigDecimal premium, String currency) {
    }

    /**
     * {@code policies}: by status; {@code premiumsByCurrency} and {@code sumInsuredByCurrency}: of the policies in force
     * (ACTIVE and EXPIRING); {@code renewalsDue}: in force and ending within 60 days, not yet renewed, soonest first.
     * {@code assets}: in reach and the switchers, not disposed or transferred out; {@code covered} today and
     * {@code uncovered}, with the uncovered ones' cost by currency.
     */
    public record Summary(Map<BusinessRules.PolicyStatus, Integer> policies, int inForce, Map<String, BigDecimal> premiumsByCurrency,
                          Map<String, BigDecimal> sumInsuredByCurrency, List<PolicyBrief> renewalsDue, int assets, int covered, int uncovered,
                          Map<String, BigDecimal> uncoveredValueByCurrency, int openClaims, Map<String, BigDecimal> openClaimedByCurrency,
                          Map<String, BigDecimal> settledThisYearByCurrency) {
    }

    /** {@code lastCoveredUntil}: the end of its last cover, null if it never had one. */
    public record UncoveredAsset(UUID assetId, String code, String name, UUID categoryId, String categoryName, UUID branchId, String branchName,
                                 Asset.Status status, BigDecimal acquisitionCost, String currency, LocalDate lastCoveredUntil) {
    }

    public record Uncovered(int count, Map<String, BigDecimal> valueByCurrency, boolean truncated, List<UncoveredAsset> list) {
    }

    /** An asset's cover: {@code covered} today, its policies (any status) and claims. */
    public record AssetCover(UUID assetId, boolean covered, List<PolicyBrief> policies, List<ClaimView> claims) {
    }

    // ---- policies

    /**
     * {@code GET /business/policies}: soonest ending first. With a branch or sector, only the policies covering an asset
     * there. {@code q}: number, insurer or broker.
     */
    public Policies policies(BusinessRules.PolicyStatus status, InsurancePolicy.Kind kind, UUID branchId, String sector, String q) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = today(new HashMap<>());
        String assetFilter = scope.assets(branchId, sector, p);
        StringBuilder where = new StringBuilder(seen(p));
        if (branchId != null || JavaUtils.trimToNull(sector) != null) {
            where.append(" AND EXISTS (SELECT 1 FROM biz_policy_asset pa JOIN asset a ON a.id = pa.asset_id WHERE pa.policy_id = y.id")
                    .append(" AND pa.deleted_at IS NULL AND a.deleted_at IS NULL").append(assetFilter).append(")");
        }
        if (kind != null) {
            where.append(" AND y.kind = :kind");
            p.put("kind", kind.name());
        }
        String text = BusinessRules.text(q, 100);
        if (text != null) {
            where.append(" AND (y.policy_number ILIKE :q OR y.insurer ILIKE :q OR y.broker ILIKE :q)");
            p.put("q", "%" + text.replace("%", "").replace("_", "") + "%");
        }
        Map<BusinessRules.PolicyStatus, Integer> byStatus = new EnumMap<>(BusinessRules.PolicyStatus.class);
        for (BusinessRules.PolicyStatus s : BusinessRules.PolicyStatus.values()) byStatus.put(s, 0);
        int[] count = new int[1];
        cs.sql("SELECT " + STATUS_SQL + ", count(*) FROM biz_policy y WHERE y.deleted_at IS NULL" + where + " GROUP BY 1").params(p)
                .list(r -> {
                    byStatus.put(BusinessRules.PolicyStatus.valueOf(r.getString(0)), r.intValue(1));
                    count[0] += r.intValue(1);
                    return null;
                });
        if (status != null) {
            where.append(" AND ").append(STATUS_SQL).append(" = :status");
            p.put("status", status.name());
        }
        List<PolicyView> rows = policyViews(where.toString(), assetFilter, p, BusinessScope.MAX_ROWS + 1);
        boolean truncated = rows.size() > BusinessScope.MAX_ROWS;
        if (truncated) rows = rows.subList(0, BusinessScope.MAX_ROWS);
        return new Policies(count[0], byStatus, truncated, rows);
    }

    /** {@code GET /business/policies/{id}}: with its covered assets and claims in reach. */
    public PolicyView policy(UUID id) {
        scope.require(FEATURE, NAME);
        return policyDetail(policyEntity(id));
    }

    /**
     * {@code POST /business/policies}. 400 {@code POLICY_NUMBER_REQUIRED}, {@code INSURER_REQUIRED}, {@code KIND_REQUIRED},
     * {@code PERIOD_REQUIRED}, {@code PERIOD_INVALID}, {@code AMOUNT_INVALID}, {@code CURRENCY_INVALID}; 409
     * {@code POLICY_EXISTS} (the insurer's number starting that day).
     */
    @Transactional
    public PolicyView createPolicy(PolicyIn in) {
        scope.require(FEATURE, NAME);
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the policy number.", "POLICY_NUMBER_REQUIRED");
        InsurancePolicy y = new InsurancePolicy();
        y.setPolicyNumber(BusinessRules.required(in.policyNumber(), 60, "policy number", "POLICY_NUMBER_REQUIRED"));
        y.setInsurer(BusinessRules.required(in.insurer(), 120, "insurer", "INSURER_REQUIRED"));
        y.setBroker(BusinessRules.text(in.broker(), 120));
        if (in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the kind of cover.", "KIND_REQUIRED");
        y.setKind(in.kind());
        BusinessRules.period(in.startsOn(), in.endsOn());
        y.setStartsOn(in.startsOn());
        y.setEndsOn(in.endsOn());
        y.setSumInsured(BusinessRules.sumInsured(in.sumInsured()));
        y.setPremium(BusinessRules.money(in.premium()));
        y.setExcess(BusinessRules.money(in.excess()));
        y.setCurrency(BusinessRules.currency(in.currency(), "GHS"));
        y.setNote(BusinessRules.text(in.note(), 1000));
        unique(y, null);
        cs.save(y);
        cs.getEm().flush();
        return policyDetail(y);
    }

    /** {@code PATCH /business/policies/{id}}: as {@link #createPolicy}; 409 {@code POLICY_CANCELLED}, {@code VERSION_CONFLICT}. */
    @Transactional
    public PolicyView updatePolicy(UUID id, PolicyChange in) {
        scope.require(FEATURE, NAME);
        InsurancePolicy y = policyEntity(id);
        requireWholeReach(y);
        scope.lock(y, in == null ? null : in.version());
        if (y.getCancelledOn() != null) throw new ApiError(HttpStatus.CONFLICT, "This policy was cancelled.", "POLICY_CANCELLED");
        if (in.policyNumber() != null) y.setPolicyNumber(BusinessRules.required(in.policyNumber(), 60, "policy number", "POLICY_NUMBER_REQUIRED"));
        if (in.insurer() != null) y.setInsurer(BusinessRules.required(in.insurer(), 120, "insurer", "INSURER_REQUIRED"));
        if (in.broker() != null) y.setBroker(BusinessRules.text(in.broker(), 120));
        if (in.kind() != null) y.setKind(in.kind());
        LocalDate starts = in.startsOn() != null ? in.startsOn() : y.getStartsOn();
        LocalDate ends = in.endsOn() != null ? in.endsOn() : y.getEndsOn();
        BusinessRules.period(starts, ends);
        y.setStartsOn(starts);
        y.setEndsOn(ends);
        if (in.sumInsured() != null) y.setSumInsured(BusinessRules.sumInsured(in.sumInsured()));
        if (in.premium() != null) y.setPremium(BusinessRules.money(in.premium()));
        if (in.excess() != null) y.setExcess(BusinessRules.money(in.excess()));
        if (in.currency() != null) y.setCurrency(BusinessRules.currency(in.currency(), y.getCurrency()));
        if (in.note() != null) y.setNote(BusinessRules.text(in.note(), 1000));
        unique(y, y.getId());
        cs.save(y);
        cs.getEm().flush();
        return policyDetail(y);
    }

    /** {@code POST /business/policies/{id}/cancel}. 400 {@code REASON_REQUIRED}, {@code DATE_IN_FUTURE}; 409 {@code POLICY_CANCELLED}. */
    @Transactional
    public PolicyView cancelPolicy(UUID id, CancelIn in) {
        scope.require(FEATURE, NAME);
        InsurancePolicy y = policyEntity(id);
        requireWholeReach(y);
        scope.lock(y, in == null ? null : in.version());
        if (y.getCancelledOn() != null) throw new ApiError(HttpStatus.CONFLICT, "This policy was cancelled already.", "POLICY_CANCELLED");
        y.setCancelReason(BusinessRules.required(in.reason(), 500, "reason", "REASON_REQUIRED"));
        y.setCancelledOn(BusinessRules.past(in.cancelledOn(), AppTime.today()));
        cs.save(y);
        cs.getEm().flush();
        return policyDetail(y);
    }

    /**
     * {@code POST /business/policies/{id}/renew}: the next period's policy (201). 409 {@code POLICY_CANCELLED},
     * {@code ALREADY_RENEWED}, {@code POLICY_EXISTS}; 400 as {@link #createPolicy}.
     */
    @Transactional
    public PolicyView renew(UUID id, RenewIn in) {
        scope.require(FEATURE, NAME);
        InsurancePolicy old = policyEntity(id);
        requireWholeReach(old);
        scope.lockAndBump(old, in == null ? null : in.version());
        if (old.getCancelledOn() != null) throw new ApiError(HttpStatus.CONFLICT, "A cancelled policy is not renewed.", "POLICY_CANCELLED");
        if (InsurancePolicy.query(cs.getEm()).where(InsurancePolicy._renewedFromId, old.getId()).andWhereIsNull(InsurancePolicy._deletedAt).execute() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This policy was renewed already.", "ALREADY_RENEWED");
        }
        LocalDate[] period = BusinessRules.renewalPeriod(old.getStartsOn(), old.getEndsOn(), in.startsOn(), in.endsOn());
        InsurancePolicy y = new InsurancePolicy();
        y.setPolicyNumber(in.policyNumber() == null ? old.getPolicyNumber()
                : BusinessRules.required(in.policyNumber(), 60, "policy number", "POLICY_NUMBER_REQUIRED"));
        y.setInsurer(old.getInsurer());
        y.setBroker(old.getBroker());
        y.setKind(old.getKind());
        y.setStartsOn(period[0]);
        y.setEndsOn(period[1]);
        y.setSumInsured(in.sumInsured() == null ? old.getSumInsured() : BusinessRules.sumInsured(in.sumInsured()));
        y.setPremium(in.premium() == null ? old.getPremium() : BusinessRules.money(in.premium()));
        y.setExcess(in.excess() == null ? old.getExcess() : BusinessRules.money(in.excess()));
        y.setCurrency(old.getCurrency());
        y.setNote(in.note() == null ? old.getNote() : BusinessRules.text(in.note(), 1000));
        y.setRenewedFromId(old.getId());
        unique(y, null);
        cs.save(y);
        if (!Boolean.FALSE.equals(in.carryAssets())) {
            for (PolicyAsset pa : PolicyAsset.query(cs.getEm()).where(PolicyAsset._policyId, old.getId()).andWhereIsNull(PolicyAsset._deletedAt).list()) {
                if (gone(pa.getAssetId())) continue;
                PolicyAsset copy = new PolicyAsset();
                copy.setPolicyId(y.getId());
                copy.setAssetId(pa.getAssetId());
                copy.setSumInsured(pa.getSumInsured());
                cs.save(copy);
            }
        }
        cs.getEm().flush();
        return policyDetail(y);
    }

    /**
     * {@code POST /business/policies/{id}/assets}: covers the assets (each in reach). 400 {@code ASSETS_REQUIRED},
     * {@code TOO_MANY_ASSETS}, {@code AMOUNT_INVALID}; 404 {@code ASSET_NOT_FOUND}; 409 {@code POLICY_CLOSED} (cancelled or
     * expired), {@code ASSET_GONE} (disposed or transferred out).
     */
    @Transactional
    public PolicyView addAssets(UUID id, AssetsIn in) {
        scope.require(FEATURE, NAME);
        InsurancePolicy y = policyEntity(id);
        scope.lockAndBump(y, in == null ? null : in.version());
        requireOpen(y);
        List<UUID> ids = BusinessRules.assets(in.assetIds());
        BigDecimal each = BusinessRules.sumInsured(in.sumInsured());
        for (UUID assetId : ids) {
            AssetService.AssetView a = assets.get(assetId);
            if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, a.code() + " is no longer on the register.", "ASSET_GONE");
            }
            PolicyAsset pa = PolicyAsset.query(cs.getEm()).where(PolicyAsset._policyId, y.getId()).andWhere(PolicyAsset._assetId, assetId)
                    .andWhereIsNull(PolicyAsset._deletedAt).execute();
            if (pa == null) {
                pa = new PolicyAsset();
                pa.setPolicyId(y.getId());
                pa.setAssetId(assetId);
            } else if (each == null) {
                continue;
            }
            if (each != null) pa.setSumInsured(each);
            cs.save(pa);
        }
        cs.getEm().flush();
        return policyDetail(y);
    }

    /**
     * {@code DELETE /business/policies/{id}/assets/{assetId}?version=}: the asset leaves the policy. 404
     * {@code ASSET_NOT_FOUND} (not on it, or out of reach); 409 {@code CLAIM_OPEN} (an open claim on it under this policy).
     */
    @Transactional
    public PolicyView removeAsset(UUID id, UUID assetId, Long version) {
        scope.require(FEATURE, NAME);
        InsurancePolicy y = policyEntity(id);
        PolicyAsset pa = assetId == null ? null : PolicyAsset.query(cs.getEm()).where(PolicyAsset._policyId, y.getId())
                .andWhere(PolicyAsset._assetId, assetId).andWhereIsNull(PolicyAsset._deletedAt).execute();
        if (pa == null) throw new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
        assets.get(assetId);
        scope.lockAndBump(y, version);
        Long open = cs.sql("SELECT count(*) FROM biz_claim WHERE policy_id = :p AND asset_id = :a AND deleted_at IS NULL AND status IN " + OPEN_CLAIM)
                .param("p", y.getId()).param("a", assetId).scalar(Long.class);
        if (open != null && open > 0) throw new ApiError(HttpStatus.CONFLICT, "A claim on this asset is still open under this policy.", "CLAIM_OPEN");
        pa.setDeletedAt(AppTime.now());
        cs.save(pa);
        cs.getEm().flush();
        return policyDetail(y);
    }

    // ---- summary and uncovered assets

    /** {@code GET /business/insurance/summary}. */
    public Summary summary(UUID branchId, String sector) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = today(new HashMap<>());
        String assetFilter = scope.assets(branchId, sector, p);
        String policyWhere = seen(p) + (branchId != null || JavaUtils.trimToNull(sector) != null
                ? " AND EXISTS (SELECT 1 FROM biz_policy_asset pa JOIN asset a ON a.id = pa.asset_id WHERE pa.policy_id = y.id"
                + " AND pa.deleted_at IS NULL AND a.deleted_at IS NULL" + assetFilter + ")" : "");
        Map<BusinessRules.PolicyStatus, Integer> byStatus = new EnumMap<>(BusinessRules.PolicyStatus.class);
        for (BusinessRules.PolicyStatus s : BusinessRules.PolicyStatus.values()) byStatus.put(s, 0);
        Map<String, BigDecimal> premiums = new TreeMap<>();
        Map<String, BigDecimal> sums = new TreeMap<>();
        cs.sql("SELECT " + STATUS_SQL + ", y.currency, count(*), COALESCE(sum(y.premium), 0), COALESCE(sum(y.sum_insured), 0)"
                        + " FROM biz_policy y WHERE y.deleted_at IS NULL" + policyWhere + " GROUP BY 1, 2")
                .params(p).list(r -> {
                    BusinessRules.PolicyStatus s = BusinessRules.PolicyStatus.valueOf(r.getString(0));
                    byStatus.merge(s, r.intValue(2), Integer::sum);
                    if (s == BusinessRules.PolicyStatus.ACTIVE || s == BusinessRules.PolicyStatus.EXPIRING) {
                        premiums.merge(r.getString(1), r.getBigDecimal(3), BigDecimal::add);
                        sums.merge(r.getString(1), r.getBigDecimal(4), BigDecimal::add);
                    }
                    return null;
                });
        p.put("window", AppTime.today().plusDays(BusinessRules.RENEWAL_WINDOW_DAYS));
        List<PolicyBrief> due = briefs(policyWhere + " AND " + STATUS_SQL + " IN ('ACTIVE', 'EXPIRING') AND y.ends_on <= :window"
                + " AND NOT EXISTS (SELECT 1 FROM biz_policy n WHERE n.renewed_from_id = y.id AND n.deleted_at IS NULL)", p, 100);
        Row counts = cs.sql("SELECT count(*), count(*) FILTER (WHERE " + COVERED_SQL + ") FROM asset a WHERE a.deleted_at IS NULL"
                        + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')" + assetFilter)
                .params(p).list(r -> r).getFirst();
        Map<String, BigDecimal> uncoveredValue = new TreeMap<>();
        cs.sql("SELECT a.currency, COALESCE(sum(a.acquisition_cost), 0) FROM asset a WHERE a.deleted_at IS NULL"
                        + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND NOT " + COVERED_SQL + assetFilter + " GROUP BY a.currency")
                .params(p).list(r -> uncoveredValue.put(r.getString(0), r.getBigDecimal(1)));
        Map<String, BigDecimal> openClaimed = new TreeMap<>();
        Map<String, BigDecimal> settled = new TreeMap<>();
        int[] open = new int[1];
        p.put("yearStart", LocalDate.of(AppTime.today().getYear(), 1, 1));
        cs.sql("SELECT m.currency, count(*) FILTER (WHERE m.status IN " + OPEN_CLAIM + "),"
                        + " COALESCE(sum(m.amount_claimed) FILTER (WHERE m.status IN " + OPEN_CLAIM + "), 0),"
                        + " COALESCE(sum(m.settled_amount) FILTER (WHERE m.status = 'SETTLED' AND m.settled_on >= :yearStart), 0)"
                        + " FROM biz_claim m JOIN asset a ON a.id = m.asset_id WHERE m.deleted_at IS NULL" + assetFilter + " GROUP BY m.currency")
                .params(p).list(r -> {
                    open[0] += r.intValue(1);
                    if (r.getBigDecimal(2).signum() > 0) openClaimed.put(r.getString(0), r.getBigDecimal(2));
                    if (r.getBigDecimal(3).signum() > 0) settled.put(r.getString(0), r.getBigDecimal(3));
                    return null;
                });
        int all = counts.intValue(0);
        int covered = counts.intValue(1);
        return new Summary(byStatus, byStatus.get(BusinessRules.PolicyStatus.ACTIVE) + byStatus.get(BusinessRules.PolicyStatus.EXPIRING), premiums,
                sums, due, all, covered, all - covered, uncoveredValue, open[0], openClaimed, settled);
    }

    /**
     * {@code GET /business/insurance/uncovered}: assets in reach, not disposed or transferred out, with no cover today;
     * {@code categoryId}: that category and those below; {@code minValue}: a cost of at least that. Costliest first.
     */
    public Uncovered uncovered(UUID branchId, String sector, UUID categoryId, BigDecimal minValue) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = today(new HashMap<>());
        String where = " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND NOT " + COVERED_SQL + scope.assets(branchId, sector, p);
        if (categoryId != null) {
            where += " AND a.category_id IN (SELECT s.id FROM asset_category s JOIN asset_category top ON s.path <@ top.path"
                    + " WHERE top.id = :category AND s.deleted_at IS NULL)";
            p.put("category", categoryId);
        }
        if (minValue != null) {
            where += " AND a.acquisition_cost >= :minValue";
            p.put("minValue", minValue);
        }
        Map<String, BigDecimal> value = new TreeMap<>();
        int[] count = new int[1];
        cs.sql("SELECT a.currency, count(*), COALESCE(sum(a.acquisition_cost), 0) FROM asset a WHERE a.deleted_at IS NULL" + where
                        + " GROUP BY a.currency")
                .params(p).list(r -> {
                    count[0] += r.intValue(1);
                    value.put(r.getString(0), r.getBigDecimal(2));
                    return null;
                });
        List<UncoveredAsset> rows = cs.sql("SELECT a.id, a.code, a.name, a.category_id, c.name, a.branch_id, b.name, a.status, a.acquisition_cost,"
                        + " a.currency, (SELECT max(LEAST(ly.ends_on, COALESCE(ly.cancelled_on - 1, ly.ends_on))) FROM biz_policy_asset la"
                        + " JOIN biz_policy ly ON ly.id = la.policy_id WHERE la.asset_id = a.id AND la.deleted_at IS NULL AND ly.deleted_at IS NULL"
                        + " AND ly.starts_on <= :today)"
                        + " FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                        + " WHERE a.deleted_at IS NULL" + where + " ORDER BY a.acquisition_cost DESC NULLS LAST, a.code LIMIT " + (BusinessScope.MAX_ROWS + 1))
                .params(p).list(x -> new UncoveredAsset((UUID) x.get(0), x.getString(1), x.getString(2), (UUID) x.get(3), x.getString(4),
                        (UUID) x.get(5), x.getString(6), Asset.Status.valueOf(x.getString(7)), x.getBigDecimal(8), x.getString(9), x.getLocalDate(10)));
        boolean truncated = rows.size() > BusinessScope.MAX_ROWS;
        if (truncated) rows = rows.subList(0, BusinessScope.MAX_ROWS);
        return new Uncovered(count[0], value, truncated, rows);
    }

    /** {@code GET /business/assets/{assetId}/insurance}: 404 {@code ASSET_NOT_FOUND} out of reach. */
    public AssetCover assetCover(UUID assetId) {
        scope.require(FEATURE, NAME);
        assets.get(assetId);
        Map<String, Object> p = today(new HashMap<>());
        p.put("asset", assetId);
        List<PolicyBrief> policies = briefs(" AND EXISTS (SELECT 1 FROM biz_policy_asset pa WHERE pa.policy_id = y.id AND pa.asset_id = :asset"
                + " AND pa.deleted_at IS NULL)", p, 200);
        Long covered = cs.sql("SELECT count(*) FROM asset a WHERE a.id = :asset AND " + COVERED_SQL).params(p).scalar(Long.class);
        Map<String, Object> c = today(new HashMap<>());
        c.put("asset", assetId);
        return new AssetCover(assetId, covered != null && covered > 0, policies, claimViews(" AND m.asset_id = :asset", c, 200));
    }

    // ---- claims

    /** {@code GET /business/claims}: newest lodged first; {@code from}, {@code to}: the day lodged. */
    public Claims claims(InsuranceClaim.Status status, UUID policyId, UUID assetId, UUID branchId, String sector, LocalDate from, LocalDate to) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = today(new HashMap<>());
        StringBuilder where = new StringBuilder(scope.assets(branchId, sector, p));
        if (policyId != null) {
            where.append(" AND m.policy_id = :policy");
            p.put("policy", policyId);
        }
        if (assetId != null) {
            where.append(" AND m.asset_id = :asset");
            p.put("asset", assetId);
        }
        if (from != null) {
            where.append(" AND m.lodged_on >= :from");
            p.put("from", from);
        }
        if (to != null) {
            where.append(" AND m.lodged_on <= :to");
            p.put("to", to);
        }
        Map<InsuranceClaim.Status, Integer> byStatus = new EnumMap<>(InsuranceClaim.Status.class);
        for (InsuranceClaim.Status s : InsuranceClaim.Status.values()) byStatus.put(s, 0);
        Map<String, BigDecimal> openClaimed = new TreeMap<>();
        Map<String, BigDecimal> settled = new TreeMap<>();
        int[] count = new int[1];
        cs.sql("SELECT m.status, m.currency, count(*), COALESCE(sum(m.amount_claimed), 0), COALESCE(sum(m.settled_amount), 0)"
                        + " FROM biz_claim m JOIN asset a ON a.id = m.asset_id WHERE m.deleted_at IS NULL" + where + " GROUP BY 1, 2")
                .params(p).list(r -> {
                    InsuranceClaim.Status s = InsuranceClaim.Status.valueOf(r.getString(0));
                    byStatus.merge(s, r.intValue(2), Integer::sum);
                    count[0] += r.intValue(2);
                    if (BusinessRules.open(s)) openClaimed.merge(r.getString(1), r.getBigDecimal(3), BigDecimal::add);
                    if (s == InsuranceClaim.Status.SETTLED) settled.merge(r.getString(1), r.getBigDecimal(4), BigDecimal::add);
                    return null;
                });
        if (status != null) {
            where.append(" AND m.status = :status");
            p.put("status", status.name());
        }
        List<ClaimView> rows = claimViews(where.toString(), p, BusinessScope.MAX_ROWS + 1);
        boolean truncated = rows.size() > BusinessScope.MAX_ROWS;
        if (truncated) rows = rows.subList(0, BusinessScope.MAX_ROWS);
        int open = byStatus.get(InsuranceClaim.Status.LODGED) + byStatus.get(InsuranceClaim.Status.UNDER_ASSESSMENT)
                + byStatus.get(InsuranceClaim.Status.APPROVED);
        return new Claims(count[0], byStatus, open, openClaimed, settled, truncated, rows);
    }

    /** {@code GET /business/claims/{id}}. */
    public ClaimView claim(UUID id) {
        scope.require(FEATURE, NAME);
        return claimView(claimEntity(id).getId());
    }

    /**
     * {@code POST /business/claims}: on an asset the policy covers. 400 {@code DESCRIPTION_REQUIRED}, {@code KIND_REQUIRED},
     * {@code INCIDENT_DATE_REQUIRED}, {@code AMOUNT_REQUIRED}, {@code AMOUNT_INVALID}, {@code DATE_IN_FUTURE},
     * {@code DATE_INVALID}; 404 {@code POLICY_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code ASSET_NOT_COVERED},
     * {@code INCIDENT_OUTSIDE_COVER}.
     */
    @Transactional
    public ClaimView createClaim(ClaimIn in) {
        scope.require(FEATURE, NAME);
        if (in == null) throw new ApiError(HttpStatus.NOT_FOUND, "Policy not found", "POLICY_NOT_FOUND");
        InsurancePolicy y = policyEntity(in.policyId());
        if (in.assetId() == null) throw new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
        assets.get(in.assetId());
        if (PolicyAsset.query(cs.getEm()).where(PolicyAsset._policyId, y.getId()).andWhere(PolicyAsset._assetId, in.assetId())
                .andWhereIsNull(PolicyAsset._deletedAt).execute() == null) {
            throw new ApiError(HttpStatus.CONFLICT, "This policy does not cover that asset.", "ASSET_NOT_COVERED");
        }
        LocalDate today = AppTime.today();
        if (in.incidentOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day it happened.", "INCIDENT_DATE_REQUIRED");
        LocalDate incident = BusinessRules.past(in.incidentOn(), today);
        if (!BusinessRules.covers(y.getStartsOn(), y.getEndsOn(), y.getCancelledOn(), incident)) {
            throw new ApiError(HttpStatus.CONFLICT, "The policy did not cover that day.", "INCIDENT_OUTSIDE_COVER");
        }
        if (in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the kind of loss.", "KIND_REQUIRED");
        if (in.amountClaimed() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount claimed.", "AMOUNT_REQUIRED");
        InsuranceClaim m = new InsuranceClaim();
        m.setPolicyId(y.getId());
        m.setAssetId(in.assetId());
        m.setIncidentOn(incident);
        m.setKind(in.kind());
        m.setDescription(BusinessRules.required(in.description(), 1000, "description of what happened", "DESCRIPTION_REQUIRED"));
        m.setPoliceReport(BusinessRules.text(in.policeReport(), 60));
        m.setAmountClaimed(BusinessRules.money(in.amountClaimed()));
        m.setCurrency(BusinessRules.currency(in.currency(), y.getCurrency()));
        m.setLodgedOn(BusinessRules.notBefore(BusinessRules.past(in.lodgedOn(), today), incident, "the incident"));
        m.setInsurerReference(BusinessRules.text(in.insurerReference(), 60));
        m.setNote(BusinessRules.text(in.note(), 1000));
        m.setStatus(InsuranceClaim.Status.LODGED);
        int year = today.getYear();
        m.setNumber(BusinessRules.number("IC", year, counters.next(CurrentUser.organisationId(), "biz_claim-" + year)));
        cs.save(m);
        cs.getEm().flush();
        return claimView(m.getId());
    }

    /**
     * {@code PATCH /business/claims/{id}}: see {@link ClaimChange}. 400 {@code AMOUNT_REQUIRED}, {@code AMOUNT_INVALID},
     * {@code REASON_REQUIRED}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}; 409 {@code STATUS_INVALID}, {@code CLAIM_CLOSED}
     * (the amount claimed once assessed), {@code VERSION_CONFLICT}.
     */
    @Transactional
    public ClaimView updateClaim(UUID id, ClaimChange in) {
        scope.require(FEATURE, NAME);
        InsuranceClaim m = claimEntity(id);
        scope.lock(m, in == null ? null : in.version());
        if (in.amountClaimed() != null) {
            if (m.getStatus() != InsuranceClaim.Status.LODGED && m.getStatus() != InsuranceClaim.Status.UNDER_ASSESSMENT) {
                throw new ApiError(HttpStatus.CONFLICT, "The amount claimed is fixed once the claim is decided.", "CLAIM_CLOSED");
            }
            m.setAmountClaimed(BusinessRules.money(in.amountClaimed()));
        }
        if (in.insurerReference() != null) m.setInsurerReference(BusinessRules.text(in.insurerReference(), 60));
        if (in.policeReport() != null) m.setPoliceReport(BusinessRules.text(in.policeReport(), 60));
        if (in.note() != null) m.setNote(BusinessRules.text(in.note(), 1000));
        if (in.status() != null && in.status() != m.getStatus()) {
            BusinessRules.requireStep(m.getStatus(), in.status());
            switch (in.status()) {
                case APPROVED -> {
                    BigDecimal approved = BusinessRules.money(in.approvedAmount());
                    if (approved == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount the insurer approved.", "AMOUNT_REQUIRED");
                    if (approved.compareTo(m.getAmountClaimed()) > 0) {
                        throw new ApiError(HttpStatus.BAD_REQUEST, "The amount approved is at most the amount claimed.", "AMOUNT_INVALID");
                    }
                    m.setApprovedAmount(approved);
                }
                case REJECTED -> m.setRejectionReason(BusinessRules.required(in.rejectionReason(), 500, "insurer's reason", "REASON_REQUIRED"));
                case SETTLED -> {
                    BigDecimal paid = in.settledAmount() == null ? m.getApprovedAmount() : BusinessRules.money(in.settledAmount());
                    if (paid.compareTo(m.getApprovedAmount()) > 0) {
                        throw new ApiError(HttpStatus.BAD_REQUEST, "The amount settled is at most the amount approved.", "AMOUNT_INVALID");
                    }
                    m.setSettledAmount(paid);
                    m.setSettledOn(BusinessRules.notBefore(BusinessRules.past(in.settledOn(), AppTime.today()), m.getLodgedOn(), "the claim was lodged"));
                }
                default -> {
                }
            }
            m.setStatus(in.status());
        }
        cs.save(m);
        cs.getEm().flush();
        return claimView(m.getId());
    }

    // ---- inside

    private static Map<String, Object> today(Map<String, Object> p) {
        LocalDate today = AppTime.today();
        p.put("today", today);
        p.put("expiring", today.plusDays(BusinessRules.EXPIRING_DAYS));
        return p;
    }

    /** The policy, if the member sees it ({@link #seen}); 404 {@code POLICY_NOT_FOUND} otherwise. */
    private InsurancePolicy policyEntity(UUID id) {
        InsurancePolicy y = id == null ? null
                : InsurancePolicy.query(cs.getEm()).where(InsurancePolicy._id, id).andWhereIsNull(InsurancePolicy._deletedAt).execute();
        if (y != null && !scope.everything()) {
            Map<String, Object> p = new HashMap<>();
            p.put("one", id);
            if (cs.sql("SELECT y.id FROM biz_policy y WHERE y.id = :one" + seen(p)).params(p).count() == 0) y = null;
        }
        if (y == null) throw new ApiError(HttpStatus.NOT_FOUND, "Policy not found", "POLICY_NOT_FOUND");
        return y;
    }

    /**
     * The policies (on {@code y}) a member limited to some branches or sectors sees: those covering an asset in their
     * reach, and those covering none yet.
     */
    private String seen(Map<String, Object> p) {
        if (scope.everything()) return "";
        String on = " FROM biz_policy_asset va JOIN asset vb ON vb.id = va.asset_id WHERE va.policy_id = y.id AND va.deleted_at IS NULL"
                + " AND vb.deleted_at IS NULL";
        return " AND (NOT EXISTS (SELECT 1" + on + ") OR EXISTS (SELECT 1" + on + scope.reach("vb", p) + "))";
    }

    /** 409 {@code POLICY_OUT_OF_REACH}: changing, cancelling or renewing a policy needs every asset it covers in reach. */
    private void requireWholeReach(InsurancePolicy y) {
        if (scope.everything()) return;
        Map<String, Object> p = new HashMap<>();
        p.put("one", y.getId());
        Long out = cs.sql("SELECT count(*) FROM biz_policy_asset va JOIN asset vb ON vb.id = va.asset_id WHERE va.policy_id = :one"
                + " AND va.deleted_at IS NULL AND vb.deleted_at IS NULL AND NOT (true" + scope.reach("vb", p) + ")").params(p).scalar(Long.class);
        if (out != null && out > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This policy covers assets outside your reach; someone who reaches them all changes it.",
                    "POLICY_OUT_OF_REACH");
        }
    }

    /** The claim, its asset in reach; 404 {@code CLAIM_NOT_FOUND} otherwise. */
    private InsuranceClaim claimEntity(UUID id) {
        InsuranceClaim m = id == null ? null
                : InsuranceClaim.query(cs.getEm()).where(InsuranceClaim._id, id).andWhereIsNull(InsuranceClaim._deletedAt).execute();
        if (m != null) {
            Map<String, Object> p = new HashMap<>();
            p.put("one", m.getAssetId());
            if (cs.sql("SELECT a.id FROM asset a WHERE a.id = :one" + scope.assets(null, null, p)).params(p).count() > 0) return m;
        }
        throw new ApiError(HttpStatus.NOT_FOUND, "Claim not found", "CLAIM_NOT_FOUND");
    }

    private void requireOpen(InsurancePolicy y) {
        BusinessRules.PolicyStatus s = BusinessRules.policyStatus(y.getStartsOn(), y.getEndsOn(), y.getCancelledOn(), AppTime.today());
        if (s == BusinessRules.PolicyStatus.CANCELLED || s == BusinessRules.PolicyStatus.EXPIRED) {
            throw new ApiError(HttpStatus.CONFLICT, "This policy is " + BusinessRules.word(s.name()) + ".", "POLICY_CLOSED");
        }
    }

    private boolean gone(UUID assetId) {
        String status = cs.sql("SELECT status FROM asset WHERE id = :id AND deleted_at IS NULL").param("id", assetId).scalar(String.class);
        return status == null || "DISPOSED".equals(status) || "TRANSFERRED_OUT".equals(status);
    }

    /** 409 {@code POLICY_EXISTS}: the same insurer's number starting the same day. */
    private void unique(InsurancePolicy y, UUID self) {
        Long n = cs.sql("SELECT count(*) FROM biz_policy WHERE deleted_at IS NULL AND lower(insurer) = lower(:insurer)"
                        + " AND lower(policy_number) = lower(:number) AND starts_on = :starts" + (self == null ? "" : " AND id <> :self"))
                .param("insurer", y.getInsurer()).param("number", y.getPolicyNumber()).param("starts", y.getStartsOn())
                .params(self == null ? Map.of() : Map.of("self", self)).scalar(Long.class);
        if (n != null && n > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This insurer's policy " + y.getPolicyNumber() + " starting that day is on record already.", "POLICY_EXISTS");
        }
    }

    private PolicyView policyDetail(InsurancePolicy y) {
        Map<String, Object> p = today(new HashMap<>());
        String assetFilter = scope.assets(null, null, p);
        p.put("one", y.getId());
        PolicyView v = policyViews(" AND y.id = :one", assetFilter, p, 1).getFirst();
        List<CoveredAsset> covered = cs.sql("SELECT a.id, a.code, a.name, c.name, a.branch_id, b.name, a.status, a.acquisition_cost, a.currency,"
                        + " pa.sum_insured, pa.created_at FROM biz_policy_asset pa JOIN asset a ON a.id = pa.asset_id"
                        + " JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                        + " WHERE pa.policy_id = :one AND pa.deleted_at IS NULL AND a.deleted_at IS NULL" + assetFilter + " ORDER BY a.code")
                .params(p).list(x -> new CoveredAsset((UUID) x.get(0), x.getString(1), x.getString(2), x.getString(3), (UUID) x.get(4),
                        x.getString(5), Asset.Status.valueOf(x.getString(6)), x.getBigDecimal(7), x.getString(8), x.getBigDecimal(9),
                        x.getOffsetDateTime(10)));
        Map<String, Object> c = today(new HashMap<>());
        c.put("policy", y.getId());
        List<ClaimView> claims = claimViews(scope.assets(null, null, c) + " AND m.policy_id = :policy", c, BusinessScope.MAX_ROWS);
        return new PolicyView(v.id(), v.policyNumber(), v.insurer(), v.broker(), v.kind(), v.startsOn(), v.endsOn(), v.status(), v.daysToExpiry(),
                v.sumInsured(), v.premium(), v.excess(), v.currency(), v.cancelledOn(), v.cancelReason(), v.renewedFromId(), v.renewedFromNumber(),
                v.renewedById(), v.renewedByNumber(), v.note(), v.assets(), v.assetsElsewhere(), v.coveredValue(), v.openClaims(), v.createdBy(),
                v.createdAt(), v.version(), covered, claims);
    }

    /** Policies on {@code y}; {@code assetFilter} (on {@code a}) picks the assets counted as in view. */
    private List<PolicyView> policyViews(String where, String assetFilter, Map<String, Object> p, int limit) {
        String inView = "FROM biz_policy_asset pa JOIN asset a ON a.id = pa.asset_id WHERE pa.policy_id = y.id AND pa.deleted_at IS NULL"
                + " AND a.deleted_at IS NULL" + assetFilter;
        LocalDate today = AppTime.today();
        return cs.sql("SELECT y.id, y.policy_number, y.insurer, y.broker, y.kind, y.starts_on, y.ends_on, " + STATUS_SQL + ", y.sum_insured,"
                        + " y.premium, y.excess, y.currency, y.cancelled_on, y.cancel_reason, y.renewed_from_id, f.policy_number, n.id, n.policy_number,"
                        + " y.note, (SELECT count(*) " + inView + "),"
                        + " (SELECT count(*) FROM biz_policy_asset ta JOIN asset t ON t.id = ta.asset_id WHERE ta.policy_id = y.id"
                        + " AND ta.deleted_at IS NULL AND t.deleted_at IS NULL),"
                        + " (SELECT COALESCE(sum(COALESCE(pa.sum_insured, CASE WHEN a.currency = y.currency THEN a.acquisition_cost END)), 0) " + inView + "),"
                        + " (SELECT count(*) FROM biz_claim m JOIN asset a ON a.id = m.asset_id WHERE m.policy_id = y.id AND m.deleted_at IS NULL"
                        + " AND m.status IN " + OPEN_CLAIM + assetFilter + "),"
                        + " y.created_by, y.created_at, y.version"
                        + " FROM biz_policy y LEFT JOIN biz_policy f ON f.id = y.renewed_from_id"
                        + " LEFT JOIN biz_policy n ON n.renewed_from_id = y.id AND n.deleted_at IS NULL"
                        + " WHERE y.deleted_at IS NULL" + where + " ORDER BY y.ends_on, y.policy_number LIMIT " + limit)
                .params(p).list(x -> {
                    int inScope = x.intValue(19);
                    return new PolicyView((UUID) x.get(0), x.getString(1), x.getString(2), x.getString(3), InsurancePolicy.Kind.valueOf(x.getString(4)),
                            x.getLocalDate(5), x.getLocalDate(6), BusinessRules.PolicyStatus.valueOf(x.getString(7)),
                            BusinessRules.daysTo(x.getLocalDate(6), today), x.getBigDecimal(8), x.getBigDecimal(9), x.getBigDecimal(10), x.getString(11),
                            x.getLocalDate(12), x.getString(13), (UUID) x.get(14), x.getString(15), (UUID) x.get(16), x.getString(17), x.getString(18),
                            inScope, Math.max(0, x.intValue(20) - inScope), x.getBigDecimal(21), x.intValue(22), x.getString(23),
                            x.getOffsetDateTime(24), x.longValue(25), null, null);
                });
    }

    private List<PolicyBrief> briefs(String where, Map<String, Object> p, int limit) {
        LocalDate today = AppTime.today();
        return cs.sql("SELECT y.id, y.policy_number, y.insurer, y.kind, y.ends_on, " + STATUS_SQL + ","
                        + " EXISTS (SELECT 1 FROM biz_policy n WHERE n.renewed_from_id = y.id AND n.deleted_at IS NULL), y.premium, y.currency"
                        + " FROM biz_policy y WHERE y.deleted_at IS NULL" + where + " ORDER BY y.ends_on, y.policy_number LIMIT " + limit)
                .params(p).list(x -> new PolicyBrief((UUID) x.get(0), x.getString(1), x.getString(2), InsurancePolicy.Kind.valueOf(x.getString(3)),
                        x.getLocalDate(4), BusinessRules.daysTo(x.getLocalDate(4), today), BusinessRules.PolicyStatus.valueOf(x.getString(5)),
                        x.bool(6), x.getBigDecimal(7), x.getString(8)));
    }

    private ClaimView claimView(UUID id) {
        Map<String, Object> p = new HashMap<>();
        p.put("one", id);
        return claimViews(" AND m.id = :one", p, 1).getFirst();
    }

    private List<ClaimView> claimViews(String where, Map<String, Object> p, int limit) {
        LocalDate today = AppTime.today();
        return cs.sql("SELECT m.id, m.number, m.policy_id, y.policy_number, y.insurer, y.excess, m.asset_id, a.code, a.name, a.branch_id, b.name,"
                        + " m.incident_on, m.kind, m.description, m.police_report, m.amount_claimed, m.currency, m.status, m.lodged_on,"
                        + " m.approved_amount, m.settled_amount, m.settled_on, m.insurer_reference, m.rejection_reason, m.note, m.created_by,"
                        + " m.created_at, m.version, y.currency"
                        + " FROM biz_claim m JOIN biz_policy y ON y.id = m.policy_id JOIN asset a ON a.id = m.asset_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE m.deleted_at IS NULL" + where + " ORDER BY m.lodged_on DESC, m.number DESC LIMIT " + limit)
                .params(p).list(x -> {
                    InsuranceClaim.Status s = InsuranceClaim.Status.valueOf(x.getString(17));
                    LocalDate lodged = x.getLocalDate(18);
                    return new ClaimView((UUID) x.get(0), x.getString(1), (UUID) x.get(2), x.getString(3), x.getString(4), x.getBigDecimal(5),
                            (UUID) x.get(6), x.getString(7), x.getString(8), (UUID) x.get(9), x.getString(10), x.getLocalDate(11),
                            InsuranceClaim.Kind.valueOf(x.getString(12)), x.getString(13), x.getString(14), x.getBigDecimal(15), x.getString(16), s,
                            lodged, x.getBigDecimal(19), x.getBigDecimal(20), x.getLocalDate(21), x.getString(22), x.getString(23), x.getString(24),
                            BusinessRules.open(s) ? (int) ChronoUnit.DAYS.between(lodged, today) : null, x.getString(25), x.getOffsetDateTime(26),
                            x.longValue(27), x.getString(28));
                });
    }
}
