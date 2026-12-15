-- Pricing changes (spec "Point Register: Pricing changes (Enterprise quotes, setup fees, founding offer, custom work)").
--
-- Platform tables (the API reads them, only the platform console changes them):
--   plan_tier.quoted     a tier sold by quote (Enterprise): never chosen by the organisation, only set by the platform
--   coupon.platform_only a coupon only the platform applies (FOUNDING30): typing it in Billing is refused
--   one_off_charge       the catalogue of one-off charges (setup, labels, training, custom work)
--   enquiry              a sales or custom-work enquiry from the landing page or the owner app
--   billing.asset_grace_percent in platform_setting: the share over a tier's asset limit before new assets are refused
--
-- Tenant tables:
--   price_agreement      a negotiated price for one organisation, used instead of the price list while in force
--   invoice_line         gains the one-off charge, quantity, unit price and a line discount (manual invoices)
--   invoice.coupon_label the coupon as the invoice shows it ("Founding customer: 30% off (month 3 of 12)")

ALTER TABLE plan_tier ADD COLUMN quoted boolean NOT NULL DEFAULT false;
UPDATE plan_tier SET quoted = true, updated_at = now(), updated_by = 'V102' WHERE code = 'ENTERPRISE';

ALTER TABLE coupon ADD COLUMN platform_only boolean NOT NULL DEFAULT false;

-- the founding-customer offer: 30% off for 12 monthly cycles, 25 organisations, until 30 June 2027; applied by the platform
INSERT INTO coupon (id, code, description, percent_off, duration, duration_cycles, sector_codes, max_redemptions, redeem_by,
                    is_active, platform_only, created_by)
SELECT gen_random_uuid(), 'FOUNDING30', 'Founding customer: 30% off for 12 months', 30, 'REPEATING', 12, '{}', 25, DATE '2027-06-30',
       true, true, 'V102'
WHERE NOT EXISTS (SELECT 1 FROM coupon WHERE upper(code) = 'FOUNDING30');

ALTER TABLE invoice ADD COLUMN coupon_label text CHECK (coupon_label IS NULL OR length(coupon_label) <= 200);

-- the enquiry references share the platform-wide counters
ALTER TABLE billing_counter DROP CONSTRAINT billing_counter_kind_check;
ALTER TABLE billing_counter ADD CONSTRAINT billing_counter_kind_check CHECK (kind IN ('INVOICE', 'CREDIT_NOTE', 'ENQUIRY'));

INSERT INTO platform_setting (key, value, updated_by) VALUES ('billing.asset_grace_percent', '10', 'V102')
ON CONFLICT (key) DO NOTHING;

CREATE TABLE price_agreement (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    -- NULL: every sector of the organisation on the tier
    sector_code      text,
    tier_code        text NOT NULL REFERENCES plan_tier (code),
    billing_interval text NOT NULL CHECK (billing_interval IN ('MONTHLY', 'YEARLY')),
    amount           numeric(12, 2) NOT NULL CHECK (amount >= 0),
    currency         text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    starts_on        date NOT NULL,
    -- the last day it applies (a cycle starting after it renews at the list price); NULL: open-ended
    ends_on          date,
    -- the multi-sector discount and a coupon apply on top only when true
    allow_discounts  boolean NOT NULL DEFAULT false,
    -- the order form number
    reference        text CHECK (reference IS NULL OR length(reference) <= 60),
    note             text CHECK (note IS NULL OR length(note) <= 500),
    ended_early_at   timestamptz,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT ck_price_agreement_dates CHECK (ends_on IS NULL OR ends_on >= starts_on)
);
CREATE INDEX ix_price_agreement_org ON price_agreement (organisation_id, tier_code, billing_interval) WHERE deleted_at IS NULL;

CREATE TABLE one_off_charge (
    code               text PRIMARY KEY CHECK (code ~ '^[A-Z][A-Z0-9_]{1,39}$'),
    name               text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    description        text CHECK (description IS NULL OR length(description) <= 500),
    unit               text NOT NULL CHECK (unit IN ('EACH', 'DAY', 'FIXED')),
    -- NULL: quoted each time
    default_unit_price numeric(12, 2) CHECK (default_unit_price IS NULL OR default_unit_price >= 0),
    currency           text NOT NULL DEFAULT 'GHS' CHECK (currency ~ '^[A-Z]{3}$'),
    taxable            boolean NOT NULL DEFAULT true,
    is_active          boolean NOT NULL DEFAULT true,
    version            bigint NOT NULL DEFAULT 0,
    created_at         timestamptz NOT NULL DEFAULT now(),
    created_by         text,
    updated_at         timestamptz,
    updated_by         text
);

