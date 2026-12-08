-- Phase 10, subscriptions and billing: the core (the Paystack side, payments and receipts come in V87).
--
-- Platform tables (one for every organisation; the API reads them, only the platform console changes them):
--   plan_tier          FREE, STARTER, GROWTH, ENTERPRISE: the asset and storage limits of each
--   price              a sector's price on a tier, by interval (MONTHLY, YEARLY) and currency
--   coupon             a discount code: percent or amount off, once, for some cycles or for ever
--   billing_counter    the platform-wide invoice and credit note numbers, by year
--   billing.* keys in platform_setting: the multi-sector discount steps, the grace days, VAT, bank details, TIN
--
-- Tenant tables:
--   subscription       one per organisation: interval, currency, billing cycle, payment method, coupon, billing details
--   subscription_item  one line per enabled sector: tier and status (TRIAL, ACTIVE, GRACE, READ_ONLY, CANCELLED)
--   invoice            RENEWAL, PRORATION or MANUAL; DRAFT, OPEN, PAID, VOID or UNCOLLECTIBLE
--   invoice_line       a sector's charge (or credit) for a period, with its discounts
--   credit_note        a credit the platform gives against a paid invoice, used on the next invoice
--   coupon_redemption  a coupon an organisation used
--   usage_snapshot     a sector's asset count and storage, each day

CREATE TABLE plan_tier (
    code          text PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{1,29}$'),
    name          text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 60),
    -- NULL: no limit
    asset_limit   integer CHECK (asset_limit IS NULL OR asset_limit >= 0),
    storage_mb    bigint NOT NULL CHECK (storage_mb >= 0),
    -- the sectors the tier is open to; empty: every sector
    sector_codes  text[] NOT NULL DEFAULT '{}',
    -- a free tier is never billed and never counts towards the multi-sector discount
    is_free       boolean NOT NULL DEFAULT false,
    sort_order    integer NOT NULL DEFAULT 0,
    is_active     boolean NOT NULL DEFAULT true,
    version       bigint NOT NULL DEFAULT 0,
    created_at    timestamptz NOT NULL DEFAULT now(),
    created_by    text,
    updated_at    timestamptz,
    updated_by    text
);

INSERT INTO plan_tier (code, name, asset_limit, storage_mb, sector_codes, is_free, sort_order, created_by) VALUES
    ('FREE', 'Free', 50, 1024, ARRAY['GENERAL_BUSINESS'], true, 10, 'V86'),
    ('STARTER', 'Starter', 500, 5120, '{}', false, 20, 'V86'),
    ('GROWTH', 'Growth', 5000, 51200, '{}', false, 30, 'V86'),
    ('ENTERPRISE', 'Enterprise', NULL, 512000, '{}', false, 40, 'V86');

CREATE TABLE price (
    id               uuid PRIMARY KEY,
    sector_code      text NOT NULL REFERENCES sector (code),
    tier_code        text NOT NULL REFERENCES plan_tier (code),
    billing_interval text NOT NULL CHECK (billing_interval IN ('MONTHLY', 'YEARLY')),
    amount           numeric(12, 2) NOT NULL CHECK (amount >= 0),
    currency         text NOT NULL DEFAULT 'GHS' CHECK (currency ~ '^[A-Z]{3}$'),
    is_active        boolean NOT NULL DEFAULT true,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text
);
-- one price in force per sector, tier, interval and currency; an old one is kept (inactive) for the record
CREATE UNIQUE INDEX uq_price_active ON price (sector_code, tier_code, billing_interval, currency) WHERE is_active;

