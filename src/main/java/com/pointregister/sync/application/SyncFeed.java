package com.pointregister.sync.application;

import java.util.List;

/**
 * The syncable tables, as SQL: what of each a device may see ({@code live}, a condition on the row {@code t}) and what
 * it receives of it ({@code data}). The scope parameters are {@code :allBranches} / {@code :paths} (the member's
 * branches and those below them) and {@code :sectors} (the sectors the member reaches that are active).
 * <p>
 * Raw SQL by necessity: one generic reader over two dozen tables of a dozen modules, with ltree reach. Nothing here
 * writes those tables.
 */
final class SyncFeed {
    /** One syncable table. {@code orgFilter}: the condition that keeps the row to the organisation ({@code :org}). */
    record Table(String entity, String table, String orgFilter, String live, String data) {
    }

    private static final String OWN = "t.organisation_id = :org";

    /** Columns no device needs: the tenant, the feed's own numbers, who wrote it. */
    static final String CLEAN = " - 'organisation_id' - 'change_seq' - 'change_txid' - 'created_by' - 'updated_by' - 'deleted_at'";

    static String branchReach(String column) {
        return "(:allBranches OR " + column + " IN (SELECT b.id FROM branch b WHERE b.organisation_id = :org "
                + "AND b.path <@ ANY(CAST(:paths AS ltree[]))))";
    }

    static String sectorReach(String column) {
        return column + " IN (:sectors)";
    }

    /** An asset the device sees: in reach, of a sector it sees, still in the organisation, not removed. */
    static String assetLive(String a) {
        return a + ".deleted_at IS NULL AND " + branchReach(a + ".branch_id") + " AND " + sectorReach(a + ".sector_code")
                + " AND " + a + ".status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')";
    }

    /**
     * A movement the device sees: open, from or to a branch in reach, and (as on the web) carrying an asset of a sector
     * the device sees.
     */
    static String movementLive(String m) {
        return m + ".deleted_at IS NULL AND " + m + ".status NOT IN ('COMPLETED', 'CANCELLED') AND (" + branchReach(m + ".from_branch_id")
                + " OR (" + m + ".to_branch_id IS NOT NULL AND " + branchReach(m + ".to_branch_id") + ")) AND EXISTS (SELECT 1 FROM "
                + "movement_item mi JOIN asset ma ON ma.id = mi.asset_id WHERE mi.movement_id = " + m + ".id AND mi.deleted_at IS NULL AND "
                + sectorReach("ma.sector_code") + ")";
    }

    /** An item of a movement the device sees, of an asset of a sector it sees. */
    static String itemLive(String t) {
        return "EXISTS (SELECT 1 FROM movement m WHERE m.id = " + t + ".movement_id AND " + movementLive("m") + ") "
                + "AND EXISTS (SELECT 1 FROM asset ia WHERE ia.id = " + t + ".asset_id AND " + sectorReach("ia.sector_code") + ")";
    }

    // ---- transfers between organisations: two-sided, each side sees its own part

    /**
     * A transfer the device sees: accepted or in transit, and for the sender, from a branch in reach with an asset of a
     * sector it sees; for the receiver, to a branch in reach with an item mapped to a category of a sector it sees.
     */
    static String transferLive(String tr) {
        return tr + ".deleted_at IS NULL AND " + tr + ".status IN ('ACCEPTED', 'IN_TRANSIT') AND (("
                + tr + ".sender_org_id = :org AND " + branchReach(tr + ".sender_branch_id")
                + " AND EXISTS (SELECT 1 FROM org_transfer_item ti JOIN asset ta ON ta.id = ti.source_asset_id WHERE ti.transfer_id = "
                + tr + ".id AND ti.deleted_at IS NULL AND " + sectorReach("ta.sector_code") + ")) OR ("
                + tr + ".receiver_org_id = :org AND " + tr + ".receiver_branch_id IS NOT NULL AND " + branchReach(tr + ".receiver_branch_id")
                + " AND EXISTS (SELECT 1 FROM org_transfer_item ti JOIN asset_category tc ON tc.id = ti.target_category_id WHERE "
                + "ti.transfer_id = " + tr + ".id AND ti.deleted_at IS NULL AND " + sectorReach("tc.sector_code") + ")))";
    }

