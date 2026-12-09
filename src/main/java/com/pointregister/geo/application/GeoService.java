package com.pointregister.geo.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.geo.domain.AssetPosition;
import com.pointregister.geo.domain.MapFeature;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The map view (Phase 9 shared block): branches and locations at their points, assets at their last known position,
 * and drawn features (land parcels, sites, towers, outlets, zones), within the caller's reach and the branch and
 * sector switchers, for the viewport asked. Each layer is capped; the answer says which layers were cut.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class GeoService {
    static final int LAYER_CAP = 5000;
    static final Set<String> LAYERS = Set.of("branches", "locations", "assets", "features");

    private final com.pointregister.catalogue.application.SectorFeatures features;
    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;

    public GeoService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger,
            com.pointregister.catalogue.application.SectorFeatures features) {
        this.features = features;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
    }

    public record PositionIn(BigDecimal lat, BigDecimal lng, BigDecimal accuracyM) {
    }

    public record PositionView(UUID assetId, BigDecimal lat, BigDecimal lng, BigDecimal accuracyM, AssetPosition.Source source,
                               OffsetDateTime recordedAt, UUID recordedByMembershipId) {
    }

    /** Only the values sent change; {@code version} is the one read (an update). */
    public record FeatureIn(Long version, MapFeature.Kind kind, String name, String reference, UUID branchId, String sectorCode, UUID assetId,
                            UUID locationId, JsonNode geometry, String note, Boolean clearAsset, Boolean clearLocation) {
    }

    public record FeatureView(UUID id, MapFeature.Kind kind, String name, String reference, UUID branchId, String sectorCode, UUID assetId,
                              UUID locationId, JsonNode geometry, BigDecimal centreLat, BigDecimal centreLng, BigDecimal areaM2, String note,
                              OffsetDateTime createdAt, String createdBy, long version) {
    }

    /** A GeoJSON FeatureCollection, and the layers cut at {@link #LAYER_CAP}. */
    public record MapView(String type, List<Map<String, Object>> features, List<String> truncated) {
    }

    // ---- asset positions

    /** {@code PUT /assets/{id}/position}: where the asset is now (set by hand). 404 {@code ASSET_NOT_FOUND}; 400 {@code POSITION_INVALID}. */
    @Transactional
    public PositionView setPosition(UUID assetId, PositionIn in) {
        requireFeature();
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        GeoRules.Point p = GeoRules.point(in == null ? null : in.lat(), in == null ? null : in.lng());
        return view(record(a.id(), p, GeoRules.accuracy(in.accuracyM()), AssetPosition.Source.MANUAL));
    }

    /**
     * Records where an asset was seen (a scan with the phone's position, an import), in the caller's transaction; the
     * asset was checked by the caller.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void seen(UUID assetId, BigDecimal lat, BigDecimal lng, BigDecimal accuracyM, AssetPosition.Source source) {
        record(assetId, GeoRules.point(lat, lng), GeoRules.accuracy(accuracyM), source, null);
    }

    /**
     * As above, seen at {@code seenAt} (a scan recorded offline; null or ahead of now: now). A position recorded later
     * than that (set by hand meanwhile, or a newer scan) stays.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void seen(UUID assetId, BigDecimal lat, BigDecimal lng, BigDecimal accuracyM, AssetPosition.Source source, OffsetDateTime seenAt) {
        record(assetId, GeoRules.point(lat, lng), GeoRules.accuracy(accuracyM), source, seenAt);
    }

    /** {@code GET /assets/{id}/position}: null when it has none. 404 {@code ASSET_NOT_FOUND}. */
    public PositionView position(UUID assetId) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        AssetPosition p = find(a.id());
        return p == null ? null : view(p);
    }

    /** {@code DELETE /assets/{id}/position}. 404 {@code ASSET_NOT_FOUND}. */
    @Transactional
    public void clearPosition(UUID assetId) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        AssetPosition p = find(a.id());
        if (p != null) {
            p.setDeletedAt(AppTime.now());
            cs.save(p);
            cs.flush();
        }
    }

    private AssetPosition record(UUID assetId, GeoRules.Point p, BigDecimal accuracy, AssetPosition.Source source) {
        return record(assetId, p, accuracy, source, null);
    }

    /** {@code seenAt} null: now, always recorded. Otherwise recorded only over an older position (or a cleared one). */
    private AssetPosition record(UUID assetId, GeoRules.Point p, BigDecimal accuracy, AssetPosition.Source source, OffsetDateTime seenAt) {
        OffsetDateTime at = seenAt != null && seenAt.isBefore(AppTime.now()) ? seenAt : AppTime.now();
        // one row per asset, written in one statement: two first positions at once do not collide on the unique key
        cs.sql("""
                        INSERT INTO asset_position (id, organisation_id, asset_id, lat, lng, accuracy_m, source, recorded_at, recorded_by_membership_id,
                                                    created_at, created_by)
                        VALUES (:id, :org, :asset, :lat, :lng, :accuracy, :source, :at, :by, now(), :createdBy)
                        ON CONFLICT (organisation_id, asset_id) DO UPDATE SET lat = EXCLUDED.lat, lng = EXCLUDED.lng, accuracy_m = EXCLUDED.accuracy_m,
                            source = EXCLUDED.source, recorded_at = EXCLUDED.recorded_at, recorded_by_membership_id = EXCLUDED.recorded_by_membership_id,
                            deleted_at = NULL, updated_at = now(), updated_by = EXCLUDED.created_by, version = asset_position.version + 1
                        WHERE NOT :onlyNewer OR asset_position.deleted_at IS NOT NULL OR asset_position.recorded_at <= EXCLUDED.recorded_at""")
                .param("onlyNewer", seenAt != null)
                .param("id", JavaUtils.genId()).param("org", CurrentUser.organisationId()).param("asset", assetId).param("lat", p.lat())
                .param("lng", p.lng()).param("accuracy", accuracy).param("source", source.name()).param("at", at)
                .param("by", com.pointregister.utils.RequestContext.find().map(com.pointregister.utils.RequestContext::membershipId).orElse(null))
                .param("createdBy", com.pointregister.config.Auditor.current())
                .update();
        AssetPosition pos = AssetPosition.query(cs.getEm()).where(AssetPosition._assetId, assetId).execute();
        cs.getEm().refresh(pos);
        return pos;
    }

    private AssetPosition find(UUID assetId) {
        return AssetPosition.query(cs.getEm()).where(AssetPosition._assetId, assetId).andWhereIsNull(AssetPosition._deletedAt).execute();
    }

    private static PositionView view(AssetPosition p) {
        return new PositionView(p.getAssetId(), p.getLat(), p.getLng(), p.getAccuracyM(), p.getSource(), p.getRecordedAt(), p.getRecordedByMembershipId());
    }

    // ---- features

    /** {@code GET /map/features}: features in reach, in the viewport, of a kind; by name. */
    public List<FeatureView> features(String bbox, MapFeature.Kind kind, UUID branchId, String sector) {
        requireFeature();
        GeoRules.Box box = GeoRules.box(bbox);
        Scope s = scope(branchId, sector, "f.branch_id", "f.sector_code", true);
        StringBuilder sql = new StringBuilder("SELECT f.id FROM map_feature f WHERE f.deleted_at IS NULL AND ").append(s.where());
        Map<String, Object> p = new HashMap<>(s.params());
        if (kind != null) {
            sql.append(" AND f.kind = :kind");
            p.put("kind", kind.name());
        }
        overlap(sql, p, box);
        sql.append(" ORDER BY f.name, f.id LIMIT ").append(LAYER_CAP);
        List<UUID> ids = cs.sql(sql.toString()).params(p).list(r -> (UUID) r.get(0));
        if (ids.isEmpty()) return List.of();
        Map<UUID, MapFeature> byId = new HashMap<>();
        MapFeature.query(cs.getEm()).whereIn(MapFeature._id, ids).list().forEach(f -> byId.put(f.getId(), f));
        return ids.stream().map(byId::get).filter(Objects::nonNull).map(GeoService::view).toList();
    }

    /** One feature in reach (404 {@code FEATURE_NOT_FOUND}). */
    public FeatureView feature(UUID id) {
        return view(featureEntity(id));
    }

    /**
     * {@code POST /map/features}. 400 {@code KIND_REQUIRED}, {@code NAME_REQUIRED}, {@code TEXT_TOO_LONG},
     * {@code GEOMETRY_INVALID}, {@code BRANCH_REQUIRED}; 404 {@code BRANCH_NOT_FOUND}, {@code SECTOR_NOT_FOUND},
     * {@code ASSET_NOT_FOUND}, {@code LOCATION_NOT_FOUND}.
     */
    @Transactional
    public FeatureView create(FeatureIn in) {
        requireFeature();
        if (in == null || in.kind() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose what the feature is.", "KIND_REQUIRED");
        if (in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch it belongs to.", "BRANCH_REQUIRED");
        MapFeature f = new MapFeature();
        f.setId(JavaUtils.genId());
        f.setOrganisationId(CurrentUser.organisationId());
        f.setKind(in.kind());
        f.setName(name(in.name()));
        apply(f, in, true);
        cs.save(f);
        cs.flush();
        return view(f);
    }

    /** {@code PATCH /map/features/{id}}: the checks of {@link #create}; 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public FeatureView update(UUID id, FeatureIn in) {
        MapFeature f = featureEntity(id);
        cs.getEm().refresh(f, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.version() != f.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This feature was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (in.kind() != null) f.setKind(in.kind());
        if (in.name() != null) f.setName(name(in.name()));
        apply(f, in, false);
        cs.save(f);
        cs.flush();
        return view(f);
    }

    /** {@code DELETE /map/features/{id}}. 404 {@code FEATURE_NOT_FOUND}. */
    @Transactional
    public void delete(UUID id) {
        MapFeature f = featureEntity(id);
        f.setDeletedAt(AppTime.now());
        cs.save(f);
        cs.flush();
    }

    private void apply(MapFeature f, FeatureIn in, boolean creating) {
        if (in.branchId() != null) f.setBranchId(branches.getReachable(in.branchId()).getId());
        if (in.sectorCode() != null) {
            String code = in.sectorCode().isBlank() ? null : in.sectorCode().strip().toUpperCase(Locale.ROOT);
            if (code != null) access.requireSector(code);
            f.setSectorCode(code);
        }
        if (Boolean.TRUE.equals(in.clearAsset())) f.setAssetId(null);
        else if (in.assetId() != null) f.setAssetId(ledger.reachable(in.assetId()).id());
        if (Boolean.TRUE.equals(in.clearLocation())) f.setLocationId(null);
        else if (in.locationId() != null) {
            UUID branch = cs.sql("SELECT branch_id FROM location WHERE id = :id AND deleted_at IS NULL").param("id", in.locationId()).scalar(UUID.class);
            if (branch == null || !reachesBranch(branch)) throw new ApiError(HttpStatus.NOT_FOUND, "Location not found", "LOCATION_NOT_FOUND");
            f.setLocationId(in.locationId());
        }
        if (in.reference() != null) f.setReference(text(in.reference(), 80));
        if (in.note() != null) f.setNote(text(in.note(), 1000));
        if (creating || in.geometry() != null) {
            GeoRules.Shape s = GeoRules.shape(in.geometry());
            f.setGeometry(s.geoJson());
            f.setMinLat(s.box().minLat());
            f.setMinLng(s.box().minLng());
            f.setMaxLat(s.box().maxLat());
            f.setMaxLng(s.box().maxLng());
            f.setCentreLat(s.centre().lat());
            f.setCentreLng(s.centre().lng());
            f.setAreaM2(s.areaM2());
        }
    }

    private MapFeature featureEntity(UUID id) {
        MapFeature f = id == null ? null : MapFeature.query(cs.getEm()).where(MapFeature._id, id).andWhereIsNull(MapFeature._deletedAt).execute();
        if (f == null || !reachesBranch(f.getBranchId()) || f.getSectorCode() != null && !access.sectorScope().reaches(f.getSectorCode())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Feature not found", "FEATURE_NOT_FOUND");
        }
        return f;
    }

    private boolean reachesBranch(UUID branchId) {
        BranchScope s = access.scope();
        return s.all() || branches.reachableIds(s).contains(branchId);
    }

    private static String name(String name) {
        String n = name == null ? null : name.strip();
        if (n == null || n.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Name it.", "NAME_REQUIRED");
        return text(n, 160);
    }

    private static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }

    private static FeatureView view(MapFeature f) {
        return new FeatureView(f.getId(), f.getKind(), f.getName(), f.getReference(), f.getBranchId(), f.getSectorCode(), f.getAssetId(),
                f.getLocationId(), GeoRules.JSON.readTree(f.getGeometry()), f.getCentreLat(), f.getCentreLng(), f.getAreaM2(), f.getNote(),
                f.getCreatedAt(), f.getCreatedBy(), f.getVersion());
    }

    // ---- the map

    /**
     * {@code GET /map?bbox=&layers=&branchId=&sector=}: a GeoJSON FeatureCollection of the layers asked (branches,
     * locations, assets, features; all by default) in the viewport. Each feature's properties say its layer, id and
     * name; assets their code, status and category; features their kind and area. 400 {@code BBOX_INVALID},
     * {@code LAYER_INVALID}.
     */
    public MapView map(String bbox, String layers, UUID branchId, String sector) {
        requireFeature();
        GeoRules.Box box = GeoRules.box(bbox);
        Set<String> wanted = layers(layers);
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> cut = new ArrayList<>();
        if (wanted.contains("branches")) {
            Scope s = scope(branchId, null, "b.id", null, false);
            List<Map<String, Object>> rows = points("""
                    SELECT b.id, b.name, b.code, b.gps_lat, b.gps_lng FROM branch b
                    WHERE b.deleted_at IS NULL AND b.gps_lat IS NOT NULL AND b.gps_lng IS NOT NULL AND\s""" + s.where(), s.params(), box, "b.gps_lat", "b.gps_lng",
                    r -> props("branch", r.get(0), r.getString(1), Map.of("code", Objects.toString(r.getString(2), ""))));
            add(out, cut, "branches", rows);
        }
        if (wanted.contains("locations")) {
            Scope s = scope(branchId, null, "l.branch_id", null, false);
            List<Map<String, Object>> rows = points("""
                    SELECT l.id, l.name, l.branch_id, l.gps_lat, l.gps_lng FROM location l
                    WHERE l.deleted_at IS NULL AND l.gps_lat IS NOT NULL AND l.gps_lng IS NOT NULL AND\s""" + s.where(), s.params(), box, "l.gps_lat", "l.gps_lng",
                    r -> props("location", r.get(0), r.getString(1), Map.of("branchId", String.valueOf(r.get(2)))));
            add(out, cut, "locations", rows);
        }
        if (wanted.contains("assets")) {
            Scope s = scope(branchId, sector, "a.branch_id", "a.sector_code", false);
            List<Map<String, Object>> rows = points("""
                    SELECT a.id, a.name, a.code, p.lat, p.lng, a.status, a.category_id AS category, a.branch_id AS branch
                    FROM asset_position p JOIN asset a ON a.id = p.asset_id
                    WHERE p.deleted_at IS NULL AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND\s"""
                            + s.where(), s.params(), box, "p.lat", "p.lng",
                    r -> props("asset", r.get(0), r.getString(1), Map.of("code", Objects.toString(r.getString(2), ""), "status", r.getString(5),
                            "categoryId", String.valueOf(r.get(6)), "branchId", String.valueOf(r.get(7)))));
            add(out, cut, "assets", rows);
        }
        if (wanted.contains("features")) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (FeatureView f : features(bbox, null, branchId, sector)) {
                Map<String, Object> props = new LinkedHashMap<>();
                props.put("layer", "feature");
                props.put("id", f.id());
                props.put("name", f.name());
                props.put("kind", f.kind());
                if (f.reference() != null) props.put("reference", f.reference());
                if (f.areaM2() != null) props.put("areaM2", f.areaM2());
                if (f.assetId() != null) props.put("assetId", f.assetId());
                Map<String, Object> feature = new LinkedHashMap<>();
                feature.put("type", "Feature");
                feature.put("geometry", f.geometry());
                feature.put("properties", props);
                rows.add(feature);
            }
            add(out, cut, "features", rows);
        }
        return new MapView("FeatureCollection", out, cut);
    }

    static Set<String> layers(String layers) {
        if (layers == null || layers.isBlank()) return LAYERS;
        Set<String> out = new LinkedHashSet<>();
        for (String l : layers.split(",")) {
            String k = l.strip().toLowerCase(Locale.ROOT);
            if (k.isEmpty()) continue;
            if (!LAYERS.contains(k)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Layers are branches, locations, assets and features.", "LAYER_INVALID");
            }
            out.add(k);
        }
        return out.isEmpty() ? LAYERS : out;
    }

    private static void add(List<Map<String, Object>> out, List<String> cut, String layer, List<Map<String, Object>> rows) {
        if (rows.size() >= LAYER_CAP) cut.add(layer);
        out.addAll(rows.subList(0, Math.min(rows.size(), LAYER_CAP)));
    }

    private interface Props {
        Map<String, Object> of(com.pointregister.factory.Row r);
    }

    /** Point rows (id, name, ..., lat at 3, lng at 4) as GeoJSON point features, in the box. */
    private List<Map<String, Object>> points(String sql, Map<String, Object> params, GeoRules.Box box, String latCol, String lngCol, Props props) {
        Map<String, Object> p = new HashMap<>(params);
        StringBuilder q = new StringBuilder(sql);
        if (box != null) {
            q.append(" AND ").append(latCol).append(" BETWEEN :minLat AND :maxLat AND ").append(lngCol).append(" BETWEEN :minLng AND :maxLng");
            p.put("minLat", box.minLat());
            p.put("maxLat", box.maxLat());
            p.put("minLng", box.minLng());
            p.put("maxLng", box.maxLng());
        }
        q.append(" LIMIT ").append(LAYER_CAP);
        return cs.sql(q.toString()).params(p).list(r -> {
            Map<String, Object> feature = new LinkedHashMap<>();
            feature.put("type", "Feature");
            feature.put("geometry", Map.of("type", "Point", "coordinates", List.of(r.get(4), r.get(3))));
            feature.put("properties", props.of(r));
            return feature;
        });
    }

    private static Map<String, Object> props(String layer, Object id, String name, Map<String, String> more) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("layer", layer);
        m.put("id", id);
        m.put("name", name);
        m.putAll(more);
        return m;
    }

    private static void overlap(StringBuilder sql, Map<String, Object> p, GeoRules.Box box) {
        if (box == null) return;
        sql.append(" AND f.max_lat >= :minLat AND f.min_lat <= :maxLat AND f.max_lng >= :minLng AND f.min_lng <= :maxLng");
        p.put("minLat", box.minLat());
        p.put("maxLat", box.maxLat());
        p.put("minLng", box.minLng());
        p.put("maxLng", box.maxLng());
    }

    // ---- reach and the switchers

    record Scope(String where, Map<String, Object> params) {
    }

    /**
     * The condition on a branch column (reach, and the active branch's subtree) and a sector column (the active
     * sector, else the sectors in reach; {@code nullSectorOk}: a row with no sector is everyone's).
     */
    private Scope scope(UUID branchId, String sectorIn, String branchCol, String sectorCol, boolean nullSectorOk) {
        List<String> w = new ArrayList<>();
        Map<String, Object> p = new HashMap<>();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            p.put("reach", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
            w.add(branchCol + " IN (:reach)");
        }
        if (branchId != null) {
            p.put("branchPath", branches.getReachable(branchId).getPath());
            p.put("scopeOrg", CurrentUser.organisationId());
            w.add(branchCol + " IN (SELECT x.id FROM branch x WHERE x.organisation_id = :scopeOrg AND x.path <@ CAST(:branchPath AS ltree))");
        }
        if (sectorCol != null) {
            String sector = sectorIn == null || sectorIn.isBlank() ? null : sectorIn.strip().toUpperCase(Locale.ROOT);
            SectorScope sectors = access.sectorScope();
            String orNull = nullSectorOk ? sectorCol + " IS NULL OR " : "";
            if (sector != null) {
                access.requireSector(sector);
                p.put("sector", sector);
                w.add("(" + orNull + sectorCol + " = :sector)");
            } else if (!sectors.all()) {
                List<String> codes = sectors.filter(sectors.codes());
                p.put("sectors", codes.isEmpty() ? List.of("") : codes);
                w.add("(" + orNull + sectorCol + " IN (:sectors))");
            }
        }
        return new Scope(w.isEmpty() ? "true" : String.join(" AND ", w), p);
    }

    /** 404 {@code FEATURE_NOT_ENABLED} unless the organisation's sectors include MAP (rows already made stay readable). */
    private void requireFeature() {
        if (!features.enabled("MAP")) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (the map).", "FEATURE_NOT_ENABLED");
        }
    }
}
