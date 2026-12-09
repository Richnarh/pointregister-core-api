package com.pointregister.webhook.application;

import com.pointregister.factory.CrudService;
import com.pointregister.maintenance.application.WorkOrderListener;
import com.pointregister.maintenance.domain.WorkOrder;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code work_order.closed}: raised from the work order's timeline when it is closed, in the closing transaction, for
 * the endpoints that want it. The data is the work order as it stands closed, with its asset's code and name.
 */
@Component
class WorkOrderWebhooks implements WorkOrderListener {
    private final WebhookOutbox outbox;
    private final CrudService cs;

    WorkOrderWebhooks(WebhookOutbox outbox, CrudService cs) {
        this.outbox = outbox;
        this.cs = cs;
    }

    @Override
    public void onStep(WorkOrder w, String step, Map<String, ?> data) {
        if (!"CLOSED".equals(step) || !outbox.wants(w.getOrganisationId(), WebhookRules.WORK_ORDER_CLOSED)) return;
        var asset = cs.sql("SELECT code, name FROM asset WHERE id = :id").param("id", w.getAssetId()).rows();
        Map<String, Object> wo = new LinkedHashMap<>();
        wo.put("id", w.getId());
        wo.put("number", w.getNumber());
        wo.put("type", w.getType() == null ? null : w.getType().name());
        wo.put("title", w.getTitle());
        wo.put("assetId", w.getAssetId());
        wo.put("assetCode", asset.isEmpty() ? null : asset.getFirst().getString("code"));
        wo.put("assetName", asset.isEmpty() ? null : asset.getFirst().getString("name"));
        wo.put("branchId", w.getBranchId());
        wo.put("sectorCode", w.getSectorCode());
        wo.put("completedAt", w.getCompletedAt() == null ? null : w.getCompletedAt().toString());
        wo.put("closedAt", w.getClosedAt() == null ? null : w.getClosedAt().toString());
        wo.put("currency", w.getCurrency());
        outbox.publish(w.getOrganisationId(), WebhookRules.WORK_ORDER_CLOSED, w.getBranchId(), w.getSectorCode(), Map.of("workOrder", wo));
    }
}
