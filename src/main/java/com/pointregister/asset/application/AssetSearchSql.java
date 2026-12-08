package com.pointregister.asset.application;

import com.pointregister.catalogue.domain.FieldType;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Turns an {@link AssetFilter} into one native query over {@code asset}: a fixed SQL text with named parameters and
 * the parameters' values. Nothing the client sends is ever written into the SQL: values, attribute keys and
 * patterns are all parameters, and sort columns come from a fixed list. No database, no Spring.
 */
final class AssetSearchSql {
    /** The sort keys a search accepts, and their columns. */
    static final Map<String, String> SORTS = Map.of(
            "name", "a.name", "code", "a.code", "createdAt", "a.created_at", "updatedAt", "a.updated_at",
            "acquisitionDate", "a.acquisition_date", "acquisitionCost", "a.acquisition_cost", "status", "a.status");
    /** Most attribute conditions in one search. */
    static final int MAX_ATTRIBUTES = 10;
    static final int MAX_LIST = 50;
    /** The sort by how well an asset matches {@code q} (the default when searching for text). */
    static final String RELEVANCE = "relevance";
    /** The words of an asset, for full-text matching and ranking. */
    static final String DOCUMENT = "to_tsvector('simple', coalesce(a.name, '') || ' ' || coalesce(a.description, ''))";

    /** A field of the sector: its type and, for SELECT and MULTI_SELECT, its options as stored. */
    record Field(FieldType type, List<String> options) {
        Field {
            options = options == null ? List.of() : List.copyOf(options);
        }

        static Field of(FieldType type) {
            return new Field(type, List.of());
        }
    }

    /** What the service has already resolved and checked: the organisation, reach, and the subtrees asked for. */
    record Context(UUID organisationId, List<UUID> reachableBranches, List<String> reachableSectors, String branchPath,
                   String categoryPath, String categorySector, UUID locationBranch, String locationPath, Map<String, Field> fields) {
    }

    record Query(String sql, Map<String, Object> params) {
    }

    private AssetSearchSql() {
    }

