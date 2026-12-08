-- Phase 9, the Energy, Oil and Gas pack's features: the certificates each asset holds and their renewals (CERTIFICATES),
-- and HSE inspections done on a schedule with the corrective actions they raise (HSE_INSPECTIONS; the inspections
-- themselves are the shared checklists' of kind HSE).
--
--   compliance_certificate  an NPA licence, EPA permit, pressure test, GSA calibration, fire certificate, insurance or
--                           other certificate of an asset: its number, issuer, issue and expiry; a renewal replaces the
--                           current one of its kind (one current per asset and kind, OTHER aside)
--   hse_round               an HSE inspection of an asset or a location with a checklist, every so many days
--   hse_action              a corrective action (from a failed item of an inspection, or on its own): what, how serious,
--                           who, by when, and when it was done or dropped; one per inspection item

CREATE TABLE compliance_certificate (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('NPA_LICENCE', 'EPA_PERMIT', 'PRESSURE_TEST', 'CALIBRATION', 'FIRE_CERTIFICATE', 'INSURANCE', 'OTHER')),
    title           text CHECK (title IS NULL OR length(btrim(title)) BETWEEN 1 AND 120),
    number          text CHECK (number IS NULL OR length(number) <= 60),
    issuer          text CHECK (issuer IS NULL OR length(issuer) <= 120),
    issued_on       date,
    expires_on      date,
    replaced_by_id  uuid,
    replaced_at     timestamptz,
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_compliance_certificate_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_compliance_certificate_dates CHECK (expires_on IS NULL OR issued_on IS NULL OR expires_on >= issued_on),
    CONSTRAINT ck_compliance_certificate_other CHECK (kind <> 'OTHER' OR title IS NOT NULL),
    CONSTRAINT ck_compliance_certificate_replaced CHECK ((replaced_by_id IS NULL) = (replaced_at IS NULL) AND replaced_by_id IS DISTINCT FROM id),
    -- replaced_by_id has no foreign key: the certificate it replaces is marked first, so the new one can take the
    -- current place in uq_compliance_certificate_current (a partial unique index cannot be deferred)
    CONSTRAINT fk_compliance_certificate_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
-- one current certificate of each kind per asset (any number of OTHER)
CREATE UNIQUE INDEX uq_compliance_certificate_current ON compliance_certificate (organisation_id, asset_id, kind)
    WHERE replaced_by_id IS NULL AND deleted_at IS NULL AND kind <> 'OTHER';
CREATE INDEX ix_compliance_certificate_expiry ON compliance_certificate (organisation_id, expires_on)
    WHERE replaced_by_id IS NULL AND deleted_at IS NULL;

CREATE TABLE hse_round (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    branch_id       uuid NOT NULL,
    asset_id        uuid,
    location_id     uuid,
    template_id     uuid NOT NULL,
    name            text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    every_days      integer NOT NULL CHECK (every_days BETWEEN 1 AND 366),
    starts_on       date NOT NULL,
    active          boolean NOT NULL DEFAULT true,
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT ck_hse_round_subject CHECK ((asset_id IS NULL) <> (location_id IS NULL)),
    CONSTRAINT fk_hse_round_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT fk_hse_round_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_hse_round_location FOREIGN KEY (organisation_id, branch_id, location_id) REFERENCES location (organisation_id, branch_id, id),
    CONSTRAINT fk_hse_round_template FOREIGN KEY (organisation_id, template_id) REFERENCES inspection_template (organisation_id, id)
);
-- one round of a checklist per subject
CREATE UNIQUE INDEX uq_hse_round_subject ON hse_round (organisation_id, template_id, coalesce(asset_id, location_id)) WHERE deleted_at IS NULL;
CREATE INDEX ix_hse_round_branch ON hse_round (organisation_id, branch_id) WHERE deleted_at IS NULL;

CREATE TABLE hse_action (
    id                  uuid PRIMARY KEY,
    organisation_id     uuid NOT NULL REFERENCES organisation (id),
    number              text NOT NULL CHECK (number ~ '^HSE-[0-9]{4}-[0-9]{5,}$'),
    branch_id           uuid NOT NULL,
    asset_id            uuid,
    location_id         uuid,
    inspection_id       uuid,
    item_key            text CHECK (item_key IS NULL OR length(item_key) <= 60),
    title               text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    severity            text NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    owner_membership_id uuid,
    owner_name          text CHECK (owner_name IS NULL OR length(owner_name) <= 120),
    due_on              date,
    status              text NOT NULL CHECK (status IN ('OPEN', 'DONE', 'CANCELLED')),
    closed_at           timestamptz,
    closed_note         text CHECK (closed_note IS NULL OR length(closed_note) <= 1000),
    note                text CHECK (note IS NULL OR length(note) <= 1000),
    version             bigint NOT NULL DEFAULT 0,
    created_at          timestamptz NOT NULL DEFAULT now(),
    created_by          text,
    updated_at          timestamptz,
    updated_by          text,
    deleted_at          timestamptz,
    CONSTRAINT uq_hse_action_number UNIQUE (organisation_id, number),
    CONSTRAINT ck_hse_action_closed CHECK ((status = 'OPEN') = (closed_at IS NULL)),
    CONSTRAINT ck_hse_action_item CHECK (item_key IS NULL OR inspection_id IS NOT NULL),
    CONSTRAINT fk_hse_action_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT fk_hse_action_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_hse_action_location FOREIGN KEY (organisation_id, branch_id, location_id) REFERENCES location (organisation_id, branch_id, id),
    CONSTRAINT fk_hse_action_inspection FOREIGN KEY (organisation_id, inspection_id) REFERENCES inspection (organisation_id, id),
    CONSTRAINT fk_hse_action_owner FOREIGN KEY (organisation_id, owner_membership_id) REFERENCES membership (organisation_id, id)
);
-- one action per failed item of an inspection
CREATE UNIQUE INDEX uq_hse_action_item ON hse_action (organisation_id, inspection_id, item_key)
    WHERE item_key IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX ix_hse_action_open ON hse_action (organisation_id, status, due_on) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['compliance_certificate', 'hse_round', 'hse_action']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
