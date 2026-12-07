-- Phase 9, the Agriculture pack's own features (its biological assets, IAS 41, are the shared block of V65):
--
--   agr_season        a field's season: the crop, when it is to be planted and harvested, the yield expected and
--                     got (SEASONAL_PLANS)
--   agr_season_task   a task of the season (ploughing, planting, spraying, harvest ...), and the machine it needs,
--                     booked on the shared equipment calendar (SEASONAL_PLANS, SHARED_EQUIPMENT)

CREATE TABLE agr_season (
    id                uuid PRIMARY KEY,
    organisation_id   uuid NOT NULL REFERENCES organisation (id),
    field_id          uuid NOT NULL,
    name              text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    crop              text CHECK (crop IS NULL OR length(crop) <= 60),
    area_hectares     numeric(12, 2) CHECK (area_hectares IS NULL OR area_hectares >= 0),
    plant_on          date NOT NULL,
    harvest_on        date NOT NULL,
    status            text NOT NULL DEFAULT 'PLANNED' CHECK (status IN ('PLANNED', 'PLANTED', 'HARVESTED', 'ABANDONED')),
    planted_on        date,
    harvested_on      date,
    expected_yield_t  numeric(12, 2) CHECK (expected_yield_t IS NULL OR expected_yield_t >= 0),
    actual_yield_t    numeric(12, 2) CHECK (actual_yield_t IS NULL OR actual_yield_t >= 0),
    note              text CHECK (note IS NULL OR length(note) <= 1000),
    version           bigint NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    created_by        text,
    updated_at        timestamptz,
    updated_by        text,
    deleted_at        timestamptz,
    CONSTRAINT uq_agr_season_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_agr_season_dates CHECK (harvest_on > plant_on),
    CONSTRAINT fk_agr_season_field FOREIGN KEY (organisation_id, field_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_agr_season_field ON agr_season (organisation_id, field_id) WHERE deleted_at IS NULL;

CREATE TABLE agr_season_task (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    season_id       uuid NOT NULL,
    task            text NOT NULL CHECK (task IN ('LAND_PREPARATION', 'PLOUGHING', 'PLANTING', 'FERTILISING', 'SPRAYING', 'WEEDING',
                                                  'IRRIGATION', 'HARVEST', 'OTHER')),
    planned_on      date NOT NULL,
    days            integer NOT NULL DEFAULT 1 CHECK (days BETWEEN 1 AND 60),
    status          text NOT NULL DEFAULT 'PLANNED' CHECK (status IN ('PLANNED', 'DONE', 'CANCELLED')),
    done_on         date,
    machine_id      uuid,
    booking_id      uuid,
    -- the machine lent to a partner farm or cooperative (the booking's customer), at a day rate
    partner         text CHECK (partner IS NULL OR length(btrim(partner)) BETWEEN 1 AND 160),
    rate_per_day    numeric(14, 2) CHECK (rate_per_day IS NULL OR rate_per_day >= 0),
    hours           numeric(10, 1) CHECK (hours IS NULL OR hours >= 0),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_agr_task_season FOREIGN KEY (organisation_id, season_id) REFERENCES agr_season (organisation_id, id),
    CONSTRAINT fk_agr_task_machine FOREIGN KEY (organisation_id, machine_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_agr_task_booking FOREIGN KEY (organisation_id, booking_id) REFERENCES booking (organisation_id, id)
);
CREATE INDEX ix_agr_task_season ON agr_season_task (organisation_id, season_id) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['agr_season', 'agr_season_task']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
