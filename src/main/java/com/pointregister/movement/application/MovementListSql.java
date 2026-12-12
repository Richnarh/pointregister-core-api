package com.pointregister.movement.application;

import com.pointregister.factory.SyncCursor;
import com.pointregister.movement.domain.Movement;

import java.time.LocalDate;
import java.util.*;

/**
 * Builds the movement list query from a {@link MovementFilter}: one native SELECT over {@code movement} whose every
 * value is a parameter and whose sort comes from a fixed list. The service resolves reach and the branch subtree
 * first and passes them in the {@link Context}; this class only writes SQL.
 */
final class MovementListSql {

    static final Map<String, String> SORTS = Map.of(
            "requestedAt", "m.requested_at",
            "number", "m.number",
            "expectedOn", "m.expected_on",
            "totalValue", "m.total_value",
            "status", "m.status");

    /** What the service has resolved: reach (null = everything), the branch's subtree path, and today. */
    record Context(UUID organisationId, List<UUID> reachableBranches, List<String> reachableSectors, String branchPath,
                   String categoryPath, LocalDate today) {
    }

    record Query(String sql, Map<String, Object> params) {
    }

    private MovementListSql() {
    }

    static Query build(MovementFilter f, Context c, String sort, boolean descending) {
        return build(f, c, sort, descending, null);
    }

    /**
     * As above; with a {@code window} ({@code ?updatedSince=}) the movements changed in it, closed ones included unless
     * statuses are asked for, ordered by (change time, id) whatever the sort.
     */
    static Query build(MovementFilter f, Context c, String sort, boolean descending, SyncCursor.Window window) {
        StringBuilder sql = new StringBuilder("SELECT m.* FROM movement m WHERE m.organisation_id = :org AND m.deleted_at IS NULL");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("org", c.organisationId());

        if (c.reachableBranches() != null) {
            // a movement is seen by both ends
            sql.append(" AND (m.from_branch_id IN (:reach) OR m.to_branch_id IN (:reach))");
            p.put("reach", c.reachableBranches().isEmpty() ? List.of(new UUID(0, 0)) : c.reachableBranches());
        }
        if (c.reachableSectors() != null) {
            // a member limited to some sectors sees the movements carrying at least one of their assets
            sql.append(" AND EXISTS (SELECT 1 FROM movement_item si JOIN asset sa ON sa.organisation_id = si.organisation_id"
                    + " AND sa.id = si.asset_id WHERE si.organisation_id = m.organisation_id AND si.movement_id = m.id"
                    + " AND sa.sector_code IN (:sectors))");
            p.put("sectors", c.reachableSectors().isEmpty() ? List.of("") : c.reachableSectors());
        }
        if (f.types() != null && f.types().stream().anyMatch(Objects::nonNull)) {
            sql.append(" AND m.type IN (:types)");
            p.put("types", f.types().stream().filter(Objects::nonNull).map(Enum::name).distinct().toList());
        }
        if (f.statuses() != null && f.statuses().stream().anyMatch(Objects::nonNull)) {
            sql.append(" AND m.status IN (:statuses)");
            p.put("statuses", f.statuses().stream().filter(Objects::nonNull).map(Enum::name).distinct().toList());
        } else if (window == null && !Boolean.TRUE.equals(f.includeClosed())) {
            sql.append(" AND m.status NOT IN ('COMPLETED', 'CANCELLED')");
        }
        if (c.branchPath() != null) {
            String from = "EXISTS (SELECT 1 FROM branch fb WHERE fb.organisation_id = m.organisation_id AND fb.id = m.from_branch_id"
                    + " AND fb.path <@ CAST(:branchPath AS ltree))";
            String to = "EXISTS (SELECT 1 FROM branch tb WHERE tb.organisation_id = m.organisation_id AND tb.id = m.to_branch_id"
                    + " AND tb.path <@ CAST(:branchPath AS ltree))";
            MovementFilter.Direction d = f.direction();
            if (d == MovementFilter.Direction.OUTGOING) sql.append(" AND ").append(from);
            else if (d == MovementFilter.Direction.INCOMING) sql.append(" AND ").append(to);
            else sql.append(" AND (").append(from).append(" OR ").append(to).append(')');
            p.put("branchPath", c.branchPath());
        }
        if (f.thirdPartyId() != null) {
            sql.append(" AND m.third_party_id = :thirdParty");
            p.put("thirdParty", f.thirdPartyId());
        }
        if (Boolean.TRUE.equals(f.overdue())) {
            sql.append(" AND m.status IN ('IN_TRANSIT', 'WITH_THIRD_PARTY') AND m.expected_on < :today");
            p.put("today", c.today());
        }
        if (Boolean.TRUE.equals(f.withExceptions())) {
            sql.append(" AND EXISTS (SELECT 1 FROM movement_item xi WHERE xi.organisation_id = m.organisation_id"
                    + " AND xi.movement_id = m.id AND xi.difference IS NOT NULL AND xi.resolution IS NULL)");
        }
        if (f.requestedFrom() != null) {
            sql.append(" AND m.requested_at >= CAST(:requestedFrom AS date)");
            p.put("requestedFrom", f.requestedFrom());
        }
        if (f.requestedTo() != null) {
            // inclusive: before the next day
            sql.append(" AND m.requested_at < CAST(:requestedTo AS date) + 1");
            p.put("requestedTo", f.requestedTo());
        }
        if (f.valueMin() != null) {
            sql.append(" AND m.total_value >= :valueMin");
            p.put("valueMin", f.valueMin());
        }
        if (f.valueMax() != null) {
            sql.append(" AND m.total_value <= :valueMax");
            p.put("valueMax", f.valueMax());
        }
        if (c.categoryPath() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM movement_item ci JOIN asset ca ON ca.organisation_id = ci.organisation_id"
                    + " AND ca.id = ci.asset_id JOIN asset_category cc ON cc.organisation_id = ca.organisation_id"
                    + " AND cc.id = ca.category_id WHERE ci.organisation_id = m.organisation_id AND ci.movement_id = m.id"
                    + " AND cc.path <@ CAST(:categoryPath AS ltree))");
            p.put("categoryPath", c.categoryPath());
        }
        String q = f.q() == null ? null : f.q().strip();
        if (q != null && !q.isEmpty()) {
            sql.append(" AND (m.number ILIKE :q ESCAPE '\\' OR m.reference ILIKE :q ESCAPE '\\' OR m.waybill_number ILIKE :q ESCAPE '\\')");
            p.put("q", "%" + escapeLike(q) + "%");
        }
        String column = sort == null ? null : SORTS.get(sort);
        if (window != null) {
            sql.append(window.sqlCondition("m")).append(SyncCursor.Window.sqlOrder("m"));
            p.putAll(window.params());
        } else if (column == null) {
            sql.append(" ORDER BY m.requested_at DESC, m.id DESC");
        } else {
            String dir = descending ? " DESC" : " ASC";
            sql.append(" ORDER BY ").append(column).append(dir).append(" NULLS LAST, m.id").append(dir);
        }
        return new Query(sql.toString(), p);
    }

    /** {@code %}, {@code _} and the escape character itself, matched literally. */
    static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
