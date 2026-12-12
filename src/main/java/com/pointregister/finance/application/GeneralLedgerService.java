package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.finance.domain.GlMapping;
import com.pointregister.finance.domain.JournalExport;
import com.pointregister.finance.domain.JournalLine;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The general ledger side: the account mapping (per category, with the organisation's default; cost centres by
 * branch), the journal lines postings made, and numbered exports (a generic CSV) that mark their lines exported, so
 * nothing is exported twice. An export is refused while a line in it has no account mapped.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class GeneralLedgerService {
    static final String COUNTER = "journal_export";
    static final String AREA = "finance";

    private final CrudService cs;
    private final OrgCounters counters;
    private final Uploads uploads;
    private final com.pointregister.access.application.AccessService access;
    private final com.pointregister.organisation.application.BranchService branches;

    public GeneralLedgerService(CrudService cs, OrgCounters counters, Uploads uploads, com.pointregister.access.application.AccessService access,
                                com.pointregister.organisation.application.BranchService branches) {
        this.access = access;
        this.branches = branches;
        this.cs = cs;
        this.counters = counters;
        this.uploads = uploads;
    }

    /** A mapping: no {@code categoryId} for the organisation's default. {@code version} -1 for a new one. */
    public record Mapping(UUID categoryId, String assetCost, String accumulatedDepreciation, String depreciationExpense, String disposalGainLoss,
                          String revaluationSurplus, String impairmentLoss, String proceedsClearing, String retainedEarnings,
                          String biologicalAssets, String fairValueGainLoss, Map<UUID, String> costCentreByBranch, Long version) {
    }

    public record LineView(UUID id, String sourceType, UUID sourceId, LocalDate lineDate, String accountRole, String account, BigDecimal debit,
                           BigDecimal credit, UUID branchId, String costCentre, UUID assetId, UUID categoryId, String reference, String description,
                           UUID exportId) {
    }

    public record ExportView(UUID id, String number, LocalDate periodFrom, LocalDate periodTo, String format, int lineCount, BigDecimal totalDebit,
                             UUID exportedByMembershipId, OffsetDateTime createdAt, String downloadUrl) {
    }

    public record NewExport(LocalDate from, LocalDate to) {
    }

    // ---- mapping

    /** {@code GET /finance/gl-mapping}: the default first, then by category. */
    public List<Mapping> mappings() {
        return GlMapping.query(cs.getEm()).whereIsNull(GlMapping._deletedAt).list().stream()
                .sorted(Comparator.comparing((GlMapping m) -> m.getCategoryId() != null).thenComparing(m -> String.valueOf(m.getCategoryId())))
                .map(GeneralLedgerService::view).toList();
    }

    /** {@code PUT /finance/gl-mapping}: one mapping (the default, or a category's). 404 {@code CATEGORY_NOT_FOUND}; 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public Mapping save(Mapping in) {
        if (in.categoryId() != null && cs.sql("SELECT count(*) AS n FROM asset_category WHERE id = :id AND deleted_at IS NULL")
                .param("id", in.categoryId()).scalar(Long.class) == 0) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
        }
        var q = GlMapping.query(cs.getEm()).whereIsNull(GlMapping._deletedAt);
        if (in.categoryId() == null) q.andWhereIsNull(GlMapping._categoryId);
        else q.andWhere(GlMapping._categoryId, in.categoryId());
        GlMapping m = q.execute();
        long current = m == null ? -1 : m.getVersion();
        if (in.version() == null || in.version() != current) {
            throw new ApiError(HttpStatus.CONFLICT, "This mapping was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (m == null) {
            m = new GlMapping();
            m.setId(JavaUtils.genId());
            m.setOrganisationId(CurrentUser.organisationId());
            m.setCategoryId(in.categoryId());
        }
        m.setAssetCost(code(in.assetCost()));
        m.setAccumulatedDepreciation(code(in.accumulatedDepreciation()));
        m.setDepreciationExpense(code(in.depreciationExpense()));
        m.setDisposalGainLoss(code(in.disposalGainLoss()));
        m.setRevaluationSurplus(code(in.revaluationSurplus()));
        m.setImpairmentLoss(code(in.impairmentLoss()));
        m.setProceedsClearing(code(in.proceedsClearing()));
        m.setRetainedEarnings(code(in.retainedEarnings()));
        m.setBiologicalAssets(code(in.biologicalAssets()));
        m.setFairValueGainLoss(code(in.fairValueGainLoss()));
        Map<String, String> centres = new TreeMap<>();
        if (in.costCentreByBranch() != null) in.costCentreByBranch().forEach((b, c) -> {
            if (b != null && code(c) != null) centres.put(b.toString(), code(c));
        });
        m.setCostCentreByBranch(JournalWriter.JSON.writeValueAsString(centres));
        cs.save(m);
        cs.flush();
        // lines already written without an account take the account now mapped, until they are exported
        cs.sql("""
                        UPDATE journal_line l SET account = CASE l.account_role
                            WHEN 'ASSET_COST' THEN :assetCost WHEN 'ACCUMULATED_DEPRECIATION' THEN :accumulated
                            WHEN 'DEPRECIATION_EXPENSE' THEN :expense WHEN 'DISPOSAL_GAIN_LOSS' THEN :gainLoss
                            WHEN 'REVALUATION_SURPLUS' THEN :surplus WHEN 'IMPAIRMENT_LOSS' THEN :impairment
                            WHEN 'PROCEEDS_CLEARING' THEN :clearing WHEN 'RETAINED_EARNINGS' THEN :retained
                            WHEN 'BIOLOGICAL_ASSETS' THEN :biological WHEN 'FAIR_VALUE_GAIN_LOSS' THEN :fairValue END,
                            version = l.version + 1
                        WHERE l.account IS NULL AND l.export_id IS NULL AND l.deleted_at IS NULL
                          AND (CAST(:category AS uuid) IS NULL OR l.category_id = CAST(:category AS uuid))""")
                .param("assetCost", m.getAssetCost()).param("accumulated", m.getAccumulatedDepreciation())
                .param("expense", m.getDepreciationExpense()).param("gainLoss", m.getDisposalGainLoss())
                .param("surplus", m.getRevaluationSurplus()).param("impairment", m.getImpairmentLoss())
                .param("clearing", m.getProceedsClearing()).param("retained", m.getRetainedEarnings())
                .param("biological", m.getBiologicalAssets()).param("fairValue", m.getFairValueGainLoss())
                .param("category", m.getCategoryId() == null ? null : m.getCategoryId().toString()).update();
        return view(m);
    }

    // ---- journal

    /** {@code GET /finance/journal?from=&to=&status=unexported|exported|all}: by date. */
    public PagedResult<LineView> journal(LocalDate from, LocalDate to, String status, Pageable pageable) {
        // a member limited to some branches sees their branches' lines
        var scope = access.scope();
        List<UUID> reach = scope.all() ? null : branches.reachableIds(scope);
        PagedResult<JournalLine> page = new Pagination<>(JournalLine.class, cs).page(pageable, q -> {
            q.whereIsNull(JournalLine._deletedAt);
            if (from != null) q.andWhere(JournalLine._lineDate, ">=", from);
            if (to != null) q.andWhere(JournalLine._lineDate, "<=", to);
            if ("unexported".equalsIgnoreCase(status)) q.andWhereIsNull(JournalLine._exportId);
            else if ("exported".equalsIgnoreCase(status)) q.andWhereIsNotNull(JournalLine._exportId);
            if (reach != null) q.andWhereIn(JournalLine._branchId, reach.isEmpty() ? List.of(new UUID(0, 0)) : reach);
            q.orderByAsc(JournalLine._lineDate).thenByAsc(JournalLine._createdAt).thenByAsc(JournalLine._id);
        });
        return Pagination.withContent(page, page.pageResult().stream().map(GeneralLedgerService::view).toList());
    }

    /**
     * {@code POST /finance/journal-exports}: the unexported lines dated in the period, as a numbered CSV file. 400
     * {@code PERIOD_INVALID}; 409 {@code NOTHING_TO_EXPORT}, {@code GL_MAPPING_MISSING} (the roles without an account in
     * {@code data}).
     */
    @Transactional
    public ExportView export(NewExport in) {
        if (in.from() == null || in.to() == null || in.to().isBefore(in.from())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the period to export.", "PERIOD_INVALID");
        }
        UUID org = CurrentUser.organisationId();
        // every line not exported yet up to the end of the period: one dated in an earlier, exported period (a reversal,
        // a backdated adjustment or disposal) goes with this export, never lost
        List<JournalLine> lines = JournalLine.query(cs.getEm()).whereIsNull(JournalLine._exportId).andWhereIsNull(JournalLine._deletedAt)
                .andWhere(JournalLine._lineDate, "<=", in.to())
                .orderByAsc(JournalLine._lineDate).thenByAsc(JournalLine._createdAt).thenByAsc(JournalLine._id).list();
        if (lines.isEmpty()) throw new ApiError(HttpStatus.CONFLICT, "No journal lines wait to be exported in this period.", "NOTHING_TO_EXPORT");
        Set<String> unmapped = new TreeSet<>();
        lines.forEach(l -> {
            if (l.getAccount() == null) unmapped.add(l.getAccountRole());
        });
        if (!unmapped.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Map these accounts first: " + String.join(", ", unmapped) + ".", "GL_MAPPING_MISSING",
                    Map.of("roles", unmapped));
        }
        JournalExport e = new JournalExport();
        e.setId(JavaUtils.genId());
        e.setOrganisationId(org);
        e.setNumber(String.format("JE-%d-%05d", in.to().getYear(), counters.next(org, COUNTER)));
        e.setPeriodFrom(in.from());
        e.setPeriodTo(in.to());
        e.setLineCount(lines.size());
        e.setTotalDebit(lines.stream().map(JournalLine::getDebit).reduce(BigDecimal.ZERO, BigDecimal::add));
        e.setExportedByMembershipId(CurrentUser.membershipId());
        cs.save(e);
        cs.flush();
        e.setFileKey(uploads.store(org, AREA, e.getNumber() + ".csv", csv(lines), "text/csv"));
        cs.save(e);
        for (JournalLine l : lines) {
            l.setExportId(e.getId());
            cs.save(l);
        }
        cs.flush();
        exported(e);
        return view(e, uploads.downloadUrl(e.getFileKey()));
    }

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    /** journal.exported, for the endpoints that want it, in the export's transaction; the receiver fetches the file from the link. */
    private void exported(JournalExport e) {
        String type = com.pointregister.webhook.application.WebhookRules.JOURNAL_EXPORTED;
        if (webhooks == null || !webhooks.wants(e.getOrganisationId(), type)) return;
        Map<String, Object> export = new LinkedHashMap<>();
        export.put("id", e.getId());
        export.put("number", e.getNumber());
        export.put("periodFrom", e.getPeriodFrom().toString());
        export.put("periodTo", e.getPeriodTo().toString());
        export.put("format", e.getFormat());
        export.put("lineCount", e.getLineCount());
        export.put("totalDebit", e.getTotalDebit());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("export", export);
        // a link to the export, not a pre-signed file link: a delivery can be sent days later (retries, a receiver's
        // waits, a bulk resend), and the stored body must not hold a bearer link to the file
        data.put("link", "/api/v1/finance/journal-exports/" + e.getId());
        webhooks.publish(e.getOrganisationId(), type, null, null, data);
    }

    /** {@code GET /finance/journal-exports}: newest first. */
    public List<ExportView> exports() {
        return JournalExport.query(cs.getEm()).whereIsNull(JournalExport._deletedAt).orderByDesc(JournalExport._createdAt).list().stream()
                .map(e -> view(e, null)).toList();
    }

    /** {@code GET /finance/journal-exports/{id}}: with a short-lived download link. 404 {@code EXPORT_NOT_FOUND}. */
    public ExportView exportFile(UUID id) {
        JournalExport e = cs.findById(JournalExport.class, id).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Export not found", "EXPORT_NOT_FOUND"));
        return view(e, uploads.downloadUrl(e.getFileKey()));
    }

    /** Date, account, debit, credit, cost centre, reference, description, source: one line each. */
    static byte[] csv(List<JournalLine> lines) {
        StringBuilder b = new StringBuilder("date,account,debit,credit,cost_centre,reference,description,source_type,source_id\n");
        for (JournalLine l : lines) {
            b.append(l.getLineDate()).append(',').append(cell(l.getAccount())).append(',').append(l.getDebit().toPlainString()).append(',')
                    .append(l.getCredit().toPlainString()).append(',').append(cell(l.getCostCentre())).append(',').append(cell(l.getReference()))
                    .append(',').append(cell(l.getDescription())).append(',').append(l.getSourceType()).append(',').append(l.getSourceId()).append('\n');
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** A CSV cell: quoted when it holds a comma, quote or line break; a leading = + - @ is neutralised (spreadsheet formulas). */
    static String cell(String v) {
        if (v == null) return "";
        String s = v;
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) s = "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }

    private static String code(String v) {
        if (v == null || v.isBlank()) return null;
        String c = v.trim();
        if (c.length() > 60) throw new ApiError(HttpStatus.BAD_REQUEST, "An account code is at most 60 characters.", "ACCOUNT_INVALID");
        return c;
    }

    static Mapping view(GlMapping m) {
        Map<UUID, String> centres = new LinkedHashMap<>();
        JsonNode n = JournalWriter.JSON.readTree(m.getCostCentreByBranch());
        n.properties().forEach(e -> centres.put(UUID.fromString(e.getKey()), e.getValue().asString()));
        return new Mapping(m.getCategoryId(), m.getAssetCost(), m.getAccumulatedDepreciation(), m.getDepreciationExpense(), m.getDisposalGainLoss(),
                m.getRevaluationSurplus(), m.getImpairmentLoss(), m.getProceedsClearing(), m.getRetainedEarnings(), m.getBiologicalAssets(),
                m.getFairValueGainLoss(), centres, m.getVersion());
    }

    static LineView view(JournalLine l) {
        return new LineView(l.getId(), l.getSourceType(), l.getSourceId(), l.getLineDate(), l.getAccountRole(), l.getAccount(), l.getDebit(),
                l.getCredit(), l.getBranchId(), l.getCostCentre(), l.getAssetId(), l.getCategoryId(), l.getReference(), l.getDescription(), l.getExportId());
    }

    static ExportView view(JournalExport e, String url) {
        return new ExportView(e.getId(), e.getNumber(), e.getPeriodFrom(), e.getPeriodTo(), e.getFormat(), e.getLineCount(), e.getTotalDebit(),
                e.getExportedByMembershipId(), e.getCreatedAt(), url);
    }
}
