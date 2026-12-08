package com.pointregister.telecom.application;

import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.telecom.domain.RackMount;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Rack positions (RACK_POSITIONS): the racks in reach (assets of the pack's Racks category) with how full they are, a
 * rack's elevation (what is mounted at which units, on which face, and the free runs), and mounting, moving and taking
 * out equipment. A mounted item takes the rack's location. Answers 404 FEATURE_NOT_ENABLED to an organisation whose
 * sectors do not include it.
 */
@Service
@Transactional(readOnly = true)
public class RackService {
    static final String FEATURE = "RACK_POSITIONS";
    static final String HOLD_KIND = "RACK_MOUNT";
    private static final String RACKS = "RACKS";

    private final CrudService cs;
    private final TelecomScope scope;
    private final AssetLedger ledger;

    public RackService(CrudService cs, TelecomScope scope, AssetLedger ledger) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
    }

    // ---- views and requests

    /** A rack: its height (42 U when not recorded), what is mounted, the units taken on each face and how full it is. */
    public record RackLine(UUID rackId, String code, String name, UUID branchId, String branchName, UUID locationId, String locationName,
                           String siteId, int height, boolean heightRecorded, int mounted, int usedFront, int usedRear, BigDecimal percentFull) {
    }

    /** An item in a rack; {@code elsewhere}: the asset is now in another branch or room than the rack; {@code outOfRange}: above the rack's height. */
    public record MountView(UUID id, UUID rackId, UUID assetId, String assetCode, String assetName, String category, int unitFrom, int unitTo,
                            int units, TelecomRules.Face face, OffsetDateTime mountedAt, String note, Asset.Status assetStatus, boolean elsewhere,
                            boolean outOfRange, long version) {
    }

    public record Gap(TelecomRules.Face face, int from, int to) {
    }

    public record Elevation(RackLine rack, List<MountView> mounts, List<Gap> free) {
    }

    /** {@code units}: the item's height (its Height in U field, else 1); {@code face}: FRONT when not given. */
    public record MountIn(UUID assetId, Integer unit, Integer units, TelecomRules.Face face, String note) {
    }

    /** To another position, face or rack (of the same branch); what is not given stays. */
    public record MoveIn(Long version, UUID rackId, Integer unit, TelecomRules.Face face) {
    }

    public record RemoveIn(Long version, String note) {
    }

    /** An item where the new one would go. */
    public record Clash(UUID mountId, String assetCode, int unitFrom, int unitTo, TelecomRules.Face face) {
    }

    // ---- reading

    /** {@code GET /telecom/racks}: the racks in reach, by code; by branch, sector switcher and a search (code, name, site id). */
    public List<RackLine> racks(UUID branchId, String sector, String q) {
        scope.require(FEATURE, "Rack positions");
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql("""
                SELECT a.id AS id, a.code AS code, a.name AS name, a.branch_id AS branch, b.name AS branch_name, a.location_id AS location,
                       l.name AS location_name, a.attributes ->> 'site_id' AS site, a.attributes ->> 'rack_units_tall' AS height
                FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN location l ON l.id = a.location_id
                WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')
                  AND a.category_id IN\s""" + TelecomScope.category(RACKS) + where
                + (like == null ? "" : " AND (lower(a.code) LIKE :q OR lower(a.name) LIKE :q OR lower(coalesce(a.attributes ->> 'site_id', '')) LIKE :q)")
                + " ORDER BY a.code").param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (like != null) query.param("q", like);
        record Row(UUID id, String code, String name, UUID branch, String branchName, UUID location, String locationName, String site, String height) {
        }
        List<Row> rows = query.list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4), (UUID) r.get(5),
                r.getString(6), r.getString(7), r.getString(8)));
        if (rows.isEmpty()) return List.of();
        Map<UUID, List<TelecomRules.Slot>> slots = new HashMap<>();
        for (RackMount m : RackMount.query(cs.getEm()).whereIn(RackMount._rackId, rows.stream().map(Row::id).toList())
                .andWhereIsNull(RackMount._removedAt).andWhereIsNull(RackMount._deletedAt).list()) {
            slots.computeIfAbsent(m.getRackId(), k -> new ArrayList<>()).add(slot(m));
        }
        return rows.stream().map(r -> line(r.id(), r.code(), r.name(), r.branch(), r.branchName(), r.location(), r.locationName(), r.site(), r.height(),
                slots.getOrDefault(r.id(), List.of()))).toList();
    }

    /** {@code GET /telecom/racks/{id}}: the rack's elevation. 404 {@code RACK_NOT_FOUND}. */
    public Elevation rack(UUID id) {
        scope.require(FEATURE, "Rack positions");
        AssetLedger.AssetRef rack = rackRef(id);
        return elevation(rack);
    }

    /** An asset that can go in the rack: in its branch, on the register, not a rack and not mounted anywhere. */
    public record Candidate(UUID assetId, String code, String name, String category, Integer units, String locationName) {
    }

    /**
     * {@code GET /telecom/racks/{id}/candidates}: assets in reach that can be mounted in this rack (its branch, on the
     * register, not a rack, not already mounted), by code; {@code q}: code, name or serial number; at most 50.
     * 404 {@code RACK_NOT_FOUND}.
     */
    public List<Candidate> candidates(UUID rackId, String q) {
        scope.require(FEATURE, "Rack positions");
        AssetLedger.AssetRef rack = rackRef(rackId);
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(null, null, p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql("""
                SELECT a.id AS id, a.code AS code, a.name AS name, c.name AS category, a.attributes ->> 'rack_units_tall' AS height, l.name AS location_name
                FROM asset a JOIN asset_category c ON c.id = a.category_id LEFT JOIN location l ON l.id = a.location_id
                WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')
                  AND a.branch_id = :branch AND a.id <> :rack
                  AND a.category_id NOT IN\s""" + TelecomScope.category(RACKS) + """

                  AND NOT EXISTS (SELECT 1 FROM rack_mount m WHERE m.asset_id = a.id AND m.removed_at IS NULL AND m.deleted_at IS NULL)""" + where
                + (like == null ? "" : " AND (lower(a.code) LIKE :q OR lower(a.name) LIKE :q OR lower(coalesce(a.attributes ->> 'serial_number', '')) LIKE :q)")
                + " ORDER BY a.code LIMIT 50")
                .param("org", CurrentUser.organisationId()).param("branch", rack.branchId()).param("rack", rack.id());
        p.forEach(query::param);
        if (like != null) query.param("q", like);
        return query.list(r -> new Candidate((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), TelecomRules.units(r.getString(4)),
                r.getString(5)));
    }

    // ---- writing

    /**
     * {@code POST /telecom/racks/{id}/mounts}: an asset of the rack's branch mounted at a unit; it takes the rack's
     * location. 400 {@code ASSET_REQUIRED}, {@code POSITION_INVALID}, {@code MOUNT_SELF}, {@code RACK_IN_RACK},
     * {@code TEXT_TOO_LONG}; 404 {@code RACK_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code RACK_NOT_AVAILABLE},
     * {@code ASSET_NOT_AVAILABLE}, {@code BRANCH_MISMATCH}, {@code ALREADY_MOUNTED}, {@code POSITION_TAKEN},
     * {@code ASSET_HELD}.
     */
    @Transactional
    public Elevation mount(UUID rackId, MountIn in) {
        scope.require(FEATURE, "Rack positions");
        AssetLedger.AssetRef rack = rackRef(rackId);
        if (in == null || in.assetId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the asset to mount.", "ASSET_REQUIRED");
        if (in.unit() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the lowest unit it takes.", "POSITION_INVALID");
        if (in.assetId().equals(rack.id())) throw new ApiError(HttpStatus.BAD_REQUEST, "A rack cannot be mounted in itself.", "MOUNT_SELF");
        String note = TelecomRules.text(in.note(), 500, "TEXT_TOO_LONG");
        AssetLedger.AssetRef asset = ledger.reachable(in.assetId());
        // the rack first, then the asset: mounts into one rack queue on the rack's row
        rack = ledger.lockCurrent(rack.id());
        requireOnRegister(rack, "RACK_NOT_AVAILABLE");
        asset = ledger.lockCurrent(asset.id());
        requireOnRegister(asset, "ASSET_NOT_AVAILABLE");
        if (scope.inCategory(asset.id(), RACKS)) throw new ApiError(HttpStatus.BAD_REQUEST, "A rack cannot be mounted in another rack.", "RACK_IN_RACK");
        if (!asset.branchId().equals(rack.branchId())) {
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " is in another branch: move it to the rack's branch first.", "BRANCH_MISMATCH");
        }
        RackMount open = openMountOf(asset.id());
        if (open != null) {
            AssetLedger.AssetRef where = ledger.find(open.getRackId());
            String rackName = scope.reaches(where.branchId(), where.sectorCode()) ? label(where) : "another rack";
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " is mounted in " + rackName + " at U" + open.getUnitFrom() + ": move it instead.",
                    "ALREADY_MOUNTED", Map.of("mountId", open.getId(), "rackId", open.getRackId()));
        }
        int units = in.units() != null ? in.units() : Optional.ofNullable(TelecomRules.units(scope.attribute(asset.id(), "rack_units_tall"))).orElse(1);
        TelecomRules.Face face = in.face() == null ? TelecomRules.Face.FRONT : in.face();
        TelecomRules.requireFits(in.unit(), units, height(rack.id()));
        requireFree(rack.id(), in.unit(), units, face, null);
        ledger.requireFree(List.of(asset.id()), AssetHold.Purpose.MOVE, null, null);
        RackMount m = new RackMount();
        m.setId(JavaUtils.genId());
        m.setOrganisationId(CurrentUser.organisationId());
        m.setRackId(rack.id());
        m.setAssetId(asset.id());
        m.setUnitFrom(in.unit());
        m.setUnits(units);
        m.setFace(RackMount.Face.valueOf(face.name()));
        m.setMountedAt(AppTime.now());
        m.setNote(note);
        cs.save(m);
        cs.flush();
        takeRackLocation(asset, rack, m);
        return elevation(rack);
    }

    /**
     * {@code POST /telecom/mounts/{id}/move}: to another unit or face, or another rack of the same branch. 400
     * {@code VERSION_REQUIRED}, {@code POSITION_INVALID}, {@code MOUNT_SELF}; 404 {@code MOUNT_NOT_FOUND}, {@code RACK_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}, {@code MOUNT_REMOVED}, {@code RACK_NOT_AVAILABLE}, {@code BRANCH_MISMATCH},
     * {@code POSITION_TAKEN}, {@code ASSET_HELD} (to another rack).
     */
    @Transactional
    public Elevation move(UUID mountId, MoveIn in) {
        scope.require(FEATURE, "Rack positions");
        RackMount m = mountEntity(mountId);
        // the rack it is in now, even if no longer of the Racks category: its items can still be moved out
        AssetLedger.AssetRef from = ledger.find(m.getRackId());
        AssetLedger.AssetRef to = in == null || in.rackId() == null || in.rackId().equals(from.id()) ? from : rackRef(in.rackId());
        requireVersion(in == null ? null : in.version(), m);
        if (to.id().equals(m.getAssetId())) throw new ApiError(HttpStatus.BAD_REQUEST, "An item cannot be moved into itself.", "MOUNT_SELF");
        // both racks locked in a stable order
        List<UUID> racks = new ArrayList<>(new TreeSet<>(List.of(from.id(), to.id())));
        for (UUID r : racks) ledger.lockCurrent(r);
        cs.getEm().refresh(m, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        requireVersion(in.version(), m);
        if (m.getRemovedAt() != null) throw new ApiError(HttpStatus.CONFLICT, "This item has been taken out of the rack.", "MOUNT_REMOVED");
        to = ledger.lockCurrent(to.id());
        requireOnRegister(to, "RACK_NOT_AVAILABLE");
        AssetLedger.AssetRef asset = ledger.lockCurrent(m.getAssetId());
        if (!asset.branchId().equals(to.branchId())) {
            throw new ApiError(HttpStatus.CONFLICT, label(asset) + " is in another branch than that rack.", "BRANCH_MISMATCH");
        }
        int unit = in.unit() == null ? m.getUnitFrom() : in.unit();
        TelecomRules.Face face = in.face() == null ? TelecomRules.Face.valueOf(m.getFace().name()) : in.face();
        TelecomRules.requireFits(unit, m.getUnits(), height(to.id()));
        requireFree(to.id(), unit, m.getUnits(), face, m.getId());
        boolean otherRack = !to.id().equals(m.getRackId());
        if (otherRack) ledger.requireFree(List.of(asset.id()), AssetHold.Purpose.MOVE, HOLD_KIND, m.getId());
        m.setRackId(to.id());
        m.setUnitFrom(unit);
        m.setFace(RackMount.Face.valueOf(face.name()));
        cs.save(m);
        cs.flush();
        if (otherRack) takeRackLocation(asset, to, m);
        return elevation(to);
    }

    /** {@code POST /telecom/mounts/{id}/remove}: taken out of the rack (it stays where it is). 404 {@code MOUNT_NOT_FOUND}; 409 {@code MOUNT_REMOVED}. */
    @Transactional
    public Elevation remove(UUID mountId, RemoveIn in) {
        scope.require(FEATURE, "Rack positions");
        RackMount m = mountEntity(mountId);
        AssetLedger.AssetRef rack = ledger.find(m.getRackId());
        requireVersion(in == null ? null : in.version(), m);
        String note = TelecomRules.text(in.note(), 500, "TEXT_TOO_LONG");
        ledger.lockCurrent(rack.id());
        cs.getEm().refresh(m, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        requireVersion(in.version(), m);
        if (m.getRemovedAt() != null) throw new ApiError(HttpStatus.CONFLICT, "This item has been taken out of the rack.", "MOUNT_REMOVED");
        m.setRemovedAt(AppTime.now());
        if (note != null) m.setNote(m.getNote() == null ? note : cut(m.getNote() + " | " + note, 500));
        cs.save(m);
        cs.flush();
        return elevation(rack);
    }

    // ---- helpers

    private Elevation elevation(AssetLedger.AssetRef rack) {
        List<RackMount> mounts = RackMount.query(cs.getEm()).where(RackMount._rackId, rack.id()).andWhereIsNull(RackMount._removedAt)
                .andWhereIsNull(RackMount._deletedAt).orderByDesc(RackMount._unitFrom).list();
        record Info(String code, String name, String category, Asset.Status status, UUID branch, String sector, UUID location) {
        }
        Map<UUID, Info> info = new HashMap<>();
        if (!mounts.isEmpty()) {
            cs.sql("""
                            SELECT a.id, a.code, a.name, c.name, a.status, a.branch_id, a.sector_code, a.location_id FROM asset a
                            LEFT JOIN asset_category c ON c.id = a.category_id WHERE a.id IN (:ids)""")
                    .param("ids", mounts.stream().map(RackMount::getAssetId).toList())
                    .list(r -> info.put((UUID) r.get(0), new Info(r.getString(1), r.getString(2), r.getString(3), Asset.Status.valueOf(r.getString(4)),
                            (UUID) r.get(5), r.getString(6), (UUID) r.get(7))));
        }
        int height = height(rack.id());
        List<TelecomRules.Slot> slots = mounts.stream().map(RackService::slot).toList();
        List<MountView> views = new ArrayList<>();
        for (RackMount m : mounts) {
            Info a = info.get(m.getAssetId());
            if (a == null) continue;
            // what is out of the viewer's reach shows as a taken position, not as the asset
            boolean visible = scope.reaches(a.branch(), a.sector());
            views.add(new MountView(m.getId(), m.getRackId(), visible ? m.getAssetId() : null, visible ? a.code() : null,
                    visible ? a.name() : "Out of your reach", visible ? a.category() : null, m.getUnitFrom(), m.getUnitFrom() + m.getUnits() - 1,
                    m.getUnits(), TelecomRules.Face.valueOf(m.getFace().name()), m.getMountedAt(), visible ? m.getNote() : null,
                    visible ? a.status() : null, !a.branch().equals(rack.branchId())
                            || (rack.locationId() != null && !rack.locationId().equals(a.location())), m.getUnitFrom() + m.getUnits() - 1 > height, m.getVersion()));
        }
        List<Gap> free = new ArrayList<>();
        for (TelecomRules.Face f : List.of(TelecomRules.Face.FRONT, TelecomRules.Face.REAR)) {
            for (int[] g : TelecomRules.freeRuns(slots, f, height)) free.add(new Gap(f, g[0], g[1]));
        }
        Object[] place = cs.sql("""
                        SELECT b.name, l.name, a.attributes ->> 'site_id', a.attributes ->> 'rack_units_tall' FROM asset a JOIN branch b ON b.id = a.branch_id
                        LEFT JOIN location l ON l.id = a.location_id WHERE a.id = :id""")
                .param("id", rack.id()).list(r -> new Object[]{r.getString(0), r.getString(1), r.getString(2), r.getString(3)}).getFirst();
        RackLine line = line(rack.id(), rack.code(), rack.name(), rack.branchId(), (String) place[0], rack.locationId(), (String) place[1],
                (String) place[2], (String) place[3], slots);
        return new Elevation(line, views, free);
    }

    private static RackLine line(UUID id, String code, String name, UUID branch, String branchName, UUID location, String locationName, String site,
                                 String heightText, List<TelecomRules.Slot> slots) {
        Integer recorded = TelecomRules.units(heightText);
        int height = recorded == null ? TelecomRules.DEFAULT_RACK_HEIGHT : recorded;
        return new RackLine(id, code, name, branch, branchName, location, locationName, site, height, recorded != null, slots.size(),
                TelecomRules.used(slots, TelecomRules.Face.FRONT, height), TelecomRules.used(slots, TelecomRules.Face.REAR, height),
                TelecomRules.percentFull(slots, height));
    }

    private static TelecomRules.Slot slot(RackMount m) {
        return new TelecomRules.Slot(m.getId(), m.getUnitFrom(), m.getUnits(), TelecomRules.Face.valueOf(m.getFace().name()));
    }

    private int height(UUID rackId) {
        Integer h = TelecomRules.units(scope.attribute(rackId, "rack_units_tall"));
        return h == null ? TelecomRules.DEFAULT_RACK_HEIGHT : h;
    }

    /** 409 {@code POSITION_TAKEN} with the items in the way. */
    private void requireFree(UUID rackId, int unit, int units, TelecomRules.Face face, UUID except) {
        List<RackMount> open = RackMount.query(cs.getEm()).where(RackMount._rackId, rackId).andWhereIsNull(RackMount._removedAt)
                .andWhereIsNull(RackMount._deletedAt).list();
        List<TelecomRules.Slot> clash = TelecomRules.overlaps(open.stream().map(RackService::slot).toList(), unit, units, face,
                except == null ? new UUID(0, 0) : except);
        if (clash.isEmpty()) return;
        Map<UUID, UUID> assetOf = new HashMap<>();
        open.forEach(m -> assetOf.put(m.getId(), m.getAssetId()));
        List<Clash> data = clash.stream().map(s -> {
            AssetLedger.AssetRef a = ledger.find(assetOf.get(s.id()));
            boolean visible = scope.reaches(a.branchId(), a.sectorCode());
            return new Clash(s.id(), visible ? a.code() : null, s.from(), s.to(), s.face());
        }).toList();
        throw new ApiError(HttpStatus.CONFLICT, "U" + data.getFirst().unitFrom() + (data.getFirst().unitTo() > data.getFirst().unitFrom()
                ? "-U" + data.getFirst().unitTo() : "") + " is taken" + (data.getFirst().assetCode() == null ? "" : " by " + data.getFirst().assetCode()) + ".",
                "POSITION_TAKEN", Map.of("clashes", data));
    }

    /** The mounted asset takes the rack's location (when the rack has one and the asset is elsewhere in the branch). */
    private void takeRackLocation(AssetLedger.AssetRef asset, AssetLedger.AssetRef rack, RackMount m) {
        if (rack.locationId() == null || rack.locationId().equals(asset.locationId())) return;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rackId", rack.id().toString());
        data.put("rackCode", rack.code());
        data.put("unit", m.getUnitFrom());
        data.put("reason", "Mounted in rack " + rack.code());
        ledger.apply(asset.id(), AssetEventType.MOVED, AssetLedger.Change.none().withPlace(null, rack.locationId()), data);
    }

    private RackMount openMountOf(UUID assetId) {
        return RackMount.query(cs.getEm()).where(RackMount._assetId, assetId).andWhereIsNull(RackMount._removedAt)
                .andWhereIsNull(RackMount._deletedAt).list().stream().findFirst().orElse(null);
    }

    /** The rack, in reach and of the Racks category; 404 {@code RACK_NOT_FOUND} otherwise. */
    private AssetLedger.AssetRef rackRef(UUID id) {
        AssetLedger.AssetRef r;
        try {
            r = ledger.reachable(id);
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Rack not found", "RACK_NOT_FOUND");
        }
        if (!scope.inCategory(r.id(), RACKS)) throw new ApiError(HttpStatus.NOT_FOUND, "Rack not found", "RACK_NOT_FOUND");
        return r;
    }

    /** The mount, its rack and its asset in reach; 404 {@code MOUNT_NOT_FOUND} otherwise. */
    private RackMount mountEntity(UUID id) {
        RackMount m = cs.findById(RackMount.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (m == null) throw new ApiError(HttpStatus.NOT_FOUND, "Mount not found", "MOUNT_NOT_FOUND");
        try {
            ledger.reachable(m.getRackId());
            ledger.reachable(m.getAssetId());
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Mount not found", "MOUNT_NOT_FOUND");
        }
        return m;
    }

    private static void requireVersion(Long version, RackMount m) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != m.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    private static void requireOnRegister(AssetLedger.AssetRef a, String code) {
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT || a.status() == Asset.Status.MISSING) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is " + a.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".", code);
        }
    }

    private static String label(AssetLedger.AssetRef a) {
        return a.code() == null ? a.name() : a.code();
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * A mounted asset is not moved, sent away or disposed of until it is taken out of its rack; a rack with equipment
     * in it neither.
     */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;

        Hold(CrudService cs) {
            this.cs = cs;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            // a status change (under repair, in store) is not blocked: the item may stay in its rack meanwhile (a form edit that
            // moves it elsewhere shows on the elevation as elsewhere); a stock-take's relocation is
            if (assetIds.isEmpty() || (purpose != Purpose.MOVE && purpose != Purpose.DISPOSE && purpose != Purpose.ADJUST)) return List.of();
            List<UUID> ids = List.copyOf(assetIds);
            List<Held> out = new ArrayList<>(cs.sql("""
                            SELECT m.asset_id, m.id, r.code, m.unit_from FROM rack_mount m JOIN asset r ON r.id = m.rack_id
                            WHERE m.asset_id IN (:ids) AND m.removed_at IS NULL AND m.deleted_at IS NULL""")
                    .param("ids", ids)
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, (UUID) r.get(1), r.getString(2),
                            "It is mounted in rack " + r.getString(2) + " at U" + r.get(3) + ": take it out of the rack first.")));
            out.addAll(cs.sql("""
                            SELECT m.rack_id, min(m.id::text), r.code, count(*) FROM rack_mount m JOIN asset r ON r.id = m.rack_id
                            WHERE m.rack_id IN (:ids) AND m.removed_at IS NULL AND m.deleted_at IS NULL GROUP BY m.rack_id, r.code""")
                    .param("ids", ids)
                    .list(r -> new Held((UUID) r.get(0), HOLD_KIND, UUID.fromString(r.getString(1)), r.getString(2),
                            "Rack " + r.getString(2) + " has " + r.get(3) + " item(s) in it: take them out first.")));
            return out;
        }
    }
}
