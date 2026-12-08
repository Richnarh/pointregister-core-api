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

    public ImportService(CrudService cs, AccessService access, BranchService branches, CategoryService categories,
                         AssetCodeService codes, Uploads uploads, AuditService audit,
                         com.pointregister.access.application.MemberService members,
                         com.pointregister.billing.application.BillingGuard billing) {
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
    public record JobView(UUID id, String sectorCode, String fileName, ImportJob.Status status, int rowCount, int errorCount,
                          int importedCount, OffsetDateTime validatedAt, OffsetDateTime importedAt, OffsetDateTime createdAt,
                          long version, List<Problem> problems) {
    }

    // ---- template

    /** The sector's import workbook: the Assets sheet with its columns, and Categories, Fields and Branches sheets. */
    public byte[] template(String sectorCode) {
        String sector = requireEnabled(sectorCode);
        ImportCheck.Context ctx = context(sector, new ImportSheet.Parsed(List.of(), List.of(), List.of()));
        List<CategoryService.FieldView> fields = categories.fields(sector, null).stream().filter(f -> !f.hidden()).toList();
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
                    f.required(), hint, f.type().name().equals("MULTI_SELECT") ? null : options));
        }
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
        return ImportSheet.template(columns, help);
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
        String sector = requireEnabled(sectorCode);
        Uploads.Confirmed file = uploads.confirmFile(CurrentUser.organisationId(), AREA, key, MAX_BYTES, Set.of(Uploads.XLSX));
        ImportJob job = new ImportJob();
        job.setId(JavaUtils.genId());
        job.setOrganisationId(CurrentUser.organisationId());
        job.setSectorCode(sector);
        job.setFileKey(file.key());
        job.setFileName(fileName == null || fileName.isBlank() ? null : fileName.trim().substring(0, Math.min(200, fileName.trim().length())));
        job.setUploadedBy(RequestContext.find().map(RequestContext::userId).orElse(null));
        ImportSheet.Parsed parsed = ImportSheet.read(uploads.read(CurrentUser.organisationId(), AREA, file.key()));
        ImportCheck.Result result = ImportCheck.check(parsed, context(sector, parsed));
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
                        List.of()))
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
    @Transactional
    public JobView commit(UUID id) {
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
        requireEnabled(job.getSectorCode());
        ImportSheet.Parsed parsed = ImportSheet.read(uploads.read(CurrentUser.organisationId(), AREA, job.getFileKey()));
        ImportCheck.Result result = ImportCheck.check(parsed, context(job.getSectorCode(), parsed));
        if (!result.valid()) {
            report(job, parsed.rows().size(), result);
            cs.sql("DELETE FROM import_row_error WHERE import_job_id = :job").param("job", job.getId()).update();
            cs.save(job);
            cs.flush();
            writeProblems(job, result);
            return view(job);
        }
        billing.requireRoomForAssets(CurrentUser.organisationId(), job.getSectorCode(), result.rows().size());
        AssetCodeService.Plan plan = codes.plan();
        OffsetDateTime now = AppTime.now();
        String by = Auditor.current();
        boolean support = RequestContext.find().map(RequestContext::isSupport).orElse(false);
        // typed codes first: a generated code must never take the number a later row types
        List<ImportCheck.Prepared> ordered = new ArrayList<>(result.rows());
        ordered.sort(Comparator.comparing((ImportCheck.Prepared p) -> p.code() == null).thenComparingInt(ImportCheck.Prepared::row));
        for (ImportCheck.Prepared p : ordered) insert(p, job.getSectorCode(), plan, now, by, support);
        job.setStatus(ImportJob.Status.IMPORTED);
        job.setImportedCount(result.rows().size());
        job.setImportedAt(now);
        cs.save(job);
        cs.flush();
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("sectorCode", job.getSectorCode());
        changes.put("assets", result.rows().size());
        changes.put("fileName", job.getFileName());
        audit.record(job.getOrganisationId(), CurrentUser.id(), "ASSETS_IMPORTED", "import_job", job.getId(), changes);
        return view(job);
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
        cs.sql("""
                        INSERT INTO asset_event (id, organisation_id, asset_id, seq, event_type, occurred_at, actor_type, actor_id,
                                                 actor_email, data, created_at, created_by)
                        VALUES (:id, :org, :asset, 1, 'REGISTERED', :now, :actorType, CAST(:actorId AS uuid), :by, CAST(:data AS jsonb),
                                :now, :by)""")
                .param("id", JavaUtils.genId())
                .param("org", org)
                .param("asset", id)
                .param("now", now)
                .param("actorType", support ? "PLATFORM_ADMIN" : "USER")
                .param("actorId", support ? null : CurrentUser.id().toString())
                .param("by", by)
                .param("data", JSON.writeValueAsString(data))
                .update();
    }

    // ---- what rows are checked against

    /** The sector's categories and fields, the importer's open branches, the locations, and the codes and tags in use. */
    ImportCheck.Context context(String sector, ImportSheet.Parsed parsed) {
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
        return new ImportCheck.Context(sector, byCode, fieldKeys, open, byName, locations, codes.registered(typed), usedTags(),
                b -> plan.scopeKey(new AssetCodeService.Target(sector, b.id(), b.code(), null)), members.activeByEmail());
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

    private void report(ImportJob job, int rows, ImportCheck.Result result) {
        job.setRowCount(rows);
        job.setErrorCount(result.problems().size());
        job.setStatus(result.valid() ? ImportJob.Status.VALIDATED : ImportJob.Status.INVALID);
        job.setValidatedAt(AppTime.now());
    }

    private void writeProblems(ImportJob job, ImportCheck.Result result) {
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
                j.getImportedCount(), j.getValidatedAt(), j.getImportedAt(), j.getCreatedAt(), j.getVersion(), problems);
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
