-- Phase 9, the NGOs and Development pack's features: donors and their grants with the assets each grant paid for
-- (DONOR_GRANTS), the donor's report of a grant's assets (DONOR_REPORTS, read from these tables and the register),
-- handing a project's assets to a community, a government body or a partner at the end of the project
-- (PROJECT_HANDOVER), and the donor's approval before a grant-funded asset leaves (DONOR_APPROVED_DISPOSAL).
--
--   donor                  a donor or funder: its name and contact
--   donor_grant            a grant or award of a donor: its number, project, currency, asset budget, period, who holds
--                          title to what it buys, and whether the donor must approve before its assets leave
--   donor_grant_asset      an asset bought with a grant's money: the donor's share of its cost (or the amount funded)
--                          and whether its leaving needs the donor's approval; one grant per asset
--   donor_approval         a request to the donor to let some of a grant's assets leave (disposal, transfer, handover)
--                          and the donor's answer: who, when and the reference of the letter
--   donor_approval_asset   the assets a donor approval covers
--   project_handover       the end-of-project handover of assets to a recipient outside the organisation, with who
--                          signed for it; once completed the assets leave the register
--   project_handover_item  the assets handed over, with their condition on the day

CREATE TABLE donor (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    name            text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    country         text CHECK (country IS NULL OR length(country) <= 60),
    contact_name    text CHECK (contact_name IS NULL OR length(contact_name) <= 120),
    contact_email   text CHECK (contact_email IS NULL OR length(contact_email) <= 254),
    contact_phone   text CHECK (contact_phone IS NULL OR length(contact_phone) <= 30),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_donor_org_id UNIQUE (organisation_id, id)
);
CREATE UNIQUE INDEX uq_donor_name ON donor (organisation_id, lower(btrim(name))) WHERE deleted_at IS NULL;

CREATE TABLE donor_grant (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    donor_id         uuid NOT NULL,
    number           text NOT NULL CHECK (length(btrim(number)) BETWEEN 1 AND 60),
    project_name     text NOT NULL CHECK (length(btrim(project_name)) BETWEEN 1 AND 120),
    currency         text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    budget           numeric(18, 2) CHECK (budget IS NULL OR budget >= 0),
    starts_on        date NOT NULL,
    ends_on          date,
    title_holder     text NOT NULL DEFAULT 'ORGANISATION' CHECK (title_holder IN ('ORGANISATION', 'DONOR', 'BENEFICIARY', 'GOVERNMENT')),
    needs_approval   boolean NOT NULL DEFAULT true,
    status           text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'CLOSED')),
    closed_at        timestamptz,
    note             text CHECK (note IS NULL OR length(note) <= 1000),
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_donor_grant_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_donor_grant_period CHECK (ends_on IS NULL OR ends_on >= starts_on),
    CONSTRAINT ck_donor_grant_closed CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CONSTRAINT fk_donor_grant_donor FOREIGN KEY (organisation_id, donor_id) REFERENCES donor (organisation_id, id)
);
CREATE UNIQUE INDEX uq_donor_grant_number ON donor_grant (organisation_id, lower(btrim(number))) WHERE deleted_at IS NULL;
CREATE INDEX ix_donor_grant_donor ON donor_grant (organisation_id, donor_id) WHERE deleted_at IS NULL;

