-- Phase 9, the Religious Organisations pack's features:
--
--   rel_branch_level      a branch's level in the faith body's tree (Headquarters, Area, District, Local assembly ...)
--                         (FAITH_TREE)
--   rel_letter            a letter of appreciation to a donor for the items they gave (THX-yyyy-nnnnn) (DONATIONS)
--   rel_rental_payment    a payment for a hire of chairs, canopies and the like (a booking), with its receipt
--                         (RCT-yyyy-nnnnn) (RENTALS)
--   rel_posting           a minister posted from an assembly, the successor who takes over, and the day (POST-yyyy-nnnnn)
--   rel_posting_item      an item handed over from the minister to the successor (CLERGY_POSTINGS)
--   rel_trustee           a member who is a trustee
--   rel_resolution        a resolution put to the trustees on property vested in them (to dispose of, transfer, lease or
--                         mortgage it) (TR-yyyy-nnnnn), and its votes; property vested in the trustees does not leave
--                         without an approved one (TRUSTEE_APPROVALS)

CREATE TABLE rel_branch_level (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    branch_id       uuid NOT NULL,
    level           text NOT NULL CHECK (length(btrim(level)) BETWEEN 1 AND 40),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_rel_branch_level_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
CREATE UNIQUE INDEX uq_rel_branch_level ON rel_branch_level (organisation_id, branch_id) WHERE deleted_at IS NULL;

CREATE TABLE rel_letter (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    number          text NOT NULL CHECK (number ~ '^THX-[0-9]{4}-[0-9]{5,}$'),
    donor           text NOT NULL CHECK (length(btrim(donor)) BETWEEN 1 AND 160),
    asset_ids       uuid[] NOT NULL,
    issued_on       date NOT NULL,
    signed_by       text CHECK (signed_by IS NULL OR length(signed_by) <= 160),
    message         text CHECK (message IS NULL OR length(message) <= 2000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rel_letter_number UNIQUE (organisation_id, number)
);

CREATE TABLE rel_rental_payment (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    booking_id      uuid NOT NULL,
    receipt_number  text NOT NULL CHECK (receipt_number ~ '^RCT-[0-9]{4}-[0-9]{5,}$'),
    amount          numeric(14, 2) NOT NULL CHECK (amount > 0),
    paid_on         date NOT NULL,
    method          text NOT NULL CHECK (method IN ('CASH', 'MOBILE_MONEY', 'BANK', 'CHEQUE')),
    payer           text CHECK (payer IS NULL OR length(payer) <= 160),
    reference       text CHECK (reference IS NULL OR length(reference) <= 100),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rel_rental_receipt UNIQUE (organisation_id, receipt_number),
    CONSTRAINT fk_rel_rental_payment_booking FOREIGN KEY (organisation_id, booking_id) REFERENCES booking (organisation_id, id)
);
CREATE INDEX ix_rel_rental_payment_booking ON rel_rental_payment (organisation_id, booking_id) WHERE deleted_at IS NULL;

CREATE TABLE rel_posting (
    id                       uuid PRIMARY KEY,
    organisation_id          uuid NOT NULL REFERENCES organisation (id),
    number                   text NOT NULL CHECK (number ~ '^POST-[0-9]{4}-[0-9]{5,}$'),
    outgoing_membership_id   uuid NOT NULL,
    incoming_membership_id   uuid NOT NULL,
    branch_id                uuid NOT NULL,
    to_branch_id             uuid,
    effective_on             date NOT NULL,
    note                     text CHECK (note IS NULL OR length(note) <= 1000),
    version                  bigint NOT NULL DEFAULT 0,
    created_at               timestamptz NOT NULL DEFAULT now(),
    created_by               text,
    updated_at               timestamptz,
    updated_by               text,
    deleted_at               timestamptz,
    CONSTRAINT uq_rel_posting_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_rel_posting_number UNIQUE (organisation_id, number),
    CONSTRAINT ck_rel_posting_people CHECK (outgoing_membership_id <> incoming_membership_id),
    CONSTRAINT fk_rel_posting_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);

CREATE TABLE rel_posting_item (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    posting_id      uuid NOT NULL,
    asset_id        uuid NOT NULL,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_rel_posting_item_posting FOREIGN KEY (organisation_id, posting_id) REFERENCES rel_posting (organisation_id, id),
    CONSTRAINT fk_rel_posting_item_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);

CREATE TABLE rel_trustee (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    membership_id   uuid NOT NULL,
    appointed_on    date NOT NULL,
    active          boolean NOT NULL DEFAULT true,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_rel_trustee_member FOREIGN KEY (organisation_id, membership_id) REFERENCES membership (organisation_id, id)
);
CREATE UNIQUE INDEX uq_rel_trustee ON rel_trustee (organisation_id, membership_id) WHERE deleted_at IS NULL;

CREATE TABLE rel_resolution (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    number          text NOT NULL CHECK (number ~ '^TR-[0-9]{4}-[0-9]{5,}$'),
    action          text NOT NULL CHECK (action IN ('DISPOSE', 'TRANSFER', 'LEASE', 'MORTGAGE')),
    asset_ids       uuid[] NOT NULL,
    reason          text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 2000),
    quorum          integer NOT NULL CHECK (quorum >= 1),
    status          text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    decided_at      timestamptz,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rel_resolution_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_rel_resolution_number UNIQUE (organisation_id, number)
);

CREATE TABLE rel_resolution_vote (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    resolution_id   uuid NOT NULL,
    membership_id   uuid NOT NULL,
    approve         boolean NOT NULL,
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_rel_vote_resolution FOREIGN KEY (organisation_id, resolution_id) REFERENCES rel_resolution (organisation_id, id)
);
CREATE UNIQUE INDEX uq_rel_resolution_vote ON rel_resolution_vote (organisation_id, resolution_id, membership_id) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['rel_branch_level', 'rel_letter', 'rel_rental_payment', 'rel_posting', 'rel_posting_item', 'rel_trustee',
                             'rel_resolution', 'rel_resolution_vote']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