CREATE TABLE coupon (
    id              uuid PRIMARY KEY,
    code            text NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9_-]{2,39}$'),
    description     text CHECK (description IS NULL OR length(description) <= 200),
    percent_off     numeric(5, 2) CHECK (percent_off IS NULL OR (percent_off > 0 AND percent_off <= 100)),
    amount_off      numeric(12, 2) CHECK (amount_off IS NULL OR amount_off > 0),
    currency        text CHECK (currency IS NULL OR currency ~ '^[A-Z]{3}$'),
    duration        text NOT NULL CHECK (duration IN ('ONCE', 'REPEATING', 'FOREVER')),
    duration_cycles integer CHECK (duration_cycles IS NULL OR duration_cycles BETWEEN 1 AND 60),
    -- the sectors whose lines it applies to; empty: every line
    sector_codes    text[] NOT NULL DEFAULT '{}',
    max_redemptions integer CHECK (max_redemptions IS NULL OR max_redemptions >= 1),
    redeem_by       date,
    is_active       boolean NOT NULL DEFAULT true,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    CONSTRAINT ck_coupon_off CHECK ((percent_off IS NULL) <> (amount_off IS NULL)),
    CONSTRAINT ck_coupon_amount_currency CHECK ((amount_off IS NULL) = (currency IS NULL)),
    CONSTRAINT ck_coupon_cycles CHECK ((duration = 'REPEATING') = (duration_cycles IS NOT NULL))
);
CREATE UNIQUE INDEX uq_coupon_code ON coupon (upper(code));

CREATE TABLE billing_counter (
    kind       text NOT NULL CHECK (kind IN ('INVOICE', 'CREDIT_NOTE')),
    year       integer NOT NULL,
    last_value bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (kind, year)
);

-- the starting settings (the platform console changes them)
INSERT INTO platform_setting (key, value, updated_by) VALUES
    ('billing.discount_steps', '10,15,20', 'V86'),
    ('billing.grace_days', '14', 'V86'),
    ('billing.vat_enabled', 'false', 'V86'),
    ('billing.taxes', '[]', 'V86')
ON CONFLICT (key) DO NOTHING;

CREATE TABLE subscription (
    id                   uuid PRIMARY KEY,
    organisation_id      uuid NOT NULL REFERENCES organisation (id),
    billing_interval     text NOT NULL DEFAULT 'MONTHLY' CHECK (billing_interval IN ('MONTHLY', 'YEARLY')),
    -- the interval taken at the next renewal (yearly to monthly waits for the yearly renewal)
    next_interval        text CHECK (next_interval IS NULL OR next_interval IN ('MONTHLY', 'YEARLY')),
    currency             text NOT NULL DEFAULT 'GHS' CHECK (currency ~ '^[A-Z]{3}$'),
    -- the billing cycle: every line renews on period_end; NULL until the first paid line starts
    period_start         date,
    period_end           date,
    payment_method       text CHECK (payment_method IS NULL OR payment_method IN ('PAYSTACK', 'BANK_TRANSFER')),
    coupon_id            uuid REFERENCES coupon (id),
    -- REPEATING coupons: the renewals it still applies to
    coupon_cycles_left   integer CHECK (coupon_cycles_left IS NULL OR coupon_cycles_left >= 0),
    billing_name         text CHECK (billing_name IS NULL OR length(billing_name) <= 200),
    billing_address      text CHECK (billing_address IS NULL OR length(billing_address) <= 500),
    tin                  text CHECK (tin IS NULL OR length(tin) <= 40),
    billing_email        text CHECK (billing_email IS NULL OR length(billing_email) <= 254),
    -- the credit (credit notes) taken off the next invoices
    credit_balance       numeric(12, 2) NOT NULL DEFAULT 0 CHECK (credit_balance >= 0),
    version              bigint NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    created_by           text,
    updated_at           timestamptz,
    updated_by           text,
    deleted_at           timestamptz,
    CONSTRAINT uq_subscription_org UNIQUE (organisation_id),
    CONSTRAINT uq_subscription_org_id UNIQUE (organisation_id, id),
    CONSTRAINT ck_subscription_period CHECK ((period_start IS NULL) = (period_end IS NULL) AND (period_end IS NULL OR period_end > period_start))
);

