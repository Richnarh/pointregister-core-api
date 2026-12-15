package com.pointregister.report.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every table a report prints, defined once: its columns (header, relative width, numbers aligned right) and the page
 * it sits on. The reports build their tables from these ({@link ReportDocument.TableBuilder}), and
 * {@link ReportDesigns} turns each into a JasperReports section design in the house style, so the PDF and the Excel
 * workbook always have the same columns. Change a layout, then run {@code ReportDesignTool} to rebuild the designs.
 */
public final class ReportLayouts {

    /** A column: its default header (a report may name it differently), its relative width, numbers aligned right. */
    public record Col(String header, float width, boolean numeric) {
    }

    /** A table layout: its design's name ({@code section_<id>}), its columns, and whether it sits on a portrait page. */
    public record Layout(String id, boolean portrait, List<Col> columns) {
        public String design() {
            return "section_" + id;
        }
    }

    private static final Map<String, Layout> ALL = new LinkedHashMap<>();

    private static Layout landscape(String id, Col... cols) {
        Layout l = new Layout(id, false, List.of(cols));
        if (ALL.put(id, l) != null) throw new IllegalStateException("Two layouts called " + id);
        return l;
    }

    private static Layout portrait(String id, Col... cols) {
        Layout l = new Layout(id, true, List.of(cols));
        if (ALL.put(id, l) != null) throw new IllegalStateException("Two layouts called " + id);
        return l;
    }

    private static Col t(String header, float width) {
        return new Col(header, width, false);
    }

    private static Col n(String header, float width) {
        return new Col(header, width, true);
    }

    // ---- registers

    public static final Layout REGISTER = landscape("register", t("Code", 15), t("Name", 21), t("Sector", 13), t("Category", 15),
            t("Branch", 13), t("Location", 13), t("Custodian", 13), t("Status", 11), t("Condition", 11), t("Acquired", 13),
            n("Cost", 13), t("Cur.", 6), t("Where now", 19));
    public static final Layout MISSING = landscape("missing", t("Code", 15), t("Name", 21), t("Sector", 13), t("Category", 15),
            t("Branch", 13), t("Location", 13), t("Custodian", 13), t("Status", 11), t("Condition", 11), t("Acquired", 13),
            n("Cost", 13), t("Cur.", 6), t("Missing since", 19));

    // ---- inventory lines (the first header names the level: Branch, Location, Custodian ...)

    public static final Layout LINES = landscape("lines", t("Line", 30), n("Own", 8), n("Total", 8), t("Cost (total)", 22),
            n("In use", 9), n("In store", 9), n("Under repair", 9), n("Missing", 9), n("In transit", 9), n("With third party", 9));
    public static final Layout LOCATION_ASSETS = landscape("location_assets", t("Location", 20), t("Code", 15), t("Name", 24),
            t("Category", 15), t("Custodian", 15), t("Status", 11), t("Condition", 11), n("Cost", 13), t("Cur.", 6));
    public static final Layout CUSTODIAN_ASSETS = landscape("custodian_assets", t("Custodian", 18), t("Code", 15), t("Name", 24),
            t("Category", 15), t("Branch", 15), t("Status", 11), t("Condition", 11), n("Cost", 13), t("Cur.", 6));

    // ---- stock-take

    public static final Layout STOCKTAKE_RESULT = landscape("stocktake_result", t("Result", 20), n("Assets", 10), t("Cost", 30));
    public static final Layout STOCKTAKE_LINES = landscape("stocktake_lines", t("Code", 12), t("Name", 19), t("Category", 12),
            t("Result", 11), t("Expected", 7), t("First scanned", 12), t("Counted by", 13), t("Condition", 9), t("Resolution", 11),
            t("Settled by", 13), t("Note", 18));
    public static final Layout STOCKTAKE_UNKNOWN = landscape("stocktake_unknown", t("Code scanned", 22), t("Outcome", 18), t("Asset", 16),
            t("Note", 44));

    // ---- movements (the overview's export)

