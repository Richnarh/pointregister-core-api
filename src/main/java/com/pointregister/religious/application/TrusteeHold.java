package com.pointregister.religious.application;

import com.pointregister.asset.application.AssetHold;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.factory.CrudService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Property vested in the trustees (its Vested in the trustees field) does not leave the body (an exit, a disposal, a
 * transfer: {@link Purpose#DISPOSE}) without the trustees' approved resolution to dispose of or transfer it; while the
 * organisation has the TRUSTEE_APPROVALS feature.
 */
@Component
class TrusteeHold implements AssetHold {
    static final String KIND = "TRUSTEES";
    private final CrudService cs;
    private final ObjectProvider<SectorFeatures> features;

    TrusteeHold(CrudService cs, ObjectProvider<SectorFeatures> features) {
        this.cs = cs;
        this.features = features;
    }

    @Override
    public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
        if (purpose != Purpose.DISPOSE || assetIds.isEmpty()) return List.of();
        record Row(UUID id, String code, UUID org) {
        }
        List<Row> rows = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.organisation_id AS org FROM asset a
                        WHERE a.id IN (:ids) AND a.sector_code = 'RELIGIOUS' AND a.attributes ->> 'trustees_vested' = 'true'
                          AND NOT EXISTS (SELECT 1 FROM rel_resolution r WHERE a.id = ANY (r.asset_ids) AND r.status = 'APPROVED'
                                          AND r.action IN ('DISPOSE', 'TRANSFER') AND r.deleted_at IS NULL)""")
                .param("ids", List.copyOf(assetIds))
                .list(r -> new Row((UUID) r.get(0), r.getString(1), (UUID) r.get(2)));
        Map<UUID, Boolean> on = new HashMap<>();
        return rows.stream().filter(r -> on.computeIfAbsent(r.org(), o -> features.getObject().of(o).contains("TRUSTEE_APPROVALS")))
                .map(r -> new Held(r.id(), KIND, r.id(), r.code(),
                        "This property is vested in the trustees: their approved resolution to dispose of or transfer it is needed first."))
                .toList();
    }
}
