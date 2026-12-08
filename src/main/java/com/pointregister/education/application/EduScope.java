package com.pointregister.education.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.*;

/** What the Education pack's services share: the feature gate and the reach filter on assets and branches. */
@Component
class EduScope {
    static final String SECTOR = "EDUCATION";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;

    EduScope(CrudService cs, AccessService access, BranchService branches, SectorFeatures features) {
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

    /** The ids of the pack's category {@code code} and the categories under it (of this organisation's Education sector). */
    static String category(String code) {
        if (!code.matches("[A-Z_]+")) throw new IllegalArgumentException(code);
        return "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
                + " WHERE top.sector_code = '" + SECTOR + "' AND top.code = '" + code + "' AND top.deleted_at IS NULL)";
    }

    /** Whether the asset is of the pack's category {@code code} (or one under it). */
    boolean inCategory(UUID assetId, String code) {
        Long n = cs.sql("SELECT count(*) FROM asset a WHERE a.id = :id AND a.deleted_at IS NULL AND a.category_id IN " + category(code))
                .param("id", assetId).scalar(Long.class);
        return n != null && n > 0;
    }

    /** A field of the asset's attributes, as text. */
    String attribute(UUID assetId, String key) {
        if (!key.matches("[a-z_]+")) throw new IllegalArgumentException(key);
        return cs.sql("SELECT attributes ->> '" + key + "' FROM asset WHERE id = :id").param("id", assetId).scalar(String.class);
    }

    /**
     * The asset filter (on {@code a}): the branches in reach (narrowed to a branch's subtree), the sector reach and the
     * sector switcher.
     */
    String scope(UUID branchId, String sector, Map<String, Object> p) {
        return scopeOn("a.branch_id", "a.sector_code", false, branchId, sector, p);
    }

    /**
     * The same filter on other columns. With {@code sectorMayBeNull}, rows with no sector (a handover by branch)
     * are kept whatever the sector reach and switcher, as map features are.
     */
    String scopeOn(String branchColumn, String sectorColumn, boolean sectorMayBeNull, UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path = branches.getReachable(branchId).getPath();
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            within = within == null ? subtree : subtree.stream().filter(within::contains).toList();
        }
        if (within != null) {
            if (within.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND ").append(branchColumn).append(" IN (:branches)");
            p.put("branches", within);
        }
        String orNull = sectorMayBeNull ? " OR " + sectorColumn + " IS NULL" : "";
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) {
                if (!sectorMayBeNull) return w.append(" AND false").toString();
                w.append(" AND ").append(sectorColumn).append(" IS NULL");
            } else {
                w.append(" AND (").append(sectorColumn).append(" IN (:reachSectors)").append(orNull).append(")");
                p.put("reachSectors", List.copyOf(sectors.codes()));
            }
        }
        if (sector != null && !sector.isBlank()) {
            String code = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(code);
            w.append(" AND (").append(sectorColumn).append(" = :sector").append(orNull).append(")");
            p.put("sector", code);
        }
        return w.toString();
    }

    /** The sector switcher's code, checked against the member's sector reach (404 otherwise); null when not given. */
    String sectorCode(String sector) {
        if (sector == null || sector.isBlank()) return null;
        String code = sector.strip().toUpperCase(Locale.ROOT);
        access.requireSector(code);
        return code;
    }

    /**
     * Whether pupils and their charges are shown: the member reaches the Education sector, and the sector switcher (when
     * set, and in reach: 404 otherwise) is on Education.
     */
    boolean educationShown(String sector) {
        String code = sectorCode(sector);
        if (!access.sectorScope().reaches(SECTOR)) return false;
        return code == null || code.equals(SECTOR);
    }

    /** Whether the signed-in member's role has the permission. */
    boolean can(String permission) {
        return access.can(permission);
    }

    /** Whether the signed-in member reaches the asset's branch and sector (an asset out of reach is left out of views). */
    boolean reaches(UUID branchId, String sectorCode) {
        return reach().test(branchId, sectorCode);
    }

    /** {@link #reaches} with the member's branches and sectors read once, for checking many rows. */
    java.util.function.BiPredicate<UUID, String> reach() {
        BranchScope reach = access.scope();
        java.util.Set<UUID> within = reach.all() ? null : new java.util.HashSet<>(branches.reachableIds(reach));
        var sectors = access.sectorScope();
        return (branchId, sectorCode) -> (within == null || within.contains(branchId)) && (sectorCode == null || sectors.reaches(sectorCode));
    }

    /** A location's branch, the branch in reach; 404 {@code LOCATION_NOT_FOUND} otherwise. */
    UUID locationBranch(UUID locationId) {
        UUID branch = cs.sql("SELECT branch_id FROM location WHERE id = :id AND deleted_at IS NULL").param("id", locationId).scalar(UUID.class);
        if (branch == null || !reaches(branch, null)) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
        return branch;
    }

    // ---- values read from native rows

    static java.time.LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof java.time.LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return java.time.LocalDate.parse(v.toString());
    }

    static java.time.OffsetDateTime time(Object v) {
        if (v == null) return null;
        if (v instanceof java.time.OffsetDateTime t) return t;
        if (v instanceof java.time.Instant t) return t.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return java.time.OffsetDateTime.parse(v.toString());
    }

    static java.math.BigDecimal decimal(Object v) {
        if (v == null) return null;
        if (v instanceof java.math.BigDecimal b) return b;
        return new java.math.BigDecimal(v.toString());
    }

    /** The signed-in person's membership, or null (a job, the demo seeder). */
    static UUID membership() {
        return com.pointregister.utils.RequestContext.find().map(com.pointregister.utils.RequestContext::membershipId).orElse(null);
    }
}