    /** An item of a transfer the device sees: the sender's asset, or the receiver's mapped category, of a sector it sees. */
    static String transferItemLive(String t) {
        return "EXISTS (SELECT 1 FROM org_transfer tr WHERE tr.id = " + t + ".transfer_id AND " + transferLive("tr") + " AND ("
                + "(tr.sender_org_id = :org AND EXISTS (SELECT 1 FROM asset ia WHERE ia.id = " + t + ".source_asset_id AND "
                + sectorReach("ia.sector_code") + ")) OR (tr.receiver_org_id = :org AND EXISTS (SELECT 1 FROM asset_category ic "
                + "WHERE ic.id = " + t + ".target_category_id AND " + sectorReach("ic.sector_code") + "))))";
    }

    /** The transfer as each side sees it: the other organisation by its name and code, and its own branch only. */
    static final String TRANSFER_DATA = """
            CASE WHEN t.sender_org_id = :org THEN jsonb_build_object('id', t.id, 'number', t.number, 'side', 'SENDER',
                'status', t.status, 'reason', t.reason, 'handoverMode', t.handover_mode, 'counterpartName', t.receiver_org_name,
                'counterpartCode', t.receiver_org_code, 'branchId', t.sender_branch_id, 'movementId', t.movement_id,
                'sentAt', t.sent_at, 'acceptedAt', t.accepted_at, 'version', t.version)
            ELSE jsonb_build_object('id', t.id, 'number', t.number, 'side', 'RECEIVER', 'status', t.status, 'reason', t.reason,
                'handoverMode', t.handover_mode, 'counterpartName', t.sender_org_name, 'counterpartCode', t.sender_org_code,
                'branchId', t.receiver_branch_id, 'sentAt', t.sent_at, 'acceptedAt', t.accepted_at, 'version', t.version) END""";

    /**
     * An item as each side sees it: the sender its own asset; the receiver the shared snapshot and its own mapping, never
     * the sender's asset id.
     */
    static final String TRANSFER_ITEM_DATA = """
            CASE WHEN (SELECT tr.sender_org_id FROM org_transfer tr WHERE tr.id = t.transfer_id) = :org
            THEN jsonb_build_object('id', t.id, 'transferId', t.transfer_id, 'side', 'SENDER', 'assetId', t.source_asset_id,
                'status', t.status, 'conditionDispatch', t.condition_dispatch, 'conditionReceipt', t.condition_receipt,
                'version', t.version)
            ELSE jsonb_build_object('id', t.id, 'transferId', t.transfer_id, 'side', 'RECEIVER', 'snapshot', t.snapshot,
                'status', t.status, 'conditionDispatch', t.condition_dispatch, 'conditionReceipt', t.condition_receipt,
                'categoryId', t.target_category_id, 'branchId', t.target_branch_id, 'locationId', t.target_location_id,
                'code', t.target_code, 'assetId', t.target_asset_id, 'version', t.version) END""";

    static final String TRANSFER_OWN = "(t.sender_org_id = :org OR t.receiver_org_id = :org)";
    static final String TRANSFER_ITEM_OWN = "t.transfer_id IN (SELECT tro.id FROM org_transfer tro "
            + "WHERE tro.sender_org_id = :org OR tro.receiver_org_id = :org)";

    static final Table ORG_TRANSFER = new Table("org_transfer", "org_transfer", TRANSFER_OWN, transferLive("t"), TRANSFER_DATA);
    static final Table ORG_TRANSFER_ITEM = new Table("org_transfer_item", "org_transfer_item", TRANSFER_ITEM_OWN,
            transferItemLive("t"), TRANSFER_ITEM_DATA);

    static final Table ORGANISATION = new Table("organisation", "organisation", "t.id = :org", "TRUE",
            "jsonb_build_object('id', t.id, 'code', t.code, 'name', t.name, 'settings', t.settings, 'version', t.version)");
    static final Table ASSET = new Table("asset", "asset", OWN,
            assetLive("t"), "to_jsonb(t)" + CLEAN);
    static final Table MEDIA = new Table("media", "media", OWN,
            "((t.target_type = 'asset' AND EXISTS (SELECT 1 FROM asset a WHERE a.id = t.target_id AND " + assetLive("a") + ")) "
                    + "OR (t.target_type = 'asset_event' AND EXISTS (SELECT 1 FROM asset_event e JOIN asset a ON a.id = e.asset_id "
                    + "WHERE e.id = t.target_id AND " + assetLive("a") + ")) "
                    + "OR (t.target_type = 'movement' AND EXISTS (SELECT 1 FROM movement mm WHERE mm.id = t.target_id AND "
                    + movementLive("mm") + ")))",
            // the stored object's key stays on the server: files download through the media endpoints
            "to_jsonb(t)" + CLEAN + " - 'storage_key'");
    static final Table MOVEMENT = new Table("movement", "movement", OWN,
            movementLive("t"), "to_jsonb(t)" + CLEAN);
    static final Table MOVEMENT_ITEM = new Table("movement_item", "movement_item", OWN, itemLive("t"),
            "to_jsonb(t)" + CLEAN);

