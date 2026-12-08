-- Phase 10 payments (the other half of V86's billing core): payments of invoices through Paystack (checkout, a renewal
-- link, a charge on a saved card) or by bank transfer (marked paid by the platform), the Paystack customer and its
-- saved cards, and the webhook's events (idempotency).
--
--   payment                 one try at paying an invoice: PENDING until Paystack (or the platform) says, then SUCCEEDED
--                           or FAILED; its id is the Paystack reference
--   paystack_customer       the organisation as a Paystack customer
--   paystack_authorization  a saved card (a reusable authorisation), one of them the default
--   webhook_event           every Paystack event received, once (event + data id): a platform table, no tenant

CREATE TABLE payment (
    id                uuid PRIMARY KEY,
    organisation_id   uuid NOT NULL REFERENCES organisation (id),
    invoice_id        uuid NOT NULL,
    -- how it came: the organisation's checkout, a renewal link (no sign-in), a charge on a saved card, a bank transfer
    source            text NOT NULL CHECK (source IN ('CHECKOUT', 'LINK', 'RECURRING', 'BANK_TRANSFER')),
    -- how it was paid: known once it succeeds or fails (Paystack's channel)
    method            text CHECK (method IS NULL OR method IN ('PAYSTACK_CARD', 'PAYSTACK_MOBILE_MONEY', 'BANK_TRANSFER')),
    status            text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    amount            numeric(12, 2) NOT NULL CHECK (amount > 0),
    currency          text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    -- Paystack's own transaction id, or the bank transfer's reference
    provider_reference text CHECK (provider_reference IS NULL OR length(provider_reference) <= 100),
    authorization_url text CHECK (authorization_url IS NULL OR length(authorization_url) <= 500),
    channel           text CHECK (channel IS NULL OR length(channel) <= 40),
    card_brand        text CHECK (card_brand IS NULL OR length(card_brand) <= 40),
    card_last4        text CHECK (card_last4 IS NULL OR card_last4 ~ '^[0-9]{4}$'),
    mobile_network    text CHECK (mobile_network IS NULL OR length(mobile_network) <= 40),
    paid_at           timestamptz,
    failure_reason    text CHECK (failure_reason IS NULL OR length(failure_reason) <= 500),
    recorded_by       text CHECK (recorded_by IS NULL OR length(recorded_by) <= 254),
    version           bigint NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    created_by        text,
    updated_at        timestamptz,
    updated_by        text,
    deleted_at        timestamptz,
    CONSTRAINT uq_payment_org_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_payment_invoice FOREIGN KEY (organisation_id, invoice_id) REFERENCES invoice (organisation_id, id),
    CONSTRAINT ck_payment_paid CHECK ((status = 'SUCCEEDED') = (paid_at IS NOT NULL)),
    CONSTRAINT ck_payment_method CHECK (status <> 'SUCCEEDED' OR method IS NOT NULL),
    CONSTRAINT ck_payment_bank CHECK ((source = 'BANK_TRANSFER') = (method IS NOT DISTINCT FROM 'BANK_TRANSFER'))
);
CREATE INDEX ix_payment_invoice ON payment (organisation_id, invoice_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_payment_created ON payment (organisation_id, created_at) WHERE deleted_at IS NULL;

CREATE TABLE paystack_customer (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    customer_code   text NOT NULL CHECK (length(customer_code) BETWEEN 1 AND 60),
    email           text CHECK (email IS NULL OR length(email) <= 254),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_paystack_customer_org_id UNIQUE (organisation_id, id)
);
CREATE UNIQUE INDEX uq_paystack_customer_org ON paystack_customer (organisation_id) WHERE deleted_at IS NULL;

CREATE TABLE paystack_authorization (
    id                 uuid PRIMARY KEY,
    organisation_id    uuid NOT NULL REFERENCES organisation (id),
    customer_id        uuid NOT NULL,
    -- what Paystack charges again: never shown, never audited
    authorization_code text NOT NULL CHECK (length(authorization_code) BETWEEN 1 AND 100),
    -- the card's own fingerprint: the same card saved twice is one row
    signature          text CHECK (signature IS NULL OR length(signature) <= 100),
    channel            text NOT NULL DEFAULT 'card' CHECK (length(channel) <= 40),
    brand              text CHECK (brand IS NULL OR length(brand) <= 40),
    last4              text CHECK (last4 IS NULL OR last4 ~ '^[0-9]{4}$'),
    exp_month          integer CHECK (exp_month IS NULL OR exp_month BETWEEN 1 AND 12),
    exp_year           integer CHECK (exp_year IS NULL OR exp_year BETWEEN 2000 AND 2200),
    bank               text CHECK (bank IS NULL OR length(bank) <= 100),
    -- the Paystack customer's email the card was saved under: a charge must quote it
    email              text CHECK (email IS NULL OR length(email) <= 254),
    is_default         boolean NOT NULL DEFAULT false,
    version            bigint NOT NULL DEFAULT 0,
    created_at         timestamptz NOT NULL DEFAULT now(),
    created_by         text,
    updated_at         timestamptz,
    updated_by         text,
    deleted_at         timestamptz,
    CONSTRAINT uq_paystack_authorization_org_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_paystack_authorization_customer FOREIGN KEY (organisation_id, customer_id) REFERENCES paystack_customer (organisation_id, id)
);
CREATE UNIQUE INDEX uq_paystack_authorization_signature ON paystack_authorization (organisation_id, signature)
    WHERE signature IS NOT NULL AND deleted_at IS NULL;
CREATE UNIQUE INDEX uq_paystack_authorization_code ON paystack_authorization (organisation_id, authorization_code) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX uq_paystack_authorization_default ON paystack_authorization (organisation_id) WHERE is_default AND deleted_at IS NULL;

-- Every Paystack event, once: a replay answers 200 and does nothing. Platform-wide (the event arrives before any
-- organisation is known); what it was about is noted once found.
CREATE TABLE webhook_event (
    id              uuid PRIMARY KEY,
    provider        text NOT NULL DEFAULT 'PAYSTACK' CHECK (provider IN ('PAYSTACK')),
    event           text NOT NULL CHECK (length(event) BETWEEN 1 AND 80),
    data_id         text NOT NULL CHECK (length(data_id) BETWEEN 1 AND 100),
    reference       text CHECK (reference IS NULL OR length(reference) <= 100),
    organisation_id uuid,
    payment_id      uuid,
    -- what came of it: PAID, ALREADY_PAID, FAILED, SAVED, RECORDED, IGNORED, UNKNOWN_REFERENCE, MISMATCH, ERROR
    outcome         text CHECK (outcome IS NULL OR length(outcome) <= 40),
    received_at     timestamptz NOT NULL DEFAULT now(),
    processed_at    timestamptz,
    CONSTRAINT uq_webhook_event UNIQUE (provider, event, data_id)
);
CREATE INDEX ix_webhook_event_received ON webhook_event (received_at);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['payment', 'paystack_customer', 'paystack_authorization']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

-- The webhook's lookup (as V69): the organisation of a payment, by its reference, before any organisation is bound.
CREATE POLICY definer_lookup ON payment FOR SELECT TO CURRENT_USER USING (true);

CREATE FUNCTION billing_payment_org(reference uuid) RETURNS uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT organisation_id FROM payment WHERE id = reference AND deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION billing_payment_org(uuid) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION billing_payment_org(uuid) TO asset_app;
        -- events are written once and noted; never deleted by the API
        REVOKE DELETE, TRUNCATE ON webhook_event FROM asset_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_platform') THEN
        -- the console's billing summary counts payments (failed ones, by method)
        GRANT SELECT ON payment TO asset_platform;
        EXECUTE 'CREATE POLICY platform_billing ON payment FOR SELECT TO asset_platform USING (true)';
    END IF;
END
$$;
