package com.pointregister.webhook.application;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A sample body of each event, as receivers get it, for the event list and the developer docs page. The values follow
 * the demo data (a laptop of the head office, the finance office); the ids are fixed so the samples never change.
 */
final class WebhookSamples {
    private WebhookSamples() {
    }

    private static final String ASSET_ID = "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d20";
    private static final String BRANCH_ID = "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d22";
    private static final String OTHER_BRANCH_ID = "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d26";

    static Map<String, Object> of(String type) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d40");
        body.put("type", type);
        body.put("sequence", 48213L);
        body.put("createdAt", "2026-12-08T16:30:00Z");
        body.put("organisationId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d41");
        body.put("data", data(type));
        return body;
    }

    private static Map<String, Object> asset(String type) {
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("id", ASSET_ID);
        asset.put("code", "LAP-00042");
        asset.put("name", "Dell Latitude 5440");
        asset.put("status", type.equals(WebhookRules.ASSET_DISPOSED) ? "DISPOSED" : "IN_USE");
        asset.put("sectorCode", "GENERAL_BUSINESS");
        asset.put("categoryId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d21");
        asset.put("categoryName", "Laptops");
        asset.put("branchId", BRANCH_ID);
        asset.put("branchName", "Head office");
        asset.put("locationId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d23");
        asset.put("locationName", "Finance office");
        asset.put("holderMembershipId", type.equals(WebhookRules.ASSET_TRANSFERRED) ? "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d24" : null);
        asset.put("holderName", type.equals(WebhookRules.ASSET_TRANSFERRED) ? "Ama Owusu" : null);
        asset.put("version", 7L);
        return asset;
    }

    private static Map<String, Object> data(String type) {
        Map<String, Object> data = new LinkedHashMap<>();
        switch (type) {
            case WebhookRules.ASSET_CREATED, WebhookRules.ASSET_UPDATED, WebhookRules.ASSET_MOVED, WebhookRules.ASSET_TRANSFERRED,
                 WebhookRules.ASSET_DISPOSED -> {
                data.put("asset", asset(type));
                Map<String, Object> cause = new LinkedHashMap<>();
                cause.put("ledgerEventId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d31");
                cause.put("ledgerEventType", switch (type) {
                    case WebhookRules.ASSET_CREATED -> "REGISTERED";
                    case WebhookRules.ASSET_UPDATED -> "UPDATED";
                    case WebhookRules.ASSET_MOVED -> "MOVEMENT_RECEIVED";
                    case WebhookRules.ASSET_TRANSFERRED -> "ASSIGNED";
                    default -> "DISPOSED";
                });
                data.put("cause", cause);
                if (type.equals(WebhookRules.ASSET_MOVED)) {
                    data.put("changes", Map.of("locationId", List.of("0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d25", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d23")));
                }
                if (type.equals(WebhookRules.ASSET_UPDATED)) {
                    Map<String, Object> changes = new LinkedHashMap<>();
                    changes.put("currentCondition", List.of("GOOD", "FAIR"));
                    changes.put("attributes.serialNumber", List.of("5CD3401XYZ", "5CD3401XZZ"));
                    data.put("changes", changes);
                }
            }
            case WebhookRules.MOVEMENT_APPROVED, WebhookRules.MOVEMENT_DISPATCHED, WebhookRules.MOVEMENT_RECEIVED -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d50");
                m.put("number", "MV-2026-00318");
                m.put("type", "BRANCH_TO_BRANCH");
                m.put("status", switch (type) {
                    case WebhookRules.MOVEMENT_APPROVED -> "APPROVED";
                    case WebhookRules.MOVEMENT_DISPATCHED -> "IN_TRANSIT";
                    default -> "COMPLETED";
                });
                m.put("fromBranchId", BRANCH_ID);
                m.put("toBranchId", OTHER_BRANCH_ID);
                m.put("toLocationId", null);
                m.put("thirdPartyId", null);
                m.put("expectedOn", "2026-12-10");
                data.put("movement", m);
                switch (type) {
                    case WebhookRules.MOVEMENT_APPROVED -> {
                        data.put("approvedAt", "2026-12-08T09:12:00Z");
                        data.put("automatic", false);
                        data.put("assetIds", List.of(ASSET_ID, "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d51"));
                    }
                    case WebhookRules.MOVEMENT_DISPATCHED -> {
                        data.put("dispatchedBy", "kofi.mensah@ridgeview.example");
                        data.put("dispatchedAt", "2026-12-08T11:40:00Z");
                        data.put("assets", 2);
                        data.put("leftBehind", 0);
                        data.put("carrier", "Ridgeview fleet");
                        data.put("vehicleRegistration", "GR 4521-24");
                        data.put("waybillNumber", "WB-77120");
                    }
                    default -> {
                        data.put("receivedNow", 2);
                        data.put("received", 2);
                        data.put("short", 0);
                        data.put("damaged", 0);
                        data.put("onTheWay", 0);
                        data.put("receivedBy", "esi.boateng@ridgeview.example");
                        data.put("locationId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d27");
                    }
                }
            }
            case WebhookRules.STOCKTAKE_COMPLETED -> {
                data.put("stocktake", Map.of("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d60", "number", "ST-2026-00012",
                        "name", "Head office year-end count", "branchId", BRANCH_ID, "closedAt", "2026-12-08T17:05:00Z"));
                data.put("expected", 412);
                data.put("found", 405);
                data.put("foundElsewhere", 6);
                data.put("missing", 7);
                data.put("unexpected", 3);
                data.put("link", "/api/v1/stocktakes/0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d60/variance");
            }
            case WebhookRules.WORK_ORDER_CREATED, WebhookRules.WORK_ORDER_CLOSED -> {
                Map<String, Object> wo = new LinkedHashMap<>();
                wo.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d30");
                wo.put("number", "WO-2026-00117");
                wo.put("type", "CORRECTIVE");
                wo.put("priority", "HIGH");
                wo.put("status", type.equals(WebhookRules.WORK_ORDER_CREATED) ? "OPEN" : "CLOSED");
                wo.put("title", "Replace the battery");
                wo.put("assetId", ASSET_ID);
                wo.put("assetCode", "LAP-00042");
                wo.put("assetName", "Dell Latitude 5440");
                wo.put("branchId", BRANCH_ID);
                wo.put("sectorCode", "GENERAL_BUSINESS");
                wo.put("assigneeMembershipId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d32");
                wo.put("assigneeName", "Yaw Asante");
                wo.put("dueDate", "2026-12-12");
                if (type.equals(WebhookRules.WORK_ORDER_CREATED)) {
                    wo.put("planId", null);
                    wo.put("faultRequestId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d33");
                } else {
                    wo.put("completedAt", "2026-12-08T14:05:00Z");
                    wo.put("closedAt", "2026-12-08T16:30:00Z");
                }
                wo.put("currency", "GHS");
                data.put("workOrder", wo);
            }
            case WebhookRules.DEPRECIATION_POSTED -> {
                Map<String, Object> run = new LinkedHashMap<>();
                run.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d70");
                run.put("number", "DR-2026-11");
                run.put("period", "2026-11");
                run.put("bookId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d71");
                run.put("bookName", "Accounting book");
                run.put("bookType", "ACCOUNTING");
                run.put("totalCharge", 48250.75);
                run.put("lineCount", 1284);
                run.put("postedAt", "2026-12-02T10:00:00Z");
                data.put("run", run);
                data.put("journal", Map.of("sourceType", "RUN", "sourceId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d70", "date", "2026-11-30"));
            }
            case WebhookRules.JOURNAL_EXPORTED -> {
                Map<String, Object> export = new LinkedHashMap<>();
                export.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d80");
                export.put("number", "JE-2026-00011");
                export.put("periodFrom", "2026-11-01");
                export.put("periodTo", "2026-11-30");
                export.put("format", "CSV");
                export.put("lineCount", 96);
                export.put("totalDebit", 61420.10);
                data.put("export", export);
                data.put("link", "/api/v1/finance/journal-exports/0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d80");
            }
            case WebhookRules.TRANSFER_INCOMING -> {
                Map<String, Object> transfer = new LinkedHashMap<>();
                transfer.put("id", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1d90");
                transfer.put("number", "TR-2026-00004");
                transfer.put("reason", "SALE");
                transfer.put("price", 12000.00);
                transfer.put("currency", "GHS");
                transfer.put("expiresAt", "2026-12-22T16:30:00Z");
                transfer.put("suggestedBranchId", BRANCH_ID);
                data.put("transfer", transfer);
                data.put("senderOrganisation", Map.of("name", "Lakeside Academy", "code", "LKS-4821"));
                data.put("assetCount", 14);
            }
            case WebhookRules.IMPORT_COMPLETED -> {
                data.put("importId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1da0");
                data.put("kind", "CREATE");
                data.put("created", 5000);
                data.put("updated", 0);
                data.put("failed", 0);
                data.put("rows", 5000);
                data.put("branchId", null);
                data.put("sectorCode", "GENERAL_BUSINESS");
                data.put("fileName", "register-2026.xlsx");
                data.put("link", "/api/v1/imports/0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1da0");
            }
            default -> {
                data.put("endpointId", "0193f0a2-6b1c-7d3e-9a41-2f5c8b7e1db0");
                data.put("message", "A test event from Point Register.");
            }
        }
        return data;
    }
}
