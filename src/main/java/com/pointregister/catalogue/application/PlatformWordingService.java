package com.pointregister.catalogue.application;

import com.pointregister.exception.ApiError;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.SQLException;
import java.util.*;

/**
 * The platform console's side of the public wording (on the platform connection): each sector feature's title,
 * sentence, order and whether it is shown, and the landing page's texts. Codes and keys come with migrations, so the
 * console changes wording only. Every change is written to the platform audit log.
 */
@Service
public class PlatformWordingService {
    private final PlatformDb db;
    private final PlatformAudit audit;

    PlatformWordingService(PlatformDb db, PlatformAudit audit) {
        this.db = db;
        this.audit = audit;
    }

    /** {@code sectorCodes}: the sectors whose current template lists the feature. */
    public record FeatureRow(String code, String title, String description, int sortOrder, boolean active, List<String> sectorCodes,
                             long version) {
    }

    /** Only what is sent changes; {@code version} is the one read. */
    public record FeatureIn(String title, String description, Integer sortOrder, Boolean active, Long version) {
    }

    public record TextRow(String key, String value, long version) {
    }

    public record TextIn(String value, Long version) {
    }

    // ---- sector features

    public List<FeatureRow> features() {
        return db.inTransaction(jdbc -> features(jdbc, null));
    }

    private List<FeatureRow> features(JdbcTemplate jdbc, String only) {
        String sql = """
                SELECT f.code, f.title, f.description, f.sort_order, f.is_active, f.version,
                       ARRAY(SELECT s.code FROM sector s WHERE s.deleted_at IS NULL AND f.code = ANY (s.features)
                             ORDER BY s.sort_order, s.code) AS sector_codes
                FROM sector_feature f""" + (only == null ? "" : " WHERE f.code = ?") + " ORDER BY f.sort_order, f.code";
        Object[] args = only == null ? new Object[0] : new Object[]{only};
        return jdbc.query(sql, (rs, n) -> new FeatureRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getBoolean(5),
                strings(rs.getArray(7)), rs.getLong(6)), args);
    }

    /**
     * {@code PUT /platform/sector-features/{code}}: 404 {@code FEATURE_NOT_FOUND}; 400 {@code VERSION_REQUIRED},
     * {@code TITLE_INVALID}, {@code DESCRIPTION_INVALID}, {@code SORT_ORDER_INVALID}; 409 {@code VERSION_CONFLICT}.
     */
    public FeatureRow saveFeature(PlatformAdmin admin, String code, FeatureIn in, HttpServletRequest http) {
        String c = WordingRules.code(code);
        FeatureIn body = in == null ? new FeatureIn(null, null, null, null, null) : in;
        return db.inTransaction(jdbc -> {
            // found first: an unknown code is 404 whatever the body holds
            FeatureRow before = features(jdbc, c).stream().findFirst()
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Feature not found", "FEATURE_NOT_FOUND"));
            WordingRules.version(body.version(), before.version());
            String title = body.title() == null ? before.title() : WordingRules.title(body.title());
            String description = body.description() == null ? before.description() : WordingRules.description(body.description());
            int sortOrder = WordingRules.sortOrder(body.sortOrder(), before.sortOrder());
            boolean active = body.active() == null ? before.active() : body.active();
            // nothing changed: no new version, no audit row
            if (title.equals(before.title()) && description.equals(before.description()) && sortOrder == before.sortOrder()
                    && active == before.active()) {
                return before;
            }
            int n = jdbc.update("""
                            UPDATE sector_feature SET title = ?, description = ?, sort_order = ?, is_active = ?, version = version + 1,
                                   updated_at = now(), updated_by = ? WHERE code = ? AND version = ?""",
                    title, description, sortOrder, active, "platform:" + admin.email(), c, before.version());
            if (n == 0) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
            audit.write(jdbc, admin.id(), "SECTOR_FEATURE_SAVED", null, changes("code", c, before.title(), title, before.description(), description,
                    before.sortOrder(), sortOrder, before.active(), active), http);
            return features(jdbc, c).getFirst();
        });
    }

    // ---- landing texts

    public List<TextRow> texts() {
        return db.inTransaction(jdbc -> texts(jdbc, null));
    }

    private List<TextRow> texts(JdbcTemplate jdbc, String only) {
        String sql = "SELECT key, value, version FROM landing_text" + (only == null ? "" : " WHERE key = ?") + " ORDER BY key";
        Object[] args = only == null ? new Object[0] : new Object[]{only};
        return jdbc.query(sql, (rs, n) -> new TextRow(rs.getString(1), rs.getString(2), rs.getLong(3)), args);
    }

    /**
     * {@code PUT /platform/landing-texts/{key}}: 404 {@code TEXT_NOT_FOUND}; 400 {@code VERSION_REQUIRED},
     * {@code VALUE_INVALID} (1-80 for a key ending {@code .eyebrow} or {@code .title}, 1-400 otherwise); 409
     * {@code VERSION_CONFLICT}.
     */
    public TextRow saveText(PlatformAdmin admin, String key, TextIn in, HttpServletRequest http) {
        String k = WordingRules.key(key);
        TextIn body = in == null ? new TextIn(null, null) : in;
        return db.inTransaction(jdbc -> {
            TextRow before = texts(jdbc, k).stream().findFirst()
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Text not found", "TEXT_NOT_FOUND"));
            WordingRules.version(body.version(), before.version());
            String value = WordingRules.value(k, body.value());
            if (value.equals(before.value())) return before;
            int n = jdbc.update("UPDATE landing_text SET value = ?, version = version + 1, updated_at = now(), updated_by = ? WHERE key = ? AND version = ?",
                    value, "platform:" + admin.email(), k, before.version());
            if (n == 0) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("key", k);
            details.put("from", before.value());
            details.put("to", value);
            audit.write(jdbc, admin.id(), "LANDING_TEXT_SAVED", null, details, http);
            return texts(jdbc, k).getFirst();
        });
    }

    // ---- helpers

    /** The audit details of a feature change: its code and, for each field that changed, from and to. */
    static Map<String, Object> changes(String key, String code, String titleFrom, String titleTo, String descriptionFrom, String descriptionTo,
                                       int orderFrom, int orderTo, boolean activeFrom, boolean activeTo) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put(key, code);
        if (!titleFrom.equals(titleTo)) d.put("title", Map.of("from", titleFrom, "to", titleTo));
        if (!descriptionFrom.equals(descriptionTo)) d.put("description", Map.of("from", descriptionFrom, "to", descriptionTo));
        if (orderFrom != orderTo) d.put("sortOrder", Map.of("from", orderFrom, "to", orderTo));
        if (activeFrom != activeTo) d.put("active", Map.of("from", activeFrom, "to", activeTo));
        return d;
    }

    private static List<String> strings(Array a) throws SQLException {
        if (a == null) return List.of();
        return List.of((String[]) a.getArray());
    }
}