    // ---- stock-takes being counted: the count itself, its places and its lines, so a device can count offline

    /** Counting, in reach, for a member who may count or read stock-takes ({@code :canStocktake}, as the web). */
    static String stocktakeLive(String s) {
        return ":canStocktake AND " + s + ".deleted_at IS NULL AND " + s + ".status = 'COUNTING' AND " + branchReach(s + ".branch_id");
    }

    static final Table STOCKTAKE = new Table("stocktake", "stocktake", OWN, stocktakeLive("t"), "to_jsonb(t)" + CLEAN);
    static final Table STOCKTAKE_SCOPE = new Table("stocktake_scope", "stocktake_scope", OWN,
            "EXISTS (SELECT 1 FROM stocktake s WHERE s.id = t.stocktake_id AND " + stocktakeLive("s") + ")", "to_jsonb(t)" + CLEAN);
    /**
     * A line (what the count expects and what it found so far, every counter's scans included), of an asset of a sector
     * the device sees, with the asset's code and name: a line may be of an asset the device does not hold (found here
     * from another branch). How each difference was settled stays on the server.
     */
    static final Table STOCKTAKE_LINE = new Table("stocktake_line", "stocktake_variance", OWN,
            "EXISTS (SELECT 1 FROM stocktake s WHERE s.id = t.stocktake_id AND " + stocktakeLive("s") + ") AND EXISTS (SELECT 1 FROM "
                    + "asset la WHERE la.id = t.asset_id AND " + sectorReach("la.sector_code") + ")",
            """
                    jsonb_build_object('id', t.id, 'stocktakeId', t.stocktake_id, 'assetId', t.asset_id, 'expected', t.expected,
                        'expectedLocationId', t.expected_location_id, 'foundLocationId', t.found_location_id, 'result', t.result,
                        'firstScannedAt', t.first_scanned_at, 'assetCode', (SELECT la.code FROM asset la WHERE la.id = t.asset_id),
                        'assetName', (SELECT la.name FROM asset la WHERE la.id = t.asset_id), 'version', t.version)""");

    // ---- Phase 9 blocks: checklists, open inspections, customer sites and their placements, biological groups

    /** Of no sector (every member's), or of one the device sees. */
    static String anySectorOrReach(String column) {
        return "(" + column + " IS NULL OR " + sectorReach(column) + ")";
    }

    static String siteLive(String s) {
        return s + ".deleted_at IS NULL AND " + s + ".status = 'ACTIVE' AND " + branchReach(s + ".branch_id") + " AND "
                + anySectorOrReach(s + ".sector_code");
    }

    static final Table INSPECTION_TEMPLATE = new Table("inspection_template", "inspection_template", OWN,
            "t.active AND " + anySectorOrReach("t.sector_code"), "to_jsonb(t)" + CLEAN);
    /** Inspections under way in reach (to finish one begun elsewhere); their answers so far stay on the server. */
    static final Table INSPECTION = new Table("inspection", "inspection", OWN,
            "t.status = 'IN_PROGRESS' AND " + branchReach("t.branch_id") + " AND " + anySectorOrReach("t.sector_code"),
            "to_jsonb(t)" + CLEAN);
    static final Table CUSTOMER_SITE = new Table("customer_site", "customer_site", OWN, siteLive("t"), "to_jsonb(t)" + CLEAN);
    /** What is placed at a site (to audit it offline), with the asset's code and name. */
    static final Table SITE_PLACEMENT = new Table("site_placement", "site_placement", OWN,
            "t.status IN ('PLACED', 'RECOVERY_REQUESTED') AND EXISTS (SELECT 1 FROM customer_site cs WHERE cs.id = t.site_id AND "
                    + siteLive("cs") + ") AND EXISTS (SELECT 1 FROM asset pa WHERE pa.id = t.asset_id AND "
                    + branchReach("pa.branch_id") + " AND " + sectorReach("pa.sector_code") + ")",
            "to_jsonb(t)" + CLEAN + " || jsonb_build_object('assetCode', (SELECT pa.code FROM asset pa WHERE pa.id = t.asset_id), "
                    + "'assetName', (SELECT pa.name FROM asset pa WHERE pa.id = t.asset_id))");
    /** Active groups, to count offline; their valuation (BIOLOGICAL_VALUE on the web) stays on the server. */
    static final Table BIO_GROUP = new Table("bio_group", "bio_group", OWN,
            "t.status = 'ACTIVE' AND " + branchReach("t.branch_id") + " AND " + anySectorOrReach("t.sector_code"),
            "to_jsonb(t)" + CLEAN + " - 'price_per_unit' - 'cost_to_sell_percent' - 'fair_value' - 'valued_on'");

