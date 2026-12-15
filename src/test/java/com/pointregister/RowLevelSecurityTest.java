package com.pointregister;

import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The database-level cross-tenant suite: connected as asset_app with organisation A set, no tenant table returns a
 * row of organisation B, and a row for B cannot be written. Without any organisation set, nothing is visible.
 * Transfers from A to B are seen by each side as V41/V44 allow, and by a third organisation C not at all.
 */
class RowLevelSecurityTest {
    private static final List<String> TENANT_TABLES = List.of("organisation", "branch", "membership",
            "membership_branch", "membership_sector", "invitation", "verification_document", "support_grant", "audit_log",
            "idempotency_key", "org_counter", "organisation_sector", "asset_category", "field_definition", "category_field", "location",
            "asset", "asset_event", "asset_code_setting", "code_pattern", "code_counter", "asset_code_alias", "media",
            "import_job", "import_row_error", "saved_view",
            "evidence_rule", "approval_rule", "approval", "custody_assignment", "damage_report", "asset_exit",
            "third_party", "movement_route_setting", "movement", "movement_item", "movement_step",
            "stocktake", "stocktake_scope", "stocktake_variance", "stocktake_scan", "stocktake_extra",
            "inventory_snapshot_run", "inventory_snapshot", "data_export",
            "organisation_transfer_settings", "asset_lineage",
            "sync_tombstone", "device", "device_code_block", "device_sync_item", "sync_action", "sync_conflict",
            "maintenance_settings", "maintenance_plan", "maintenance_plan_task", "plan_asset_state", "meter_reading", "fault_request",
            "asset_public_token", "service_contract", "work_order", "work_order_task", "work_order_labour", "store", "part",
            "part_stock", "part_movement", "work_order_cost", "work_order_step", "downtime", "operating_hours",
            "finance_settings", "book", "category_finance", "tax_pool", "asset_book", "period", "depreciation_run", "depreciation_line",
            "value_adjustment", "tax_pool_year", "disposal", "disposal_item", "gl_mapping", "journal_export", "journal_line",
            "notification_settings", "notification", "delivery", "notification_preference", "sms_consent", "tracked_date", "reminder_rule", "store_count", "store_count_line", "asset_position", "map_feature", "inspection_template", "inspection", "inspection_answer", "booking", "booking_item", "customer_site", "site_placement", "site_audit", "site_audit_line", "bio_group", "bio_movement", "bio_count", "bio_valuation",
            "opening_balance_job", "sector_pilot", "fleet_driver", "fleet_fuel", "fleet_trip", "fleet_accident", "re_lease", "re_document", "machine_part", "mining_component_fit", "licence_seat", "data_wipe", "ps_embossing_check", "ps_board_survey", "ps_board_survey_item", "land_document", "land_payment", "land_hearing", "land_patrol", "land_encroachment", "rel_branch_level", "rel_letter", "rel_rental_payment", "rel_posting", "rel_posting_item", "rel_trustee", "rel_resolution", "rel_resolution_vote", "agr_season", "agr_season_task", "rack_mount", "cpe_install", "eol_plan", "htl_room", "htl_damage", "htl_stock_entry", "compliance_certificate", "hse_round", "hse_action", "rtl_outlet", "rtl_volume", "rnt_return", "rnt_return_line", "rnt_charge", "donor", "donor_grant", "donor_grant_asset", "donor_approval", "donor_approval_asset", "project_handover", "project_handover_item", "edu_term", "edu_pupil", "edu_loan", "edu_charge", "biz_request", "biz_request_issue", "biz_policy", "biz_policy_asset", "biz_claim", "biz_clearance", "biz_clearance_item", "con_project", "con_allocation", "con_hire", "con_plant_log", "con_statutory", "subscription", "subscription_item", "invoice", "invoice_line", "credit_note", "coupon_redemption", "usage_snapshot", "price_agreement", "payment", "paystack_customer", "paystack_authorization", "api_key", "api_key_usage", "api_key_request", "label_template",
            "webhook_endpoint", "webhook_outbox", "webhook_delivery", "webhook_attempt", "developer_share_link",
            "legal_acceptance", "data_request");

