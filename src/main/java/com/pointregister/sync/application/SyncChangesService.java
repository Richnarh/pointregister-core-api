package com.pointregister.sync.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.catalogue.application.SectorService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.sync.domain.Device;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

/**
 * {@code GET /sync/changes}: what changed since the device's cursor, among what its member may see (branch reach and
 * the active sectors they reach). A row the device may see is an upsert; a row it held and may no longer see (removed,
 * closed, moved out of reach, of a lost branch or sector) is a delete. The server keeps what each device holds
 * ({@code device_sync_item}), so a delete is only ever sent for a row the device had, and nothing out of reach is
 * named. When the member's reach changes, the device first receives deletes for what it lost and, if it gained
 * anything, a cursor back at the start ({@code reset}) to download everything again.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class SyncChangesService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID NONE = new UUID(0, 0);

    private final CrudService cs;
    private final AccessService access;
    private final DeviceService devices;
    private final SectorService sectors;
    private final BranchService branchService;

    public SyncChangesService(CrudService cs, AccessService access, DeviceService devices, SectorService sectors,
                              BranchService branchService) {
        this.branchService = branchService;
        this.cs = cs;
        this.access = access;
        this.devices = devices;
        this.sectors = sectors;
    }

    public enum Op { upsert, delete }

    /** One change: {@code data} is the row as the device stores it (null for a delete). */
    public record Change(String entity, Op op, UUID id, Long version, JsonNode data) {
    }

    /**
     * {@code reset}: the device drops everything it holds and downloads again from the cursor given (the start): its
     * reach grew, or it was away longer than deletes are kept ({@link SyncRules#TOMBSTONE_RETENTION}).
     */
    public record Page(List<Change> changes, String cursor, boolean hasMore, boolean reset) {
    }

    private record Candidate(SyncFeed.Table table, String entity, UUID id, long txid, long seq, Long version, boolean live,
                             String data) {
    }

    @Transactional
    public Page changes(UUID deviceId, String since, Integer limit, String appVersion) {
        // the oldest transaction still running: rows of younger ones wait for a later page (read before any lock,
        // which would make this transaction one of them)
        long xmin = cs.sql("SELECT CAST(CAST(pg_snapshot_xmin(pg_current_snapshot()) AS text) AS bigint)").scalar(Long.class);
        SyncRules.Cursor cursor = SyncRules.cursor(since);
        int n = SyncRules.limit(limit);
        Device device = devices.own(deviceId);
        devices.seen(device, appVersion);
        SyncRules.Scope scope = scope();
        SyncRules.Scope before = storedScope(device);
        Map<String, Object> params = params(device, scope);

        // the member's reach changed since the last page: drop what was lost, then start again if anything was gained
        if (before != null && !before.equals(scope)) {
            if (scope.lostFrom(before)) {
                List<Change> drops = stale(params, n);
                if (!drops.isEmpty()) {
                    forget(device, drops);
                    return done(device, null, new Page(drops, cursor.toString(), true, false));
                }
            }
            // from the start already: this download brings the gained data anyway
            if (scope.gainedOver(before) && !cursor.equals(SyncRules.Cursor.START)) return reset(device, scope);
        }
        // away longer than deletes are kept: some it would need are gone, so it starts again. And a reset is pending
        // until the device asks from the start: one whose answer was lost is sent again
        if (!cursor.equals(SyncRules.Cursor.START) && (SyncRules.resetPending(device.getLastCursor())
                || device.getLastSyncAt() != null && device.getLastSyncAt().isBefore(AppTime.now().minus(SyncRules.TOMBSTONE_RETENTION)))) {
            return reset(device, scope);
        }

        params.put("tx", cursor.txid());
        params.put("seq", cursor.seq());
        params.put("xmin", xmin);
        params.put("n", n + 1);
        List<Candidate> candidates = new ArrayList<>();
        for (SyncFeed.Table t : SyncFeed.TABLES) {
            for (Row r : cs.sql(SyncFeed.changes(t)).params(params).rows()) {
                candidates.add(new Candidate(t, t.entity(), (UUID) r.get("id"), r.longValue("change_txid"), r.longValue("change_seq"),
                        r.getLong("version"), r.bool("live"), r.getString("data")));
            }
        }
        for (Row r : cs.sql(SyncFeed.TOMBSTONES).params(params).rows()) {
            candidates.add(new Candidate(null, r.getString("entity"), (UUID) r.get("id"), r.longValue("change_txid"),
                    r.longValue("change_seq"), null, false, null));
        }
        candidates.sort(Comparator.comparingLong(Candidate::txid).thenComparingLong(Candidate::seq));
        boolean hasMore = candidates.size() > n;
        List<Candidate> page = hasMore ? candidates.subList(0, n) : candidates;

        Set<String> held = held(device, page.stream().map(c -> key(c.entity(), c.id())).toList());
        LinkedHashMap<String, Change> out = new LinkedHashMap<>();
        List<UUID> newAssets = new ArrayList<>();
        List<UUID> newMovements = new ArrayList<>();
        List<UUID> goneAssets = new ArrayList<>();
        List<UUID> goneMovements = new ArrayList<>();
        List<UUID> goneCategories = new ArrayList<>();
        List<UUID> newTransfers = new ArrayList<>();
        List<UUID> goneTransfers = new ArrayList<>();
        List<UUID> goneStocktakes = new ArrayList<>();
        List<UUID> newStocktakes = new ArrayList<>();
        List<UUID> newSites = new ArrayList<>();
        List<UUID> goneSites = new ArrayList<>();
        for (Candidate c : page) {
            String key = key(c.entity(), c.id());
            boolean had = held.contains(key);
            if (c.live()) {
                out.put(key, new Change(c.entity(), Op.upsert, c.id(), c.version(), data(c.data())));
                if (!had && c.entity().equals("asset")) newAssets.add(c.id());
                if (!had && c.entity().equals("movement")) newMovements.add(c.id());
                if (!had && c.entity().equals("org_transfer")) newTransfers.add(c.id());
                if (!had && c.entity().equals("stocktake")) newStocktakes.add(c.id());
                if (!had && c.entity().equals("customer_site")) newSites.add(c.id());
            } else if (had) {
                out.put(key, new Change(c.entity(), Op.delete, c.id(), null, null));
                if (c.entity().equals("asset")) goneAssets.add(c.id());
                if (c.entity().equals("movement")) goneMovements.add(c.id());
                if (c.entity().equals("asset_category")) goneCategories.add(c.id());
                if (c.entity().equals("org_transfer")) goneTransfers.add(c.id());
                if (c.entity().equals("stocktake")) goneStocktakes.add(c.id());
                if (c.entity().equals("customer_site")) goneSites.add(c.id());
            }
        }
        // what hangs on an asset, a movement or a transfer arrives and leaves with it (its own rows did not change)
        dependents(params, SyncFeed.MEDIA_OF_ASSETS, "media", newAssets, out);
        dependents(params, SyncFeed.ITEMS_OF_MOVEMENTS, "movement_item", newMovements, out);
        dependents(params, SyncFeed.MEDIA_OF_MOVEMENTS, "media", newMovements, out);
        dependents(params, SyncFeed.ITEMS_OF_TRANSFERS, "org_transfer_item", newTransfers, out);
        dependents(params, SyncFeed.SCOPES_OF_STOCKTAKES, "stocktake_scope", newStocktakes, out);
        dependents(params, SyncFeed.LINES_OF_STOCKTAKES, "stocktake_line", newStocktakes, out);
        dependents(params, SyncFeed.PLACEMENTS_OF_SITES, "site_placement", newSites, out);
        drops(params, SyncFeed.HELD_MEDIA_OF_ASSETS, "media", goneAssets, out);
        drops(params, SyncFeed.HELD_ITEMS_OF_MOVEMENTS, "movement_item", goneMovements, out);
        drops(params, SyncFeed.HELD_MEDIA_OF_MOVEMENTS, "media", goneMovements, out);
        drops(params, SyncFeed.HELD_ITEMS_OF_TRANSFERS, "org_transfer_item", goneTransfers, out);
        drops(params, SyncFeed.HELD_FIELDS_OF_CATEGORIES, "category_field", goneCategories, out);
        drops(params, SyncFeed.HELD_SCOPES_OF_STOCKTAKES, "stocktake_scope", goneStocktakes, out);
        drops(params, SyncFeed.HELD_LINES_OF_STOCKTAKES, "stocktake_line", goneStocktakes, out);
        drops(params, SyncFeed.HELD_PLACEMENTS_OF_SITES, "site_placement", goneSites, out);

        List<Change> changes = new ArrayList<>(out.values());
        remember(device, changes.stream().filter(c -> c.op() == Op.upsert).toList());
        forget(device, changes.stream().filter(c -> c.op() == Op.delete).toList());
        SyncRules.Cursor next = page.isEmpty() ? cursor : new SyncRules.Cursor(page.getLast().txid(), page.getLast().seq());
        return done(device, scope, new Page(changes, next.toString(), hasMore, false));
    }

    /** The device starts again: it drops what it holds, and so does the server's record of it. */
    private Page reset(Device device, SyncRules.Scope scope) {
        cs.sql("DELETE FROM device_sync_item WHERE device_id = :device").param("device", device.getId()).update();
        return done(device, scope, new Page(List.of(), SyncRules.Cursor.START.toString(), true, true));
    }

    // ---- scope

    /** The member's reach now: their branches (by id) and the sectors they reach that the organisation has active. */
    SyncRules.Scope scope() {
        BranchScope branches = access.scope();
        SectorScope reach = access.sectorScope();
        Set<String> active = new TreeSet<>(sectors.activeCodes());
        active.removeIf(code -> !reach.reaches(code));
        Set<String> ids = new TreeSet<>();
        if (!branches.all()) branchService.reachableIds(branches).forEach(id -> ids.add(id.toString()));
        return new SyncRules.Scope(branches.all(), ids, false, active);
    }

    private SyncRules.Scope storedScope(Device d) {
        if (d.getSyncedScope() == null) return null;
        StoredScope s = JSON.readValue(d.getSyncedScope(), StoredScope.class);
        return new SyncRules.Scope(s.allBranches(), new TreeSet<>(s.branches()), false, new TreeSet<>(s.sectors()));
    }

    /** As kept on the device row. */
    record StoredScope(boolean allBranches, List<String> branches, List<String> sectors) {
    }

    private Map<String, Object> params(Device d, SyncRules.Scope scope) {
        Map<String, Object> p = new HashMap<>();
        p.put("org", CurrentUser.organisationId());
        p.put("device", d.getId());
        BranchScope reach = access.scope();
        p.put("allBranches", reach.all());
        p.put("paths", reach.all() ? "{}" : reach.sqlArray());
        p.put("sectors", scope.sectors().isEmpty() ? List.of("") : List.copyOf(scope.sectors()));
        // stock-takes as the web shows them: to those who count, run or read them
        p.put("canStocktake", access.can("STOCKTAKE_COUNT") || access.can("STOCKTAKE_MANAGE") || access.can("INVENTORY_VIEW"));
        return p;
    }

    // ---- what the device holds

    private List<Change> stale(Map<String, Object> params, int n) {
        Map<String, Object> p = new HashMap<>(params);
        List<Change> out = new ArrayList<>();
        for (SyncFeed.Table t : SyncFeed.TABLES) {
            if (out.size() >= n) break;
            p.put("n", n - out.size());
            for (Row r : cs.sql(SyncFeed.stale(t)).params(p).rows()) {
                out.add(new Change(t.entity(), Op.delete, (UUID) r.get(0), null, null));
            }
        }
        return out;
    }

    private Set<String> held(Device d, List<String> keys) {
        if (keys.isEmpty()) return Set.of();
        Set<UUID> ids = new HashSet<>();
        keys.forEach(k -> ids.add(UUID.fromString(k.substring(k.indexOf('|') + 1))));
        Set<String> out = new HashSet<>();
        cs.sql("SELECT entity, entity_id FROM device_sync_item WHERE device_id = :device AND entity_id IN (:ids)")
                .param("device", d.getId())
                .param("ids", ids)
                .rows().forEach(r -> out.add(key(r.getString("entity"), (UUID) r.get("entity_id"))));
        return out;
    }

    private void dependents(Map<String, Object> params, String sql, String entity, List<UUID> parents, Map<String, Change> out) {
        if (parents.isEmpty()) return;
        Map<String, Object> p = new HashMap<>(params);
        p.put("parents", parents);
        for (Row r : cs.sql(sql).params(p).rows()) {
            UUID id = (UUID) r.get("id");
            out.putIfAbsent(key(entity, id), new Change(entity, Op.upsert, id, r.getLong("version"), data(r.getString("data"))));
        }
    }

    private void drops(Map<String, Object> params, String sql, String entity, List<UUID> parents, Map<String, Change> out) {
        if (parents.isEmpty()) return;
        Map<String, Object> p = new HashMap<>(params);
        p.put("parents", parents);
        for (Row r : cs.sql(sql).params(p).rows()) {
            UUID id = (UUID) r.get(0);
            out.put(key(entity, id), new Change(entity, Op.delete, id, null, null));
        }
    }

    private void remember(Device d, List<Change> upserts) {
        if (upserts.isEmpty()) return;
        cs.sql("""
                        INSERT INTO device_sync_item (organisation_id, device_id, entity, entity_id, created_at)
                        SELECT :org, :device, x.entity, x.entity_id, now()
                        FROM unnest(string_to_array(:entities, ','), CAST(string_to_array(:ids, ',') AS uuid[])) AS x (entity, entity_id)
                        ON CONFLICT (device_id, entity, entity_id) DO NOTHING""")
                .param("org", CurrentUser.organisationId())
                .param("device", d.getId())
                .param("entities", String.join(",", upserts.stream().map(Change::entity).toList()))
                .param("ids", String.join(",", upserts.stream().map(c -> c.id().toString()).toList()))
                .update();
    }

    private void forget(Device d, List<Change> deletes) {
        if (deletes.isEmpty()) return;
        cs.sql("""
                        DELETE FROM device_sync_item WHERE device_id = :device AND (entity, entity_id) IN (
                            SELECT x.entity, x.entity_id
                            FROM unnest(string_to_array(:entities, ','), CAST(string_to_array(:ids, ',') AS uuid[])) AS x (entity, entity_id))""")
                .param("device", d.getId())
                .param("entities", String.join(",", deletes.stream().map(Change::entity).toList()))
                .param("ids", String.join(",", deletes.stream().map(c -> c.id().toString()).toList()))
                .update();
    }

    /**
     * Records the sync on the device; {@code scope} null keeps the stored one (deletes of a lost reach still to come).
     * Plain SQL: bookkeeping of every page, not a change anyone audits.
     */
    private Page done(Device d, SyncRules.Scope scope, Page page) {
        cs.sql("""
                        UPDATE device SET last_sync_at = :at, last_cursor = :cursor,
                               synced_scope = COALESCE(CAST(:scope AS jsonb), synced_scope)
                        WHERE id = :device""")
                .param("at", AppTime.now())
                .param("cursor", page.cursor())
                .param("scope", scope == null ? null : JSON.writeValueAsString(new StoredScope(scope.allBranches(),
                        List.copyOf(scope.branches()), List.copyOf(scope.sectors()))))
                .param("device", d.getId())
                .update();
        return page;
    }

    // ---- helpers

    private static String key(String entity, UUID id) {
        return entity + "|" + (id == null ? NONE : id);
    }

    /** The row's columns as the API names them (camelCase). */
    static JsonNode data(String json) {
        if (json == null) return null;
        JsonNode node = JSON.readTree(json);
        if (!(node instanceof ObjectNode o)) return node;
        ObjectNode out = JSON.createObjectNode();
        for (String name : o.propertyNames()) out.set(camel(name), o.get(name));
        return out;
    }

    static String camel(String snake) {
        StringBuilder out = new StringBuilder(snake.length());
        boolean up = false;
        for (char ch : snake.toCharArray()) {
            if (ch == '_') {
                up = true;
            } else {
                out.append(up ? Character.toUpperCase(ch) : ch);
                up = false;
            }
        }
        return out.toString();
    }
}