CREATE TABLE donor_grant_asset (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    grant_id        uuid NOT NULL,
    asset_id        uuid NOT NULL,
    share_percent   numeric(5, 2) NOT NULL DEFAULT 100 CHECK (share_percent > 0 AND share_percent <= 100),
    funded_amount   numeric(18, 2) CHECK (funded_amount IS NULL OR funded_amount >= 0),
    needs_approval  boolean NOT NULL,
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_donor_grant_asset_grant FOREIGN KEY (organisation_id, grant_id) REFERENCES donor_grant (organisation_id, id),
    CONSTRAINT fk_donor_grant_asset_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
-- one grant per asset
CREATE UNIQUE INDEX uq_donor_grant_asset ON donor_grant_asset (organisation_id, asset_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_donor_grant_asset_grant ON donor_grant_asset (organisation_id, grant_id) WHERE deleted_at IS NULL;

CREATE TABLE donor_approval (
    id                        uuid PRIMARY KEY,
    organisation_id           uuid NOT NULL REFERENCES organisation (id),
    number                    text NOT NULL CHECK (number ~ '^DAP-[0-9]{4}-[0-9]{5,}$'),
    grant_id                  uuid NOT NULL,
    purpose                   text NOT NULL CHECK (purpose IN ('DISPOSAL', 'TRANSFER', 'HANDOVER', 'OTHER')),
    status                    text NOT NULL DEFAULT 'REQUESTED' CHECK (status IN ('REQUESTED', 'APPROVED', 'REFUSED', 'WITHDRAWN')),
    requested_on              date NOT NULL,
    request_note              text CHECK (request_note IS NULL OR length(request_note) <= 1000),
    approver_name             text CHECK (approver_name IS NULL OR length(approver_name) <= 120),
    decided_on                date,
    reference                 text CHECK (reference IS NULL OR length(reference) <= 100),
    decision_note             text CHECK (decision_note IS NULL OR length(decision_note) <= 1000),
    recorded_by_membership_id uuid,
    recorded_at               timestamptz,
    version                   bigint NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    created_by                text,
    updated_at                timestamptz,
    updated_by                text,
    deleted_at                timestamptz,
    CONSTRAINT uq_donor_approval_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_donor_approval_number UNIQUE (organisation_id, number),
    -- an answer from the donor says who gave it and when; an approval also its reference
    CONSTRAINT ck_donor_approval_decided CHECK (status NOT IN ('APPROVED', 'REFUSED') OR (approver_name IS NOT NULL AND decided_on IS NOT NULL
                                                                                         AND recorded_at IS NOT NULL)),
    CONSTRAINT ck_donor_approval_reference CHECK (status <> 'APPROVED' OR reference IS NOT NULL),
    CONSTRAINT fk_donor_approval_grant FOREIGN KEY (organisation_id, grant_id) REFERENCES donor_grant (organisation_id, id)
);
CREATE INDEX ix_donor_approval_grant ON donor_approval (organisation_id, grant_id) WHERE deleted_at IS NULL;

CREATE TABLE donor_approval_asset (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    approval_id     uuid NOT NULL,
    asset_id        uuid NOT NULL,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_donor_approval_asset UNIQUE (approval_id, asset_id),
    CONSTRAINT fk_donor_approval_asset_approval FOREIGN KEY (organisation_id, approval_id) REFERENCES donor_approval (organisation_id, id),
    CONSTRAINT fk_donor_approval_asset_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_donor_approval_asset_asset ON donor_approval_asset (organisation_id, asset_id);

CREATE TABLE project_handover (
    id                          uuid PRIMARY KEY,
    organisation_id             uuid NOT NULL REFERENCES organisation (id),
    number                      text NOT NULL CHECK (number ~ '^PHO-[0-9]{4}-[0-9]{5,}$'),
    branch_id                   uuid NOT NULL,
    grant_id                    uuid,
    recipient_type              text NOT NULL CHECK (recipient_type IN ('COMMUNITY', 'GOVERNMENT', 'PARTNER', 'BENEFICIARY', 'OTHER')),
    recipient_name              text NOT NULL CHECK (length(btrim(recipient_name)) BETWEEN 1 AND 160),
    recipient_contact           text CHECK (recipient_contact IS NULL OR length(recipient_contact) <= 160),
    planned_on                  date,
    status                      text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'COMPLETED', 'CANCELLED')),
    handed_on                   date,
    signed_by_name              text CHECK (signed_by_name IS NULL OR length(signed_by_name) <= 120),
    signed_by_role              text CHECK (signed_by_role IS NULL OR length(signed_by_role) <= 120),
    witness_name                text CHECK (witness_name IS NULL OR length(witness_name) <= 120),
    note                        text CHECK (note IS NULL OR length(note) <= 1000),
    cancel_reason               text CHECK (cancel_reason IS NULL OR length(cancel_reason) <= 1000),
    closed_by_membership_id     uuid,
    closed_at                   timestamptz,
    version                     bigint NOT NULL DEFAULT 0,
    created_at                  timestamptz NOT NULL DEFAULT now(),
    created_by                  text,
    updated_at                  timestamptz,
    updated_by                  text,
    deleted_at                  timestamptz,
    CONSTRAINT uq_project_handover_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_project_handover_number UNIQUE (organisation_id, number),
    CONSTRAINT ck_project_handover_completed CHECK (status <> 'COMPLETED' OR (handed_on IS NOT NULL AND signed_by_name IS NOT NULL)),
    CONSTRAINT ck_project_handover_cancelled CHECK (status <> 'CANCELLED' OR cancel_reason IS NOT NULL),
    CONSTRAINT ck_project_handover_closed CHECK ((status = 'DRAFT') = (closed_at IS NULL)),
    CONSTRAINT fk_project_handover_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT fk_project_handover_grant FOREIGN KEY (organisation_id, grant_id) REFERENCES donor_grant (organisation_id, id)
);
CREATE INDEX ix_project_handover_branch ON project_handover (organisation_id, branch_id) WHERE deleted_at IS NULL;

CREATE TABLE project_handover_item (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    handover_id     uuid NOT NULL,
    asset_id        uuid NOT NULL,
    condition       text CHECK (condition IS NULL OR length(condition) <= 30),
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_project_handover_item UNIQUE (handover_id, asset_id),
    CONSTRAINT fk_project_handover_item_handover FOREIGN KEY (organisation_id, handover_id) REFERENCES project_handover (organisation_id, id),
    CONSTRAINT fk_project_handover_item_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_project_handover_item_asset ON project_handover_item (organisation_id, asset_id);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['donor', 'donor_grant', 'donor_grant_asset', 'donor_approval', 'donor_approval_asset', 'project_handover',
                             'project_handover_item']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
