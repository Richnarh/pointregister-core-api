package com.pointregister.publicsector.application;

import com.pointregister.asset.application.AssetHold;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.CurrentUser;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Embossing before issue (PFM Regulations, 2019, reg 155): a public-sector asset is labelled, marked or embossed before
 * it is issued for use. A Public Sector asset still in store with no embossed number is held against being issued: no
 * hand-over to a person until its embossed number is recorded (moves between stores stay free). Assets already in use are not held (the
 * PFM register and the audit pack list them as not embossed). Only where the organisation has the PFM register.
 */
@Component
class EmbossingHold implements AssetHold {
    static final String KIND = "EMBOSSING";

    private final CrudService cs;
    private final SectorFeatures features;

    EmbossingHold(CrudService cs, SectorFeatures features) {
        this.cs = cs;
        this.features = features;
    }

    @Override
    public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
        if (assetIds.isEmpty() || purpose != Purpose.CUSTODY) return List.of();
        List<Held> held = cs.sql("""
                        SELECT a.id, a.code FROM asset a
                        WHERE a.id IN (:assets) AND a.sector_code = 'PUBLIC_SECTOR' AND a.status = 'IN_STORE' AND a.deleted_at IS NULL
                          AND NULLIF(btrim(a.attributes ->> 'embossed_number'), '') IS NULL""")
                .param("assets", List.copyOf(assetIds))
                .list(r -> new Held((UUID) r.get(0), KIND, null, (String) r.get(1),
                        "Emboss " + (r.get(1) == null ? "this asset" : r.get(1)) + " and record its embossed number before it is issued for use "
                                + "(PFM Regulations, 2019, reg 155)."));
        if (held.isEmpty() || CurrentUser.organisationId() == null || !features.enabled("PFM_REGISTER")) return List.of();
        return held;
    }
}