    public static final Layout MOVEMENT_TOTALS = landscape("movement_totals", t("Figure", 30), n("Assets", 10), n("Value", 14));
    public static final Layout MOVEMENT_LIST = landscape("movement_list", t("Number", 15), t("Type", 14), t("Status", 13),
            t("From", 16), t("To", 18), t("Requested", 15), t("Dispatched", 15), t("Expected", 13), n("Assets", 8),
            n("Exceptions", 11), n("Value", 13), t("Cur.", 6), t("Overdue", 9));
    public static final Layout MOVEMENT_BRANCHES = landscape("movement_branches", t("Branch", 30), n("Away (own)", 10),
            n("Away (with below)", 12), n("Value (with below)", 14));
    public static final Layout MOVEMENT_ROUTES = landscape("movement_routes", t("From", 20), t("To", 20), n("Movements", 10),
            n("Assets", 10), n("Avg days in transit", 12));
    public static final Layout MOVEMENT_AGE = landscape("movement_age", t("Days away", 14), n("Movements", 10));
    public static final Layout MOVEMENT_OVERDUE = landscape("movement_overdue", t("Number", 15), t("Type", 14), t("From", 18),
            t("To", 18), t("Expected", 11), n("Days away", 10), n("Value", 13));
    public static final Layout MOVEMENT_PARTIES = landscape("movement_parties", t("Third party", 30), n("Assets", 10), n("Value", 14));
    public static final Layout MOVEMENT_TREND = landscape("movement_trend", t("Week from", 12), n("Started", 10), n("Completed", 10));

    // ---- the audit pack's own sheets (Excel only, but kept here so they can be printed too)

    public static final Layout EXITS = landscape("exits", t("Number", 14), t("Code", 15), t("Asset", 20), t("Type", 14),
            t("Status", 15), t("Date", 11), n("Proceeds", 12), n("Book value", 12), t("Cur.", 6), t("Reason", 22));
    public static final Layout DAMAGE = landscape("damage", t("Code", 15), t("Asset", 20), t("Occurred", 11), t("Cause", 14),
            t("Severity", 12), t("Status", 10), n("Estimate", 12), t("Cur.", 6), t("Resolution", 14), t("Description", 26));
    public static final Layout STOCKTAKES = landscape("stocktakes", t("Number", 14), t("Name", 22), t("Branch", 18), t("Status", 12),
            t("Started", 15), t("Closed", 15), n("Found", 9), n("Wrong location", 11), n("Unexpected", 11), n("Missing", 9));

    // ---- the asset passport

    public static final Layout PASSPORT_HISTORY = portrait("passport_history", t("#", 4), t("When", 16), t("Event", 20), t("By", 22),
            t("Changes", 56));
    public static final Layout PASSPORT_CUSTODY = portrait("passport_custody", t("Kind", 12), t("Out", 14), t("Due", 14),
            t("Returned", 14), t("Condition out", 12), t("Condition back", 12), t("Acknowledged", 14));
    public static final Layout PASSPORT_MOVEMENTS = portrait("passport_movements", t("Number", 14), t("Type", 14), t("Status", 12),
            t("From", 18), t("To", 18), t("Requested", 14), t("Dispatched", 14));
    public static final Layout PASSPORT_DAMAGE = portrait("passport_damage", t("Occurred", 10), t("Cause", 14), t("Severity", 12),
            t("Status", 10), n("Estimate", 12), t("Resolution", 14), t("Description", 40));

    // ---- movement documents

    public static final Layout GATE_PASS = portrait("gate_pass", t("#", 4), t("Code", 14), t("Asset", 40), t("Category", 26),
            t("Condition", 14));
    public static final Layout TRANSFER_NOTE = portrait("transfer_note", t("#", 4), t("Code", 14), t("Asset", 32), n("Value", 14),
            t("Out", 10), t("In", 10), t("Status", 16));

    // ---- maintenance (Phase 6)

