package com.pointregister.webhook.application;

import com.pointregister.factory.CrudService;
import com.pointregister.maintenance.application.WorkOrderListener;
import com.pointregister.maintenance.domain.WorkOrder;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code work_order.created} and {@code work_order.closed}: raised from the work order's timeline when it is opened
 * (CREATED, whether by hand, from a plan or from a fault request) and when it is closed, in that step's transaction, for
 * the endpoints that want them. The data is the work order as it stands, with its asset's code and name and its
 * assignee's name.
 */
@Component
class WorkOrderWebhooks implements WorkOrderListener {
    private final WebhookOutbox outbox;
    private final CrudService cs;

    WorkOrderWebhooks(WebhookOutbox outbox, CrudService cs) {
        this.outbox = outbox;
        this.cs = cs;
    }

    /** The webhook event of a timeline step, or null for a step that raises none. */
    static String eventOf(String step) {
        if ("CREATED".equals(step)) return WebhookRules.WORK_ORDER_CREATED;
        if ("CLOSED".equals(step)) return WebhookRules.WORK_ORDER_CLOSED;
        return null;
    }

    @Override
    public void onStep(WorkOrder w, String step, Map<String, ?> data) {
        String type = eventOf(step);
        if (type == null || !outbox.wants(w.getOrganisationId(), type)) return;
        var names = cs.sql("""
                        SELECT (SELECT code FROM asset WHERE id = :asset) AS code, (SELECT name FROM asset WHERE id = :asset) AS name,
                               (SELECT u.full_name FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = :assignee) AS assignee""")
                .param("asset", w.getAssetId()).param("assignee", w.getAssigneeMembershipId()).rows().getFirst();
        Map<String, Object> wo = new LinkedHashMap<>();
        wo.put("id", w.getId());
        wo.put("number", w.getNumber());
        wo.put("type", w.getType() == null ? null : w.getType().name());
        wo.put("priority", w.getPriority() == null ? null : w.getPriority().name());
        wo.put("status", w.getStatus() == null ? null : w.getStatus().name());
        wo.put("title", w.getTitle());
        wo.put("assetId", w.getAssetId());
        wo.put("assetCode", names.getString("code"));
        wo.put("assetName", names.getString("name"));
        wo.put("branchId", w.getBranchId());
        wo.put("sectorCode", w.getSectorCode());
        wo.put("assigneeMembershipId", w.getAssigneeMembershipId());
        wo.put("assigneeName", names.getString("assignee"));
        wo.put("dueDate", w.getDueDate() == null ? null : w.getDueDate().toString());
        if (WebhookRules.WORK_ORDER_CREATED.equals(type)) {
            wo.put("planId", w.getPlanId());
            wo.put("faultRequestId", w.getFaultRequestId());
        } else {
            wo.put("completedAt", w.getCompletedAt() == null ? null : w.getCompletedAt().toString());
            wo.put("closedAt", w.getClosedAt() == null ? null : w.getClosedAt().toString());
        }
        wo.put("currency", w.getCurrency());
        outbox.publish(w.getOrganisationId(), type, w.getBranchId(), w.getSectorCode(), Map.of("workOrder", wo));
    }
}