    /** {@code SELECT a.id FROM asset a WHERE ... ORDER BY ...}, the last order key always the id. */
    static Query build(AssetFilter f, Context c, String sort, boolean descending) {
        StringBuilder sql = new StringBuilder("SELECT a.id FROM asset a WHERE a.organisation_id = :org AND a.deleted_at IS NULL");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("org", c.organisationId());
        if (c.reachableBranches() != null) {
            sql.append(" AND a.branch_id IN (:reach)");
            p.put("reach", c.reachableBranches().isEmpty() ? List.of(new UUID(0, 0)) : c.reachableBranches());
        }
        if (c.reachableSectors() != null) {
            // a member limited to some sectors; none at all matches nothing
            sql.append(" AND a.sector_code IN (:sectors)");
            p.put("sectors", c.reachableSectors().isEmpty() ? List.of("") : c.reachableSectors());
        }
        String q = f.q() == null ? null : f.q().strip();
        String words = null;
        if (q != null && !q.isEmpty()) {
            if (q.length() > 100) throw invalid("Search for at most 100 characters.");
            words = prefixQuery(q);
            // the text anywhere in the name, code, tag or description; or, for several words, every word starting a word
            // of the name or description, in any order ("dell laptop" finds "Dell Latitude laptop")
            sql.append(" AND (a.name ILIKE :q ESCAPE '\\' OR a.code ILIKE :q ESCAPE '\\' OR a.tag_code ILIKE :q ESCAPE '\\'"
                    + " OR a.description ILIKE :q ESCAPE '\\'")
                    .append(words != null ? " OR " + DOCUMENT + " @@ to_tsquery('simple', :words)" : "").append(")");
            p.put("q", "%" + likeEscape(q) + "%");
            if (words != null) p.put("words", words);
        }
        if (f.sector() != null && !f.sector().isBlank()) {
            sql.append(" AND a.sector_code = :sector");
            p.put("sector", f.sector().strip().toUpperCase(Locale.ROOT));
        }
        if (c.categoryPath() != null) {
            sql.append(" AND a.category_id IN (SELECT ac.id FROM asset_category ac WHERE ac.organisation_id = :org"
                    + " AND ac.sector_code = :catSector AND ac.path <@ CAST(:catPath AS ltree))");
            p.put("catSector", c.categorySector());
            p.put("catPath", c.categoryPath());
        }
        if (c.branchPath() != null) {
            sql.append(" AND a.branch_id IN (SELECT b.id FROM branch b WHERE b.organisation_id = :org AND b.path <@ CAST(:branchPath AS ltree))");
            p.put("branchPath", c.branchPath());
        }
        if (c.locationPath() != null) {
            sql.append(" AND a.location_id IN (SELECT l.id FROM location l WHERE l.organisation_id = :org AND l.branch_id = :locBranch"
                    + " AND l.path <@ CAST(:locPath AS ltree))");
            p.put("locBranch", c.locationBranch());
            p.put("locPath", c.locationPath());
        }
        if (f.custodianMembershipId() != null) {
            sql.append(" AND a.custodian_membership_id = :custodian");
            p.put("custodian", f.custodianMembershipId());
        }
        if (f.statuses() != null && f.statuses().stream().anyMatch(Objects::nonNull)) {
            sql.append(" AND a.status IN (:statuses)");
            p.put("statuses", f.statuses().stream().filter(Objects::nonNull).map(Enum::name).distinct().toList());
        } else {
            // disposed assets are archived: found only when asked for by status
            sql.append(" AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')");
        }
        if (f.conditions() != null && f.conditions().stream().anyMatch(Objects::nonNull)) {
            sql.append(" AND a.current_condition IN (:conditions)");
            p.put("conditions", f.conditions().stream().filter(Objects::nonNull).map(Enum::name).distinct().toList());
        }
        range(sql, p, "a.acquisition_date", "acquiredFrom", f.acquiredFrom(), "acquiredTo", f.acquiredTo());
        if (f.acquiredFrom() != null && f.acquiredTo() != null && f.acquiredFrom().isAfter(f.acquiredTo())) {
            throw invalid("The acquisition dates are the wrong way round.");
        }
        range(sql, p, "a.acquisition_cost", "costMin", f.costMin(), "costMax", f.costMax());
        if (f.costMin() != null && f.costMax() != null && f.costMin().compareTo(f.costMax()) > 0) {
            throw invalid("The cost range is the wrong way round.");
        }
        if (f.hasCode() != null) sql.append(f.hasCode() ? " AND a.code IS NOT NULL" : " AND a.code IS NULL");
        if (f.hasPhoto() != null) {
            sql.append(f.hasPhoto() ? " AND EXISTS" : " AND NOT EXISTS").append(" (SELECT 1 FROM media m WHERE m.organisation_id = :org"
                    + " AND m.target_type = 'asset' AND m.target_id = a.id AND m.kind = 'PHOTO' AND m.deleted_at IS NULL)");
        }
        attributes(sql, p, f.attributes(), c.fields());

        boolean searching = q != null && !q.isEmpty();
        boolean relevance = RELEVANCE.equals(sort) || (sort == null && searching);
        String column = sort == null || relevance ? null : SORTS.get(sort);
        if (sort != null && !relevance && column == null) {
            throw invalid("Sort by one of " + new TreeSet<>(SORTS.keySet()) + " or " + RELEVANCE + ".");
        }
        if (relevance && searching) {
            // the asset whose code or tag is the text first, then those whose code or name starts with it, then by how
            // well the words match the name and description, the newest first among equals
            sql.append(" ORDER BY CASE WHEN upper(a.code) = upper(:exact) OR lower(a.tag_code) = lower(:exact) THEN 0"
                    + " WHEN a.code ILIKE :prefix ESCAPE '\\' OR a.name ILIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END");
            if (words != null) sql.append(", ts_rank(").append(DOCUMENT).append(", to_tsquery('simple', :words)) DESC");
            sql.append(", a.created_at DESC, a.id DESC");
            p.put("exact", q);
            p.put("prefix", likeEscape(q) + "%");
        } else if (column == null) sql.append(" ORDER BY a.created_at DESC, a.id DESC");
        else sql.append(" ORDER BY ").append(column).append(descending ? " DESC NULLS LAST" : " ASC NULLS LAST").append(", a.id");
        return new Query(sql.toString(), p);
    }

