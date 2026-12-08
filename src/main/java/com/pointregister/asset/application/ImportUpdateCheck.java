package com.pointregister.asset.application;

import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.FieldRules;
import com.pointregister.exception.ApiError;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Checks an update sheet: every row names an existing asset of the sector by its code (and its branch, when the code is
 * used in more than one), and the columns it fills are the changes. A blank cell leaves the value as it is; the word
 * {@value #CLEAR} empties a value that may be empty. Each row becomes the {@link AssetService.AssetChange} the asset form
 * would send, so the commit goes through the same rules as an edit. Pure: the caller loads the assets the file names.
 * <p>
 * The branch, the asset code itself and the currency are not changed here: a branch changes by a movement, a code on
 * the asset's page, and the currency goes with the cost (it is the asset's).
 */
public final class ImportUpdateCheck {
    /** A cell with this text empties the value (where the form allows it). */
    public static final String CLEAR = "(clear)";
    /**
     * Columns an update sheet may hold; {@code code} and {@code branch} find the asset, {@code version} is the one the
     * sheet was made from (a row of an asset changed since is refused, so stale values never overwrite newer ones).
     */
    static final List<String> COLUMNS = List.of("code", "branch", "version", "category", "name", "tag_code", "location", "custodian", "status",
            "acquired_condition", "current_condition", "acquisition_date", "acquisition_cost", "supplier", "invoice_number", "description");
    /** The sheet's columns that may hold {@value #CLEAR}, with the form's name for each. */
    static final Map<String, String> CLEARABLE = Map.of("tag_code", "tagCode", "location", "locationId", "custodian", "custodianMembershipId",
            "acquired_condition", "acquiredCondition", "current_condition", "currentCondition", "acquisition_date", "acquisitionDate",
            "acquisition_cost", "acquisitionCost", "supplier", "supplier", "invoice_number", "invoiceNumber", "description", "description");
    /** Most rows of one update sheet (each is an edit with its event). */
    public static final int MAX_ROWS = 5_000;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private ImportUpdateCheck() {
    }

    /**
     * An asset the file names, as it is now: a cell equal to its value is no change. {@code notEditable}: why it can't
     * be changed (disposed of, say), else null.
     */
    public record Existing(UUID id, long version, UUID branchId, String branchCode, String categoryCode, Asset.Status status,
                           String tagCode, ObjectNode attributes, String notEditable, Values values) {
    }