CREATE TABLE subscription_item (
    id                   uuid PRIMARY KEY,
    organisation_id      uuid NOT NULL REFERENCES organisation (id),
    subscription_id      uuid NOT NULL,
    sector_code          text NOT NULL REFERENCES sector (code),
    tier_code            text NOT NULL REFERENCES plan_tier (code),
    status               text NOT NULL CHECK (status IN ('TRIAL', 'ACTIVE', 'GRACE', 'READ_ONLY', 'CANCELLED')),
    trial_ends_at        timestamptz,
    -- the day the line was first billed
    billed_from          date,
    -- a downgrade waiting for the next renewal
    next_tier_code       text REFERENCES plan_tier (code),
    cancel_at_period_end boolean NOT NULL DEFAULT false,
    grace_ends_on        date,
    cancelled_on         date,
    version              bigint NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    created_by           text,
    updated_at           timestamptz,
    updated_by           text,
    deleted_at           timestamptz,
    CONSTRAINT uq_subscription_item_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_subscription_item_sector UNIQUE (organisation_id, sector_code),
    CONSTRAINT fk_subscription_item_subscription FOREIGN KEY (organisation_id, subscription_id) REFERENCES subscription (organisation_id, id),
    CONSTRAINT ck_subscription_item_grace CHECK (status <> 'GRACE' OR grace_ends_on IS NOT NULL)
);

CREATE TABLE invoice (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    subscription_id  uuid NOT NULL,
    number           text NOT NULL,
    kind             text NOT NULL CHECK (kind IN ('RENEWAL', 'PRORATION', 'MANUAL')),
    status           text NOT NULL CHECK (status IN ('DRAFT', 'OPEN', 'PAID', 'VOID', 'UNCOLLECTIBLE')),
    billing_interval text NOT NULL CHECK (billing_interval IN ('MONTHLY', 'YEARLY')),
    period_start     date NOT NULL,
    period_end       date NOT NULL,
    currency         text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    subtotal         numeric(12, 2) NOT NULL,
    discount_total   numeric(12, 2) NOT NULL DEFAULT 0,
    coupon_total     numeric(12, 2) NOT NULL DEFAULT 0,
    tax_total        numeric(12, 2) NOT NULL DEFAULT 0,
    total            numeric(12, 2) NOT NULL,
    credit_applied   numeric(12, 2) NOT NULL DEFAULT 0 CHECK (credit_applied >= 0),
    amount_due       numeric(12, 2) NOT NULL CHECK (amount_due >= 0),
    -- [{name, rate, amount}]
    taxes            jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(taxes) = 'array'),
    -- who is billed, as it stood: {organisationName, billingName, address, tin, email}
    billed_to        jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(billed_to) = 'object'),
    coupon_code      text,
    issued_on        date NOT NULL,
    due_on           date NOT NULL,
    paid_at          timestamptz,
    voided_at        timestamptz,
    void_reason      text CHECK (void_reason IS NULL OR length(void_reason) <= 500),
    -- the renewal job's collection: how often it tried, and when it tries next
    attempts         integer NOT NULL DEFAULT 0,
    next_attempt_on  date,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_invoice_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_invoice_number UNIQUE (number),
    CONSTRAINT fk_invoice_subscription FOREIGN KEY (organisation_id, subscription_id) REFERENCES subscription (organisation_id, id),
    CONSTRAINT ck_invoice_period CHECK (period_end >= period_start),
    CONSTRAINT ck_invoice_paid CHECK ((status = 'PAID') = (paid_at IS NOT NULL))
);
CREATE INDEX ix_invoice_status ON invoice (organisation_id, status, due_on) WHERE deleted_at IS NULL;
-- one renewal invoice per cycle
CREATE UNIQUE INDEX uq_invoice_renewal ON invoice (organisation_id, period_start) WHERE kind = 'RENEWAL' AND status <> 'VOID' AND deleted_at IS NULL;