    private static void range(StringBuilder sql, Map<String, Object> p, String column, String fromName, Object from,
                              String toName, Object to) {
        if (from != null) {
            sql.append(" AND ").append(column).append(" >= :").append(fromName);
            p.put(fromName, from);
        }
        if (to != null) {
            sql.append(" AND ").append(column).append(" <= :").append(toName);
            p.put(toName, to);
        }
    }

    /**
     * One condition per attribute, its key and values as parameters ({@code a.attributes ->> :k0}). Keys must be
     * fields of the sector; each value must have the shape its field type takes (see {@link AssetFilter}).
     */
    private static void attributes(StringBuilder sql, Map<String, Object> p, Map<String, JsonNode> attributes,
                                   Map<String, Field> fields) {
        if (attributes == null || attributes.isEmpty()) return;
        if (fields == null) throw invalid("Choose the sector to filter by its fields.", "SECTOR_REQUIRED");
        if (attributes.size() > MAX_ATTRIBUTES) throw invalid("Filter by at most " + MAX_ATTRIBUTES + " fields at a time.");
        int i = 0;
        for (Map.Entry<String, JsonNode> e : new TreeMap<>(attributes).entrySet()) {
            String key = e.getKey();
            Field field = fields.get(key);
            if (field == null) throw invalid("There is no field '" + key + "' in this sector.", "FIELD_UNKNOWN");
            FieldType type = field.type();
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) continue;
            String k = "k" + i, a = "v" + i, b = "w" + i;
            p.put(k, key);
            switch (type) {
                case TEXT, LONG_TEXT -> {
                    String text = v.isString() ? v.asString().strip() : null;
                    if (text == null || text.isEmpty() || text.length() > 100) throw shape(key, "some text (at most 100 characters)");
                    sql.append(" AND (a.attributes ->> :").append(k).append(") ILIKE :").append(a).append(" ESCAPE '\\'");
                    p.put(a, "%" + likeEscape(text) + "%");
                }
                case INTEGER, DECIMAL -> {
                    BigDecimal min = number(v, "min", key), max = number(v, "max", key);
                    if (min == null && max == null) throw shape(key, "{\"min\": n, \"max\": n}");
                    // only values stored as numbers take part, so the cast never fails
                    String value = "(CASE WHEN jsonb_typeof(a.attributes -> :" + k + ") = 'number' THEN CAST(a.attributes ->> :" + k
                            + " AS numeric) END)";
                    if (min != null) {
                        sql.append(" AND ").append(value).append(" >= :").append(a);
                        p.put(a, min);
                    }
                    if (max != null) {
                        sql.append(" AND ").append(value).append(" <= :").append(b);
                        p.put(b, max);
                    }
                }
                case DATE -> {
                    LocalDate from = date(v, "min", key), to = date(v, "max", key);
                    if (from == null && to == null) throw shape(key, "{\"min\": \"yyyy-mm-dd\", \"max\": \"yyyy-mm-dd\"}");
                    // dates are stored as yyyy-mm-dd, which sort as text
                    if (from != null) {
                        sql.append(" AND a.attributes ->> :").append(k).append(" >= :").append(a);
                        p.put(a, from.toString());
                    }
                    if (to != null) {
                        sql.append(" AND a.attributes ->> :").append(k).append(" <= :").append(b);
                        p.put(b, to.toString());
                    }
                }
                case BOOLEAN -> {
                    if (!v.isBoolean()) throw shape(key, "true or false");
                    sql.append(" AND a.attributes -> :").append(k).append(" = CAST(:").append(a).append(" AS jsonb)");
                    p.put(a, v.asBoolean() ? "true" : "false");
                }
                case SELECT, MULTI_SELECT -> {
                    List<String> options = options(strings(v, key), field.options(), key);
                    if (type == FieldType.SELECT) {
                        sql.append(" AND a.attributes ->> :").append(k).append(" IN (:").append(a).append(")");
                    } else {
                        // any of the options among the stored list (jsonb_exists_any: the ?| operator clashes with JDBC)
                        sql.append(" AND jsonb_typeof(a.attributes -> :").append(k).append(") = 'array' AND jsonb_exists_any(a.attributes -> :")
                                .append(k).append(", CAST(ARRAY[:").append(a).append("] AS text[]))");
                    }
                    p.put(a, options);
                }
            }
            i++;
        }
    }

    private static BigDecimal number(JsonNode v, String name, String key) {
        if (!v.isObject()) throw shape(key, "{\"min\": n, \"max\": n}");
        JsonNode n = v.get(name);
        if (n == null || n.isNull()) return null;
        if (!n.isNumber()) throw shape(key, "{\"min\": n, \"max\": n}");
        return n.decimalValue();
    }

    private static LocalDate date(JsonNode v, String name, String key) {
        if (!v.isObject()) throw shape(key, "{\"min\": \"yyyy-mm-dd\", \"max\": \"yyyy-mm-dd\"}");
        JsonNode n = v.get(name);
        if (n == null || n.isNull()) return null;
        try {
            return LocalDate.parse(n.asString());
        } catch (DateTimeParseException e) {
            throw shape(key, "dates as yyyy-mm-dd");
        }
    }

    private static List<String> strings(JsonNode v, String key) {
        List<String> out = new ArrayList<>();
        if (v.isString()) out.add(v.asString());
        else if (v.isArray()) v.forEach(n -> {
            if (!n.isString()) throw shape(key, "a list of options");
            out.add(n.asString());
        });
        else throw shape(key, "a list of options");
        if (out.isEmpty() || out.size() > MAX_LIST) throw shape(key, "1 to " + MAX_LIST + " options");
        return out;
    }

    /**
     * The options asked for, spelt as the field stores them (writes keep the field's own spelling, matched ignoring
     * case and surrounding spaces); 400 for one the field does not have.
     */
    static List<String> options(List<String> asked, List<String> known, String key) {
        List<String> out = new ArrayList<>();
        for (String a : asked) {
            String wanted = a.strip();
            String match = known.stream().filter(o -> o.strip().equalsIgnoreCase(wanted)).findFirst()
                    .orElseThrow(() -> shape(key, "its own options (" + String.join(", ", known) + ")"));
            if (!out.contains(match)) out.add(match);
        }
        return out;
    }

    /**
     * The words of the text as a prefix query ({@code dell:* & lap:*}), each word letters and digits only, so nothing
     * the client typed reaches the query's syntax; null for one term or fewer than two words (matched as text).
     */
    static String prefixQuery(String text) {
        // one term ("DSK-1", "laptop") is matched as text: a code's parts are not words
        if (text.strip().split("\\s+").length < 2) return null;
        List<String> words = new ArrayList<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (!w.isEmpty() && words.size() < 8) words.add(w + ":*");
        }
        return words.size() < 2 ? null : String.join(" & ", words);
    }

    /** {@code %}, {@code _} and the escape character itself, matched literally. */
    static String likeEscape(String text) {
        return text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static ApiError shape(String key, String expected) {
        return invalid("Filter the field '" + key + "' by " + expected + ".", "FILTER_INVALID");
    }

    private static ApiError invalid(String message) {
        return invalid(message, "FILTER_INVALID");
    }

    private static ApiError invalid(String message, String code) {
        return new ApiError(HttpStatus.BAD_REQUEST, message, code);
    }
}
