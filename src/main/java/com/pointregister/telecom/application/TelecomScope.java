package com.pointregister.telecom.application;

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

/** What the Telecom pack's services share: the feature gate, the reach filter on assets, and the pack's categories. */
@Component
class TelecomScope {
    static final String SECTOR = "TELECOM";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;

    TelecomScope(CrudService cs, AccessService access, BranchService branches, SectorFeatures features) {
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

    /** The ids of the pack's category {@code code} and the categories under it (of this organisation's Telecom sector). */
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
     * sector switcher. Telecom's own lists add {@code a.sector_code = 'TELECOM'} where they need it.
     */
    String scope(UUID branchId, String sector, Map<String, Object> p) {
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
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.sector_code IN (:reachSectors)");
            p.put("reachSectors", List.copyOf(sectors.codes()));
        }
        if (sector != null && !sector.isBlank()) {
            String code = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(code);
            w.append(" AND a.sector_code = :sector");
            p.put("sector", code);
        }
        return w.toString();
    }

    /** Whether the signed-in member reaches the asset's branch and sector (an asset out of reach is left out of views). */
    boolean reaches(UUID branchId, String sectorCode) {
        BranchScope reach = access.scope();
        if (!reach.all() && !branches.reachableIds(reach).contains(branchId)) return false;
        return access.sectorScope().reaches(sectorCode);
    }
}
