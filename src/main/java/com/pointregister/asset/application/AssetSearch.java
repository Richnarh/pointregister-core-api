package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.catalogue.domain.FieldDefinition;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.location.application.LocationService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.CurrentUser;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Asset search: every filter of {@link AssetFilter} at once, within the branches and sectors the person reaches.
 * Anything named
 * in the filter that is out of reach (a branch, a location, a category of another organisation) answers 404, as
 * elsewhere. Saved views run their stored filter through here.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class AssetSearch {
    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final LocationService locations;
    private final AssetService assets;

    public AssetSearch(CrudService cs, AccessService access, BranchService branches, LocationService locations, AssetService assets) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.locations = locations;
        this.assets = assets;
    }

    /** A page of the reachable assets that match; {@code sort} is one of {@link #sorts()}, default newest first (with {@code q}: relevance). */
    public PagedResult<AssetService.AssetView> search(AssetFilter filter, Pageable pageable, String sort, boolean descending) {
        return run(filter, pageable, sort, descending, false);
    }

    /**
     * The same for a saved view, which may name a branch, location or category the runner does not reach (a
     * colleague shared it): then nothing is within the runner's reach, an empty page rather than 404.
     */
    public PagedResult<AssetService.AssetView> searchWithin(AssetFilter filter, Pageable pageable, String sort, boolean descending) {
        return run(filter, pageable, sort, descending, true);
    }

    private PagedResult<AssetService.AssetView> run(AssetFilter filter, Pageable pageable, String sort, boolean descending,
                                                    boolean emptyWhenOutOfReach) {
        AssetFilter f = filter == null ? AssetFilter.none() : filter;
        AssetSearchSql.Context context;
        try {
            context = context(f);
        } catch (ApiError e) {
            if (!emptyWhenOutOfReach || e.getStatus() != HttpStatus.NOT_FOUND) throw e;
            return new PagedResult<>(List.of(), pageable.getPageNumber(), pageable.getPageSize(), 0, 0);
        }
        AssetSearchSql.Query query = AssetSearchSql.build(f, context, sort, descending);
        QueryBuilder<?> sql = cs.sql(query.sql());
        query.params().forEach(sql::param);
        PagedResult<UUID> ids = Pagination.nativePage(sql, pageable, row -> (UUID) row.get(0));
        if (ids.pageResult().isEmpty()) return Pagination.withContent(ids, List.of());
        Map<UUID, Asset> byId = new HashMap<>();
        Asset.query(cs.getEm()).whereIn(Asset._id, ids.pageResult()).list().forEach(a -> byId.put(a.getId(), a));
        List<Asset> ordered = ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).toList();
        return Pagination.withContent(ids, assets.views(ordered));
    }

    /**
     * Checks a filter as a search would (fields of the sector, value shapes, ranges, sort) without running it, and
     * that what it names exists and is within reach; for saved views.
     */
    public void check(AssetFilter filter, String sort) {
        AssetFilter f = filter == null ? AssetFilter.none() : filter;
        AssetSearchSql.build(f, context(f), sort, false);
    }

    /** The sort keys, and {@code relevance} (how well an asset matches the text searched for, the default with {@code q}). */
    public static Set<String> sorts() {
        Set<String> out = new TreeSet<>(AssetSearchSql.SORTS.keySet());
        out.add(AssetSearchSql.RELEVANCE);
        return out;
    }

    private static List<String> options(String json) {
        try {
            return json == null ? List.of() : List.of(JSON.readValue(json, String[].class));
        } catch (tools.jackson.core.JacksonException e) {
            return List.of();
        }
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** Resolves reach and the subtrees asked for; 404 for anything out of reach or unknown. */
    private AssetSearchSql.Context context(AssetFilter f) {
        UUID org = CurrentUser.organisationId();
        BranchScope scope = access.scope();
        List<UUID> reachable = scope.all() ? null : branches.reachableIds(scope);
        SectorScope sectors = access.sectorScope();
        List<String> reachableSectors = sectors.all() ? null : sectors.filter(sectors.codes());
        // a sector out of reach does not exist for this member (404 SECTOR_NOT_FOUND), nor do its fields
        if (f.sector() != null && !f.sector().isBlank()) access.requireSector(f.sector().strip().toUpperCase(Locale.ROOT));

        String branchPath = null;
        if (f.branchId() != null) {
            Branch b = cs.findById(Branch.class, f.branchId()).filter(x -> x.getDeletedAt() == null).orElse(null);
            if (b == null || !scope.reaches(b.getPath())) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found with id: " + f.branchId(), "BRANCH_NOT_FOUND");
            }
            branchPath = b.getPath();
        }

        String categoryPath = null, categorySector = null;
        if (f.categoryId() != null) {
            AssetCategory c = cs.findById(AssetCategory.class, f.categoryId())
                    .filter(x -> x.getDeletedAt() == null && sectors.reaches(x.getSectorCode()))
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Category not found with id: " + f.categoryId(), "CATEGORY_NOT_FOUND"));
            categoryPath = c.getPath();
            categorySector = c.getSectorCode();
        }

        UUID locationBranch = null;
        String locationPath = null;
        if (f.locationId() != null) {
            LocationService.LocationRef l = locations.requireReachable(f.locationId());
            locationBranch = l.branchId();
            locationPath = l.path();
        }

        Map<String, AssetSearchSql.Field> fields = null;
        String sector = f.sector() == null || f.sector().isBlank() ? categorySector : f.sector().strip().toUpperCase(Locale.ROOT);
        if (f.attributes() != null && !f.attributes().isEmpty() && sector != null) {
            fields = new HashMap<>();
            for (FieldDefinition d : FieldDefinition.query(cs.getEm()).where(FieldDefinition._sectorCode, sector)
                    .andWhereIsNull(FieldDefinition._deletedAt).list()) {
                fields.put(d.getKey(), new AssetSearchSql.Field(d.getType(), options(d.getOptions())));
            }
        }
        return new AssetSearchSql.Context(org, reachable, reachableSectors, branchPath, categoryPath, categorySector, locationBranch,
                locationPath, fields);
    }
}