    public static final Layout MAINT_WORK_ORDERS = landscape("maint_work_orders", t("Number", 13), t("Type", 11), t("Priority", 8),
            t("Status", 11), t("Code", 13), t("Asset", 18), t("Branch", 13), t("Created", 10), t("Due", 10), t("Completed", 10), n("Cost", 11));
    public static final Layout MAINT_OVERDUE = landscape("maint_overdue", t("Number", 13), t("Type", 11), t("Code", 13), t("Asset", 20),
            t("Branch", 14), t("Assigned to", 16), t("Due", 11), n("Days late", 9));
    public static final Layout MAINT_COSTS = landscape("maint_costs", t("Group", 30), n("Work orders", 10), n("Labour", 12), n("Parts", 12),
            n("Vendor", 12), n("Other", 12), n("Total", 13));
    public static final Layout MAINT_REPAIR_REPLACE = landscape("maint_repair_replace", t("Code", 14), t("Asset", 24), t("Branch", 16),
            n("Asset cost", 13), n("12-month cost", 13), n("Threshold", 13), n("% of cost", 9));
    public static final Layout MAINT_DOWNTIME = landscape("maint_downtime", t("Group", 34), n("Downtimes", 10), n("Down hours", 12),
            n("Scheduled hours", 14), n("Uptime %", 10));
    public static final Layout MAINT_VENDORS = landscape("maint_vendors", t("Vendor", 26), n("Work orders", 10), n("Response met", 11),
            n("Response missed", 11), n("Resolution met", 11), n("Resolution missed", 11), n("Met %", 8), n("Cost", 12));
    public static final Layout MAINT_STOCK = landscape("maint_stock", t("Store", 18), t("Part number", 14), t("Part", 24), t("Unit", 8),
            n("On hand", 10), n("Average cost", 11), n("Value", 12), n("Minimum", 9));
    public static final Layout MAINT_PART_MOVEMENTS = landscape("maint_part_movements", t("When", 14), t("Store", 15), t("Part number", 12),
            t("Part", 18), t("Type", 11), n("Quantity", 9), n("Unit cost", 10), n("Value", 11), t("Work order", 12), t("By", 14));
    public static final Layout MAINT_BELOW_MINIMUM = landscape("maint_below_minimum", t("Store", 18), t("Part number", 14), t("Part", 26),
            n("On hand", 10), n("Minimum", 10), n("Reorder level", 11), n("Suggested order", 11));
    public static final Layout MAINT_CALIBRATION = landscape("maint_calibration", t("Code", 14), t("Asset", 22), t("Branch", 15), t("Plan", 20),
            t("Last done", 11), t("Next due", 11), t("Last work order", 14));

    // ---- transfers between organisations

    /** The transfer certificate's assets: the sender's code and the receiver's, what it is and how it arrived. */
    public static final Layout TRANSFER_CERTIFICATE = portrait("transfer_certificate", t("#", 4), t("Sender's code", 16),
            t("Receiver's code", 16), t("Asset", 34), t("Serial number", 18), t("Condition", 12));

    // ---- finance (Phase 7)

