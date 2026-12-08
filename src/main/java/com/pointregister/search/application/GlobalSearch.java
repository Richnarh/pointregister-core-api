package com.pointregister.search.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * The global search box ({@code GET /search?q=}): the first few matches of each kind of record, as Bluekios does it.
 * Each kind is searched only for a person who may view it, within their reach (branches and sectors; a Technician:
 * their own work orders), and within the active branch (and those below it) and sector when the switchers are set,
 * like every list. Codes and numbers that start with what was typed come first; then names that contain it.
 * <p>
 * Assets match on their code, tag code, any earlier or external code (aliases), name, and the identity fields (serial,
 * chassis, registration number); work orders, movements, transfers, stock-takes and exits on their number and name;
 * locations, branches, members and vendors on their names (members also on email).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class GlobalSearch {
    public static final int DEFAULT_LIMIT = 5;
    public static final int MAX_LIMIT = 20;
    static final int MIN_LENGTH = 2;
    static final int MAX_LENGTH = 100;
    /** Asset attributes that identify an asset, searched like its codes. */
    static final List<String> IDENTITY_KEYS = List.of("serial_number", "chassis_number", "registration_number");

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;

    public GlobalSearch(CrudService cs, AccessService access, BranchService branches) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
    }

    // ---- hits

    public record AssetHit(UUID id, String code, String tagCode, String name, String categoryName, UUID branchId, String branchName,
                           String status, String matchedOn) {
    }

    public record WorkOrderHit(UUID id, String number, String title, String status, String priority, UUID assetId, String assetCode,
                               String assetName) {
    }

    public record MovementHit(UUID id, String number, String type, String status, String fromBranchName, String toName, String reference) {
    }

    public record TransferHit(UUID id, String number, String status, String side, String otherOrganisation) {
    }

    public record StocktakeHit(UUID id, String number, String name, String status, String branchName) {
    }

    public record ExitHit(UUID id, String number, String exitType, String status, UUID assetId, String assetCode, String assetName) {
    }

    public record LocationHit(UUID id, String name, String type, UUID branchId, String branchName) {
    }

    public record BranchHit(UUID id, String name, String code, String type) {
    }

    public record MemberHit(UUID id, String fullName, String email, String roleCode, String status) {
    }

    public record VendorHit(UUID id, String name, String type, String phone, boolean active) {
    }

    /** Every kind, empty when nothing matched or the person may not view it; {@code total} counts the hits returned. */
    public record Results(String q, List<AssetHit> assets, List<WorkOrderHit> workOrders, List<MovementHit> movements,
                          List<TransferHit> transfers, List<StocktakeHit> stocktakes, List<ExitHit> exits, List<LocationHit> locations,
                          List<BranchHit> branches, List<MemberHit> members, List<VendorHit> vendors, int total) {
        static Results empty(String q) {
            return new Results(q, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(), 0);
        }
    }

    /**
     * Searches. Fewer than 2 characters finds nothing; at most 100. {@code branchId} and {@code sector} are the active
     * switchers (404 {@code BRANCH_NOT_FOUND}, {@code SECTOR_NOT_FOUND} outside reach); {@code limit} per kind, 1 to 20.
     */
    public Results search(String q, UUID branchId, String sector, Integer limit) {
        String term = q == null ? "" : q.strip();
        if (term.length() < MIN_LENGTH) return Results.empty(term);
        if (term.length() > MAX_LENGTH) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Search for at most " + MAX_LENGTH + " characters.", "SEARCH_TOO_LONG");
        }
        int n = limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(MAX_LIMIT, limit));
        Scope scope = scope(branchId, sector);
        Map<String, Object> p = new HashMap<>();
        p.put("org", CurrentUser.organisationId());
        p.put("like", "%" + escape(term.toLowerCase(Locale.ROOT)) + "%");
        p.put("prefix", escape(term.toLowerCase(Locale.ROOT)) + "%");
        p.put("exact", term.toLowerCase(Locale.ROOT));
        p.put("n", n);
        scope.into(p);

        List<AssetHit> assets = access.can("ASSET_VIEW") ? assets(p, scope) : List.of();
        List<WorkOrderHit> workOrders = access.can("MAINTENANCE_VIEW") ? workOrders(p, scope) : List.of();
        List<MovementHit> movements = access.can("MOVEMENT_VIEW") ? movements(p, scope) : List.of();
        List<TransferHit> transfers = access.can("TRANSFER_VIEW") ? transfers(p, scope) : List.of();
        List<StocktakeHit> stocktakes = access.can("STOCKTAKE_MANAGE") || access.can("STOCKTAKE_COUNT") || access.can("INVENTORY_VIEW")
                ? stocktakes(p, scope) : List.of();
        List<ExitHit> exits = access.can("ASSET_VIEW") ? exits(p, scope) : List.of();
        List<LocationHit> locations = access.can("BRANCH_VIEW") ? locations(p, scope) : List.of();
        List<BranchHit> branchHits = access.can("BRANCH_VIEW") ? branches(p, scope) : List.of();
        List<MemberHit> members = access.can("USER_MANAGE") ? members(p) : List.of();
        List<VendorHit> vendors = access.can("MOVEMENT_VIEW") || access.can("THIRD_PARTY_MANAGE") ? vendors(p) : List.of();
        int total = assets.size() + workOrders.size() + movements.size() + transfers.size() + stocktakes.size() + exits.size()
                + locations.size() + branchHits.size() + members.size() + vendors.size();
        return new Results(term, assets, workOrders, movements, transfers, stocktakes, exits, locations, branchHits, members, vendors,
                total);
    }

    // ---- each kind

    private List<AssetHit> assets(Map<String, Object> p, Scope s) {
        StringBuilder identity = new StringBuilder();
        for (String key : IDENTITY_KEYS) identity.append(" OR lower(coalesce(a.attributes ->> '").append(key).append("', '')) LIKE :like ESCAPE '\\'");
        String sql = """
                SELECT a.id, a.code, a.tag_code, a.name, c.name AS category_name, a.branch_id, b.name AS branch_name, a.status,
                       CASE WHEN lower(coalesce(a.code, '')) = :exact OR lower(coalesce(a.tag_code, '')) = :exact THEN 'EXACT_CODE'
                            WHEN lower(coalesce(a.code, '')) LIKE :prefix ESCAPE '\\' OR lower(coalesce(a.tag_code, '')) LIKE :prefix ESCAPE '\\' THEN 'CODE'
                            WHEN EXISTS (SELECT 1 FROM asset_code_alias x WHERE x.asset_id = a.id AND x.deleted_at IS NULL
                                         AND lower(x.code) LIKE :prefix ESCAPE '\\') THEN 'OTHER_CODE'
                            WHEN lower(a.name) LIKE :like ESCAPE '\\' THEN 'NAME'
                            ELSE 'IDENTITY' END AS matched_on
                FROM asset a
                JOIN branch b ON b.id = a.branch_id
                LEFT JOIN asset_category c ON c.id = a.category_id
                WHERE a.organisation_id = :org AND a.deleted_at IS NULL
                  AND (lower(coalesce(a.code, '')) LIKE :prefix ESCAPE '\\' OR lower(coalesce(a.tag_code, '')) LIKE :prefix ESCAPE '\\'
                       OR lower(a.name) LIKE :like ESCAPE '\\'
                       OR EXISTS (SELECT 1 FROM asset_code_alias x WHERE x.asset_id = a.id AND x.deleted_at IS NULL
                                  AND lower(x.code) LIKE :prefix ESCAPE '\\')
                       %s)
                  %s %s
                ORDER BY CASE WHEN lower(coalesce(a.code, '')) = :exact OR lower(coalesce(a.tag_code, '')) = :exact THEN 0
                              WHEN lower(coalesce(a.code, '')) LIKE :prefix ESCAPE '\\' THEN 1
                              WHEN lower(a.name) LIKE :prefix ESCAPE '\\' THEN 2 ELSE 3 END,
                         CASE WHEN a.status IN ('DISPOSED', 'TRANSFERRED_OUT') THEN 1 ELSE 0 END, lower(a.name), a.id
                LIMIT :n""".formatted(identity, s.branchIn("a.branch_id"), s.sectorIn("a.sector_code"));
        return query(sql, p).list(r -> new AssetHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                (UUID) r.get(5), r.getString(6), r.getString(7), r.getString(8)));
    }

    private List<WorkOrderHit> workOrders(Map<String, Object> p, Scope s) {
        String mine = technician() ? " AND w.assignee_membership_id = :me" : "";
        if (!mine.isEmpty()) p.put("me", CurrentUser.membershipId());
        String sql = """
                SELECT w.id AS wo_id, w.number, w.title, w.status, w.priority, a.id AS asset_id, a.code AS asset_code, a.name AS asset_name
                FROM work_order w JOIN asset a ON a.id = w.asset_id
                WHERE w.organisation_id = :org AND w.deleted_at IS NULL
                  AND (lower(w.number) LIKE :prefix ESCAPE '\\' OR lower(w.title) LIKE :like ESCAPE '\\'
                       OR lower(coalesce(a.code, '')) LIKE :prefix ESCAPE '\\')
                  %s %s %s
                ORDER BY CASE WHEN lower(w.number) = :exact THEN 0 WHEN lower(w.number) LIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END,
                         w.created_at DESC, w.id
                LIMIT :n""".formatted(s.branchIn("w.branch_id"), s.sectorIn("w.sector_code"), mine);
        return query(sql, p).list(r -> new WorkOrderHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                (UUID) r.get(5), r.getString(6), r.getString(7)));
    }

    private List<MovementHit> movements(Map<String, Object> p, Scope s) {
        // in reach when either end is; a member limited to some sectors sees those with an asset of theirs
        String branch = s.branches == null ? ""
                : " AND (m.from_branch_id IN (:branches) OR m.to_branch_id IN (:branches))";
        String sector = s.sectors == null ? ""
                : " AND EXISTS (SELECT 1 FROM movement_item i JOIN asset ia ON ia.id = i.asset_id WHERE i.movement_id = m.id"
                + " AND i.deleted_at IS NULL AND ia.sector_code IN (:sectors))";
        String sql = """
                SELECT m.id, m.number, m.type, m.status, fb.name AS from_name, coalesce(tb.name, tp.name, m.to_organisation_name) AS to_name, m.reference
                FROM movement m
                JOIN branch fb ON fb.id = m.from_branch_id
                LEFT JOIN branch tb ON tb.id = m.to_branch_id
                LEFT JOIN third_party tp ON tp.id = m.third_party_id
                WHERE m.organisation_id = :org AND m.deleted_at IS NULL
                  AND (lower(m.number) LIKE :prefix ESCAPE '\\' OR lower(coalesce(m.reference, '')) LIKE :like ESCAPE '\\'
                       OR lower(coalesce(tp.name, '')) LIKE :like ESCAPE '\\')
                  %s %s
                ORDER BY CASE WHEN lower(m.number) = :exact THEN 0 WHEN lower(m.number) LIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END,
                         m.requested_at DESC NULLS LAST, m.id
                LIMIT :n""".formatted(branch, sector);
        return query(sql, p).list(r -> new MovementHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                r.getString(5), r.getString(6)));
    }

    private List<TransferHit> transfers(Map<String, Object> p, Scope s) {
        // row-level security shows the organisation's own transfers and those sent to it; reach as in the transfer lists
        String sender = s.branches == null ? "" : " AND t.sender_branch_id IN (:branches)";
        String receiver = s.branches == null ? "" : " AND (t.receiver_branch_id IS NULL OR t.receiver_branch_id IN (:branches))";
        String sql = """
                SELECT t.id, t.number, t.status,
                       CASE WHEN t.sender_org_id = :org THEN 'SENDER' ELSE 'RECEIVER' END AS side,
                       CASE WHEN t.sender_org_id = :org THEN t.receiver_org_name ELSE t.sender_org_name END AS other_org
                FROM org_transfer t
                WHERE t.deleted_at IS NULL
                  AND ((t.sender_org_id = :org %s) OR (t.receiver_org_id = :org AND t.sent_at IS NOT NULL %s))
                  AND (lower(t.number) LIKE :prefix ESCAPE '\\'
                       OR lower(CASE WHEN t.sender_org_id = :org THEN t.receiver_org_name ELSE t.sender_org_name END) LIKE :like ESCAPE '\\')
                ORDER BY CASE WHEN lower(t.number) = :exact THEN 0 WHEN lower(t.number) LIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END,
                         t.created_at DESC, t.id
                LIMIT :n""".formatted(sender, receiver);
        return query(sql, p).list(r -> new TransferHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
    }

    private List<StocktakeHit> stocktakes(Map<String, Object> p, Scope s) {
        String sql = """
                SELECT st.id, st.number, st.name, st.status, b.name AS branch_name
                FROM stocktake st JOIN branch b ON b.id = st.branch_id
                WHERE st.organisation_id = :org AND st.deleted_at IS NULL
                  AND (lower(st.number) LIKE :prefix ESCAPE '\\' OR lower(st.name) LIKE :like ESCAPE '\\')
                  %s
                ORDER BY CASE WHEN lower(st.number) = :exact THEN 0 WHEN lower(st.number) LIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END,
                         st.created_at DESC, st.id
                LIMIT :n""".formatted(s.branchIn("st.branch_id"));
        return query(sql, p).list(r -> new StocktakeHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
    }

    private List<ExitHit> exits(Map<String, Object> p, Scope s) {
        String sql = """
                SELECT e.id AS exit_id, e.number, e.exit_type, e.status, a.id AS asset_id, a.code AS asset_code, a.name AS asset_name
                FROM asset_exit e JOIN asset a ON a.id = e.asset_id
                WHERE e.organisation_id = :org AND e.deleted_at IS NULL
                  AND (lower(e.number) LIKE :prefix ESCAPE '\\' OR lower(coalesce(a.code, '')) LIKE :prefix ESCAPE '\\'
                       OR lower(a.name) LIKE :like ESCAPE '\\')
                  %s %s
                ORDER BY CASE WHEN lower(e.number) = :exact THEN 0 WHEN lower(e.number) LIKE :prefix ESCAPE '\\' THEN 1 ELSE 2 END,
                         e.created_at DESC, e.id
                LIMIT :n""".formatted(s.branchIn("a.branch_id"), s.sectorIn("a.sector_code"));
        return query(sql, p).list(r -> new ExitHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4),
                r.getString(5), r.getString(6)));
    }

    private List<LocationHit> locations(Map<String, Object> p, Scope s) {
        String sql = """
                SELECT l.id, l.name, l.type, l.branch_id, b.name AS branch_name
                FROM location l JOIN branch b ON b.id = l.branch_id
                WHERE l.organisation_id = :org AND l.deleted_at IS NULL AND lower(l.name) LIKE :like ESCAPE '\\'
                  %s
                ORDER BY CASE WHEN lower(l.name) LIKE :prefix ESCAPE '\\' THEN 0 ELSE 1 END, lower(l.name), l.id
                LIMIT :n""".formatted(s.branchIn("l.branch_id"));
        return query(sql, p).list(r -> new LocationHit((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4)));
    }

    private List<BranchHit> branches(Map<String, Object> p, Scope s) {
        String sql = """
                SELECT b.id, b.name, b.code, b.type
                FROM branch b
                WHERE b.organisation_id = :org AND b.deleted_at IS NULL
                  AND (lower(b.name) LIKE :like ESCAPE '\\' OR lower(coalesce(b.code, '')) LIKE :prefix ESCAPE '\\')
                  %s
                ORDER BY CASE WHEN lower(coalesce(b.code, '')) = :exact OR lower(b.name) LIKE :prefix ESCAPE '\\' THEN 0 ELSE 1 END,
                         lower(b.name), b.id
                LIMIT :n""".formatted(s.branchIn("b.id"));
        return query(sql, p).list(r -> new BranchHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3)));
    }

    /** Members are the organisation's people (as the members page: not narrowed by the switchers). */
    private List<MemberHit> members(Map<String, Object> p) {
        String sql = """
                SELECT m.id, u.full_name, u.email::text, m.role_code, m.status
                FROM membership m JOIN app_user u ON u.id = m.user_id
                WHERE m.organisation_id = :org AND m.deleted_at IS NULL AND NOT m.service
                  AND (lower(coalesce(u.full_name, '')) LIKE :like ESCAPE '\\' OR lower(u.email::text) LIKE :prefix ESCAPE '\\')
                ORDER BY CASE WHEN lower(coalesce(u.full_name, '')) LIKE :prefix ESCAPE '\\' THEN 0 ELSE 1 END,
                         lower(coalesce(u.full_name, u.email::text)), m.id
                LIMIT :n""";
        return query(sql, p).list(r -> new MemberHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
    }

    /** Vendors and other third parties belong to the organisation as a whole (not to a branch). */
    private List<VendorHit> vendors(Map<String, Object> p) {
        String sql = """
                SELECT t.id, t.name, t.type, t.phone, t.active
                FROM third_party t
                WHERE t.organisation_id = :org AND t.deleted_at IS NULL
                  AND (lower(t.name) LIKE :like ESCAPE '\\' OR lower(coalesce(t.contact_person, '')) LIKE :like ESCAPE '\\')
                ORDER BY CASE WHEN lower(t.name) LIKE :prefix ESCAPE '\\' THEN 0 ELSE 1 END, lower(t.name), t.id
                LIMIT :n""";
        return query(sql, p).list(r -> new VendorHit((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3),
                Boolean.TRUE.equals(r.get(4))));
    }

    // ---- reach and the switchers

    /** The branches (null: any) and sectors (null: any) a search may return, reach and switchers combined. */
    record Scope(List<UUID> branches, List<String> sectors) {
        String branchIn(String column) {
            return branches == null ? "" : " AND " + column + " IN (:branches)";
        }

        String sectorIn(String column) {
            return sectors == null ? "" : " AND " + column + " IN (:sectors)";
        }

        void into(Map<String, Object> p) {
            if (branches != null) p.put("branches", branches.isEmpty() ? List.of(new UUID(0, 0)) : branches);
            if (sectors != null) p.put("sectors", sectors.isEmpty() ? List.of("") : sectors);
        }
    }

    private Scope scope(UUID branchId, String sector) {
        BranchScope reach = access.scope();
        List<UUID> allowed = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path;
            try {
                path = branches.getReachable(branchId).getPath();
            } catch (ApiError e) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
            }
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            if (allowed != null) {
                Set<UUID> reachable = new HashSet<>(allowed);
                subtree = subtree.stream().filter(reachable::contains).toList();
            }
            allowed = subtree;
        }
        SectorScope sectors = access.sectorScope();
        List<String> codes = sectors.all() ? null : sectors.filter(sectors.codes());
        String code = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (code != null) {
            access.requireSector(code);
            codes = List.of(code);
        }
        return new Scope(allowed, codes);
    }

    private QueryBuilder<?> query(String sql, Map<String, Object> p) {
        // each query takes only the parameters it names
        QueryBuilder<?> q = cs.sql(sql);
        for (Map.Entry<String, Object> e : p.entrySet()) {
            if (sql.contains(":" + e.getKey())) q.param(e.getKey(), e.getValue());
        }
        return q;
    }

    private static boolean technician() {
        return RequestContext.find().map(c -> "TECHNICIAN".equals(c.role())).orElse(false);
    }

    /** LIKE wildcards typed by the person are matched literally. */
    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