CREATE TABLE invoice_line (
    id                   uuid PRIMARY KEY,
    organisation_id      uuid NOT NULL REFERENCES organisation (id),
    invoice_id           uuid NOT NULL,
    subscription_item_id uuid,
    sector_code          text,
    tier_code            text,
    description          text NOT NULL CHECK (length(description) BETWEEN 1 AND 300),
    period_start         date NOT NULL,
    period_end           date NOT NULL,
    -- the full price of the period, and the share of it billed (days / period days)
    list_amount          numeric(12, 2) NOT NULL,
    days                 integer NOT NULL CHECK (days >= 0),
    period_days          integer NOT NULL CHECK (period_days > 0),
    discount_percent     numeric(5, 2) NOT NULL DEFAULT 0,
    discount             numeric(12, 2) NOT NULL DEFAULT 0,
    coupon_discount      numeric(12, 2) NOT NULL DEFAULT 0,
    -- negative for a credit
    amount               numeric(12, 2) NOT NULL,
    sort_order           integer NOT NULL DEFAULT 0,
    version              bigint NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    created_by           text,
    updated_at           timestamptz,
    updated_by           text,
    deleted_at           timestamptz,
    CONSTRAINT fk_invoice_line_invoice FOREIGN KEY (organisation_id, invoice_id) REFERENCES invoice (organisation_id, id),
    CONSTRAINT fk_invoice_line_item FOREIGN KEY (organisation_id, subscription_item_id) REFERENCES subscription_item (organisation_id, id)
);
CREATE INDEX ix_invoice_line_invoice ON invoice_line (organisation_id, invoice_id);

CREATE TABLE credit_note (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    invoice_id      uuid NOT NULL,
    number          text NOT NULL,
    amount          numeric(12, 2) NOT NULL CHECK (amount > 0),
    currency        text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    reason          text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
    issued_by       text,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_credit_note_number UNIQUE (number),
    CONSTRAINT fk_credit_note_invoice FOREIGN KEY (organisation_id, invoice_id) REFERENCES invoice (organisation_id, id)
);

CREATE TABLE coupon_redemption (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    coupon_id       uuid NOT NULL REFERENCES coupon (id),
    subscription_id uuid NOT NULL,
    redeemed_at     timestamptz NOT NULL,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_coupon_redemption UNIQUE (organisation_id, coupon_id),
    CONSTRAINT fk_coupon_redemption_subscription FOREIGN KEY (organisation_id, subscription_id) REFERENCES subscription (organisation_id, id)
);

CREATE TABLE usage_snapshot (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    sector_code     text NOT NULL,
    taken_on        date NOT NULL,
    assets          integer NOT NULL CHECK (assets >= 0),
    storage_bytes   bigint NOT NULL CHECK (storage_bytes >= 0),
    tier_code       text,
    asset_limit     integer,
    storage_mb      bigint,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_usage_snapshot UNIQUE (organisation_id, sector_code, taken_on)
);

-- The owner's read-only policy on the tables the definer lookups below read (as V69); organisation_sector's is also
-- what lets the backfill read it.
CREATE POLICY definer_lookup ON organisation_sector FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON coupon_redemption FOR SELECT TO CURRENT_USER USING (true);

-- Every organisation with a sector gets its subscription, and each sector its line, as the sector stands (on the
-- Growth tier; the organisation picks its tier before its trial ends). Before row-level security is on for them.
INSERT INTO subscription (id, organisation_id, created_by)
SELECT gen_random_uuid(), o.organisation_id, 'V86'
FROM (SELECT DISTINCT organisation_id FROM organisation_sector WHERE deleted_at IS NULL) o;

INSERT INTO subscription_item (id, organisation_id, subscription_id, sector_code, tier_code, status, trial_ends_at, cancelled_on, created_by)
SELECT gen_random_uuid(), os.organisation_id, s.id, os.sector_code, 'GROWTH',
       CASE os.status WHEN 'TRIAL' THEN 'TRIAL' WHEN 'ACTIVE' THEN 'ACTIVE' WHEN 'SUSPENDED' THEN 'READ_ONLY' ELSE 'CANCELLED' END,
       os.trial_ends_at, CASE WHEN os.status = 'CANCELLED' THEN current_date END, 'V86'
