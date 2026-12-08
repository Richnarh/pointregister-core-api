-- Phase 9, the Construction and Contracting pack (templates/construction/v1.yaml): projects and the plant and tools
-- allocated to them (PROJECT_PLANT), plant hired in from suppliers with its off-hire date (PLANT_HIRE; hire-out of idle
-- plant to other contractors goes through the bookings block), daily plant logs giving utilisation (PLANT_LOGS), and the
-- statutory examinations and inspections of lifting equipment, scaffolding and pressure plant (STATUTORY_INSPECTIONS).
--
--   con_project      a contract or job: its code, client, site (a branch), dates, status and plant budget
--   con_allocation   an asset allocated to a project from a day until released, at a rate a day charged to the project;
--                    one open allocation per asset
--   con_hire         plant hired in from a supplier (a third party): rate a day, week or month, on hire from a day,
--                    expected off hire, off hired; charged to a project when it works for one
--   con_plant_log    a day's log of an asset or a hired machine: hours worked, idle and broken down, operator, meter,
--                    fuel; one a day each
--   con_statutory    a statutory examination or inspection of an asset (thorough examination, scaffold inspection,
--                    pressure test, electrical test): result, examiner, certificate, the day the next is due

CREATE TABLE con_project (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    branch_id       uuid NOT NULL,
    code            text NOT NULL CHECK (length(btrim(code)) BETWEEN 1 AND 30),
    name            text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 160),
    client_name     text CHECK (client_name IS NULL OR length(client_name) <= 160),
    site_manager    text CHECK (site_manager IS NULL OR length(site_manager) <= 120),
    status          text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('PLANNED', 'ACTIVE', 'ON_HOLD', 'COMPLETED', 'CANCELLED')),
    starts_on       date NOT NULL,
    ends_on         date,
    closed_on       date,
    plant_budget    numeric(14, 2) CHECK (plant_budget IS NULL OR plant_budget >= 0),
    currency        text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_con_project_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_con_project_dates CHECK ((ends_on IS NULL OR ends_on >= starts_on) AND (closed_on IS NULL OR closed_on >= starts_on OR status = 'CANCELLED')),
    CONSTRAINT ck_con_project_closed CHECK ((status IN ('COMPLETED', 'CANCELLED')) = (closed_on IS NOT NULL)),
    CONSTRAINT fk_con_project_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
CREATE UNIQUE INDEX uq_con_project_code ON con_project (organisation_id, lower(btrim(code))) WHERE deleted_at IS NULL;
CREATE INDEX ix_con_project_branch ON con_project (organisation_id, branch_id, status) WHERE deleted_at IS NULL;

