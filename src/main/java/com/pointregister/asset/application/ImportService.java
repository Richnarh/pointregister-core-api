package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.ImportJob;
import com.pointregister.audit.application.AuditService;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.catalogue.application.FieldRules;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.catalogue.domain.OrganisationSector;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.location.domain.Location;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Stream;

/**
 * Excel imports of assets, one sector at a time (ASSET_IMPORT).
 * <ol>
 *   <li>{@link #template}: the sector's workbook, with its columns and lists;</li>
 *   <li>{@link #ticket}, then {@link #validate}: the upload is checked in full and saved as an import job with its
 *       report (VALIDATED or INVALID, the problems by row and column);</li>
 *   <li>{@link #commit}: the file is read and checked again, and every row is registered in one transaction (all or
 *       nothing) with its code and REGISTERED event, or the job goes back to INVALID.</li>
 * </ol>
 * Rows are written with native SQL (an import of ten thousand rows must finish in under two minutes): the code claim,
 * the asset row and its first event, a few statements per row. One ASSETS_IMPORTED audit event stands for them.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ImportService {
    public static final String AREA = "imports";
    public static final long MAX_BYTES = 10L * 1024 * 1024;
    /** Problems kept per job; the count is always the full one. */
    static final int REPORT_MAX = 1000;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final CategoryService categories;
    private final AssetCodeService codes;
    private final Uploads uploads;
    private final AuditService audit;
    private final com.pointregister.access.application.MemberService members;
    private final com.pointregister.billing.application.BillingGuard billing;
    private final AssetService assets;
    private AssetLedger ledger;

    /** The ledger, for the webhook events of the assets an import registers (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setLedger(AssetLedger ledger) {
        this.ledger = ledger;
    }

    private com.pointregister.webhook.application.WebhookOutbox webhooks;

    /** The outgoing webhooks' outbox, for import.completed (absent in unit tests built by hand). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWebhooks(com.pointregister.webhook.application.WebhookOutbox webhooks) {
        this.webhooks = webhooks;
    }

    public ImportService(CrudService cs, AccessService access, BranchService branches, CategoryService categories,
                         AssetCodeService codes, Uploads uploads, AuditService audit,
                         com.pointregister.access.application.MemberService members,
                         com.pointregister.billing.application.BillingGuard billing, AssetService assets) {
        this.assets = assets;
        this.members = members;
        this.billing = billing;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.categories = categories;
        this.codes = codes;
        this.uploads = uploads;
        this.audit = audit;
    }

    public record Problem(int row, String column, String message) {
    }

    /** {@code problems}: the first {@value #REPORT_MAX}, in row order; {@code errorCount}: all of them. */
    /**
     * {@code mode}: CREATE (new assets) or UPDATE (changes to existing ones); {@code importedCount}: the assets
     * registered, or for an update the assets that changed (a row that changes nothing is not counted).
     */
    public record JobView(UUID id, String sectorCode, String fileName, ImportJob.Status status, int rowCount, int errorCount,
                          int importedCount, OffsetDateTime validatedAt, OffsetDateTime importedAt, OffsetDateTime createdAt,
                          long version, List<Problem> problems, ImportJob.Mode mode) {
    }

    /**
     * A row an update could not apply at commit (the asset changed, or a rule of the edit refused it): the whole update
     * is undone. Its own class so the commit's transaction rolls back on it (other ApiErrors there change nothing).
     */
    static final class RowFailed extends ApiError {
        RowFailed(int row, String code, UUID assetId, ApiError cause) {
            super(cause.getStatus(), "Row " + row + " (" + code + "): " + cause.getMessage() + " Nothing was changed.", cause.getDetails(),
                    Map.of("row", row, "assetCode", code, "assetId", assetId));
        }
    }

    // ---- template

    /** The sector's import workbook: the Assets sheet with its columns, and Categories, Fields and Branches sheets. */
    public byte[] template(String sectorCode) {
        return template(sectorCode, ImportJob.Mode.CREATE, null);
    }

    /**
     * The workbook of a mode: for CREATE an empty one; for UPDATE one filled with the sector's assets in reach (under
     * {@code branchId} when given; those that left the organisation are not listed), at most
     * {@value ImportUpdateCheck#MAX_ROWS} by code, with their current values and version.
     */
    public byte[] template(String sectorCode, ImportJob.Mode mode, UUID branchId) {
        if (mode == ImportJob.Mode.UPDATE) requireEdit();
        String sector = requireEnabled(sectorCode);
        if (mode == ImportJob.Mode.UPDATE) return updateTemplate(sector, branchId);
        ImportCheck.Context ctx = context(sector, EMPTY);
        List<CategoryService.FieldView> fields = visibleFields(sector);
        List<ImportSheet.Column> columns = new ArrayList<>();
        columns.add(new ImportSheet.Column("category", "Category", true, "The category's code (see the Categories sheet)",
                new ArrayList<>(ctx.categories().keySet())));
        columns.add(new ImportSheet.Column("name", "Name", true, "What the asset is, e.g. Student desk", null));
        columns.add(new ImportSheet.Column("code", "Asset code", false, "Leave empty to have one generated from the code pattern", null));
        columns.add(new ImportSheet.Column("tag_code", "Tag code", false, "The code of a pre-printed barcode or RFID tag", null));
        columns.add(new ImportSheet.Column("branch", "Branch", ctx.openBranches().size() > 1,
                "The branch's code or name; may be left empty when there is only one", ctx.openBranches().stream().map(ImportCheck.Branch::code).toList()));
        columns.add(new ImportSheet.Column("location", "Location", false, "The location's code (site, building, floor or room of that branch)", null));
        columns.add(new ImportSheet.Column("custodian", "Custodian", false, "The email of the active member who holds it", null));
        columns.add(new ImportSheet.Column("status", "Status", false, "IN_USE (default), IN_STORE, UNDER_REPAIR or MISSING",
                List.of("IN_USE", "IN_STORE", "UNDER_REPAIR", "MISSING")));
        List<String> conditions = Arrays.stream(Asset.Condition.values()).map(Enum::name).toList();
        columns.add(new ImportSheet.Column("acquired_condition", "Condition when acquired", false, null, conditions));
        columns.add(new ImportSheet.Column("current_condition", "Condition now", false, "Defaults to the condition when acquired", conditions));
        columns.add(new ImportSheet.Column("acquisition_date", "Acquisition date", false, "yyyy-mm-dd or dd/mm/yyyy", null));
        columns.add(new ImportSheet.Column("acquisition_cost", "Cost", false, "An amount, at most 2 decimals", null));
        columns.add(new ImportSheet.Column("currency", "Currency", false, "3 letters; GHS when empty", null));
        columns.add(new ImportSheet.Column("supplier", "Supplier", false, null, null));
        columns.add(new ImportSheet.Column("invoice_number", "Invoice number", false, null, null));
        columns.add(new ImportSheet.Column("description", "Description", false, null, null));
        columns.addAll(fieldColumns(fields, ctx, ""));
        return ImportSheet.template(columns, helpSheets(sector, fields, ctx));
    }

    private static final ImportSheet.Parsed EMPTY = new ImportSheet.Parsed(List.of(), List.of(), List.of());

    private List<CategoryService.FieldView> visibleFields(String sector) {
        return categories.fields(sector, null).stream().filter(f -> !f.hidden()).toList();
    }

    /** A column per visible field; {@code extra} ends each hint. */
    private static List<ImportSheet.Column> fieldColumns(List<CategoryService.FieldView> fields, ImportCheck.Context ctx, String extra) {
        List<ImportSheet.Column> columns = new ArrayList<>();
        Map<UUID, String> categoryCodes = new HashMap<>();
        ctx.categories().values().forEach(c -> categoryCodes.put(c.id(), c.code()));
        for (CategoryService.FieldView f : fields) {
            String applies = f.categoryIds().isEmpty() ? "every category"
                    : String.join(", ", f.categoryIds().stream().map(id -> categoryCodes.getOrDefault(id, "?")).toList()) + " (and below)";
            String hint = f.type() + (f.unit() != null ? ", in " + f.unit() : "") + "; for " + applies
                    + (f.helpText() != null ? ". " + f.helpText() : "")
                    + (f.type().name().equals("MULTI_SELECT") ? ". Separate choices with ;" : "");
            List<String> options = new ArrayList<>();
            if (f.type().hasOptions()) f.options().forEach(o -> options.add(o.asString()));
            if (f.type().name().equals("BOOLEAN")) options.addAll(List.of("Yes", "No"));
            columns.add(new ImportSheet.Column(ImportRules.FIELD_PREFIX + f.key(), f.label() + (f.unit() != null ? " (" + f.unit() + ")" : ""),
                    f.required() && extra.isEmpty(), hint + extra, f.type().name().equals("MULTI_SELECT") ? null : options));
        }
        return columns;
    }

    /** The Categories, Fields and Branches sheets. */
    private List<ImportSheet.Help> helpSheets(String sector, List<CategoryService.FieldView> fields, ImportCheck.Context ctx) {
        List<ImportSheet.Help> help = new ArrayList<>();
        List<List<String>> categoryRows = new ArrayList<>();
        for (CategoryService.CategoryView root : categories.tree(sector)) addCategoryRows(root, "", categoryRows);
        help.add(new ImportSheet.Help("Categories", List.of("Code", "Category"), categoryRows));
        List<List<String>> fieldRows = new ArrayList<>();
        for (CategoryService.FieldView f : fields) {
            List<String> options = new ArrayList<>();
            f.options().forEach(o -> options.add(o.asString()));
            fieldRows.add(Arrays.asList(ImportRules.FIELD_PREFIX + f.key(), f.label(), f.type().name(), f.required() ? "required" : "",
                    String.join("; ", options), f.unit(), f.validation().isEmpty() ? "" : f.validation().toString()));
        }
        help.add(new ImportSheet.Help("Fields", List.of("Column", "Field", "Type", "Required", "Options", "Unit", "Limits"), fieldRows));
        help.add(new ImportSheet.Help("Branches", List.of("Code", "Branch"),
                ctx.openBranches().stream().map(b -> List.of(b.code(), b.name())).toList()));
        return help;
    }

    private byte[] updateTemplate(String sector, UUID branchId) {
        ImportCheck.Context ctx = context(sector, EMPTY);
        List<CategoryService.FieldView> fields = visibleFields(sector);
        String clear = ". " + ImportUpdateCheck.CLEAR + " empties it";
        List<String> statuses = List.of("IN_USE", "IN_STORE", "UNDER_REPAIR", "MISSING");
        List<String> conditions = Arrays.stream(Asset.Condition.values()).map(Enum::name).toList();
        List<ImportSheet.Column> columns = new ArrayList<>();
        columns.add(new ImportSheet.Column("code", "Asset code", true, "Finds the asset: don't change it (a code changes on the asset's page)", null));
        columns.add(new ImportSheet.Column("branch", "Branch", false, "Where the asset is; only read to tell apart a code used in two branches "
                + "(a branch changes by a movement)", null));
        columns.add(new ImportSheet.Column("version", "Version", false, "The version this sheet was made from: leave it as it is", null));
        columns.add(new ImportSheet.Column("category", "Category", false, "The category's code (see the Categories sheet)",
                new ArrayList<>(ctx.categories().keySet())));
        columns.add(new ImportSheet.Column("name", "Name", false, null, null));
        columns.add(new ImportSheet.Column("tag_code", "Tag code", false, "The code of a barcode or RFID tag" + clear, null));
        columns.add(new ImportSheet.Column("location", "Location", false, "A location code of the asset's branch" + clear, null));
        columns.add(new ImportSheet.Column("custodian", "Custodian", false, "The email of the active member who holds it" + clear, null));
        columns.add(new ImportSheet.Column("status", "Status", false, String.join(", ", statuses), statuses));
        columns.add(new ImportSheet.Column("acquired_condition", "Condition when acquired", false, null, conditions));
        columns.add(new ImportSheet.Column("current_condition", "Condition now", false, null, conditions));
        columns.add(new ImportSheet.Column("acquisition_date", "Acquisition date", false, "yyyy-mm-dd or dd/mm/yyyy" + clear, null));
        columns.add(new ImportSheet.Column("acquisition_cost", "Cost", false, "In the asset's currency, at most 2 decimals" + clear, null));
        columns.add(new ImportSheet.Column("supplier", "Supplier", false, null, null));
        columns.add(new ImportSheet.Column("invoice_number", "Invoice number", false, null, null));
        columns.add(new ImportSheet.Column("description", "Description", false, null, null));
        columns.addAll(fieldColumns(fields, ctx, clear));

        // the assets as they are, with what the cells show
        Map<UUID, String> categoryCodes = new HashMap<>();
        AssetCategory.query(cs.getEm()).where(AssetCategory._sectorCode, sector).list().forEach(c -> categoryCodes.put(c.getId(), c.getCode()));
        Map<UUID, String> branchCodes = new HashMap<>();
        Branch.query(cs.getEm()).list().forEach(b -> branchCodes.put(b.getId(),
                b.getCode() != null && !b.getCode().isBlank() ? b.getCode() : b.getLabel()));
        Map<UUID, String> locationCodes = new HashMap<>();
        Location.query(cs.getEm()).whereIsNotNull(Location._code).list().forEach(l -> locationCodes.put(l.getId(), l.getCode()));
        Map<UUID, String> emails = new HashMap<>();
        members.activeByEmail().forEach((email, id) -> emails.put(id, email));
        List<List<String>> data = new ArrayList<>();
        List<Asset> listed = assetsForUpdate(sector, branchId);
        boolean more = listed.size() > ImportUpdateCheck.MAX_ROWS;
        if (more) listed = listed.subList(0, ImportUpdateCheck.MAX_ROWS);
        for (Asset a : listed) {
            List<String> row = new ArrayList<>(Arrays.asList(a.getCode(), branchCodes.get(a.getBranchId()), String.valueOf(a.getVersion()),
                    categoryCodes.get(a.getCategoryId()), a.getName(), a.getTagCode(), locationCodes.get(a.getLocationId()),
                    emails.get(a.getCustodianMembershipId()), a.getStatus().name(), name(a.getAcquiredCondition()), name(a.getCurrentCondition()),
                    a.getAcquisitionDate() == null ? null : a.getAcquisitionDate().toString(),
                    a.getAcquisitionCost() == null ? null : a.getAcquisitionCost().toPlainString(), a.getSupplier(), a.getInvoiceNumber(),
                    a.getDescription()));
            tools.jackson.databind.JsonNode attributes = a.getAttributes() == null ? null : JSON.readTree(a.getAttributes());
            for (CategoryService.FieldView f : fields) row.add(cellText(attributes == null ? null : attributes.get(f.key())));
            data.add(row);
        }
        List<ImportSheet.Help> help = new ArrayList<>();
        help.add(new ImportSheet.Help("Read me", List.of("How this sheet works"), Stream.of(
                "Each row is an asset as it was when this sheet was made. Change the cells you want, then upload the sheet.",
                "A blank cell keeps the value. " + ImportUpdateCheck.CLEAR + " empties a value that may be empty.",
                "Leave the asset code, branch and version as they are: they find the asset and tell whether it changed since.",
                "A tag code can't move from one asset to another in the same sheet: clear it in one upload, give it in the next.",
                more ? "Only the first " + ImportUpdateCheck.MAX_ROWS + " assets by code are listed: make a sheet per branch for the rest." : null)
                .filter(Objects::nonNull).map(List::of).toList()));
        help.addAll(helpSheets(sector, fields, ctx));
        return ImportSheet.template(columns, help, data);
    }

    /** The sector's assets in reach (under the branch when given) that may still change, by code. */
    private List<Asset> assetsForUpdate(String sector, UUID branchId) {
        var q = Asset.query(cs.getEm()).where(Asset._sectorCode, sector).andWhereIsNull(Asset._deletedAt)
                .andWhereNotIn(Asset._status, List.copyOf(AssetRules.GONE));
        List<UUID> within = branchId == null ? null : cs.sql("SELECT id FROM branch WHERE path <@ CAST(:path AS ltree)")
                .param("path", branches.getReachable(branchId).getPath()).list(r -> (UUID) r.get(0));
        BranchScope scope = access.scope();
        if (!scope.all()) {
            Set<UUID> reach = new HashSet<>(branches.reachableIds(scope));
            within = within == null ? List.copyOf(reach) : within.stream().filter(reach::contains).toList();
        }
        if (within != null) q.andWhereIn(Asset._branchId, within.isEmpty() ? List.of(new UUID(0, 0)) : within);
        // one more than a sheet holds, to tell that some were left out
        return q.orderByAsc(Asset._code).setMaxResults(ImportUpdateCheck.MAX_ROWS + 1).list();
    }

    /** A field's stored value as a cell shows it: a list joined with "; ", a yes/no as Yes or No. */
    static String cellText(tools.jackson.databind.JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isArray()) {
            List<String> parts = new ArrayList<>();
            value.forEach(x -> parts.add(x.asString()));
            return String.join("; ", parts);
        }
        if (value.isBoolean()) return value.booleanValue() ? "Yes" : "No";
        return value.asString();
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }

    private static void addCategoryRows(CategoryService.CategoryView c, String path, List<List<String>> rows) {
        if (c.hidden()) return;
        String name = path.isEmpty() ? c.name() : path + " > " + c.name();
        rows.add(List.of(c.code(), name));
        for (CategoryService.CategoryView child : c.children()) addCategoryRows(child, name, rows);
    }

    // ---- upload and check

    public Uploads.Ticket ticket(long size) {
        return uploads.ticket(CurrentUser.organisationId(), AREA, Uploads.XLSX, size, MAX_BYTES, Uploads.SPREADSHEET_TYPES);
    }

    /** Confirms the upload (an .xlsx of at most 10 MB), checks every row and saves the job with its report. */
    @Transactional
    public JobView validate(String sectorCode, String key, String fileName) {
        return validate(sectorCode, key, fileName, ImportJob.Mode.CREATE);
    }

    /** As above, for a mode: an UPDATE sheet's rows are changes to existing assets (ASSET_EDIT too, else 403). */
    @Transactional
    public JobView validate(String sectorCode, String key, String fileName, ImportJob.Mode mode) {
        ImportJob.Mode m = mode == null ? ImportJob.Mode.CREATE : mode;
        if (m == ImportJob.Mode.UPDATE) requireEdit();
        String sector = requireEnabled(sectorCode);
        Uploads.Confirmed file = uploads.confirmFile(CurrentUser.organisationId(), AREA, key, MAX_BYTES, Set.of(Uploads.XLSX));
        ImportJob job = new ImportJob();
        job.setId(JavaUtils.genId());
        job.setOrganisationId(CurrentUser.organisationId());
        job.setSectorCode(sector);
        job.setFileKey(file.key());
        job.setFileName(fileName == null || fileName.isBlank() ? null : fileName.trim().substring(0, Math.min(200, fileName.trim().length())));
        job.setUploadedBy(RequestContext.find().map(RequestContext::userId).orElse(null));
        job.setMode(m);
        ImportSheet.Parsed parsed = ImportSheet.read(uploads.read(CurrentUser.organisationId(), AREA, file.key()));
        Checked result = check(job, parsed);
        report(job, parsed.rows().size(), result);
        cs.save(job);
        cs.flush();
        writeProblems(job, result);
        return view(job);
    }

    public List<JobView> list() {
        var sectors = access.sectorScope();
        var q = ImportJob.query(cs.getEm()).whereIsNull(ImportJob._deletedAt);
        if (!sectors.all()) q.andWhereIn(ImportJob._sectorCode, sectors.codes().isEmpty() ? List.of("") : sectors.codes());
        return q.orderByDesc(ImportJob._createdAt).setMaxResults(50)
                .list().stream().map(j -> new JobView(j.getId(), j.getSectorCode(), j.getFileName(), j.getStatus(), j.getRowCount(),
                        j.getErrorCount(), j.getImportedCount(), j.getValidatedAt(), j.getImportedAt(), j.getCreatedAt(), j.getVersion(),
                        List.of(), j.getMode()))
                .toList();
    }

    public JobView get(UUID id) {
        return view(job(id));
    }

    /**
     * Registers every row of a VALIDATED job in one transaction. The file is checked again first: when the register has
     * changed so that a row no longer fits, nothing is imported and the job is INVALID with the new report (200).
     * 409 {@code IMPORT_NOT_VALIDATED} for an INVALID job, {@code IMPORT_DONE} for one already imported.
     */
    @Transactional(noRollbackFor = ApiError.class, rollbackFor = RowFailed.class)
    public JobView commit(UUID id) {
        // the webhook events of the rows say they came from an import (an endpoint may leave imported assets out)
        return com.pointregister.webhook.application.WebhookOutbox.withSource(com.pointregister.webhook.application.WebhookOutbox.IMPORT,
                () -> commitJob(id));
    }

    private JobView commitJob(UUID id) {
        ImportJob job = job(id);
        // one commit at a time per job: the row lock makes a second, concurrent commit wait and then see IMPORTED
        cs.sql("SELECT 1 FROM import_job WHERE id = :id FOR UPDATE").param("id", job.getId()).scalar(Integer.class);
        cs.getEm().refresh(job);
        if (job.getStatus() == ImportJob.Status.IMPORTED) {
            throw new ApiError(HttpStatus.CONFLICT, "This import is already done.", "IMPORT_DONE");
        }
        if (job.getStatus() != ImportJob.Status.VALIDATED) {
            throw new ApiError(HttpStatus.CONFLICT, "Fix the file and upload it again: this import has errors.", "IMPORT_NOT_VALIDATED");
        }
        if (job.getMode() == ImportJob.Mode.UPDATE) requireEdit();
        requireEnabled(job.getSectorCode());
        ImportSheet.Parsed parsed = ImportSheet.read(uploads.read(CurrentUser.organisationId(), AREA, job.getFileKey()));
        Checked result = check(job, parsed);
        if (!result.valid()) {
            report(job, parsed.rows().size(), result);
            cs.sql("DELETE FROM import_row_error WHERE import_job_id = :job").param("job", job.getId()).update();
            cs.save(job);
            cs.flush();
            writeProblems(job, result);
            return view(job);
        }
        if (job.getMode() == ImportJob.Mode.UPDATE) return applyUpdates(job, result.updates());
        billing.requireRoomForAssets(CurrentUser.organisationId(), job.getSectorCode(), result.created().rows().size());
        AssetCodeService.Plan plan = codes.plan();
        OffsetDateTime now = AppTime.now();
        String by = Auditor.current();
        boolean support = RequestContext.find().map(RequestContext::isSupport).orElse(false);
        // typed codes first: a generated code must never take the number a later row types
        List<ImportCheck.Prepared> ordered = new ArrayList<>(result.created().rows());
        ordered.sort(Comparator.comparing((ImportCheck.Prepared p) -> p.code() == null).thenComparingInt(ImportCheck.Prepared::row));
        for (ImportCheck.Prepared p : ordered) insert(p, job.getSectorCode(), plan, now, by, support);
        job.setStatus(ImportJob.Status.IMPORTED);
        job.setImportedCount(result.created().rows().size());
        job.setImportedAt(now);
        cs.save(job);
        cs.flush();
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("sectorCode", job.getSectorCode());
        changes.put("assets", result.created().rows().size());
        changes.put("fileName", job.getFileName());
        audit.record(job.getOrganisationId(), CurrentUser.id(), "ASSETS_IMPORTED", "import_job", job.getId(), changes);
        completed(job, result.created().rows().size(), 0);
        return view(job);
    }

    /**
     * Applies an update sheet's rows, each as the asset form's edit (its rules, its UPDATED event). A row the edit refuses
     * undoes them all: 409/400 with the row and the asset's code ({@link RowFailed}).
     */
    private JobView applyUpdates(ImportJob job, ImportUpdateCheck.Result result) {
        int changed = 0, done = 0;
        for (ImportUpdateCheck.Update u : result.rows()) {
            if (u.change() == null) continue; // the row as the sheet gave it: nothing to change
            try {
                if (assets.change(u.assetId(), u.change())) changed++;
            } catch (ApiError e) {
                throw new RowFailed(u.row(), u.code(), u.assetId(), e);
            }
            // a few hundred edited assets at a time in the persistence context, so its checks stay cheap
            if (++done % 200 == 0) {
                cs.flush();
                cs.getEm().clear();
            }
        }
        job = cs.getEm().merge(job);
        job.setStatus(ImportJob.Status.IMPORTED);
        job.setImportedCount(changed);
        job.setImportedAt(AppTime.now());
        cs.save(job);
        cs.flush();
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("sectorCode", job.getSectorCode());
        changes.put("rows", result.rows().size());
        changes.put("assetsChanged", changed);
        changes.put("fileName", job.getFileName());
        audit.record(job.getOrganisationId(), CurrentUser.id(), "ASSETS_UPDATED_BY_IMPORT", "import_job", job.getId(), changes);
        completed(job, 0, changed);
        return view(job);
    }

    /** import.completed, for the endpoints that want it: one event for the whole import, in its transaction. */
    private void completed(ImportJob job, int created, int updated) {
        String type = com.pointregister.webhook.application.WebhookRules.IMPORT_COMPLETED;
        if (webhooks == null || !webhooks.wants(job.getOrganisationId(), type)) return;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("importId", job.getId());
        data.put("kind", job.getMode().name());
        data.put("created", created);
        data.put("updated", updated);
        // an import is all or nothing: a row that fails stops it, so a completed one has none
        data.put("failed", 0);
        data.put("rows", job.getRowCount());
        data.put("branchId", null);
        data.put("sectorCode", job.getSectorCode());
        data.put("fileName", job.getFileName());
        data.put("link", "/api/v1/imports/" + job.getId());
        webhooks.publish(job.getOrganisationId(), type, null, job.getSectorCode(), data);
    }

    // ---- writing rows

    private void insert(ImportCheck.Prepared p, String sector, AssetCodeService.Plan plan, OffsetDateTime now, String by, boolean support) {
        UUID id = JavaUtils.genId();
        UUID org = CurrentUser.organisationId();
        // the registry's reference to the asset is checked at commit (V26), so the code is claimed first
        String code = codes.assign(plan, id, new AssetCodeService.Target(sector, p.branch().id(), p.branch().code(), p.category().code()), p.code());
        Asset a = new Asset();
        a.setId(id);
        a.setOrganisationId(org);
        a.setSectorCode(sector);
        a.setCategoryId(p.category().id());
        a.setBranchId(p.branch().id());
        a.setLocationId(p.locationId());
        a.setCustodianMembershipId(p.custodianMembershipId());
        a.setCode(code);
        a.setTagCode(p.tagCode());
        a.setName(p.name());
        a.setDescription(p.description());
        a.setStatus(p.status());
        a.setAcquiredCondition(p.acquiredCondition());
        a.setCurrentCondition(p.currentCondition());
        a.setAcquisitionDate(p.acquisitionDate());
        a.setAcquisitionCost(p.acquisitionCost());
        a.setCurrency(p.currency());
        a.setSupplier(p.supplier());
        a.setInvoiceNumber(p.invoiceNumber());
        a.setAttributes(JSON.writeValueAsString(p.attributes()));
        cs.sql("""
                        INSERT INTO asset (id, organisation_id, sector_code, category_id, branch_id, location_id, custodian_membership_id, code, tag_code, name,
                                           description, status, acquired_condition, current_condition, acquisition_date, acquisition_cost,
                                           currency, supplier, invoice_number, attributes, created_at, created_by, updated_at)
                        VALUES (:id, :org, :sector, :category, :branch, :location, :custodian, :code, :tag, :name, :description, :status,
                                :acquired, :current, :date, :cost, :currency, :supplier, :invoice, CAST(:attributes AS jsonb), :now, :by, :now)""")
                .param("id", id)
                .param("org", org)
                .param("sector", sector)
                .param("category", a.getCategoryId())
                .param("branch", a.getBranchId())
                .param("location", a.getLocationId())
                .param("custodian", a.getCustodianMembershipId())
                .param("code", code)
                .param("tag", a.getTagCode())
                .param("name", a.getName())
                .param("description", a.getDescription())
                .param("status", a.getStatus().name())
                .param("acquired", a.getAcquiredCondition() == null ? null : a.getAcquiredCondition().name())
                .param("current", a.getCurrentCondition() == null ? null : a.getCurrentCondition().name())
                .param("date", a.getAcquisitionDate())
                .param("cost", a.getAcquisitionCost())
                .param("currency", a.getCurrency())
                .param("supplier", a.getSupplier())
                .param("invoice", a.getInvoiceNumber())
                .param("attributes", a.getAttributes())
                .param("now", now)
                .param("by", by)
                .update();
        Map<String, Object> data = AssetService.withoutNulls(AssetService.snapshot(a));
        data.put("importRow", p.row());
        UUID eventId = JavaUtils.genId();
        cs.sql("""
                        INSERT INTO asset_event (id, organisation_id, asset_id, seq, event_type, occurred_at, actor_type, actor_id,
                                                 actor_email, data, created_at, created_by)
                        VALUES (:id, :org, :asset, 1, 'REGISTERED', :now, :actorType, CAST(:actorId AS uuid), :by, CAST(:data AS jsonb),
                                :now, :by)""")
                .param("id", eventId)
                .param("org", org)
                .param("asset", id)
                .param("now", now)
                .param("actorType", support ? "PLATFORM_ADMIN" : "USER")
                .param("actorId", support ? null : CurrentUser.id().toString())
                .param("by", by)
                .param("data", JSON.writeValueAsString(data))
                .update();
        // asset.created, for the endpoints that want it
        if (ledger != null) ledger.announce(a, "REGISTERED", data, eventId, null);
    }

    // ---- what rows are checked against

    /** The sector's categories and fields, the importer's open branches, the locations, and the codes and tags in use. */
    ImportCheck.Context context(String sector, ImportSheet.Parsed parsed) {
        return context(sector, parsed, true);
    }

    /** {@code withTags}: read every tag in use (a create sheet's check needs them; an update reads only the file's). */
    private ImportCheck.Context context(String sector, ImportSheet.Parsed parsed, boolean withTags) {
        Map<String, ImportCheck.Category> byCode = new TreeMap<>();
        Set<String> fieldKeys = new HashSet<>();
        categories.fields(sector, null).stream().filter(f -> !f.hidden()).forEach(f -> fieldKeys.add(f.key()));
        List<AssetCategory> sectorCategories = AssetCategory.query(cs.getEm()).where(AssetCategory._sectorCode, sector)
                .andWhereIsNull(AssetCategory._deletedAt).list();
        for (AssetCategory c : sectorCategories) {
            if (c.isHidden()) continue;
            List<FieldRules.Spec> specs = categories.fields(sector, c.getId()).stream().filter(f -> !f.hidden())
                    .map(f -> new FieldRules.Spec(f.key(), f.label(), f.type(), f.required(), options(f), f.validation())).toList();
            byCode.put(c.getCode(), new ImportCheck.Category(c.getId(), c.getCode(), specs));
        }

        BranchScope scope = access.scope();
        var q = Branch.query(cs.getEm()).where(Branch._status, Branch.Status.ACTIVE).andWhereIsNull(Branch._deletedAt);
        if (!scope.all()) {
            List<UUID> reachable = branches.reachableIds(scope);
            q.andWhereIn(Branch._id, reachable.isEmpty() ? List.of(new UUID(0, 0)) : reachable);
        }
        List<ImportCheck.Branch> open = new ArrayList<>();
        Map<String, ImportCheck.Branch> byName = new HashMap<>();
        Map<String, Integer> nameCount = new HashMap<>();
        for (Branch b : q.orderByAsc(Branch._name).list()) {
            String code = b.getCode() != null && !b.getCode().isBlank() ? b.getCode() : b.getLabel();
            ImportCheck.Branch info = new ImportCheck.Branch(b.getId(), code, b.getName());
            open.add(info);
            byName.put(code.toLowerCase(Locale.ROOT), info);
            byName.put(b.getLabel().toLowerCase(Locale.ROOT), info);
            nameCount.merge(b.getName().toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        // a name finds a branch only when no other open branch has it
        for (ImportCheck.Branch b : open) {
            String n = b.name().toLowerCase(Locale.ROOT);
            if (nameCount.get(n) == 1) byName.putIfAbsent(n, b);
        }

        Map<String, ImportCheck.Location> locations = new HashMap<>();
        for (Location l : Location.query(cs.getEm()).whereIsNotNull(Location._code).andWhereIsNull(Location._deletedAt).list()) {
            locations.put(l.getCode().toLowerCase(Locale.ROOT), new ImportCheck.Location(l.getId(), l.getBranchId(), l.isActive()));
        }

        AssetCodeService.Plan plan = codes.plan();
        // only the codes the file types are looked up, a thousand at a time
        Set<String> typed = new HashSet<>();
        for (ImportSheet.Row row : parsed.rows()) {
            String c = ImportRules.text(row.values().get("code"));
            if (c != null && AssetCodes.valid(c)) typed.add(AssetCodes.normalise(c));
        }
        return new ImportCheck.Context(sector, byCode, fieldKeys, open, byName, locations, codes.registered(typed), withTags ? usedTags() : Set.of(),
                b -> plan.scopeKey(new AssetCodeService.Target(sector, b.id(), b.code(), null)), members.activeByEmail());
    }

    /** The sheet checked by its job's mode. */
    record Checked(ImportCheck.Result created, ImportUpdateCheck.Result updates) {
        boolean valid() {
            return created != null ? created.valid() : updates.valid();
        }

        List<ImportCheck.Problem> problems() {
            return created != null ? created.problems() : updates.problems();
        }
    }

    private Checked check(ImportJob job, ImportSheet.Parsed parsed) {
        return job.getMode() == ImportJob.Mode.UPDATE
                ? new Checked(null, ImportUpdateCheck.check(parsed, updateContext(job.getSectorCode(), parsed)))
                : new Checked(ImportCheck.check(parsed, context(job.getSectorCode(), parsed)), null);
    }

    /** What an update sheet is checked against: as {@link #context}, with the assets and tags the file names. */
    ImportUpdateCheck.Context updateContext(String sector, ImportSheet.Parsed parsed) {
        ImportCheck.Context base = context(sector, EMPTY, false);
        Set<String> typedCodes = new HashSet<>();
        Set<String> typedTags = new HashSet<>();
        for (ImportSheet.Row row : parsed.rows()) {
            String c = ImportRules.text(row.values().get("code"));
            if (c != null && AssetCodes.valid(c)) typedCodes.add(AssetCodes.normalise(c));
            String t = ImportUpdateCheck.value(row.values(), "tag_code");
            if (t != null) typedTags.add(t.toLowerCase(Locale.ROOT));
        }
        Map<UUID, String> categoryCodes = new HashMap<>();
        AssetCategory.query(cs.getEm()).where(AssetCategory._sectorCode, sector).list().forEach(c -> categoryCodes.put(c.getId(), c.getCode()));
        Map<UUID, String> branchCodes = new HashMap<>();
        Branch.query(cs.getEm()).list().forEach(b -> branchCodes.put(b.getId(),
                b.getCode() != null && !b.getCode().isBlank() ? b.getCode() : b.getLabel()));
        BranchScope scope = access.scope();
        Set<UUID> reach = scope.all() ? null : new HashSet<>(branches.reachableIds(scope));
        Map<String, List<ImportUpdateCheck.Existing>> byCode = new HashMap<>();
        List<String> codeList = List.copyOf(typedCodes);
        for (int i = 0; i < codeList.size(); i += 1000) {
            List<String> chunk = codeList.subList(i, Math.min(codeList.size(), i + 1000));
            for (Asset a : Asset.query(cs.getEm()).where(Asset._sectorCode, sector).andWhereIn(Asset._code, chunk)
                    .andWhereIsNull(Asset._deletedAt).list()) {
                if (reach != null && !reach.contains(a.getBranchId())) continue;
                tools.jackson.databind.JsonNode stored = a.getAttributes() == null ? null : JSON.readTree(a.getAttributes());
                byCode.computeIfAbsent(a.getCode().toUpperCase(Locale.ROOT), k -> new ArrayList<>()).add(new ImportUpdateCheck.Existing(
                        a.getId(), a.getVersion(), a.getBranchId(), branchCodes.get(a.getBranchId()), categoryCodes.get(a.getCategoryId()),
                        a.getStatus(), a.getTagCode(), stored instanceof tools.jackson.databind.node.ObjectNode o ? o : null,
                        AssetRules.gone(a.getStatus()) ? "This asset has left the organisation and can no longer be changed" : null,
                        new ImportUpdateCheck.Values(a.getName(), a.getLocationId(), a.getCustodianMembershipId(), a.getAcquiredCondition(),
                                a.getCurrentCondition(), a.getAcquisitionDate(), a.getAcquisitionCost(), a.getSupplier(), a.getInvoiceNumber(),
                                a.getDescription())));
                // read only: kept out of the persistence context, which every later query would otherwise flush-check
                cs.getEm().detach(a);
            }
        }
        Map<String, UUID> tags = new HashMap<>();
        List<String> tagList = List.copyOf(typedTags);
        for (int i = 0; i < tagList.size(); i += 1000) {
            cs.sql("SELECT lower(tag_code) AS tag, id FROM asset WHERE lower(tag_code) IN (:tags) AND deleted_at IS NULL")
                    .paramIn("tags", tagList.subList(i, Math.min(tagList.size(), i + 1000)))
                    .list(r -> r).forEach(r -> tags.put(r.getString("tag"), (UUID) r.get("id")));
        }
        return new ImportUpdateCheck.Context(base.categories(), base.fieldKeys(), base.branchesByName(), base.locations(), base.custodians(),
                tags, byCode);
    }

    private void requireEdit() {
        if (!access.can("ASSET_EDIT")) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Changing assets from a sheet needs the permission to edit assets.", "FORBIDDEN");
        }
    }

    private Set<String> usedTags() {
        Set<String> tags = new HashSet<>();
        cs.sql("SELECT lower(tag_code) AS tag FROM asset WHERE tag_code IS NOT NULL AND deleted_at IS NULL")
                .rows().forEach(r -> tags.add(r.getString("tag")));
        return tags;
    }

    private static List<String> options(CategoryService.FieldView f) {
        List<String> out = new ArrayList<>();
        if (f.options() != null) f.options().forEach(o -> out.add(o.asString()));
        return out;
    }

    // ---- helpers

    private void report(ImportJob job, int rows, Checked result) {
        job.setRowCount(rows);
        job.setErrorCount(result.problems().size());
        job.setStatus(result.valid() ? ImportJob.Status.VALIDATED : ImportJob.Status.INVALID);
        job.setValidatedAt(AppTime.now());
    }

    private void writeProblems(ImportJob job, Checked result) {
        int n = 0;
        for (ImportCheck.Problem p : result.problems()) {
            if (n++ == REPORT_MAX) break;
            cs.sql("""
                            INSERT INTO import_row_error (id, organisation_id, import_job_id, row_number, column_key, message, created_at)
                            VALUES (:id, :org, :job, :row, :column, :message, now())""")
                    .param("id", JavaUtils.genId())
                    .param("org", job.getOrganisationId())
                    .param("job", job.getId())
                    .param("row", p.row())
                    .param("column", p.column())
                    .param("message", p.message().length() > 500 ? p.message().substring(0, 500) : p.message())
                    .update();
        }
    }

    private JobView view(ImportJob j) {
        List<Problem> problems = cs.sql("""
                        SELECT row_number, column_key, message FROM import_row_error WHERE import_job_id = :job
                        ORDER BY row_number, column_key NULLS FIRST LIMIT 1000""")
                .param("job", j.getId())
                .list(r -> new Problem(r.getInt("row_number"), r.getString("column_key"), r.getString("message")));
        return new JobView(j.getId(), j.getSectorCode(), j.getFileName(), j.getStatus(), j.getRowCount(), j.getErrorCount(),
                j.getImportedCount(), j.getValidatedAt(), j.getImportedAt(), j.getCreatedAt(), j.getVersion(), problems, j.getMode());
    }

    private ImportJob job(UUID id) {
        ImportJob j = id == null ? null : ImportJob.query(cs.getEm()).where(ImportJob._id, id).andWhereIsNull(ImportJob._deletedAt).execute();
        if (j == null || !access.sectorScope().reaches(j.getSectorCode())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Import not found", "IMPORT_NOT_FOUND");
        }
        return j;
    }

    private String requireEnabled(String sectorCode) {
        String sector = sectorCode == null ? "" : sectorCode.trim().toUpperCase(Locale.ROOT);
        OrganisationSector s = sector.isEmpty() ? null : OrganisationSector.query(cs.getEm()).where(OrganisationSector._sectorCode, sector)
                .andWhereIsNull(OrganisationSector._deletedAt).execute();
        if (s == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Enable this sector first.", "SECTOR_NOT_ENABLED");
        access.requireSector(sector);
        if (!(s.getStatus() == OrganisationSector.Status.TRIAL || s.getStatus() == OrganisationSector.Status.ACTIVE)) {
            throw new ApiError(HttpStatus.CONFLICT, "This sector is not active for the organisation.", "SECTOR_INACTIVE");
        }
        return sector;
    }
}