FROM organisation_sector os JOIN subscription s ON s.organisation_id = os.organisation_id
WHERE os.deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['subscription', 'subscription_item', 'invoice', 'invoice_line', 'credit_note', 'coupon_redemption',
                             'usage_snapshot']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

-- The renewal job's organisations: every organisation with a sector enabled (its lines are made from them).
CREATE FUNCTION billing_orgs() RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT DISTINCT organisation_id FROM organisation_sector WHERE deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION billing_orgs() FROM PUBLIC;

-- How often a coupon was redeemed, by every organisation (its maximum is platform-wide).
CREATE FUNCTION billing_coupon_redemptions(coupon uuid) RETURNS bigint
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT count(*) FROM coupon_redemption WHERE coupon_id = coupon AND deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION billing_coupon_redemptions(uuid) FROM PUBLIC;


INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'BILLING_VIEW', 'See the subscription, invoices, payments and usage against the plan'),
    (gen_random_uuid(), 'BILLING_MANAGE', 'Change tiers, the billing interval, payment method, billing details and coupons; pay invoices');

-- what billing tells the owner and billing admins (the renewal job, and a failed charge from the payments side)
INSERT INTO notification_type (key, grp, urgency, default_channels, mandatory, digestible, description) VALUES
    ('BILLING_INVOICE', 'BILLING', 'NORMAL', '{IN_APP,EMAIL}', false, false, 'An invoice was issued'),
    ('BILLING_TRIAL_ENDING', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', false, false, 'A sector''s trial ends soon'),
    ('BILLING_PAYMENT_FAILED', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', true, false, 'A payment could not be taken'),
    ('BILLING_GRACE', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', true, false, 'An invoice is overdue: the sector is in its grace period'),
    ('BILLING_READ_ONLY', 'BILLING', 'CRITICAL', '{IN_APP,EMAIL}', true, false, 'A sector became read only after its grace period'),
    ('BILLING_LIMIT', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', false, false, 'A sector is close to its asset or storage limit');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES
    ('OWNER', 'BILLING_VIEW'), ('OWNER', 'BILLING_MANAGE'),
    ('ADMIN', 'BILLING_VIEW'), ('ADMIN', 'BILLING_MANAGE'),
    ('FINANCE', 'BILLING_VIEW')
) AS r (role_code, permission_code);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION billing_orgs(), billing_coupon_redemptions(uuid) TO asset_app;
        -- the price list, tiers and coupons are read by the API; only the platform console changes them
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON plan_tier, price, coupon FROM asset_app;
        GRANT SELECT ON plan_tier, price, coupon TO asset_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_platform') THEN
        GRANT SELECT, INSERT, UPDATE ON plan_tier, price, coupon TO asset_platform;
        GRANT SELECT ON sector TO asset_platform;
        -- the console's billing lists read every organisation's invoices and lines
        GRANT SELECT ON subscription, subscription_item, invoice, invoice_line, credit_note, coupon_redemption TO asset_platform;
        EXECUTE 'CREATE POLICY platform_billing ON subscription FOR SELECT TO asset_platform USING (true)';
        EXECUTE 'CREATE POLICY platform_billing ON subscription_item FOR SELECT TO asset_platform USING (true)';
        EXECUTE 'CREATE POLICY platform_billing ON invoice FOR SELECT TO asset_platform USING (true)';
        EXECUTE 'CREATE POLICY platform_billing ON invoice_line FOR SELECT TO asset_platform USING (true)';
        EXECUTE 'CREATE POLICY platform_billing ON credit_note FOR SELECT TO asset_platform USING (true)';
        EXECUTE 'CREATE POLICY platform_billing ON coupon_redemption FOR SELECT TO asset_platform USING (true)';
    END IF;
END
$$;