    /** The fixed asset schedule: the movement of net book value per group, with the difference that should be 0. */
    public static final Layout FIN_SCHEDULE = landscape("fin_schedule", t("Group", 24), n("Opening", 12), n("Additions", 11), n("Depreciation", 12),
            n("Revaluation", 11), n("Impairment", 11), n("Disposals", 11), n("Closing", 12), n("Difference", 9));
    public static final Layout FIN_COST_SCHEDULE = landscape("fin_cost_schedule", t("Group", 30), n("Opening cost", 14),
            n("Opening accumulated", 14), n("Closing cost", 14), n("Closing accumulated", 14), n("Closing NBV", 14));
    public static final Layout FIN_DEPRECIATION = landscape("fin_depreciation", t("Run", 13), t("Month", 9), t("Code", 12), t("Asset", 21),
            t("Category", 14), t("Branch", 13), t("Kind", 9), n("Months", 6), n("Charge", 11), n("NBV after", 11));
    public static final Layout FIN_FORECAST = landscape("fin_forecast", t("Code", 13), t("Asset", 25), t("Category", 16), t("Method", 14),
            t("Year", 7), n("Charge", 12), n("NBV at year end", 13));
    public static final Layout FIN_NBV_REGISTER = landscape("fin_nbv_register", t("Code", 12), t("Asset", 24), t("Category", 15),
            t("Branch", 14), t("In service", 10), n("Cost", 12), n("Accumulated", 12), n("NBV", 12));
    public static final Layout FIN_ADDITIONS = landscape("fin_additions", t("Date", 10), t("Code", 12), t("Asset", 24), t("Category", 15),
            t("Branch", 14), t("Kind", 12), n("Amount", 12));
    public static final Layout FIN_DISPOSALS = landscape("fin_disposals", t("Number", 13), t("Date", 10), t("Code", 12), t("Asset", 19),
            t("Method", 10), t("Buyer", 14), n("Proceeds", 11), n("NBV", 11), n("Gain or loss", 11));
    public static final Layout FIN_CAPITAL_ALLOWANCE = landscape("fin_capital_allowance", t("Class", 8), t("Pool", 14), n("Opening WDV", 10),
            n("Additions", 10), n("Disposal proceeds", 10), n("Repairs added", 9), t("Days", 5), n("Allowance", 10), n("Balancing charge", 9),
            n("Closing WDV", 10), t("Note", 9), t("Status", 6));
    public static final Layout FIN_REVALUATIONS = landscape("fin_revaluations", t("Date", 10), t("Type", 14), t("Code", 12), t("Asset", 22),
            t("Valuer", 16), n("NBV before", 12), n("NBV after", 12), n("Change", 12));
    public static final Layout FIN_NON_CAPITALISED = landscape("fin_non_capitalised", t("Code", 13), t("Asset", 26), t("Category", 16),
            t("Branch", 15), t("Acquired", 10), n("Cost", 12));
    public static final Layout FIN_RECONCILIATION = portrait("fin_reconciliation", t("Check", 40), n("Register", 15), n("Books", 15),
            n("Journal", 15), n("Difference", 15));
    /** The disposal certificate's assets and their share of the proceeds. */
    public static final Layout DISPOSAL_CERTIFICATE = portrait("disposal_certificate", t("#", 4), t("Code", 15), t("Asset", 35),
            t("Serial number", 18), n("Proceeds", 14));
    /** The Banking pack's CISD inventory: information assets, software licences, data wipes; and the data-wipe certificate. */
    public static final Layout BANK_CISD_ASSETS = landscape("bank_cisd_assets", t("Code", 11), t("Device", 16), t("Kind", 10), t("Branch", 10),
            t("Custodian", 12), t("Hostname", 10), t("IP address", 9), t("Data held", 9), t("Encrypted", 6), t("Support ends", 7));
    public static final Layout BANK_CISD_LICENCES = landscape("bank_cisd_licences", t("Licence", 26), t("Reference", 18), n("Seats", 8),
            n("In use", 8), n("Free", 8), t("Expires", 12), t("State", 10), t("Branch", 10));
    public static final Layout BANK_CISD_WIPES = landscape("bank_cisd_wipes", t("Certificate", 14), t("Date", 10), t("Code", 12), t("Device", 24),
            t("Method", 10), t("Performed by", 18), t("Verified", 12));
    public static final Layout BANK_WIPE_CERTIFICATE = portrait("bank_wipe_certificate", t("Item", 32), t("Detail", 68));
    /** The Public Sector pack: the PFM Act register, the Auditor-General's audit pack and the board of survey report. */
    public static final Layout PS_PFM_REGISTER = landscape("ps_pfm_register", t("Code", 8), t("Description", 13), t("Embossed no.", 8), t("Serial no.", 8),
            t("Location", 10), t("Acquired", 7), t("Funding", 6), n("Cost", 8), n("Depreciation", 8), n("NBV", 8), t("Status", 7), t("Condition", 7),
            t("Usage", 6), t("Assigned to", 10));
    public static final Layout PS_PFM_LAND = landscape("ps_pfm_land", t("Code", 9), t("Description", 16), t("Tenure", 10), t("Title / conveyance", 12),
            t("Address", 12), t("Area (acres)", 7), t("Acquired", 8), n("Cost", 10), t("Lease", 16));
    public static final Layout PS_PFM_SUMMARY = landscape("ps_pfm_summary", t("PFM class", 30), n("Assets", 10), n("Cost", 20), n("Depreciation", 20),
            n("NBV", 20));
    public static final Layout PS_AUDIT_ADDITIONS = landscape("ps_audit_additions", t("Code", 12), t("Asset", 26), t("PFM class", 16), t("Branch", 14),
            t("Acquired", 10), t("Funding", 10), n("Cost", 12));
    public static final Layout PS_AUDIT_DISPOSALS = landscape("ps_audit_disposals", t("Number", 12), t("Date", 10), t("Code", 12), t("Asset", 24),
            t("Method", 12), n("Proceeds", 14), t("Status", 16));
    public static final Layout PS_AUDIT_MOVEMENTS = landscape("ps_audit_movements", t("Number", 13), t("Dispatched", 11), t("From", 17), t("To", 17),
            t("Received", 11), n("Assets", 9), t("Status", 22));
    public static final Layout PS_AUDIT_EXCEPTIONS = landscape("ps_audit_exceptions", t("Code", 12), t("Asset", 26), t("Branch", 15), t("Issue", 30),
            t("Since", 17));
    public static final Layout PS_AUDIT_SURVEYS = landscape("ps_audit_surveys", t("Number", 13), t("Convened", 11), t("Branch", 16), t("Status", 11),
            n("Assets", 9), n("Keep", 8), n("Repair", 8), n("Dispose", 8), n("Missing", 8), t("Approved", 8));
    public static final Layout PS_SURVEY_ITEMS = landscape("ps_survey_items", t("Code", 9), t("Asset", 15), t("Embossed no.", 9), t("Location", 11),
            t("Acquired", 8), n("Cost", 9), n("Book value", 9), n("Est. value", 9), t("Condition", 7), t("Finding (cause)", 13), t("Recommendation", 12),
            t("Remarks", 11));
    /** The Religious pack: a letter of appreciation's items, a hire receipt, a posting's handover. */
    public static final Layout REL_LETTER_ITEMS = portrait("rel_letter_items", t("Item", 40), t("Code", 18), t("Received", 18), n("Value", 24));
    public static final Layout REL_RECEIPT = portrait("rel_receipt", t("Item", 65), n("Amount", 35));
    public static final Layout REL_POSTING_ITEMS = portrait("rel_posting_items", t("Code", 18), t("Item", 42), t("From", 20), t("To", 20));
    /** The NGO pack: the assets of a project handover certificate. */
    public static final Layout NGO_HANDOVER_ITEMS = portrait("ngo_handover_items", t("#", 5), t("Code", 17), t("Asset", 38), t("Serial number", 22),
            t("Condition", 18));
    /** The General Business pack: the assets of a leaver's clearance certificate. */
    public static final Layout BIZ_CLEARANCE_ITEMS = portrait("biz_clearance_items", t("#", 5), t("Code", 16), t("Asset", 33), t("Outcome", 22),
            t("Condition", 12), t("Charge", 12));

    /** Billing: an invoice's lines and its totals. */
    public static final Layout BILLING_INVOICE_LINES = portrait("billing_invoice_lines", t("Item", 44), t("Period", 26), n("Discount", 13),
            n("Amount", 17));
    public static final Layout BILLING_TOTALS = portrait("billing_totals", t("Item", 70), n("Amount", 30));

    private ReportLayouts() {
    }

    /** Every layout, in the order defined. */
    public static List<Layout> all() {
        return List.copyOf(ALL.values());
    }
}