    /** In the order a device best applies them (parents first); the feed itself is in change order. */
    static final List<Table> TABLES = List.of(
            ORGANISATION,
            new Table("asset_code_setting", "asset_code_setting", OWN, "TRUE", "to_jsonb(t)" + CLEAN),
            new Table("organisation_sector", "organisation_sector", OWN, sectorReach("t.sector_code"), "to_jsonb(t)" + CLEAN),
            new Table("code_pattern", "code_pattern", OWN,
                    "(t.sector_code IS NULL OR " + sectorReach("t.sector_code") + ")", "to_jsonb(t)" + CLEAN),
            new Table("evidence_rule", "evidence_rule", OWN,
                    "(t.sector_code IS NULL OR " + sectorReach("t.sector_code") + ")", "to_jsonb(t)" + CLEAN),
            new Table("branch", "branch", OWN, branchReach("t.id"), "to_jsonb(t)" + CLEAN),
            new Table("location", "location", OWN, branchReach("t.branch_id"), "to_jsonb(t)" + CLEAN),
            new Table("asset_category", "asset_category", OWN, sectorReach("t.sector_code"), "to_jsonb(t)" + CLEAN),
            new Table("field_definition", "field_definition", OWN, sectorReach("t.sector_code"), "to_jsonb(t)" + CLEAN),
            new Table("category_field", "category_field", OWN,
                    "EXISTS (SELECT 1 FROM asset_category c WHERE c.id = t.category_id AND c.deleted_at IS NULL AND "
                            + sectorReach("c.sector_code") + ")", "to_jsonb(t)" + CLEAN),
            ASSET,
            MEDIA,
            STOCKTAKE,
            STOCKTAKE_SCOPE,
            STOCKTAKE_LINE,
            MOVEMENT,
            MOVEMENT_ITEM,
            ORG_TRANSFER,
            ORG_TRANSFER_ITEM,
            INSPECTION_TEMPLATE,
            INSPECTION,
            CUSTOMER_SITE,
            SITE_PLACEMENT,
            BIO_GROUP);

    private SyncFeed() {
    }

    static Table table(String entity) {
        return TABLES.stream().filter(t -> t.entity().equals(entity)).findFirst().orElse(null);
    }

    /** The rows of one table changed after the cursor, by transactions all finished, oldest first. */
    static String changes(Table t) {
        return "SELECT x.id, x.change_txid, x.change_seq, x.version, x.live, CASE WHEN x.live THEN CAST(x.data AS text) END AS data "
                + "FROM (SELECT t.id, t.change_txid, t.change_seq, t.version, (t.deleted_at IS NULL AND " + t.live() + ") AS live, "
                + t.data() + " AS data FROM " + t.table() + " t WHERE " + t.orgFilter() + " "
                + "AND (t.change_txid, t.change_seq) > (:tx, :seq) AND t.change_txid < :xmin "
                + "ORDER BY t.change_txid, t.change_seq LIMIT :n) x";
    }

    /** Hard-deleted rows after the cursor. */
    static final String TOMBSTONES = """
            SELECT entity, entity_id AS id, change_txid, change_seq FROM sync_tombstone
            WHERE organisation_id = :org AND (change_txid, change_seq) > (:tx, :seq) AND change_txid < :xmin
            ORDER BY change_txid, change_seq LIMIT :n""";

    /** What the device holds of this table that it may no longer see (a lost branch or sector). */
    static String stale(Table t) {
        return "SELECT k.entity_id FROM device_sync_item k WHERE k.device_id = :device AND k.entity = '" + t.entity() + "' "
                + "AND NOT EXISTS (SELECT 1 FROM " + t.table() + " t WHERE t.id = k.entity_id AND " + t.orgFilter() + " "
                + "AND t.deleted_at IS NULL AND " + t.live() + ") LIMIT :n";
    }

    /** The files of these assets (on the asset or one of its events) the device may see, for an asset it newly holds. */
    static final String MEDIA_OF_ASSETS = "SELECT t.id, t.version, CAST(" + MEDIA.data() + " AS text) AS data FROM media t "
            + "WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND ((t.target_type = 'asset' AND t.target_id IN (:parents)) "
            + "OR (t.target_type = 'asset_event' AND t.target_id IN (SELECT e.id FROM asset_event e WHERE e.asset_id IN (:parents)))) AND "
            + MEDIA.live();