-- the prices of labels and training are set in the platform console (quoted until then)
INSERT INTO one_off_charge (code, name, description, unit, default_unit_price, created_by) VALUES
    ('SETUP_IMPORT', 'Data import and setup', 'Importing the register and setting up branches, categories and people (GH₵ 500 to 1,500, quoted)',
     'FIXED', NULL, 'V102'),
    ('QR_LABELS', 'QR asset labels, printed and delivered', NULL, 'EACH', NULL, 'V102'),
    ('TRAINING_ONSITE', 'On-site training', NULL, 'DAY', NULL, 'V102'),
    ('CUSTOM_WORK', 'Custom work, as quoted', NULL, 'FIXED', NULL, 'V102')
ON CONFLICT (code) DO NOTHING;

ALTER TABLE invoice_line
    ADD COLUMN one_off_charge_code text,
    ADD COLUMN quantity numeric(12, 2) NOT NULL DEFAULT 1 CHECK (quantity > 0),
    ADD COLUMN unit_price numeric(12, 2) CHECK (unit_price IS NULL OR unit_price >= 0),
    ADD COLUMN line_discount numeric(12, 2) NOT NULL DEFAULT 0 CHECK (line_discount >= 0),
    ADD COLUMN taxable boolean NOT NULL DEFAULT true;

CREATE TABLE enquiry (
    id               uuid PRIMARY KEY,
    reference        text NOT NULL UNIQUE,
    type             text NOT NULL CHECK (type IN ('ENTERPRISE', 'CUSTOM_WORK', 'OTHER')),
    -- the organisation of a signed-in sender
    organisation_id  uuid REFERENCES organisation (id),
    name             text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    email            text NOT NULL CHECK (length(email) BETWEEN 3 AND 254),
    phone            text CHECK (phone IS NULL OR length(phone) <= 40),
    organisation_name text CHECK (organisation_name IS NULL OR length(organisation_name) <= 200),
    sectors          text[] NOT NULL DEFAULT '{}',
    asset_count      integer CHECK (asset_count IS NULL OR asset_count >= 0),
    branch_count     integer CHECK (branch_count IS NULL OR branch_count >= 0),
    message          text NOT NULL CHECK (length(btrim(message)) BETWEEN 1 AND 5000),
    contact_time     text CHECK (contact_time IS NULL OR length(contact_time) <= 120),
    -- the page it was sent from (LANDING, BILLING, HELP)
    source           text CHECK (source IS NULL OR source IN ('LANDING', 'BILLING', 'HELP')),
    status           text NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW', 'CONTACTED', 'QUOTED', 'WON', 'LOST')),
    -- the platform admin following it up (their email)
    owner            text CHECK (owner IS NULL OR length(owner) <= 254),
    notes            text CHECK (notes IS NULL OR length(notes) <= 5000),
    follow_up_on     date,
    closed_at        timestamptz,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz,
    updated_by       text
);
CREATE INDEX ix_enquiry_status ON enquiry (status, created_at DESC);

DO $$
BEGIN
    EXECUTE 'ALTER TABLE price_agreement ENABLE ROW LEVEL SECURITY';
    EXECUTE 'ALTER TABLE price_agreement FORCE ROW LEVEL SECURITY';
    EXECUTE 'CREATE POLICY tenant_isolation ON price_agreement USING (organisation_id = app_current_org()) '
            'WITH CHECK (organisation_id = app_current_org())';
END
$$;

INSERT INTO notification_type (key, grp, urgency, default_channels, mandatory, digestible, description) VALUES
    ('PRICE_AGREEMENT_ENDING', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', false, false, 'An agreed price ends soon: the list price applies after it'),
    ('COUPON_ENDING', 'BILLING', 'NORMAL', '{IN_APP,EMAIL}', false, false, 'A coupon ends: the full price applies from the next renewal'),
    ('ASSET_LIMIT_GRACE', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', false, false, 'A sector is over its tier''s asset limit, within the grace'),
    ('BILLING_INVOICE_OVERDUE', 'BILLING', 'HIGH', '{IN_APP,EMAIL}', false, false, 'An invoice for one-off charges is overdue')
ON CONFLICT (key) DO NOTHING;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON one_off_charge FROM asset_app;
        GRANT SELECT ON one_off_charge TO asset_app;
        -- the public form only adds enquiries; it never reads them back
        REVOKE SELECT, UPDATE, DELETE, TRUNCATE ON enquiry FROM asset_app;
        GRANT INSERT ON enquiry TO asset_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_platform') THEN
        GRANT SELECT, INSERT, UPDATE ON one_off_charge TO asset_platform;
        GRANT SELECT, UPDATE, DELETE ON enquiry TO asset_platform;
        -- the console finds an agreement's organisation (to end it) and lists them
        GRANT SELECT ON price_agreement TO asset_platform;
        EXECUTE 'CREATE POLICY platform_billing ON price_agreement FOR SELECT TO asset_platform USING (true)';
    END IF;
END
$$;
