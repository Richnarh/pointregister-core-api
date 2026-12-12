package com.pointregister.webhook.application;

import com.pointregister.config.Auditor;
import com.pointregister.factory.CrudService;
import com.pointregister.movement.application.MovementListener;
import com.pointregister.movement.domain.Movement;
import com.pointregister.utils.AppTime;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code movement.approved}, {@code movement.dispatched} and {@code movement.received}: raised from the movement's
 * timeline, in the step's transaction, for the endpoints that want them. The event's branch (what endpoints filter on)
 * is the branch the assets leave for approved and dispatched, and the branch that receives them for received; its
 * sector is the movement's when all its assets are of one sector, else none.
 */
@Component
class MovementWebhooks implements MovementListener {
    private final WebhookOutbox outbox;
    private final CrudService cs;

    MovementWebhooks(WebhookOutbox outbox, CrudService cs) {
        this.outbox = outbox;
        this.cs = cs;
    }

    /** The webhook event of a timeline step, or null for a step that raises none. */
    static String eventOf(String step) {
        if (step == null) return null;
        return switch (step) {
            case "APPROVED" -> WebhookRules.MOVEMENT_APPROVED;
            case "DISPATCHED" -> WebhookRules.MOVEMENT_DISPATCHED;
            case "RECEIVED", "RETURNED" -> WebhookRules.MOVEMENT_RECEIVED;
            default -> null;
        };
    }

    @Override
    public void onStep(Movement m, String step, Map<String, ?> data) {
        String type = eventOf(step);
        if (type == null || !outbox.wants(m.getOrganisationId(), type)) return;
        cs.flush();
        Map<String, Object> movement = new LinkedHashMap<>();
        movement.put("id", m.getId());
        movement.put("number", m.getNumber());
        movement.put("type", m.getType() == null ? null : m.getType().name());
        movement.put("status", m.getStatus() == null ? null : m.getStatus().name());
        movement.put("fromBranchId", m.getFromBranchId());
        movement.put("toBranchId", m.getToBranchId());
        movement.put("toLocationId", m.getToLocationId());
        movement.put("thirdPartyId", m.getThirdPartyId());
        movement.put("expectedOn", m.getExpectedOn() == null ? null : m.getExpectedOn().toString());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("movement", movement);
        UUID branch = m.getFromBranchId();
        switch (type) {
            case WebhookRules.MOVEMENT_APPROVED -> {
                out.put("approvedAt", m.getApprovedAt() == null ? AppTime.now().toString() : m.getApprovedAt().toString());
                out.put("automatic", Boolean.TRUE.equals(data.get("automatic")));
                out.put("assetIds", cs.sql("""
                                SELECT asset_id FROM movement_item WHERE movement_id = :m AND deleted_at IS NULL ORDER BY asset_id""")
                        .param("m", m.getId()).list(r -> (UUID) r.get(0)));
            }
            case WebhookRules.MOVEMENT_DISPATCHED -> {
                out.put("dispatchedBy", Auditor.current());
                out.put("dispatchedAt", m.getDispatchedAt() == null ? AppTime.now().toString() : m.getDispatchedAt().toString());
                out.put("assets", data.get("assets"));
                out.put("leftBehind", data.get("leftBehind") == null ? 0 : data.get("leftBehind"));
                out.put("carrier", m.getCarrier());
                out.put("vehicleRegistration", m.getVehicleRegistration());
                out.put("waybillNumber", m.getWaybillNumber());
            }
            default -> {
                branch = m.getType() == Movement.Type.THIRD_PARTY || m.getToBranchId() == null ? m.getFromBranchId() : m.getToBranchId();
                var counts = cs.sql("""
                                SELECT count(*) FILTER (WHERE status = 'RECEIVED') AS received,
                                       count(*) FILTER (WHERE difference = 'SHORT') AS short,
                                       count(*) FILTER (WHERE difference = 'DAMAGED') AS damaged,
                                       count(*) FILTER (WHERE status = 'DISPATCHED') AS on_the_way
                                FROM movement_item WHERE movement_id = :m AND deleted_at IS NULL""").param("m", m.getId()).rows().getFirst();
                out.put("receivedNow", data.get("assets"));
                out.put("received", counts.longValue("received"));
                out.put("short", counts.longValue("short"));
                out.put("damaged", counts.longValue("damaged"));
                out.put("onTheWay", counts.longValue("on_the_way"));
                out.put("receivedBy", Auditor.current());
                out.put("locationId", data.get("locationId"));
            }
        }
        outbox.publish(m.getOrganisationId(), type, branch, sector(m.getId()), out);
    }

    /** The sector of the movement's assets when they are all of one, else null. */
    private String sector(UUID movementId) {
        List<String> sectors = cs.sql("""
                        SELECT DISTINCT a.sector_code FROM movement_item i JOIN asset a ON a.id = i.asset_id
                        WHERE i.movement_id = :m AND i.deleted_at IS NULL LIMIT 2""").param("m", movementId).list(r -> (String) r.get(0));
        return sectors.size() == 1 ? sectors.getFirst() : null;
    }
}
