-- Phase 9, the Retail and Warehousing pack's own features, on top of the shared customer sites block (V64: a site
-- is the outlet, a placement is a cooler or display there, audits and recovery are the block's):
--
--   rtl_outlet   an outlet's profile: its kind of trade, the sales route and representative serving it, and how often
--                its equipment is audited in the field (OUTLET_ASSETS; FIELD_AUDITS plans the rounds from it)
--   rtl_volume   the cases an outlet sold through a placed asset in a month, kept against the asset's minimum monthly
--                volume: below it month after month, the asset is a candidate for recovery (RECOVERY)

CREATE TABLE rtl_outlet (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    site_id         uuid NOT NULL,
    outlet_type     text NOT NULL DEFAULT 'SHOP' CHECK (outlet_type IN ('SHOP', 'SUPERMARKET', 'KIOSK', 'BAR', 'RESTAURANT', 'HOTEL',
                                                                        'WHOLESALER', 'FUEL_STATION', 'OTHER')),
    route           text CHECK (route IS NULL OR length(btrim(route)) BETWEEN 1 AND 60),
    sales_rep       text CHECK (sales_rep IS NULL OR length(btrim(sales_rep)) BETWEEN 1 AND 120),
    audit_days      integer NOT NULL DEFAULT 90 CHECK (audit_days BETWEEN 7 AND 365),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rtl_outlet_org_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_rtl_outlet_site FOREIGN KEY (organisation_id, site_id) REFERENCES customer_site (organisation_id, id)
);
CREATE UNIQUE INDEX uq_rtl_outlet_site ON rtl_outlet (organisation_id, site_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_rtl_outlet_route ON rtl_outlet (organisation_id, upper(route)) WHERE deleted_at IS NULL;

CREATE TABLE rtl_volume (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    placement_id    uuid NOT NULL,
    site_id         uuid NOT NULL,
    asset_id        uuid NOT NULL,
    month           date NOT NULL CHECK (extract(day FROM month) = 1),
    cases           integer NOT NULL CHECK (cases BETWEEN 0 AND 1000000),
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rtl_volume_org_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_rtl_volume_placement FOREIGN KEY (organisation_id, placement_id) REFERENCES site_placement (organisation_id, id),
    CONSTRAINT fk_rtl_volume_site FOREIGN KEY (organisation_id, site_id) REFERENCES customer_site (organisation_id, id),
    CONSTRAINT fk_rtl_volume_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
-- one figure a month for each placement
CREATE UNIQUE INDEX uq_rtl_volume_month ON rtl_volume (organisation_id, placement_id, month) WHERE deleted_at IS NULL;
CREATE INDEX ix_rtl_volume_site ON rtl_volume (organisation_id, site_id, month);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['rtl_outlet', 'rtl_volume']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