    /** The files of these movements, for a movement the device newly holds. */
    static final String MEDIA_OF_MOVEMENTS = "SELECT t.id, t.version, CAST(" + MEDIA.data() + " AS text) AS data FROM media t "
            + "WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.target_type = 'movement' AND t.target_id IN (:parents) "
            + "AND " + MEDIA.live();

    /** The items of these transfers, for a transfer the device newly holds. */
    static final String ITEMS_OF_TRANSFERS = "SELECT t.id, t.version, CAST(" + TRANSFER_ITEM_DATA + " AS text) AS data "
            + "FROM org_transfer_item t WHERE t.deleted_at IS NULL AND t.transfer_id IN (:parents) AND " + transferItemLive("t");

    /** What the device holds of the items of these transfers, to drop with them. */
    static final String HELD_ITEMS_OF_TRANSFERS = """
            SELECT k.entity_id FROM device_sync_item k JOIN org_transfer_item t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'org_transfer_item' AND t.transfer_id IN (:parents)""";

    /** What the device holds of the files of these movements, to drop with them. */
    static final String HELD_MEDIA_OF_MOVEMENTS = """
            SELECT k.entity_id FROM device_sync_item k JOIN media t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'media' AND t.target_type = 'movement' AND t.target_id IN (:parents)""";

    /** The items of these movements, for a movement the device newly holds. */
    static final String ITEMS_OF_MOVEMENTS = "SELECT t.id, t.version, CAST(" + MOVEMENT_ITEM.data() + " AS text) AS data "
            + "FROM movement_item t WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.movement_id IN (:parents) AND "
            + itemLive("t");

    /** What the device holds of the fields of these categories, to drop with them. */
    static final String HELD_FIELDS_OF_CATEGORIES = """
            SELECT k.entity_id FROM device_sync_item k JOIN category_field t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'category_field' AND t.category_id IN (:parents)""";

    /** What the device holds of the files of these assets, to drop with them. */
    static final String HELD_MEDIA_OF_ASSETS = """
            SELECT k.entity_id FROM device_sync_item k JOIN media t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'media'
              AND ((t.target_type = 'asset' AND t.target_id IN (:parents))
                OR (t.target_type = 'asset_event' AND t.target_id IN (SELECT e.id FROM asset_event e WHERE e.asset_id IN (:parents))))""";

    /** What the device holds of the items of these movements, to drop with them. */
    static final String HELD_ITEMS_OF_MOVEMENTS = """
            SELECT k.entity_id FROM device_sync_item k JOIN movement_item t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'movement_item' AND t.movement_id IN (:parents)""";

    /** The places of these stock-takes, for a stock-take the device newly holds (written while it was a draft). */
    static final String SCOPES_OF_STOCKTAKES = "SELECT t.id, t.version, CAST(" + STOCKTAKE_SCOPE.data() + " AS text) AS data "
            + "FROM stocktake_scope t WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.stocktake_id IN (:parents) AND "
            + STOCKTAKE_SCOPE.live();

    /** The lines of these stock-takes, for a stock-take the device newly holds. */
    static final String LINES_OF_STOCKTAKES = "SELECT t.id, t.version, CAST(" + STOCKTAKE_LINE.data() + " AS text) AS data "
            + "FROM stocktake_variance t WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.stocktake_id IN (:parents) AND "
            + STOCKTAKE_LINE.live();

    /** What is placed at these sites, for a site the device newly holds (moved into its reach). */
    static final String PLACEMENTS_OF_SITES = "SELECT t.id, t.version, CAST(" + SITE_PLACEMENT.data() + " AS text) AS data "
            + "FROM site_placement t WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.site_id IN (:parents) AND "
            + SITE_PLACEMENT.live();

    /** What the device holds of the places of these stock-takes, to drop with them (counting ended). */
    static final String HELD_SCOPES_OF_STOCKTAKES = """
            SELECT k.entity_id FROM device_sync_item k JOIN stocktake_scope t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'stocktake_scope' AND t.stocktake_id IN (:parents)""";

    /** What the device holds of the lines of these stock-takes, to drop with them. */
    static final String HELD_LINES_OF_STOCKTAKES = """
            SELECT k.entity_id FROM device_sync_item k JOIN stocktake_variance t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'stocktake_line' AND t.stocktake_id IN (:parents)""";

    /** What the device holds of the placements at these sites, to drop with them. */
    static final String HELD_PLACEMENTS_OF_SITES = """
            SELECT k.entity_id FROM device_sync_item k JOIN site_placement t ON t.id = k.entity_id
            WHERE k.device_id = :device AND k.entity = 'site_placement' AND t.site_id IN (:parents)""";
}
