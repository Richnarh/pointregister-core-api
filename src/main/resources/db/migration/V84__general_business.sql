-- Phase 9, the General Business pack's own features (its template was seeded in SQL, V19 and V58, with the shared
-- blocks only):
--
--   biz_request          a member asks for equipment (a laptop, a chair, a phone): approved or declined, bought when
--                        there is none in store, met by issuing assets to the requester (EQUIPMENT_REQUESTS)
--   biz_request_issue    an asset issued against a request (its custody record)
--   biz_policy           an insurance policy: insurer, number, kind, period, sum insured, premium, excess (INSURANCE)
--   biz_policy_asset     an asset a policy covers, with its own sum insured
--   biz_claim            a claim on a policy for an asset's damage or loss: lodged, assessed, approved or rejected, settled
--   biz_clearance        a leaver's clearance: every asset they hold returned, passed on or lost (charged), then cleared
--                        with a certificate (LEAVER_CLEARANCE)
--   biz_clearance_item   an asset the leaver held, and what became of it

CREATE TABLE biz_request (
    id                       uuid PRIMARY KEY,
    organisation_id          uuid NOT NULL REFERENCES organisation (id),
    number                   text NOT NULL,
    requester_membership_id  uuid NOT NULL,
    branch_id                uuid NOT NULL,
    category_id              uuid,
    item                     text NOT NULL CHECK (length(btrim(item)) BETWEEN 1 AND 200),
    quantity                 integer NOT NULL DEFAULT 1 CHECK (quantity BETWEEN 1 AND 50),
    reason                   text CHECK (reason IS NULL OR length(reason) <= 1000),
    needed_by                date,
    priority                 text NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW', 'NORMAL', 'URGENT')),
    status                   text NOT NULL DEFAULT 'SUBMITTED'
                             CHECK (status IN ('SUBMITTED', 'APPROVED', 'ORDERED', 'FULFILLED', 'DECLINED', 'CANCELLED')),
    decided_by_membership_id uuid,
    decided_at               timestamptz,
    decision_note            text CHECK (decision_note IS NULL OR length(decision_note) <= 1000),
    ordered_on               date,
    expected_on              date,
    fulfilled_at             timestamptz,
    cancelled_at             timestamptz,
    version                  bigint NOT NULL DEFAULT 0,
    created_at               timestamptz NOT NULL DEFAULT now(),
    created_by               text,
    updated_at               timestamptz,
    updated_by               text,
    deleted_at               timestamptz,
    CONSTRAINT uq_biz_request_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_biz_request_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_biz_request_requester FOREIGN KEY (organisation_id, requester_membership_id) REFERENCES membership (organisation_id, id),
    CONSTRAINT fk_biz_request_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
CREATE INDEX ix_biz_request_status ON biz_request (organisation_id, status, created_at) WHERE deleted_at IS NULL;
CREATE INDEX ix_biz_request_requester ON biz_request (organisation_id, requester_membership_id);

CREATE TABLE biz_request_issue (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    request_id      uuid NOT NULL,
    asset_id        uuid NOT NULL,
    custody_id      uuid,
    issued_at       timestamptz NOT NULL,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_biz_request_issue UNIQUE (organisation_id, request_id, asset_id),
    CONSTRAINT fk_biz_request_issue_request FOREIGN KEY (organisation_id, request_id) REFERENCES biz_request (organisation_id, id),
    CONSTRAINT fk_biz_request_issue_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);

CREATE TABLE biz_policy (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    policy_number   text NOT NULL CHECK (length(btrim(policy_number)) BETWEEN 1 AND 60),
    insurer         text NOT NULL CHECK (length(btrim(insurer)) BETWEEN 1 AND 120),
    broker          text CHECK (broker IS NULL OR length(broker) <= 120),
    kind            text NOT NULL CHECK (kind IN ('ALL_RISKS', 'FIRE_AND_PERILS', 'BURGLARY', 'MOTOR', 'ELECTRONIC_EQUIPMENT',
                                                  'MACHINERY_BREAKDOWN', 'GOODS_IN_TRANSIT', 'OTHER')),
    starts_on       date NOT NULL,
    ends_on         date NOT NULL,
    sum_insured     numeric(16, 2) CHECK (sum_insured IS NULL OR sum_insured >= 0),
    premium         numeric(14, 2) CHECK (premium IS NULL OR premium >= 0),
    excess          numeric(14, 2) CHECK (excess IS NULL OR excess >= 0),
    currency        text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    cancelled_on    date,
    cancel_reason   text CHECK (cancel_reason IS NULL OR length(cancel_reason) <= 500),
    renewed_from_id uuid,
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_biz_policy_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_biz_policy_period CHECK (ends_on > starts_on),
    CONSTRAINT fk_biz_policy_renewed_from FOREIGN KEY (organisation_id, renewed_from_id) REFERENCES biz_policy (organisation_id, id)
);
CREATE UNIQUE INDEX uq_biz_policy_number ON biz_policy (organisation_id, lower(insurer), lower(policy_number), starts_on)
    WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_biz_policy_renewal ON biz_policy (organisation_id, renewed_from_id) WHERE deleted_at IS NULL AND renewed_from_id IS NOT NULL;
CREATE INDEX ix_biz_policy_ends ON biz_policy (organisation_id, ends_on) WHERE deleted_at IS NULL;

CREATE TABLE biz_policy_asset (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    policy_id       uuid NOT NULL,
    asset_id        uuid NOT NULL,
    sum_insured     numeric(16, 2) CHECK (sum_insured IS NULL OR sum_insured >= 0),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_biz_policy_asset_policy FOREIGN KEY (organisation_id, policy_id) REFERENCES biz_policy (organisation_id, id),
    CONSTRAINT fk_biz_policy_asset_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE UNIQUE INDEX uq_biz_policy_asset ON biz_policy_asset (organisation_id, policy_id, asset_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_biz_policy_asset_asset ON biz_policy_asset (organisation_id, asset_id) WHERE deleted_at IS NULL;

CREATE TABLE biz_claim (
    id                uuid PRIMARY KEY,
    organisation_id   uuid NOT NULL REFERENCES organisation (id),
    number            text NOT NULL,
    policy_id         uuid NOT NULL,
    asset_id          uuid NOT NULL,
    incident_on       date NOT NULL,
    kind              text NOT NULL CHECK (kind IN ('DAMAGE', 'THEFT', 'LOSS', 'FIRE', 'ACCIDENT', 'OTHER')),
    description       text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 1000),
    police_report     text CHECK (police_report IS NULL OR length(police_report) <= 60),
    amount_claimed    numeric(14, 2) NOT NULL CHECK (amount_claimed >= 0),
    currency          text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status            text NOT NULL DEFAULT 'LODGED' CHECK (status IN ('LODGED', 'UNDER_ASSESSMENT', 'APPROVED', 'REJECTED', 'SETTLED', 'WITHDRAWN')),
    lodged_on         date NOT NULL,
    approved_amount   numeric(14, 2) CHECK (approved_amount IS NULL OR approved_amount >= 0),
    settled_amount    numeric(14, 2) CHECK (settled_amount IS NULL OR settled_amount >= 0),
    settled_on        date,
    insurer_reference text CHECK (insurer_reference IS NULL OR length(insurer_reference) <= 60),
    rejection_reason  text CHECK (rejection_reason IS NULL OR length(rejection_reason) <= 500),
    note              text CHECK (note IS NULL OR length(note) <= 1000),
    version           bigint NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    created_by        text,
    updated_at        timestamptz,
    updated_by        text,
    deleted_at        timestamptz,
    CONSTRAINT uq_biz_claim_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_biz_claim_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_biz_claim_policy FOREIGN KEY (organisation_id, policy_id) REFERENCES biz_policy (organisation_id, id),
    CONSTRAINT fk_biz_claim_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_biz_claim_status ON biz_claim (organisation_id, status, lodged_on) WHERE deleted_at IS NULL;

CREATE TABLE biz_clearance (
    id                     uuid PRIMARY KEY,
    organisation_id        uuid NOT NULL REFERENCES organisation (id),
    number                 text NOT NULL,
    membership_id          uuid NOT NULL,
    member_name            text NOT NULL,
    branch_id              uuid NOT NULL,
    last_day               date NOT NULL,
    reason                 text NOT NULL CHECK (reason IN ('RESIGNED', 'CONTRACT_ENDED', 'RETIRED', 'DISMISSED', 'TRANSFERRED', 'OTHER')),
    status                 text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLEARED', 'CANCELLED')),
    cleared_at             timestamptz,
    cleared_by_membership_id uuid,
    cancelled_at           timestamptz,
    note                   text CHECK (note IS NULL OR length(note) <= 1000),
    version                bigint NOT NULL DEFAULT 0,
    created_at             timestamptz NOT NULL DEFAULT now(),
    created_by             text,
    updated_at             timestamptz,
    updated_by             text,
    deleted_at             timestamptz,
    CONSTRAINT uq_biz_clearance_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_biz_clearance_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_biz_clearance_member FOREIGN KEY (organisation_id, membership_id) REFERENCES membership (organisation_id, id),
    CONSTRAINT fk_biz_clearance_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);
-- one open clearance a member
CREATE UNIQUE INDEX uq_biz_clearance_open ON biz_clearance (organisation_id, membership_id) WHERE deleted_at IS NULL AND status = 'OPEN';

CREATE TABLE biz_clearance_item (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    clearance_id     uuid NOT NULL,
    asset_id         uuid NOT NULL,
    custody_kind     text CHECK (custody_kind IS NULL OR custody_kind IN ('ASSIGNMENT', 'CHECKOUT')),
    outcome          text CHECK (outcome IS NULL OR outcome IN ('RETURNED', 'REASSIGNED', 'LOST')),
    resolved_at      timestamptz,
    condition        text CHECK (condition IS NULL OR condition IN ('NEW', 'GOOD', 'FAIR', 'POOR', 'BROKEN')),
    to_membership_id uuid,
    charge_amount    numeric(14, 2) CHECK (charge_amount IS NULL OR charge_amount >= 0),
    currency         text CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$'),
    note             text CHECK (note IS NULL OR length(note) <= 500),
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_biz_clearance_item UNIQUE (organisation_id, clearance_id, asset_id),
    CONSTRAINT fk_biz_clearance_item_clearance FOREIGN KEY (organisation_id, clearance_id) REFERENCES biz_clearance (organisation_id, id),
    CONSTRAINT fk_biz_clearance_item_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['biz_request', 'biz_request_issue', 'biz_policy', 'biz_policy_asset', 'biz_claim', 'biz_clearance',
                             'biz_clearance_item']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'REQUEST_SUBMIT', 'Ask for equipment and follow one''s own requests'),
    (gen_random_uuid(), 'REQUEST_APPROVE', 'See every equipment request, approve, decline, order and issue'),
    (gen_random_uuid(), 'INSURANCE_VIEW', 'See insurance policies, the assets they cover and claims'),
    (gen_random_uuid(), 'INSURANCE_MANAGE', 'Manage insurance policies, their assets and claims'),
    (gen_random_uuid(), 'CLEARANCE_VIEW', 'See leavers'' clearances'),
    (gen_random_uuid(), 'CLEARANCE_MANAGE', 'Start, settle and complete leavers'' clearances');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES
    ('OWNER', 'REQUEST_SUBMIT'), ('OWNER', 'REQUEST_APPROVE'), ('OWNER', 'INSURANCE_VIEW'), ('OWNER', 'INSURANCE_MANAGE'),
    ('OWNER', 'CLEARANCE_VIEW'), ('OWNER', 'CLEARANCE_MANAGE'),
    ('ADMIN', 'REQUEST_SUBMIT'), ('ADMIN', 'REQUEST_APPROVE'), ('ADMIN', 'INSURANCE_VIEW'), ('ADMIN', 'INSURANCE_MANAGE'),
    ('ADMIN', 'CLEARANCE_VIEW'), ('ADMIN', 'CLEARANCE_MANAGE'),
    ('ASSET_MANAGER', 'REQUEST_SUBMIT'), ('ASSET_MANAGER', 'REQUEST_APPROVE'), ('ASSET_MANAGER', 'INSURANCE_VIEW'),
    ('ASSET_MANAGER', 'INSURANCE_MANAGE'), ('ASSET_MANAGER', 'CLEARANCE_VIEW'), ('ASSET_MANAGER', 'CLEARANCE_MANAGE'),
    ('FINANCE', 'REQUEST_SUBMIT'), ('FINANCE', 'INSURANCE_VIEW'), ('FINANCE', 'INSURANCE_MANAGE'), ('FINANCE', 'CLEARANCE_VIEW'),
    ('AUDITOR', 'INSURANCE_VIEW'), ('AUDITOR', 'CLEARANCE_VIEW'),
    ('FIELD_OFFICER', 'REQUEST_SUBMIT'), ('TECHNICIAN', 'REQUEST_SUBMIT'), ('VIEWER', 'REQUEST_SUBMIT')
) AS r (role_code, permission_code);

-- the pack's features, beside the shared blocks V58 set
UPDATE sector SET features = ARRAY['MAP', 'INSPECTIONS', 'BOOKINGS', 'THIRD_PARTY_SITES', 'EQUIPMENT_REQUESTS', 'INSURANCE', 'LEAVER_CLEARANCE'],
                  updated_at = now(), updated_by = 'V84', version = version + 1
WHERE code = 'GENERAL_BUSINESS';