    /** The asset's other values a sheet shows. */
    public record Values(String name, UUID locationId, UUID custodianId, Asset.Condition acquiredCondition, Asset.Condition currentCondition,
                         LocalDate acquisitionDate, BigDecimal acquisitionCost, String supplier, String invoiceNumber, String description) {
        public static final Values NONE = new Values(null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * What an update sheet is checked against: the sector's categories and fields, the branches by name (to tell apart a
     * code used in two branches), the locations, the custodians, the tags in use by asset ({@code tag -> asset id}) and
     * the assets by their current code (upper case).
     */
    public record Context(Map<String, ImportCheck.Category> categories, Set<String> fieldKeys, Map<String, ImportCheck.Branch> branchesByName,
                          Map<String, ImportCheck.Location> locations, Map<String, UUID> custodians, Map<String, UUID> tags,
                          Map<String, List<Existing>> assetsByCode) {
    }

    /** One asset's change; {@code row} its spreadsheet row; {@code change} null when the row changes nothing. */
    public record Update(int row, UUID assetId, String code, AssetService.AssetChange change) {
    }

    public record Result(List<Update> rows, List<ImportCheck.Problem> problems) {
        public boolean valid() {
            return problems.isEmpty();
        }
    }

    public static Result check(ImportSheet.Parsed parsed, Context ctx) {
        List<ImportCheck.Problem> problems = new ArrayList<>();
        for (String e : parsed.fileErrors()) problems.add(new ImportCheck.Problem(0, null, e));
        for (String key : parsed.keys()) {
            if (key == null) continue;
            boolean field = key.startsWith(ImportRules.FIELD_PREFIX) && ctx.fieldKeys().contains(key.substring(ImportRules.FIELD_PREFIX.length()));
            if (!field && !COLUMNS.contains(key)) {
                problems.add(new ImportCheck.Problem(0, key, ImportRules.COMMON.contains(key)
                        ? "The column " + key + " can't be changed by an update sheet: leave it out."
                        : "Unknown column " + key + ": start from this sector's update sheet."));
            }
        }
        if (!parsed.keys().contains("code")) problems.add(new ImportCheck.Problem(0, "code", "The column code is missing: it finds each asset."));
        if (!parsed.keys().contains("version")) {
            problems.add(new ImportCheck.Problem(0, "version", "The column version is missing: start from a new update sheet."));
        }
        if (!problems.isEmpty()) return new Result(List.of(), problems);
        if (parsed.rows().isEmpty()) return new Result(List.of(), List.of(new ImportCheck.Problem(0, null, "The sheet has no assets.")));
        if (parsed.rows().size() > MAX_ROWS) {
            return new Result(List.of(), List.of(new ImportCheck.Problem(0, null,
                    "An update sheet holds at most " + MAX_ROWS + " assets: split it.")));
        }

        List<Update> out = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        Map<String, UUID> tagsInFile = new HashMap<>();
        for (ImportSheet.Row row : parsed.rows()) {
            int before = problems.size();
            Update u = row(row, ctx, problems, seen, tagsInFile);
            if (problems.size() == before && u != null) out.add(u);
        }
        return new Result(problems.isEmpty() ? out : List.of(), problems);
    }

    private static Update row(ImportSheet.Row row, Context ctx, List<ImportCheck.Problem> problems, Set<UUID> seen, Map<String, UUID> tagsInFile) {
        int n = row.number();
        Map<String, Object> v = row.values();
        Errors e = new Errors(n, problems);

        String code = ImportRules.text(v.get("code"));
        if (code == null) {
            e.add("code", "The asset code is required: it finds the asset");
            return null;
        }
        String normalised = e.get("code", () -> AssetCodes.normalise(code));
        if (normalised == null) return null;
        List<Existing> matches = ctx.assetsByCode().getOrDefault(normalised.toUpperCase(Locale.ROOT), List.of());
        String branchText = e.get("branch", () -> ImportRules.text(v.get("branch")));
        if (branchText != null && !matches.isEmpty()) {
            // the branch's code or tree label as the sheet shows it (closed branches too), else an open branch's name
            ImportCheck.Branch named = ctx.branchesByName().get(branchText.toLowerCase(Locale.ROOT));
            List<Existing> inBranch = matches.stream().filter(x -> branchText.equalsIgnoreCase(x.branchCode())
                    || (named != null && named.id().equals(x.branchId()))).toList();
            if (inBranch.isEmpty() && matches.size() == 1) {
                e.add("branch", "The asset " + normalised + " is in " + matches.getFirst().branchCode()
                        + ": a branch changes by a movement, not by a sheet");
                return null;
            }
            matches = inBranch;
        }
        if (matches.isEmpty()) {
            e.add("code", "No asset of this sector you reach has the code " + normalised
                    + (branchText != null ? " in that branch" : ""));
            return null;
        }
        if (matches.size() > 1) {
            e.add("branch", "The code " + normalised + " is used in more than one branch: give the branch");
            return null;
        }
        Existing a = matches.getFirst();
        if (!seen.add(a.id())) {
            e.add("code", "The asset " + normalised + " is in the file twice");
            return null;
        }
        if (a.notEditable() != null) {
            e.add("code", a.notEditable());
            return null;
        }
        BigDecimal version = e.get("version", () -> ImportRules.number(cell(v, "version")));
        if (version == null) {
            e.add("version", "The version is required (as the update sheet gives it): download a new update sheet");
            return null;
        }
        if (version.stripTrailingZeros().scale() > 0 || version.longValue() != a.version()) {
            e.add("version", "The asset " + normalised + " was changed since this sheet was made: download a new update sheet");
            return null;
        }
        List<String> clear = new ArrayList<>();
        for (Map.Entry<String, Object> cell : v.entrySet()) {
            String t = ImportRules.text(cell.getValue());
            if (t == null || !CLEAR.equalsIgnoreCase(t) || cell.getKey().startsWith(ImportRules.FIELD_PREFIX)) continue;
            String form = CLEARABLE.get(cell.getKey());
            if (form == null) e.add(cell.getKey(), "This value can't be emptied");
            else clear.add(form);
        }

        Values now = a.values() == null ? Values.NONE : a.values();
        clear.removeIf(form -> isEmpty(form, a, now));

        ImportCheck.Category category = null;
        String categoryCode = e.get("category", () -> value(v, "category"));
        // the asset's own category, as the sheet shows it, is no change (even a hidden one)
        if (categoryCode != null && categoryCode.equalsIgnoreCase(a.categoryCode())) categoryCode = null;
        if (categoryCode != null) {
            category = ctx.categories().get(categoryCode.toUpperCase(Locale.ROOT));
            if (category == null) e.add("category", "No visible category of this sector has the code " + categoryCode);
        }
        String name = unchanged(e.get("name", () -> {
            String s = value(v, "name");
            return s == null ? null : AssetRules.name(s);
        }), now.name());

        UUID locationId = null;
        String locationCode = e.get("location", () -> value(v, "location"));
        if (locationCode != null) {
            ImportCheck.Location l = ctx.locations().get(locationCode.toLowerCase(Locale.ROOT));
            if (l == null) e.add("location", "No location has the code " + locationCode);
            else if (!l.active()) e.add("location", "The location " + locationCode + " is closed");
            else if (!l.branchId().equals(a.branchId())) e.add("location", "The location " + locationCode + " is in another branch than the asset");
            else if (!l.id().equals(now.locationId())) locationId = l.id();
        }
        UUID custodianId = null;
        String custodian = e.get("custodian", () -> value(v, "custodian"));
        if (custodian != null) {
            custodianId = ctx.custodians() == null ? null : ctx.custodians().get(custodian.toLowerCase(Locale.ROOT));
            if (custodianId == null) e.add("custodian", "No active member has the email " + custodian);
            else if (custodianId.equals(now.custodianId())) custodianId = null;
        }
        Asset.Status status = e.get("status", () -> {
            Asset.Status s = ImportRules.choice(Asset.Status.class, value(v, "status"));
            return s == null || s == a.status() ? null : AssetRules.editStatus(a.status(), s);
        });
        Asset.Condition acquired = unchanged(e.get("acquired_condition", () -> ImportRules.choice(Asset.Condition.class, value(v, "acquired_condition"))),
                now.acquiredCondition());
        Asset.Condition current = unchanged(e.get("current_condition", () -> ImportRules.choice(Asset.Condition.class, value(v, "current_condition"))),
                now.currentCondition());
        LocalDate date = unchanged(e.get("acquisition_date", () -> ImportRules.date(cell(v, "acquisition_date"))), now.acquisitionDate());
        BigDecimal cost = e.get("acquisition_cost", () -> AssetService.cost(ImportRules.number(cell(v, "acquisition_cost"))));
        if (cost != null && now.acquisitionCost() != null && cost.compareTo(now.acquisitionCost()) == 0) cost = null;
        String supplier = unchanged(value(v, "supplier"), now.supplier());
        String invoice = unchanged(value(v, "invoice_number"), now.invoiceNumber());
        String description = unchanged(value(v, "description"), now.description());
        String tag = unchanged(e.get("tag_code", () -> {
            String s = value(v, "tag_code");
            return s == null ? null : AssetRules.code(s);
        }), a.tagCode());
        if (tag != null) {
            String low = tag.toLowerCase(Locale.ROOT);
            UUID other = ctx.tags().get(low);
            UUID inFile = tagsInFile.putIfAbsent(low, a.id());
            if (inFile != null && !inFile.equals(a.id())) e.add("tag_code", "The tag " + tag + " is in the file twice");
            else if (other != null && !other.equals(a.id())) e.add("tag_code", "Another asset has the tag " + tag);
        }

        // the fields: the asset's values, with the row's on top, checked against the (new) category
        ObjectNode attributes = null;
        boolean fieldsGiven = v.keySet().stream().anyMatch(k -> k.startsWith(ImportRules.FIELD_PREFIX) && ImportRules.text(v.get(k)) != null);
        ImportCheck.Category target = category != null ? category : ctx.categories().get(a.categoryCode() == null ? "" : a.categoryCode());
        if (category == null && fieldsGiven && sameFields(v, a.attributes())) fieldsGiven = false;
        if ((fieldsGiven || category != null) && target == null) {
            e.add("category", "The asset's category is hidden: choose a visible one");
        } else if (fieldsGiven || category != null) {
            Map<String, FieldRules.Spec> fields = new LinkedHashMap<>();
            target.fields().forEach(f -> fields.put(f.key(), f));
            ObjectNode merged = a.attributes() == null ? NODES.objectNode() : a.attributes().deepCopy();
            for (Map.Entry<String, Object> c : v.entrySet()) {
                if (!c.getKey().startsWith(ImportRules.FIELD_PREFIX)) continue;
                String key = c.getKey().substring(ImportRules.FIELD_PREFIX.length());
                String text = ImportRules.text(c.getValue());
                if (text == null) continue;
                FieldRules.Spec spec = fields.get(key);
                if (spec == null) {
                    e.add(c.getKey(), "Category " + target.code() + " has no field " + key);
                    continue;
                }
                if (CLEAR.equalsIgnoreCase(text)) {
                    merged.remove(key);
                    continue;
                }
                try {
                    JsonNode value = ImportRules.attribute(spec.type(), c.getValue());
                    if (value != null) merged.set(key, value);
                } catch (IllegalArgumentException ex) {
                    e.add(c.getKey(), spec.label() + " " + ex.getMessage());
                }
            }
            // a field of the old category that the new one lacks is dropped, as the form does
            List<String> dropped = new ArrayList<>();
            merged.propertyNames().forEach(k -> {
                if (!fields.containsKey(k)) dropped.add(k);
            });
            dropped.forEach(merged::remove);
            FieldRules.Result checked = FieldRules.checkValues(target.fields(), merged);
            checked.errors().forEach((key, message) -> e.add(ImportRules.FIELD_PREFIX + key, message));
            attributes = checked.attributes();
            if (category == null && attributes.equals(a.attributes())) attributes = null;
        }

        if (!e.clean()) return null;
        boolean nothing = category == null && locationId == null && custodianId == null && tag == null && name == null && description == null
                && status == null && acquired == null && current == null && date == null && cost == null && supplier == null && invoice == null
                && attributes == null && clear.isEmpty();
        AssetService.AssetChange change = nothing ? null : new AssetService.AssetChange(a.version(), category == null ? null : category.id(),
                locationId, custodianId, null, tag, name, description, status, acquired, current, date, cost, supplier, invoice, null, null,
                attributes, clear.isEmpty() ? null : clear);
        return new Update(n, a.id(), normalised, change);
    }

    /** Null when the cell holds the value the asset has (no change). */
    private static <T> T unchanged(T cell, T now) {
        return cell != null && cell.equals(now) ? null : cell;
    }

    /** Whether the form's clearable value is already empty (clearing it changes nothing). */
    private static boolean isEmpty(String form, Existing a, Values now) {
        return switch (form) {
            case "tagCode" -> a.tagCode() == null;
            case "locationId" -> now.locationId() == null;
            case "custodianMembershipId" -> now.custodianId() == null;
            case "acquiredCondition" -> now.acquiredCondition() == null;
            case "currentCondition" -> now.currentCondition() == null;
            case "acquisitionDate" -> now.acquisitionDate() == null;
            case "acquisitionCost" -> now.acquisitionCost() == null;
            case "supplier" -> now.supplier() == null;
            case "invoiceNumber" -> now.invoiceNumber() == null;
            case "description" -> now.description() == null;
            default -> false;
        };
    }

    /**
     * Whether every field cell shows what the asset already holds (as the update sheet writes it): a row sent back
     * untouched leaves the fields alone, even where a field became required since.
     */
    private static boolean sameFields(Map<String, Object> v, ObjectNode stored) {
        for (Map.Entry<String, Object> c : v.entrySet()) {
            if (!c.getKey().startsWith(ImportRules.FIELD_PREFIX)) continue;
            String text = ImportRules.text(c.getValue());
            if (text == null) continue;
            if (CLEAR.equalsIgnoreCase(text)) return false;
            JsonNode was = stored == null ? null : stored.get(c.getKey().substring(ImportRules.FIELD_PREFIX.length()));
            if (!text.equals(ImportService.cellText(was))) return false;
        }
        return true;
    }

    /** The cell as text, null when blank or {@value #CLEAR} (emptying is sent apart). */
    static String value(Map<String, Object> v, String key) {
        String t = ImportRules.text(v.get(key));
        return t == null || CLEAR.equalsIgnoreCase(t) ? null : t;
    }

    /** The raw cell, null when {@value #CLEAR}. */
    private static Object cell(Map<String, Object> v, String key) {
        Object raw = v.get(key);
        String t = ImportRules.text(raw);
        return t != null && CLEAR.equalsIgnoreCase(t) ? null : raw;
    }

    private static final class Errors {
        private final int row;
        private final List<ImportCheck.Problem> problems;
        private boolean clean = true;

        Errors(int row, List<ImportCheck.Problem> problems) {
            this.row = row;
            this.problems = problems;
        }

        void add(String column, String message) {
            problems.add(new ImportCheck.Problem(row, column, message));
            clean = false;
        }

        <T> T get(String column, java.util.function.Supplier<T> value) {
            try {
                return value.get();
            } catch (ApiError ex) {
                add(column, ex.getMessage());
            } catch (IllegalArgumentException ex) {
                String s = column.replace('_', ' ');
                add(column, Character.toUpperCase(s.charAt(0)) + s.substring(1) + " " + ex.getMessage());
            }
            return null;
        }

        boolean clean() {
            return clean;
        }
    }
}
