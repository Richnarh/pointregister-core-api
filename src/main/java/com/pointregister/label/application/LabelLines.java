package com.pointregister.label.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

import java.util.*;

/**
 * The text lines a label template prints, top to bottom: what each key shows for an asset, and the checks of a
 * template's list. The code line is the one people read out and type, so every label has it exactly once. No database,
 * no Spring.
 */
public final class LabelLines {
    public static final String ORGANISATION = "ORGANISATION", NAME = "NAME", CODE = "CODE", BRANCH_CATEGORY = "BRANCH_CATEGORY",
            BRANCH = "BRANCH", CATEGORY = "CATEGORY", LOCATION = "LOCATION", TAG_CODE = "TAG_CODE", SECTOR = "SECTOR";
    /** The fixed keys, with what each prints. */
    public static final Map<String, String> FIXED = fixed();
    /** A line printing an asset field: {@code field:<key>}, as "Label: value". */
    public static final String FIELD = "field:";
    /** The standard label's lines (no template). */
    public static final List<String> STANDARD = List.of(ORGANISATION, NAME, CODE, BRANCH_CATEGORY);
    public static final int MAX = 4;

    /** How a line is drawn: small text, the name (bold) or the code (bold, larger, shrunk to fit before it is ever cut). */
    public enum Style { SMALL, NAME, CODE }

    /** What a label of an asset can print; {@code fieldLabels} by field key, {@code attributes} the asset's fields. */
    public record Source(String code, String name, String organisation, String branch, String category, String location,
                         String tagCode, String sector, JsonNode attributes, Map<String, String> fieldLabels) {
    }

    private LabelLines() {
    }

    private static Map<String, String> fixed() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(ORGANISATION, "The organisation's name");
        m.put(NAME, "The asset's name");
        m.put(CODE, "The asset code (or its tag code when it has none)");
        m.put(BRANCH_CATEGORY, "Branch - category");
        m.put(BRANCH, "The branch");
        m.put(CATEGORY, "The category");
        m.put(LOCATION, "The location (room, floor ...)");
        m.put(TAG_CODE, "The tag code");
        m.put(SECTOR, "The sector");
        return Collections.unmodifiableMap(m);
    }

    /**
     * The lines as stored: fixed keys upper case, {@code field:<key>} lower case. 400 {@code LINES_INVALID} when there
     * are none or more than {@value #MAX}, one is unknown or listed twice, or the code is missing; {@code fieldKeys}:
     * the organisation's field keys.
     */
    public static List<String> check(List<String> lines, Set<String> fieldKeys) {
        if (lines == null || lines.isEmpty() || lines.size() > MAX) throw invalid("A label prints 1 to " + MAX + " lines.");
        List<String> out = new ArrayList<>();
        for (String raw : lines) {
            String line = raw == null ? "" : raw.strip();
            String key;
            if (line.regionMatches(true, 0, FIELD, 0, FIELD.length())) {
                String field = line.substring(FIELD.length()).strip().toLowerCase(Locale.ROOT);
                if (!fieldKeys.contains(field)) throw invalid("No field of the organisation's sectors has the key " + field + ".");
                key = FIELD + field;
            } else {
                key = line.toUpperCase(Locale.ROOT);
                if (!FIXED.containsKey(key)) throw invalid("Print one of " + FIXED.keySet() + " or field:<key> on each line.");
            }
            if (out.contains(key)) throw invalid("The line " + key + " is listed twice.");
            out.add(key);
        }
        if (!out.contains(CODE)) throw invalid("A label always prints the code: add the line CODE.");
        return List.copyOf(out);
    }

    public static Style style(String line) {
        return switch (line) {
            case CODE -> Style.CODE;
            case NAME -> Style.NAME;
            default -> Style.SMALL;
        };
    }

    /** The lines of one asset's label, each with its style; a line with nothing to print stays (blank) in its place. */
    public static List<LabelSheet.Line> render(List<String> lines, Source a) {
        List<LabelSheet.Line> out = new ArrayList<>();
        for (String line : lines) out.add(new LabelSheet.Line(text(line, a), style(line)));
        return out;
    }

    static String text(String line, Source a) {
        if (line.startsWith(FIELD)) {
            String key = line.substring(FIELD.length());
            String value = value(a.attributes() == null ? null : a.attributes().get(key));
            if (value == null) return "";
            String label = a.fieldLabels() == null ? null : a.fieldLabels().get(key);
            return (label == null ? key : label) + ": " + value;
        }
        return Objects.requireNonNullElse(switch (line) {
            case ORGANISATION -> a.organisation();
            case NAME -> a.name();
            case CODE -> a.code();
            case BRANCH_CATEGORY -> LabelRules.detail(a.branch(), a.category());
            case BRANCH -> a.branch();
            case CATEGORY -> a.category();
            case LOCATION -> a.location();
            case TAG_CODE -> a.tagCode();
            case SECTOR -> a.sector();
            default -> null;
        }, "");
    }

    /** A field's value as printed: lists joined with ", ", yes/no as Yes or No. */
    static String value(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            v.forEach(x -> parts.add(x.asString()));
            return parts.isEmpty() ? null : String.join(", ", parts);
        }
        if (v.isBoolean()) return v.booleanValue() ? "Yes" : "No";
        String s = v.asString();
        return s == null || s.isBlank() ? null : s;
    }

    private static ApiError invalid(String message) {
        return new ApiError(HttpStatus.BAD_REQUEST, message, "LINES_INVALID");
    }
}
