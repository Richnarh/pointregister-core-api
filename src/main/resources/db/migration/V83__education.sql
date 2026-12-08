-- Phase 9, the Education pack's features (template v2, templates/education/v2.yaml): pupils borrowing laptops, tablets
-- and textbooks for the term (PUPIL_LOANS), the terms and their returns with charges for what came back lost or damaged
-- (TERM_RETURNS), and the report of what each funding source paid for (FUNDING_REPORT, read from the register's
-- funding_source and donor_name fields).
--
--   edu_term     a school term: its dates and the day what was lent for it is due back; the organisation's, not a school's
--   edu_pupil    a pupil of a school (branch): admission number, name, class and guardian; pupils are not members and
--                never sign in
--   edu_loan     an asset lent to a pupil: one laptop or tablet, or copies of a textbook set (an asset with a number of
--                copies, its volumes field); due back on the term's return day or a date of its own; returned (with the
--                condition it came back in and how many copies) or lost
--   edu_charge   what a pupil (their guardian) owes for something lost or damaged, late or other: open, paid with a receipt,
--                or waived with a reason

CREATE TABLE edu_term (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    name            text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 60),
    starts_on       date NOT NULL,
    ends_on         date NOT NULL,
    returns_due_on  date NOT NULL,
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_edu_term_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_edu_term_dates CHECK (ends_on >= starts_on AND returns_due_on >= starts_on)
);
CREATE UNIQUE INDEX uq_edu_term_name ON edu_term (organisation_id, lower(btrim(name))) WHERE deleted_at IS NULL;

CREATE TABLE edu_pupil (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    branch_id        uuid NOT NULL,
    admission_number text NOT NULL CHECK (length(btrim(admission_number)) BETWEEN 1 AND 40),
    full_name        text NOT NULL CHECK (length(btrim(full_name)) BETWEEN 1 AND 120),
    class_name       text NOT NULL CHECK (length(btrim(class_name)) BETWEEN 1 AND 40),
    guardian_name    text CHECK (guardian_name IS NULL OR length(guardian_name) <= 120),
    guardian_phone   text CHECK (guardian_phone IS NULL OR length(guardian_phone) <= 30),
    status           text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'LEFT')),
    left_on          date,
    note             text CHECK (note IS NULL OR length(note) <= 1000),
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_edu_pupil_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_edu_pupil_left CHECK ((status = 'LEFT') = (left_on IS NOT NULL)),
    CONSTRAINT fk_edu_pupil_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
CREATE UNIQUE INDEX uq_edu_pupil_admission ON edu_pupil (organisation_id, lower(btrim(admission_number))) WHERE deleted_at IS NULL;
CREATE INDEX ix_edu_pupil_class ON edu_pupil (organisation_id, branch_id, class_name) WHERE deleted_at IS NULL;

CREATE TABLE edu_loan (
    id                        uuid PRIMARY KEY,
    organisation_id           uuid NOT NULL REFERENCES organisation (id),
    number                    text NOT NULL CHECK (number ~ '^PLN-[0-9]{4}-[0-9]{5,}$'),
    pupil_id                  uuid NOT NULL,
    asset_id                  uuid NOT NULL,
    term_id                   uuid,
    quantity                  integer NOT NULL DEFAULT 1 CHECK (quantity BETWEEN 1 AND 50),
    lent_on                   date NOT NULL,
    due_on                    date NOT NULL,
    status                    text NOT NULL DEFAULT 'OUT' CHECK (status IN ('OUT', 'RETURNED', 'LOST')),
    returned_on               date,
    returned_quantity         integer CHECK (returned_quantity IS NULL OR returned_quantity >= 0),
    condition_back            text CHECK (condition_back IS NULL OR condition_back IN ('NEW', 'GOOD', 'FAIR', 'POOR', 'BROKEN')),
    lent_by_membership_id     uuid,
    received_by_membership_id uuid,
    note                      text CHECK (note IS NULL OR length(note) <= 500),
    return_note               text CHECK (return_note IS NULL OR length(return_note) <= 500),
    version                   bigint NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    created_by                text,
    updated_at                timestamptz,
    updated_by                text,
    deleted_at                timestamptz,
    CONSTRAINT uq_edu_loan_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_edu_loan_due CHECK (due_on >= lent_on),
    CONSTRAINT ck_edu_loan_closed CHECK ((status = 'OUT') = (returned_on IS NULL)
        AND (status = 'OUT') = (returned_quantity IS NULL)
        AND (returned_on IS NULL OR returned_on >= lent_on)
        AND (returned_quantity IS NULL OR returned_quantity <= quantity)
        AND (status <> 'LOST' OR returned_quantity = 0)
        AND (status <> 'RETURNED' OR returned_quantity >= 1)),
    CONSTRAINT fk_edu_loan_pupil FOREIGN KEY (organisation_id, pupil_id) REFERENCES edu_pupil (organisation_id, id),
    CONSTRAINT fk_edu_loan_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_edu_loan_term FOREIGN KEY (organisation_id, term_id) REFERENCES edu_term (organisation_id, id)
);
CREATE UNIQUE INDEX uq_edu_loan_number ON edu_loan (organisation_id, number);
CREATE INDEX ix_edu_loan_pupil ON edu_loan (organisation_id, pupil_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_edu_loan_asset_out ON edu_loan (organisation_id, asset_id) WHERE deleted_at IS NULL AND status = 'OUT';
CREATE INDEX ix_edu_loan_term ON edu_loan (organisation_id, term_id, status) WHERE deleted_at IS NULL;

CREATE TABLE edu_charge (
    id                      uuid PRIMARY KEY,
    organisation_id         uuid NOT NULL REFERENCES organisation (id),
    pupil_id                uuid NOT NULL,
    loan_id                 uuid,
    kind                    text NOT NULL CHECK (kind IN ('LOST', 'DAMAGED', 'LATE', 'OTHER')),
    amount                  numeric(14, 2) NOT NULL CHECK (amount > 0),
    currency                text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    description             text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 500),
    status                  text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'PAID', 'WAIVED')),
    paid_on                 date,
    receipt_reference       text CHECK (receipt_reference IS NULL OR length(receipt_reference) <= 60),
    waived_reason           text CHECK (waived_reason IS NULL OR length(waived_reason) <= 500),
    closed_by_membership_id uuid,
    closed_at               timestamptz,
    version                 bigint NOT NULL DEFAULT 0,
    created_at              timestamptz NOT NULL DEFAULT now(),
    created_by              text,
    updated_at              timestamptz,
    updated_by              text,
    deleted_at              timestamptz,
    CONSTRAINT uq_edu_charge_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_edu_charge_closed CHECK ((status = 'OPEN') = (closed_at IS NULL)
        AND (status = 'PAID') = (paid_on IS NOT NULL)
        AND (status <> 'WAIVED' OR waived_reason IS NOT NULL)),
    CONSTRAINT fk_edu_charge_pupil FOREIGN KEY (organisation_id, pupil_id) REFERENCES edu_pupil (organisation_id, id),
    CONSTRAINT fk_edu_charge_loan FOREIGN KEY (organisation_id, loan_id) REFERENCES edu_loan (organisation_id, id)
);
CREATE INDEX ix_edu_charge_pupil ON edu_charge (organisation_id, pupil_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_edu_charge_status ON edu_charge (organisation_id, status, created_at) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['edu_term', 'edu_pupil', 'edu_loan', 'edu_charge']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
