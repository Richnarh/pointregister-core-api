package com.pointregister.demo.application;

import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The phone of Ridgeview's Kumasi field officer (Kofi Adjei), as an offline count leaves it: "Kofi's Galaxy A15"
 * (Android, app 2.4.1, synced 20 minutes ago) pushed the scans of the Annex term-end count as STOCKTAKE_SCAN actions,
 * recorded offline the hour before, and each scanned asset took the phone's position (source SCAN). One scan of a code
 * the register does not know (OLD-TAG-0091) is in the history with no position. Once (an organisation with a device is
 * left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoMobile {
    private final DemoOrganisations orgs;
    private final CrudService cs;

    DemoMobile(DemoOrganisations orgs, CrudService cs) {
        this.orgs = orgs;
        this.cs = cs;
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "device")) return;
        orgs.inOrganisation(d, () -> {
            UUID stocktake = cs.sql("SELECT id FROM stocktake WHERE organisation_id = :org AND name = 'Annex term-end count' "
                    + "AND status = 'COUNTING' AND deleted_at IS NULL").param("org", d.org).scalar(UUID.class);
            if (stocktake == null) return null;
            UUID member = d.membership("kumasi.officer");
            UUID device = JavaUtils.genId();
            OffsetDateTime now = AppTime.now();
            cs.sql("""
                            INSERT INTO device (id, organisation_id, membership_id, name, platform, app_version, last_sync_at, created_at, created_by)
                            VALUES (:id, :org, :member, 'Kofi''s Galaxy A15', 'ANDROID', '2.4.1', :synced, :created, :by)""")
                    .param("id", device).param("org", d.org).param("member", member).param("synced", now.minusMinutes(20))
                    .param("created", now.minusDays(35)).param("by", d.email("kumasi.officer")).update();
            List<com.pointregister.factory.Row> scans = cs.sql("""
                            SELECT client_id, asset_id FROM stocktake_scan WHERE stocktake_id = :st ORDER BY client_id""")
                    .param("st", stocktake).rows();
            int i = 0;
            for (com.pointregister.factory.Row scan : scans) {
                OffsetDateTime at = now.minusMinutes(80 - 7L * i);
                cs.sql("""
                                INSERT INTO sync_action (id, organisation_id, device_id, membership_id, idempotency_key, action_type, entity_id,
                                                         occurred_at, result, created_at, created_by)
                                VALUES (:id, :org, :device, :member, :key, 'STOCKTAKE_SCAN', :st, :at, 'APPLIED', :pushed, :by)""")
                        .param("id", JavaUtils.genId()).param("org", d.org).param("device", device).param("member", member)
                        .param("key", "kofi-a15:scan:" + scan.getString("client_id")).param("st", stocktake).param("at", at)
                        .param("pushed", now.minusMinutes(20)).param("by", d.email("kumasi.officer")).update();
                Object asset = scan.get("asset_id");
                if (asset != null) {
                    // around the Annex block, a few metres apart
                    cs.sql("""
                                    INSERT INTO asset_position (id, organisation_id, asset_id, lat, lng, accuracy_m, source, recorded_at,
                                                                recorded_by_membership_id, created_at, created_by)
                                    VALUES (:id, :org, :asset, :lat, :lng, 6.0, 'SCAN', :at, :member, :at, :by)
                                    ON CONFLICT (organisation_id, asset_id) DO NOTHING""")
                            .param("id", JavaUtils.genId()).param("org", d.org).param("asset", asset)
                            .param("lat", new java.math.BigDecimal("6.687310").add(java.math.BigDecimal.valueOf(i * 0.00004)))
                            .param("lng", new java.math.BigDecimal("-1.624150").add(java.math.BigDecimal.valueOf(i * 0.00003)))
                            .param("at", at).param("member", member).param("by", d.email("kumasi.officer")).update();
                }
                i++;
            }
            return null;
        });
    }
}
