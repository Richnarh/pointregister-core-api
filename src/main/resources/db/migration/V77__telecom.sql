-- Phase 9, the Telecom and ICT Infrastructure pack's features: what is mounted where in each rack (RACK_POSITIONS),
-- equipment installed at customers' premises and its recovery at the end of the contract (CUSTOMER_EQUIPMENT), and the
-- plan for equipment whose vendor support ends (END_OF_LIFE; the end of support itself is the template's field).
--
--   rack_mount   an asset in a rack (an asset of the pack's Racks category): its lowest unit, its height in U and the
--                face it takes (front, rear or the full depth), from when to when; an asset is in one rack at a time
--   cpe_install  customer premises equipment at a customer's address under their account and contract: installed,
--                its recovery asked for, recovered or lost; one open install per asset
--   eol_plan     the decision about a device whose support ends (replace, extend support, retire, accept the risk), when,
--                its budget, the support bought, the replacement, and when it was done; one per device

CREATE TABLE rack_mount (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    rack_id         uuid NOT NULL,
    asset_id        uuid NOT NULL,
    unit_from       integer NOT NULL CHECK (unit_from BETWEEN 1 AND 60),
    units           integer NOT NULL CHECK (units BETWEEN 1 AND 60),
    face            text NOT NULL CHECK (face IN ('FRONT', 'REAR', 'FULL')),
    mounted_at      timestamptz NOT NULL,
    removed_at      timestamptz,
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT ck_rack_mount_top CHECK (unit_from + units - 1 <= 60),
    CONSTRAINT ck_rack_mount_self CHECK (rack_id <> asset_id),
    CONSTRAINT ck_rack_mount_dates CHECK (removed_at IS NULL OR removed_at >= mounted_at),
    CONSTRAINT fk_rack_mount_rack FOREIGN KEY (organisation_id, rack_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_rack_mount_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
-- an asset is in one rack at a time
CREATE UNIQUE INDEX uq_rack_mount_asset ON rack_mount (organisation_id, asset_id) WHERE removed_at IS NULL AND deleted_at IS NULL;
CREATE INDEX ix_rack_mount_rack ON rack_mount (organisation_id, rack_id) WHERE removed_at IS NULL AND deleted_at IS NULL;

CREATE TABLE cpe_install (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    asset_id         uuid NOT NULL,
    number           text NOT NULL CHECK (number ~ '^CPE-[0-9]{4}-[0-9]{5,}$'),
    branch_id        uuid NOT NULL,
    customer_account text NOT NULL CHECK (length(btrim(customer_account)) BETWEEN 1 AND 60),
    customer_name    text NOT NULL CHECK (length(btrim(customer_name)) BETWEEN 1 AND 160),
    customer_phone   text CHECK (customer_phone IS NULL OR length(customer_phone) <= 40),
    address          text NOT NULL CHECK (length(btrim(address)) BETWEEN 1 AND 500),
    lat              numeric(9, 6) CHECK (lat IS NULL OR lat BETWEEN -90 AND 90),
    lng              numeric(9, 6) CHECK (lng IS NULL OR lng BETWEEN -180 AND 180),
    installed_on     date NOT NULL,
    contract_end     date,
    technician       text CHECK (technician IS NULL OR length(technician) <= 160),
    status           text NOT NULL CHECK (status IN ('INSTALLED', 'RECOVERY_DUE', 'RECOVERED', 'LOST')),
    recovery_reason  text CHECK (recovery_reason IS NULL OR length(recovery_reason) <= 500),
    recovery_due     date,
    closed_on        date,
    outcome_note     text CHECK (outcome_note IS NULL OR length(outcome_note) <= 1000),
    note             text CHECK (note IS NULL OR length(note) <= 1000),
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_cpe_install_number UNIQUE (organisation_id, number),
    CONSTRAINT ck_cpe_install_position CHECK ((lat IS NULL) = (lng IS NULL)),
    CONSTRAINT ck_cpe_install_contract CHECK (contract_end IS NULL OR contract_end >= installed_on),
    CONSTRAINT ck_cpe_install_closed CHECK ((status IN ('RECOVERED', 'LOST')) = (closed_on IS NOT NULL)),
    CONSTRAINT ck_cpe_install_closed_on CHECK (closed_on IS NULL OR closed_on >= installed_on),
    CONSTRAINT fk_cpe_install_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_cpe_install_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
-- an asset is at one customer's premises at a time
CREATE UNIQUE INDEX uq_cpe_install_open ON cpe_install (organisation_id, asset_id)
    WHERE status IN ('INSTALLED', 'RECOVERY_DUE') AND deleted_at IS NULL;
CREATE INDEX ix_cpe_install_status ON cpe_install (organisation_id, status, contract_end) WHERE deleted_at IS NULL;
CREATE INDEX ix_cpe_install_account ON cpe_install (organisation_id, customer_account) WHERE deleted_at IS NULL;

CREATE TABLE eol_plan (
    id                   uuid PRIMARY KEY,
    organisation_id      uuid NOT NULL REFERENCES organisation (id),
    asset_id             uuid NOT NULL,
    decision             text NOT NULL CHECK (decision IN ('REPLACE', 'EXTEND_SUPPORT', 'RETIRE', 'ACCEPT_RISK')),
    planned_on           date,
    budget               numeric(14, 2) CHECK (budget IS NULL OR budget >= 0),
    extended_until       date,
    replacement_asset_id uuid,
    done_at              timestamptz,
    note                 text CHECK (note IS NULL OR length(note) <= 1000),
    version              bigint NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    created_by           text,
    updated_at           timestamptz,
    updated_by           text,
    deleted_at           timestamptz,
    CONSTRAINT ck_eol_plan_extension CHECK (extended_until IS NULL OR decision = 'EXTEND_SUPPORT'),
    CONSTRAINT ck_eol_plan_replacement CHECK (replacement_asset_id IS NULL OR (decision = 'REPLACE' AND replacement_asset_id <> asset_id)),
    CONSTRAINT fk_eol_plan_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_eol_plan_replacement FOREIGN KEY (organisation_id, replacement_asset_id) REFERENCES asset (organisation_id, id)
);
-- one plan per device
CREATE UNIQUE INDEX uq_eol_plan_asset ON eol_plan (organisation_id, asset_id) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['rack_mount', 'cpe_install', 'eol_plan']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
