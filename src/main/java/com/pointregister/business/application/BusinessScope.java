package com.pointregister.business.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.entities.BaseModel;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.RequestContext;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.BiPredicate;

/** What the General Business pack's services share: the feature gate, the reach filter on assets and branches, locking. */
@Component
class BusinessScope {
    static final int MAX_ROWS = 5000;

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;

    BusinessScope(CrudService cs, AccessService access, BranchService branches, SectorFeatures features) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
    }

    /** 404 {@code FEATURE_NOT_ENABLED} unless the organisation's sectors include the feature. */
    void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    /** The asset filter (on {@code a}): the branches in reach (narrowed to a branch's subtree), the sector reach and switcher. */
    String assets(UUID branchId, String sector, Map<String, Object> p) {
        return on("a.branch_id", "a.sector_code", branchId, sector, p);
    }

    /**
     * The same filter on other columns; {@code sectorColumn} null leaves the sectors out (a row tied to a branch only).
     * A row with a null sector (a request with no category) is kept by the sector reach, not by the switcher.
     */
    String on(String branchColumn, String sectorColumn, UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        List<UUID> within = within(branchId);
        if (within != null) {
            if (within.isEmpty()) return " AND false";
            w.append(" AND ").append(branchColumn).append(" IN (:branches)");
            p.put("branches", within);
        }
        if (sectorColumn == null) return w.toString();
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) {
                w.append(" AND ").append(sectorColumn).append(" IS NULL");
            } else {
                w.append(" AND (").append(sectorColumn).append(" IN (:reachSectors) OR ").append(sectorColumn).append(" IS NULL)");
                p.put("reachSectors", List.copyOf(sectors.codes()));
            }
        }
        String code = sectorCode(sector);
        if (code != null) {
            w.append(" AND ").append(sectorColumn).append(" = :sector");
            p.put("sector", code);
        }
        return w.toString();
    }

    /** The member's sector codes as a bound list ({@code :reachSectorList}); null when they reach every sector. */
    String sectorCodesParam(Map<String, Object> p) {
        var sectors = access.sectorScope();
        if (sectors.all()) return null;
        p.put("reachSectorList", sectors.codes().isEmpty() ? List.of("-") : List.copyOf(sectors.codes()));
        return ":reachSectorList";
    }

    /** Whether the member reaches every branch and sector. */
    boolean everything() {
        return access.scope().all() && access.sectorScope().all();
    }

    /**
     * The member's own reach on an asset alias (no switchers), with parameters of its own names so it can sit beside
     * {@link #assets}: " AND alias.branch_id IN (...) AND alias.sector_code IN (...)", "" when they reach everything.
     */
    String reach(String alias, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        List<UUID> within = within(null);
        if (within != null) {
            if (within.isEmpty()) return " AND false";
            w.append(" AND ").append(alias).append(".branch_id IN (:reachBranchIds)");
            p.put("reachBranchIds", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return " AND false";
            w.append(" AND ").append(alias).append(".sector_code IN (:reachSectorCodes)");
            p.put("reachSectorCodes", List.copyOf(sectors.codes()));
        }
        return w.toString();
    }

    /** The branches in reach narrowed to {@code branchId}'s subtree (404 when out of reach); null for every branch. */
    List<UUID> within(UUID branchId) {
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path = branches.getReachable(branchId).getPath();
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree) AND deleted_at IS NULL")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            within = within == null ? subtree : subtree.stream().filter(within::contains).toList();
        }
        return within;
    }

    /** The sector switcher's code, checked against the member's sector reach (404 otherwise); null when not given. */
    String sectorCode(String sector) {
        if (sector == null || sector.isBlank()) return null;
        String code = sector.strip().toUpperCase(Locale.ROOT);
        access.requireSector(code);
        return code;
    }

    /** Whether the signed-in member reaches the branch and sector (null: any); read once, for checking many rows. */
    BiPredicate<UUID, String> reach() {
        BranchScope reach = access.scope();
        Set<UUID> within = reach.all() ? null : new HashSet<>(branches.reachableIds(reach));
        var sectors = access.sectorScope();
        return (branchId, sectorCode) -> (branchId == null || within == null || within.contains(branchId))
                && (sectorCode == null || sectors.reaches(sectorCode));
    }

    boolean reaches(UUID branchId, String sectorCode) {
        return reach().test(branchId, sectorCode);
    }

    boolean can(String permission) {
        return access.can(permission);
    }

    Map<UUID, String> names(Collection<UUID> membershipIds) {
        List<UUID> ids = membershipIds.stream().filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : access.memberNames(ids);
    }

    /** 400 {@code VERSION_REQUIRED}, 409 {@code VERSION_CONFLICT}; the row locked for the rest of the transaction. */
    void lock(BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    /** As {@link #lock}, and its version goes up at commit though only rows under it changed. */
    void lockAndBump(BaseModel row, Long version) {
        lock(row, version);
        cs.getEm().lock(row, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
    }

    /** The signed-in person's membership, or null (a job, the demo seeder). */
    static UUID membership() {
        return RequestContext.find().map(RequestContext::membershipId).orElse(null);
    }
}