    /** Transfers between organisations: no organisation_id; each side sees its own (V41, V44), a third sees nothing. */
    private static final List<String> TRANSFER_TABLES = List.of("org_transfer", "org_transfer_item", "org_transfer_file",
            "org_transfer_approval", "org_transfer_event");

    private static String url;
    private static final UUID ORG_A = UUID.randomUUID();
    private static final UUID ORG_B = UUID.randomUUID();
    private static final UUID ORG_C = UUID.randomUUID();
    private static final UUID USER_A = UUID.randomUUID();
    private static final UUID USER_B = UUID.randomUUID();
    private static final UUID USER_C = UUID.randomUUID();
    private static final UUID BRANCH_A = UUID.randomUUID();
    private static final UUID BRANCH_B = UUID.randomUUID();
    /** A's transfers to B: one sent, one cancelled while still a draft (never sent). */
    private static final UUID TRANSFER_SENT = UUID.randomUUID();
    private static final UUID TRANSFER_UNSENT = UUID.randomUUID();
    private static UUID assetA;

    @BeforeAll
    static void seed() throws SQLException {
        url = TestDatabases.createMigrated("asset_rls");
        // seeded as the owner-superuser, which row-level security does not restrict
        try (Connection c = TestDatabases.connectAsOwner(url); Statement s = c.createStatement()) {
            for (Object[] o : new Object[][]{{ORG_A, "ORG-AAAAAA", USER_A, "a@example.test"}, {ORG_B, "ORG-BBBBBB", USER_B, "b@example.test"},
                    {ORG_C, "ORG-CCCCCC", USER_C, "c@example.test"}}) {
                s.execute("INSERT INTO app_user (id, email) VALUES ('" + o[2] + "', '" + o[3] + "')");
                s.execute("INSERT INTO organisation (id, code, name, region_code) VALUES ('" + o[0] + "', '" + o[1] + "', 'Org', 'GA')");
            }
            for (Object[] b : new Object[][]{{BRANCH_A, ORG_A, USER_A}, {BRANCH_B, ORG_B, USER_B}}) {
                s.execute("INSERT INTO branch (id, organisation_id, label, path, depth, name, type) VALUES ('"
                        + b[0] + "', '" + b[1] + "', 'b1', 'b1', 1, 'Head office', 'HEAD_OFFICE')");
                s.execute("INSERT INTO membership (id, organisation_id, user_id, role_code, home_branch_id) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + b[2] + "', 'OWNER', '" + b[0] + "')");
                s.execute("INSERT INTO audit_log (id, organisation_id, actor_type, action) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', 'SYSTEM', 'TEST')");
                s.execute("INSERT INTO org_counter (id, organisation_id, name, value) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', 'branch_label', 1)");
                // a sector with one category, one field and the link between them
                UUID category = UUID.randomUUID();
                UUID field = UUID.randomUUID();
                s.execute("INSERT INTO organisation_sector (id, organisation_id, sector_code, template_id, status) SELECT '"
                        + UUID.randomUUID() + "', '" + b[1] + "', 'EDUCATION', id, 'TRIAL' FROM sector_template "
                        + "WHERE sector_code = 'EDUCATION' AND is_current");
                s.execute("INSERT INTO asset_category (id, organisation_id, sector_code, label, path, depth, code, name) VALUES ('"
                        + category + "', '" + b[1] + "', 'EDUCATION', 'c1', 'c1', 1, 'FURNITURE', 'Furniture')");
                s.execute("INSERT INTO field_definition (id, organisation_id, sector_code, field_key, label, field_type) VALUES ('"
                        + field + "', '" + b[1] + "', 'EDUCATION', 'brand', 'Brand', 'TEXT')");
                s.execute("INSERT INTO category_field (id, organisation_id, category_id, field_id) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + category + "', '" + field + "')");
                // the member limited to the Education sector
                s.execute("INSERT INTO membership_sector (id, organisation_id, membership_id, sector_code) SELECT '" + UUID.randomUUID()
                        + "', '" + b[1] + "', id, 'EDUCATION' FROM membership WHERE organisation_id = '" + b[1] + "'");
                // a rule: a photo of every new asset
                s.execute("INSERT INTO evidence_rule (id, organisation_id, event_type, media_kind) VALUES ('" + UUID.randomUUID()
                        + "', '" + b[1] + "', 'REGISTERED', 'PHOTO')");
                // an approval rule for exits, and one pending step of a request
                UUID approvalRule = UUID.randomUUID();
                s.execute("INSERT INTO approval_rule (id, organisation_id, subject_type) VALUES ('" + approvalRule + "', '" + b[1]
                        + "', 'EXIT')");
                s.execute("INSERT INTO approval (id, organisation_id, subject_type, subject_id, rule_id, level, requested_by_membership_id) "
                        + "SELECT '" + UUID.randomUUID() + "', '" + b[1] + "', 'EXIT', '" + UUID.randomUUID() + "', '" + approvalRule
                        + "', 1, id FROM membership WHERE organisation_id = '" + b[1] + "' LIMIT 1");
                // a site under the Head office
                s.execute("INSERT INTO location (id, organisation_id, branch_id, label, path, depth, type, name) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + b[0] + "', 'l1', 'l1', 1, 'SITE', 'Main site')");
                // an asset of that category in the Head office, with its first ledger event
                UUID asset = UUID.randomUUID();
                if (ORG_A.equals(b[1])) assetA = asset;
                s.execute("INSERT INTO asset (id, organisation_id, sector_code, category_id, branch_id, name) VALUES ('"
                        + asset + "', '" + b[1] + "', 'EDUCATION', '" + category + "', '" + b[0] + "', 'Desk')");
                s.execute("INSERT INTO asset_event (id, organisation_id, asset_id, seq, event_type, actor_type) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + asset + "', 1, 'REGISTERED', 'SYSTEM')");
                // assigned to the owner, and a damage report
                s.execute("INSERT INTO custody_assignment (id, organisation_id, asset_id, membership_id, kind, out_at, out_event_id) "
                        + "SELECT '" + UUID.randomUUID() + "', '" + b[1] + "', '" + asset + "', id, 'ASSIGNMENT', now(), '"
                        + UUID.randomUUID() + "' FROM membership WHERE organisation_id = '" + b[1] + "' LIMIT 1");
                s.execute("INSERT INTO damage_report (id, organisation_id, asset_id, event_id, occurred_on, cause, severity, description) "
                        + "VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "', '" + asset + "', '" + UUID.randomUUID()
                        + "', current_date, 'ACCIDENT', 'MINOR', 'Scratched top')");
                // its transfer settings, and the asset's lineage
                s.execute("INSERT INTO organisation_transfer_settings (id, organisation_id) VALUES ('" + UUID.randomUUID() + "', '"
                        + b[1] + "')");
                s.execute("INSERT INTO asset_lineage (id, organisation_id, lineage_id, asset_id, sequence) VALUES ('" + UUID.randomUUID()
                        + "', '" + b[1] + "', '" + UUID.randomUUID() + "', '" + asset + "', 1)");
                // a pending exit of it
                s.execute("INSERT INTO asset_exit (id, organisation_id, number, asset_id, exit_type, reason, exit_date, "
                        + "requested_by_membership_id, request_event_id) SELECT '" + UUID.randomUUID() + "', '" + b[1]
                        + "', 'EX-2026-00001', '" + asset + "', 'SCRAPPED', 'Broken', current_date, id, '" + UUID.randomUUID()
                        + "' FROM membership WHERE organisation_id = '" + b[1] + "' LIMIT 1");
                // a stock-take of the Head office counting the site, with the asset's line and a scan
                UUID stocktake = UUID.randomUUID();
                s.execute("INSERT INTO stocktake (id, organisation_id, number, name, branch_id, status) VALUES ('" + stocktake + "', '"
                        + b[1] + "', 'ST-2026-00001', 'Year end', '" + b[0] + "', 'COUNTING')");
                s.execute("INSERT INTO stocktake_scope (id, organisation_id, stocktake_id, branch_id, location_id) SELECT '"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + stocktake + "', '" + b[0] + "', id FROM location WHERE organisation_id = '"
                        + b[1] + "' LIMIT 1");
                s.execute("INSERT INTO stocktake_variance (id, organisation_id, stocktake_id, asset_id, expected) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + stocktake + "', '" + asset + "', true)");
                s.execute("INSERT INTO stocktake_scan (id, organisation_id, stocktake_id, client_id, method, asset_id, outcome, scanned_at) "
                        + "VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "', '" + stocktake + "', 'c1', 'TICK', '" + asset + "', 'FOUND', now())");
                // its code, the code settings, a pattern and a counter
                s.execute("INSERT INTO asset_code_alias (id, organisation_id, asset_id, code, scope_key, kind) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + asset + "', 'DESK-00001', 'ORG', 'CURRENT')");
                s.execute("INSERT INTO asset_code_setting (id, organisation_id) VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "')");
                s.execute("INSERT INTO code_pattern (id, organisation_id, pattern) VALUES ('" + UUID.randomUUID() + "', '"
                        + b[1] + "', '{CAT}-{SEQ:5}')");
                s.execute("INSERT INTO code_counter (id, organisation_id, counter_key, value) VALUES ('" + UUID.randomUUID()
                        + "', '" + b[1] + "', 'ORG|DESK-{5}', 1)");
                // a photo of the asset
                s.execute("INSERT INTO media (id, organisation_id, kind, content_type, size_bytes, sha256, storage_key, uploaded_by, "
                        + "target_type, target_id, attached_at) VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "', 'PHOTO', 'image/png', 16, '"
                        + "0".repeat(64) + "', 'org/" + b[1] + "/media/" + UUID.randomUUID() + ".png', '" + b[2] + "', 'asset', '"
                        + asset + "', now())");
                // the Owner's saved view
                s.execute("INSERT INTO saved_view (id, organisation_id, owner_membership_id, name) SELECT '" + UUID.randomUUID()
                        + "', '" + b[1] + "', id, 'My desks' FROM membership WHERE organisation_id = '" + b[1] + "'");
                // a repairer, the default days in transit, and the desk on its way to the repairer
                UUID party = UUID.randomUUID();
                s.execute("INSERT INTO third_party (id, organisation_id, name, type) VALUES ('" + party + "', '" + b[1]
                        + "', 'Kofi Repairs', 'VENDOR_REPAIRER')");
                s.execute("INSERT INTO movement_route_setting (id, organisation_id, expected_days) VALUES ('" + UUID.randomUUID()
                        + "', '" + b[1] + "', 3)");
                UUID movement = UUID.randomUUID();
                s.execute("INSERT INTO movement (id, organisation_id, number, type, status, from_branch_id, third_party_id, purpose) VALUES ('"
                        + movement + "', '" + b[1] + "', 'MV-2026-00001', 'THIRD_PARTY', 'REQUESTED', '" + b[0] + "', '" + party
                        + "', 'REPAIR')");
                s.execute("INSERT INTO movement_item (id, organisation_id, movement_id, asset_id, prior_status) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + movement + "', '" + asset + "', 'IN_USE')");
                s.execute("INSERT INTO movement_step (id, organisation_id, movement_id, step) VALUES ('" + UUID.randomUUID()
                        + "', '" + b[1] + "', '" + movement + "', 'REQUESTED')");
                // October's inventory snapshot, holding the desk
                UUID run = UUID.randomUUID();
                s.execute("INSERT INTO inventory_snapshot_run (id, organisation_id, period, taken_at, assets) VALUES ('" + run + "', '"
                        + b[1] + "', '2026-10-31', '2026-11-01T00:05:00Z', 1)");
                s.execute("INSERT INTO inventory_snapshot (id, organisation_id, run_id, asset_id, branch_id, status, sector_code, category_id) "
                        + "VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "', '" + run + "', '" + asset + "', '" + b[0] + "', 'IN_USE', "
                        + "'EDUCATION', '" + category + "')");
                // a request about personal data, and the owner's acceptance of the terms for the organisation
                s.execute("INSERT INTO data_request (id, organisation_id, requester_name, requester_contact, type, details, received_at, due_at) "
                        + "VALUES ('" + UUID.randomUUID() + "', '" + b[1] + "', 'Ama', 'ama@example.com', 'ACCESS', 'A copy', now(), now() + interval '40 days')");
                s.execute("INSERT INTO legal_acceptance (id, user_id, organisation_id, type, version, ip, channel) SELECT '" + UUID.randomUUID()
                        + "', user_id, organisation_id, 'TERMS', '0.1-draft', '127.0.0.1', 'WEB' FROM membership WHERE organisation_id = '"
                        + b[1] + "' LIMIT 1");
                // a finished data export
                s.execute("INSERT INTO data_export (id, organisation_id, status, storage_key) VALUES ('" + UUID.randomUUID() + "', '"
                        + b[1] + "', 'DONE', 'org/" + b[1] + "/exports/x.zip')");
                // an import with one problem in its report
                UUID job = UUID.randomUUID();
                s.execute("INSERT INTO import_job (id, organisation_id, sector_code, file_key, status) VALUES ('" + job + "', '"
                        + b[1] + "', 'EDUCATION', 'org/" + b[1] + "/imports/x.xlsx', 'INVALID')");
                s.execute("INSERT INTO import_row_error (id, organisation_id, import_job_id, row_number, message) VALUES ('"
                        + UUID.randomUUID() + "', '" + b[1] + "', '" + job + "', 3, 'Name is required')");
            }
            // C: a member with a branch, and no part in any transfer
            UUID branchC = UUID.randomUUID();
            s.execute("INSERT INTO branch (id, organisation_id, label, path, depth, name, type) VALUES ('" + branchC + "', '" + ORG_C
                    + "', 'b1', 'b1', 1, 'Head office', 'HEAD_OFFICE')");
            s.execute("INSERT INTO membership (id, organisation_id, user_id, role_code, home_branch_id) VALUES ('" + UUID.randomUUID()
                    + "', '" + ORG_C + "', '" + USER_C + "', 'OWNER', '" + branchC + "')");
            // A's transfers to B, each with an item and a file; the sent one also with both sides' decisions and events
            String creatorA = "(SELECT id FROM membership WHERE organisation_id = '" + ORG_A + "')";
            for (Object[] t : new Object[][]{{TRANSFER_SENT, "TR-2026-00001", "PENDING_RECEIVER", "now()"},
                    {TRANSFER_UNSENT, "TR-2026-00002", "CANCELLED", "NULL"}}) {
                s.execute("INSERT INTO org_transfer (id, number, sender_org_id, receiver_org_id, sender_org_name, sender_org_code, "
                        + "receiver_org_name, receiver_org_code, status, reason, sender_branch_id, created_by_membership_id, sent_at) VALUES ('"
                        + t[0] + "', '" + t[1] + "', '" + ORG_A + "', '" + ORG_B + "', 'Org', 'ORG-AAAAAA', 'Org', 'ORG-BBBBBB', '" + t[2]
                        + "', 'DONATION', '" + BRANCH_A + "', " + creatorA + ", " + t[3] + ")");
                UUID item = UUID.randomUUID();
                s.execute("INSERT INTO org_transfer_item (id, transfer_id, source_asset_id) VALUES ('" + item + "', '" + t[0] + "', '"
                        + assetA + "')");
                s.execute("INSERT INTO org_transfer_file (id, transfer_id, item_id, source_media_id, kind) VALUES ('" + UUID.randomUUID()
                        + "', '" + t[0] + "', '" + item + "', '" + UUID.randomUUID() + "', 'PHOTO')");
                s.execute("INSERT INTO org_transfer_event (id, transfer_id, type, visibility, at) VALUES ('" + UUID.randomUUID() + "', '"
                        + t[0] + "', 'CREATED', 'SENDER', now())");
            }
            s.execute("INSERT INTO org_transfer_approval (id, transfer_id, side, membership_id, decision, decided_at) SELECT '"
                    + UUID.randomUUID() + "', '" + TRANSFER_SENT + "', 'SENDER', id, 'APPROVED', now() FROM membership WHERE organisation_id = '"
                    + ORG_A + "'");
            s.execute("INSERT INTO org_transfer_approval (id, transfer_id, side, membership_id, decision, decided_at) SELECT '"
                    + UUID.randomUUID() + "', '" + TRANSFER_SENT + "', 'RECEIVER', id, 'CHANGES_REQUESTED', now() FROM membership "
                    + "WHERE organisation_id = '" + ORG_B + "'");
            for (String visibility : List.of("BOTH", "RECEIVER")) {
                s.execute("INSERT INTO org_transfer_event (id, transfer_id, type, visibility, at) VALUES ('" + UUID.randomUUID() + "', '"
                        + TRANSFER_SENT + "', 'SENT', '" + visibility + "', now())");
            }
        }
    }

    @Test
    void aThirdOrganisationSeesAndWritesNothingOfATransfer() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_C, USER_C);
            for (String table : TRANSFER_TABLES) {
                assertEquals(0, count(c, "SELECT count(*) FROM " + table), table + " shows C a transfer between A and B");
            }
            assertEquals(0, update(c, "UPDATE org_transfer SET status = 'CANCELLED' WHERE id = '" + TRANSFER_SENT + "'"));
            SQLException forged = assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO org_transfer (id, number, sender_org_id, receiver_org_id, sender_org_name, sender_org_code, receiver_org_name, "
                            + "receiver_org_code, reason, sender_branch_id, created_by_membership_id) VALUES ('" + UUID.randomUUID()
                            + "', 'TR-2026-09999', '" + ORG_A + "', '" + ORG_B + "', 'Org', 'ORG-AAAAAA', 'Org', 'ORG-BBBBBB', 'DONATION', '"
                            + BRANCH_A + "', '" + UUID.randomUUID() + "')"));
            assertTrue(forged.getMessage().contains("row-level security"), forged.getMessage());
            c.rollback();
            bind(c, ORG_C, USER_C);
            SQLException event = assertThrows(SQLException.class, () -> exec(c, "INSERT INTO org_transfer_event (id, transfer_id, type, at) "
                    + "VALUES ('" + UUID.randomUUID() + "', '" + TRANSFER_SENT + "', 'FORGED', now())"));
            assertTrue(event.getMessage().contains("row-level security"), event.getMessage());
            c.rollback();
        }
    }

    @Test
    void theReceiverSeesASentTransferAndItsSideOnly() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_B, USER_B);
            // never the draft, even cancelled (V44: sent_at, not the status)
            assertEquals(1, count(c, "SELECT count(*) FROM org_transfer"));
            assertEquals(0, count(c, "SELECT count(*) FROM org_transfer WHERE id = '" + TRANSFER_UNSENT + "'"));
            assertEquals(1, count(c, "SELECT count(*) FROM org_transfer_item"));
            assertEquals(1, count(c, "SELECT count(*) FROM org_transfer_file"));
            // its own decisions, not the sender's approvals; the events for both sides and its own
            assertEquals(1, count(c, "SELECT count(*) FROM org_transfer_approval WHERE side = 'RECEIVER'"));
            assertEquals(0, count(c, "SELECT count(*) FROM org_transfer_approval WHERE side = 'SENDER'"));
            assertEquals(2, count(c, "SELECT count(*) FROM org_transfer_event"));
            assertEquals(0, count(c, "SELECT count(*) FROM org_transfer_event WHERE visibility = 'SENDER'"));
            // and never the sender's asset behind an item
            assertEquals(0, count(c, "SELECT count(*) FROM asset WHERE id = '" + assetA + "'"));
            // a receiver writes only its own side's decision
            SQLException approval = assertThrows(SQLException.class, () -> exec(c, "INSERT INTO org_transfer_approval (id, transfer_id, side, "
                    + "membership_id, decision, decided_at) VALUES ('" + UUID.randomUUID() + "', '" + TRANSFER_SENT + "', 'SENDER', '"
                    + UUID.randomUUID() + "', 'APPROVED', now())"));
            assertTrue(approval.getMessage().contains("row-level security"), approval.getMessage());
            c.rollback();
        }
    }

    @Test
    void theSenderSeesAllItsTransfersButNotTheReceiversOwnEvents() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_A, USER_A);
            assertEquals(2, count(c, "SELECT count(*) FROM org_transfer"));
            assertEquals(2, count(c, "SELECT count(*) FROM org_transfer_item"));
            assertEquals(2, count(c, "SELECT count(*) FROM org_transfer_file"));
            assertEquals(2, count(c, "SELECT count(*) FROM org_transfer_approval"), "both sides' decisions");
            assertEquals(0, count(c, "SELECT count(*) FROM org_transfer_event WHERE visibility = 'RECEIVER'"));
            assertEquals(3, count(c, "SELECT count(*) FROM org_transfer_event"));
            c.rollback();
        }
    }

    @Test
    void organisationACannotReadAnyRowOfOrganisationB() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_A, USER_A);
            for (String table : TENANT_TABLES) {
                String column = table.equals("organisation") ? "id" : "organisation_id";
                assertEquals(0, count(c, "SELECT count(*) FROM " + table + " WHERE " + column + " = '" + ORG_B + "'"),
                        table + " leaks organisation B's rows");
            }
            assertEquals(1, count(c, "SELECT count(*) FROM branch"), "A sees its own branch");
            c.rollback();
        }
    }

    @Test
    void organisationACannotWriteRowsForOrganisationB() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_A, USER_A);
            SQLException insert = assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO branch (id, organisation_id, label, path, depth, name, type) VALUES ('"
                            + UUID.randomUUID() + "', '" + ORG_B + "', 'b9', 'b9', 1, 'Intruder', 'BRANCH')"));
            assertTrue(insert.getMessage().contains("row-level security"), insert.getMessage());
            c.rollback();

            bind(c, ORG_A, USER_A);
            assertEquals(0, update(c, "UPDATE branch SET name = 'Changed' WHERE id = '" + BRANCH_B + "'"));
            assertEquals(0, update(c, "DELETE FROM branch WHERE id = '" + BRANCH_B + "'"));
            c.rollback();
        }
    }

    @Test
    void withoutATenantNothingIsVisible() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            for (String table : TENANT_TABLES) {
                assertEquals(0, count(c, "SELECT count(*) FROM " + table), table + " is visible without a tenant");
            }
            for (String table : TRANSFER_TABLES) {
                assertEquals(0, count(c, "SELECT count(*) FROM " + table), table + " is visible without a tenant");
            }
            // a setting used earlier on the connection reads as '' afterwards: still nothing, and no cast error
            bind(c, ORG_A, USER_A);
            c.commit();
            assertEquals(0, count(c, "SELECT count(*) FROM branch"));
            c.rollback();
        }
    }

    @Test
    void auditLogIsAppendOnlyForTheApp() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, ORG_A, USER_A);
            assertThrows(SQLException.class, () -> exec(c, "UPDATE audit_log SET action = 'X'"));
            c.rollback();
            bind(c, ORG_A, USER_A);
            assertThrows(SQLException.class, () -> exec(c, "DELETE FROM audit_log"));
            c.rollback();
        }
    }

    @Test
    void aUserSeesTheirOwnMembershipsInOtherOrganisationsOnly() throws SQLException {
        try (Connection c = TestDatabases.connectAsApp(url)) {
            c.setAutoCommit(false);
            bind(c, null, USER_B);
            assertEquals(1, count(c, "SELECT count(*) FROM membership"));
            assertEquals(1, count(c, "SELECT count(*) FROM organisation"), "the switcher lists B's own organisation");
            assertEquals(0, count(c, "SELECT count(*) FROM branch"));
            c.rollback();
        }
    }

    private static void bind(Connection c, UUID org, UUID user) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.current_org', ?, true), set_config('app.current_user', ?, true)")) {
            ps.setString(1, org == null ? "" : org.toString());
            ps.setString(2, user == null ? "" : user.toString());
            ps.execute();
        }
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static int update(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            return st.executeUpdate(sql);
        }
    }
}