CREATE TABLE con_allocation (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    project_id      uuid NOT NULL,
    asset_id        uuid NOT NULL,
    allocated_on    date NOT NULL,
    released_on     date,
    rate_per_day    numeric(14, 2) CHECK (rate_per_day IS NULL OR rate_per_day >= 0),
    note            text CHECK (note IS NULL OR length(note) <= 500),
    release_note    text CHECK (release_note IS NULL OR length(release_note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_con_allocation_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_con_allocation_dates CHECK (released_on IS NULL OR released_on >= allocated_on),
    CONSTRAINT fk_con_allocation_project FOREIGN KEY (organisation_id, project_id) REFERENCES con_project (organisation_id, id),
    CONSTRAINT fk_con_allocation_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE UNIQUE INDEX uq_con_allocation_open ON con_allocation (organisation_id, asset_id) WHERE released_on IS NULL AND deleted_at IS NULL;
CREATE INDEX ix_con_allocation_project ON con_allocation (organisation_id, project_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_con_allocation_asset ON con_allocation (organisation_id, asset_id, allocated_on) WHERE deleted_at IS NULL;

CREATE TABLE con_hire (
    id                   uuid PRIMARY KEY,
    organisation_id      uuid NOT NULL REFERENCES organisation (id),
    number               text NOT NULL CHECK (number ~ '^HIR-[0-9]{4}-[0-9]{5,}$'),
    supplier_id          uuid NOT NULL,
    branch_id            uuid NOT NULL,
    project_id           uuid,
    description          text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 200),
    plant_type           text CHECK (plant_type IS NULL OR length(plant_type) <= 80),
    supplier_reference   text CHECK (supplier_reference IS NULL OR length(supplier_reference) <= 60),
    rate                 numeric(14, 2) NOT NULL CHECK (rate >= 0),
    rate_unit            text NOT NULL CHECK (rate_unit IN ('DAY', 'WEEK', 'MONTH')),
    currency             text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    on_hire_on           date NOT NULL,
    expected_off_hire_on date,
    off_hired_on         date,
    off_hire_reference   text CHECK (off_hire_reference IS NULL OR length(off_hire_reference) <= 60),
    status               text NOT NULL DEFAULT 'ON_HIRE' CHECK (status IN ('ON_HIRE', 'OFF_HIRED')),
    note                 text CHECK (note IS NULL OR length(note) <= 1000),
    version              bigint NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    created_by           text,
    updated_at           timestamptz,
    updated_by           text,
    deleted_at           timestamptz,
    CONSTRAINT uq_con_hire_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_con_hire_dates CHECK ((expected_off_hire_on IS NULL OR expected_off_hire_on >= on_hire_on)
        AND (off_hired_on IS NULL OR off_hired_on >= on_hire_on)),
    CONSTRAINT ck_con_hire_off CHECK ((status = 'OFF_HIRED') = (off_hired_on IS NOT NULL)),
    CONSTRAINT fk_con_hire_supplier FOREIGN KEY (organisation_id, supplier_id) REFERENCES third_party (organisation_id, id),
    CONSTRAINT fk_con_hire_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT fk_con_hire_project FOREIGN KEY (organisation_id, project_id) REFERENCES con_project (organisation_id, id)
);
CREATE UNIQUE INDEX uq_con_hire_number ON con_hire (organisation_id, number);
CREATE INDEX ix_con_hire_open ON con_hire (organisation_id, status, expected_off_hire_on) WHERE deleted_at IS NULL;
CREATE INDEX ix_con_hire_project ON con_hire (organisation_id, project_id) WHERE deleted_at IS NULL;

CREATE TABLE con_plant_log (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid,
    hire_id         uuid,
    project_id      uuid,
    log_date        date NOT NULL,
    worked_hours    numeric(4, 1) NOT NULL DEFAULT 0 CHECK (worked_hours BETWEEN 0 AND 24),
    idle_hours      numeric(4, 1) NOT NULL DEFAULT 0 CHECK (idle_hours BETWEEN 0 AND 24),
    down_hours      numeric(4, 1) NOT NULL DEFAULT 0 CHECK (down_hours BETWEEN 0 AND 24),
    operator_name   text CHECK (operator_name IS NULL OR length(operator_name) <= 120),
    meter_reading   numeric(12, 1) CHECK (meter_reading IS NULL OR meter_reading >= 0),
    fuel_litres     numeric(8, 1) CHECK (fuel_litres IS NULL OR fuel_litres >= 0),
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_con_plant_log_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_con_plant_log_subject CHECK ((asset_id IS NULL) <> (hire_id IS NULL)),
    CONSTRAINT ck_con_plant_log_hours CHECK (worked_hours + idle_hours + down_hours <= 24 AND worked_hours + idle_hours + down_hours > 0),
    CONSTRAINT fk_con_plant_log_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_con_plant_log_hire FOREIGN KEY (organisation_id, hire_id) REFERENCES con_hire (organisation_id, id),
    CONSTRAINT fk_con_plant_log_project FOREIGN KEY (organisation_id, project_id) REFERENCES con_project (organisation_id, id)
);
CREATE UNIQUE INDEX uq_con_plant_log_asset_day ON con_plant_log (organisation_id, asset_id, log_date) WHERE asset_id IS NOT NULL AND deleted_at IS NULL;
CREATE UNIQUE INDEX uq_con_plant_log_hire_day ON con_plant_log (organisation_id, hire_id, log_date) WHERE hire_id IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX ix_con_plant_log_day ON con_plant_log (organisation_id, log_date) WHERE deleted_at IS NULL;
CREATE INDEX ix_con_plant_log_project ON con_plant_log (organisation_id, project_id, log_date) WHERE deleted_at IS NULL;

CREATE TABLE con_statutory (
    id                 uuid PRIMARY KEY,
    organisation_id    uuid NOT NULL REFERENCES organisation (id),
    asset_id           uuid NOT NULL,
    kind               text NOT NULL CHECK (kind IN ('THOROUGH_EXAMINATION', 'SCAFFOLD_INSPECTION', 'PRESSURE_TEST', 'ELECTRICAL_TEST', 'OTHER')),
    inspected_on       date NOT NULL,
    next_due_on        date NOT NULL,
    result             text NOT NULL CHECK (result IN ('PASS', 'PASS_WITH_DEFECTS', 'FAIL')),
    inspector_name     text NOT NULL CHECK (length(btrim(inspector_name)) BETWEEN 1 AND 120),
    inspection_body    text CHECK (inspection_body IS NULL OR length(inspection_body) <= 160),
    certificate_number text CHECK (certificate_number IS NULL OR length(certificate_number) <= 60),
    defects            text CHECK (defects IS NULL OR length(defects) <= 2000),
    note               text CHECK (note IS NULL OR length(note) <= 1000),
    version            bigint NOT NULL DEFAULT 0,
    created_at         timestamptz NOT NULL DEFAULT now(),
    created_by         text,
    updated_at         timestamptz,
    updated_by         text,
    deleted_at         timestamptz,
    CONSTRAINT uq_con_statutory_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_con_statutory_due CHECK (next_due_on >= inspected_on),
    CONSTRAINT ck_con_statutory_defects CHECK (result = 'PASS' OR defects IS NOT NULL),
    CONSTRAINT fk_con_statutory_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_con_statutory_asset ON con_statutory (organisation_id, asset_id, kind, inspected_on) WHERE deleted_at IS NULL;
CREATE INDEX ix_con_statutory_due ON con_statutory (organisation_id, next_due_on) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['con_project', 'con_allocation', 'con_hire', 'con_plant_log', 'con_statutory']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
