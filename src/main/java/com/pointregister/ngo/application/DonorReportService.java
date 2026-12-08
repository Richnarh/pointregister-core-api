package com.pointregister.ngo.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.factory.CrudService;
import com.pointregister.ngo.domain.DonorApproval;
import com.pointregister.ngo.domain.DonorGrant;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Donor reports (DONOR_REPORTS): what a grant (or all of a donor's grants) paid for, for a period. Its assets with
 * their place, condition and holder; spend against the grant's asset budget; what was bought in the period; what left
 * the register in the period and how (disposed of, handed over, transferred); and the donor's approvals asked and
 * given. Only assets in the viewer's reach are reported; {@code hiddenAssets} counts the others.
 */
@Service
@Transactional(readOnly = true)
public class DonorReportService {
    static final String FEATURE = "DONOR_REPORTS";

    private final CrudService cs;
    private final NgoScope scope;
    private final GrantService grants;
    private final AccessService access;

    public DonorReportService(CrudService cs, NgoScope scope, GrantService grants, AccessService access) {
        this.cs = cs;
        this.scope = scope;
        this.grants = grants;
        this.access = access;
    }

    /** A funded asset with who holds it. */
    public record ReportAsset(GrantService.FundedAsset asset, String custodianName) {
    }

    /** An asset that left the register in the period: how ({@code DISPOSED}, {@code HANDED_OVER}, {@code TRANSFERRED_OUT} ...), its reference. */
    public record LeftLine(UUID assetId, String code, String name, LocalDate on, String how, String reference, String counterparty) {
    }

    public record ApprovalLine(UUID id, String number, DonorApproval.Purpose purpose, DonorApproval.Status status, LocalDate requestedOn,
                               LocalDate decidedOn, String approverName, String reference, int assets) {
    }

    public record BranchLine(UUID branchId, String branchName, int assets, BigDecimal funded) {
    }

    /**
     * One grant's report. {@code spent}: what it paid for in its own currency ({@code spentOther}: by other currency);
     * {@code remaining}: budget less spent.
     */
    public record GrantReport(GrantService.GrantView grant, LocalDate from, LocalDate to, OffsetDateTime generatedAt, int assets, int onRegister,
                              BigDecimal spent, Map<String, BigDecimal> spentOther, BigDecimal budget, BigDecimal remaining,
                              Map<Asset.Condition, Integer> byCondition, Map<Asset.Status, Integer> byStatus, List<BranchLine> byBranch,
                              List<ReportAsset> assetList, List<ReportAsset> acquired, List<LeftLine> left, List<ApprovalLine> approvals,
                              int hiddenAssets) {
    }

    /** A donor's report: each grant's totals for the period. */
    public record DonorReport(UUID donorId, String donorName, LocalDate from, LocalDate to, OffsetDateTime generatedAt, List<GrantTotals> grants) {
    }

    public record GrantTotals(UUID grantId, String number, String projectName, String currency, NgoRules.GrantState state, BigDecimal budget,
                              BigDecimal spent, BigDecimal remaining, int assets, int onRegister, int acquired, int left, int approvalsPending,
                              int hiddenAssets) {
    }

    /**
     * {@code GET /ngo/grants/{id}/report?from=&to=&branchId=&sector=}: the grant's own period up to today by default;
     * the switchers narrow it to the assets there (and the approvals covering them). 400 {@code PERIOD_INVALID}; 404
     * {@code GRANT_NOT_FOUND}, {@code BRANCH_NOT_FOUND}.
     */
    public GrantReport grant(UUID grantId, LocalDate from, LocalDate to, UUID branchId, String sector) {
        scope.require(FEATURE, "Donor reports");
        DonorGrant g = grants.grantEntity(grantId);
        LocalDate[] period = NgoRules.reportPeriod(from, to, g.getStartsOn(), AppTime.today());
        return report(g, period[0], period[1], branchId, sector);
    }

    /**
     * {@code GET /ngo/donors/{id}/report?from=&to=&branchId=&sector=}: each grant of the donor (from the earliest start
     * up to today by default); with the switchers, only the grants that paid for assets there, their figures of those
     * assets. 400 {@code PERIOD_INVALID}; 404 {@code DONOR_NOT_FOUND}, {@code BRANCH_NOT_FOUND}.
     */
    public DonorReport donor(UUID donorId, LocalDate from, LocalDate to, UUID branchId, String sector) {
        scope.require(FEATURE, "Donor reports");
        GrantService.DonorView d = grants.donor(donorId);
        List<DonorGrant> of = DonorGrant.query(cs.getEm()).where(DonorGrant._donorId, d.id()).andWhereIsNull(DonorGrant._deletedAt).list();
        LocalDate start = of.stream().map(DonorGrant::getStartsOn).min(Comparator.naturalOrder()).orElse(AppTime.today());
        LocalDate[] period = NgoRules.reportPeriod(from, to, start, AppTime.today());
        List<GrantTotals> lines = new ArrayList<>();
        for (DonorGrant g : of.stream().sorted(Comparator.comparing(DonorGrant::getStartsOn).thenComparing(DonorGrant::getNumber)).toList()) {
            GrantReport r = report(g, period[0], period[1], branchId, sector);
            if (r.assets() == 0 && switched(branchId, sector)) continue;
            int pending = (int) r.approvals().stream().filter(a -> a.status() == DonorApproval.Status.REQUESTED).count();
            lines.add(new GrantTotals(g.getId(), g.getNumber(), g.getProjectName(), g.getCurrency(), r.grant().state(), r.budget(), r.spent(), r.remaining(),
                    r.assets(), r.onRegister(), r.acquired().size(), r.left().size(), pending, r.hiddenAssets()));
        }
        return new DonorReport(d.id(), d.name(), period[0], period[1], AppTime.now(), lines);
    }

    private GrantReport report(DonorGrant g, LocalDate from, LocalDate to, UUID branchId, String sector) {
        GrantService.GrantView view = grants.grant(g.getId());
        List<GrantService.FundedAsset> funded = grants.fundedRows(g.getId(), null, null, null, branchId, sector);
        Map<UUID, UUID> custodians = new HashMap<>();
        if (!funded.isEmpty()) {
            cs.sql("SELECT id, custodian_membership_id FROM asset WHERE id IN (:ids) AND custodian_membership_id IS NOT NULL")
                    .param("ids", funded.stream().map(GrantService.FundedAsset::assetId).toList())
                    .list(r -> custodians.put((UUID) r.get(0), (UUID) r.get(1)));
        }
        Map<UUID, String> names = access.memberNames(new HashSet<>(custodians.values()));
        List<ReportAsset> all = funded.stream().map(f -> new ReportAsset(f, custodians.containsKey(f.assetId()) ? names.get(custodians.get(f.assetId())) : null))
                .toList();
        BigDecimal spent = BigDecimal.ZERO.setScale(2);
        Map<String, BigDecimal> other = new TreeMap<>();
        Map<Asset.Condition, Integer> byCondition = new EnumMap<>(Asset.Condition.class);
        Map<Asset.Status, Integer> byStatus = new EnumMap<>(Asset.Status.class);
        Map<UUID, BranchLine> byBranch = new LinkedHashMap<>();
        int onRegister = 0;
        for (GrantService.FundedAsset f : funded) {
            boolean gone = f.status() == Asset.Status.DISPOSED || f.status() == Asset.Status.TRANSFERRED_OUT;
            if (!gone) onRegister++;
            byStatus.merge(f.status(), 1, Integer::sum);
            if (!gone && f.condition() != null) byCondition.merge(f.condition(), 1, Integer::sum);
            BigDecimal amount = f.funded() == null ? BigDecimal.ZERO.setScale(2) : f.funded();
            boolean own = g.getCurrency().equals(f.currency());
            if (own) spent = spent.add(amount);
            else other.merge(f.currency(), amount, BigDecimal::add);
            BranchLine b = byBranch.get(f.branchId());
            byBranch.put(f.branchId(), new BranchLine(f.branchId(), f.branchName(), (b == null ? 0 : b.assets()) + 1,
                    (b == null ? BigDecimal.ZERO.setScale(2) : b.funded()).add(own ? amount : BigDecimal.ZERO)));
        }
        List<ReportAsset> acquired = all.stream().filter(a -> a.asset().acquiredOn() != null && !a.asset().acquiredOn().isBefore(from)
                && !a.asset().acquiredOn().isAfter(to)).toList();
        return new GrantReport(view, from, to, AppTime.now(), funded.size(), onRegister, spent, other, g.getBudget(),
                g.getBudget() == null || switched(branchId, sector) ? null : g.getBudget().subtract(spent), byCondition, byStatus, List.copyOf(byBranch.values()), all, acquired,
                left(funded, from, to), approvals(g.getId(), from, to, branchId, sector), view.hiddenAssets());
    }

    /** Whether a switcher narrows the report (then {@code remaining} is null: the budget is the whole grant's). */
    private static boolean switched(UUID branchId, String sector) {
        return branchId != null || (sector != null && !sector.isBlank());
    }

    /** The funded assets in reach that left the register in the period, from their ledger. */
    private List<LeftLine> left(List<GrantService.FundedAsset> funded, LocalDate from, LocalDate to) {
        List<UUID> ids = funded.stream().filter(f -> f.status() == Asset.Status.DISPOSED || f.status() == Asset.Status.TRANSFERRED_OUT)
                .map(GrantService.FundedAsset::assetId).toList();
        if (ids.isEmpty()) return List.of();
        Map<UUID, GrantService.FundedAsset> byId = new HashMap<>();
        funded.forEach(f -> byId.put(f.assetId(), f));
        return cs.sql("""
                        SELECT e.asset_id, e.event_type,
                               coalesce(e.data ->> 'handedOn', e.data ->> 'exitDate', e.data ->> 'disposalDate',
                                        to_char(e.occurred_at AT TIME ZONE 'Africa/Accra', 'YYYY-MM-DD')),
                               coalesce(e.data ->> 'type', e.data ->> 'method'), e.data ->> 'number',
                               coalesce(e.data ->> 'recipient', e.data ->> 'counterparty', e.data ->> 'buyer', e.data ->> 'receiver')
                        FROM asset_event e
                        WHERE e.organisation_id = :org AND e.asset_id IN (:ids) AND e.event_type IN ('DISPOSED', 'TRANSFERRED_OUT')
                        ORDER BY e.occurred_at""")
                .param("org", CurrentUser.organisationId()).param("ids", ids)
                .list(r -> {
                    GrantService.FundedAsset f = byId.get((UUID) r.get(0));
                    String how = r.getString(3) != null ? r.getString(3) : r.getString(1);
                    return new LeftLine(f.assetId(), f.code(), f.name(), LocalDate.parse(r.getString(2).substring(0, 10)), how, r.getString(4),
                            r.getString(5));
                }).stream().filter(l -> !l.on().isBefore(from) && !l.on().isAfter(to)).toList();
    }

    /**
     * The donor's approvals of the grant asked for or answered in the period, with how many of their assets are in
     * reach; an approval with none in reach is left out (it cannot be opened either).
     */
    private List<ApprovalLine> approvals(UUID grantId, LocalDate from, LocalDate to, UUID branchId, String sector) {
        record Row(UUID id, String number, String purpose, String status, LocalDate requested, LocalDate decided, String approver, String reference) {
        }
        List<Row> rows = cs.sql("""
                        SELECT d.id, d.number, d.purpose, d.status, d.requested_on, d.decided_on, d.approver_name, d.reference
                        FROM donor_approval d
                        WHERE d.organisation_id = :org AND d.grant_id = :grant AND d.deleted_at IS NULL
                          AND ((d.requested_on BETWEEN :from AND :to) OR (d.decided_on BETWEEN :from AND :to))
                        ORDER BY d.requested_on, d.number""")
                .param("org", CurrentUser.organisationId()).param("grant", grantId).param("from", from).param("to", to)
                .list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), NgoScope.date(r.get(4)),
                        NgoScope.date(r.get(5)), r.getString(6), r.getString(7)));
        if (rows.isEmpty()) return List.of();
        // the assets of each in reach and, with the switchers, there
        Map<UUID, Integer> inReach = new HashMap<>();
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        var q = cs.sql("""
                        SELECT x.approval_id, count(*)
                        FROM donor_approval_asset x JOIN asset a ON a.id = x.asset_id
                        WHERE x.organisation_id = :org AND x.deleted_at IS NULL AND x.approval_id IN (:ids)""" + where + " GROUP BY x.approval_id")
                .param("org", CurrentUser.organisationId()).param("ids", rows.stream().map(Row::id).toList());
        p.forEach(q::param);
        q.list(r -> inReach.put((UUID) r.get(0), ((Number) r.get(1)).intValue()));
        return rows.stream().filter(r -> inReach.containsKey(r.id()))
                .map(r -> new ApprovalLine(r.id(), r.number(), DonorApproval.Purpose.valueOf(r.purpose()), DonorApproval.Status.valueOf(r.status()),
                        r.requested(), r.decided(), r.approver(), r.reference(), inReach.get(r.id())))
                .toList();
    }
}
