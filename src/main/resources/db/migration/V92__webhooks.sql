-- Phase 11 batch 1: outgoing webhooks. An organisation registers endpoints (an https URL, the events it wants,
-- optionally only some branches or sectors); a change writes an event to webhook_outbox in its own transaction (so a
-- change that rolls back sends nothing); a worker fans each event out to the matching endpoints as deliveries and
-- POSTs them, signed with the endpoint's secret, retrying on a schedule; every try is logged in webhook_attempt.

CREATE TABLE webhook_endpoint (
    id                     uuid PRIMARY KEY,
    organisation_id        uuid NOT NULL REFERENCES organisation (id),
    url                    text NOT NULL CHECK (length(url) BETWEEN 10 AND 2000),
    description            text CHECK (description IS NULL OR length(description) <= 500),
    -- asset.created, asset.moved, asset.transferred, asset.disposed, work_order.closed
    events                 text[] NOT NULL CHECK (cardinality(events) BETWEEN 1 AND 20),
    -- only events of these branches (and those below them) / sectors; empty: all
    branch_ids             uuid[] NOT NULL DEFAULT '{}',
    sector_codes           text[] NOT NULL DEFAULT '{}',
    status                 text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISABLED')),
    -- MANUAL, or FAILING (failed for 3 days running)
    disabled_reason        text CHECK (disabled_reason IS NULL OR disabled_reason IN ('MANUAL', 'FAILING')),
    disabled_at            timestamptz,
    -- the signing secret, encrypted (SecretBox); after a rotation the previous one also signs for 24 hours
    secret_encrypted       bytea NOT NULL,
    previous_secret        bytea,
    previous_expires_at    timestamptz,
    -- since when every try has failed (cleared by a success); 3 days of it disables the endpoint
    failing_since          timestamptz,
    last_success_at        timestamptz,
    last_failure_at        timestamptz,
    version                bigint NOT NULL DEFAULT 0,
    created_at             timestamptz NOT NULL DEFAULT now(),
    created_by             text,
    updated_at             timestamptz,
    updated_by             text,
    deleted_at             timestamptz,
    CONSTRAINT uq_webhook_endpoint_org_id UNIQUE (organisation_id, id)
);
CREATE INDEX ix_webhook_endpoint_active ON webhook_endpoint (organisation_id) WHERE deleted_at IS NULL AND status = 'ACTIVE';

-- an event, written with the change that caused it; dispatched once it has been fanned out to the endpoints
CREATE TABLE webhook_outbox (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    event_type      text NOT NULL CHECK (event_type ~ '^[a-z_]+\.[a-z_]+$'),
    branch_id       uuid,
    sector_code     text,
    -- the body sent: {id, type, createdAt, organisationId, data}
    payload         jsonb NOT NULL,
    dispatched_at   timestamptz,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz
);
CREATE INDEX ix_webhook_outbox_pending ON webhook_outbox (organisation_id, created_at) WHERE dispatched_at IS NULL;

-- one event to one endpoint
CREATE TABLE webhook_delivery (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    endpoint_id      uuid NOT NULL,
    event_id         uuid NOT NULL,
    event_type       text NOT NULL,
    payload          jsonb NOT NULL,
    status           text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    -- tries made in the current run (a redelivery starts a new run); the retry schedule follows it
    attempts         integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at  timestamptz,
    last_status_code integer,
    last_error       text CHECK (last_error IS NULL OR length(last_error) <= 500),
    delivered_at     timestamptz,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT uq_webhook_delivery_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_webhook_delivery_event UNIQUE (endpoint_id, event_id),
    CONSTRAINT fk_webhook_delivery_endpoint FOREIGN KEY (organisation_id, endpoint_id) REFERENCES webhook_endpoint (organisation_id, id)
);
CREATE INDEX ix_webhook_delivery_due ON webhook_delivery (organisation_id, next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX ix_webhook_delivery_endpoint ON webhook_delivery (endpoint_id, created_at);

-- every try: kept 30 days
CREATE TABLE webhook_attempt (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    delivery_id      uuid NOT NULL,
    attempted_at     timestamptz NOT NULL,
    status_code      integer,
    duration_ms      integer NOT NULL DEFAULT 0,
    -- the first 2 KB of the response body
    response_body    text CHECK (response_body IS NULL OR length(response_body) <= 2048),
    -- why no answer came (refused address, timeout, connection)
    error            text CHECK (error IS NULL OR length(error) <= 500),
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz,
    CONSTRAINT fk_webhook_attempt_delivery FOREIGN KEY (organisation_id, delivery_id) REFERENCES webhook_delivery (organisation_id, id)
        ON DELETE CASCADE
);
CREATE INDEX ix_webhook_attempt_delivery ON webhook_attempt (delivery_id, attempted_at);
CREATE INDEX ix_webhook_attempt_created ON webhook_attempt (organisation_id, attempted_at);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['webhook_endpoint', 'webhook_outbox', 'webhook_delivery', 'webhook_attempt']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

-- The worker runs with no organisation bound: this lookup (as V69) names the organisations with an event to fan out,
-- a delivery due or old attempts to clear; each is then worked on with that organisation bound.
CREATE POLICY definer_lookup ON webhook_endpoint FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON webhook_outbox FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON webhook_delivery FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON webhook_attempt FOR SELECT TO CURRENT_USER USING (true);

CREATE FUNCTION webhook_orgs_with_work(cutoff timestamptz) RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT organisation_id FROM webhook_outbox WHERE dispatched_at IS NULL
UNION
SELECT d.organisation_id FROM webhook_delivery d JOIN webhook_endpoint e ON e.id = d.endpoint_id
WHERE d.status = 'PENDING' AND d.next_attempt_at <= now() AND e.deleted_at IS NULL
  AND (e.status = 'ACTIVE' OR d.event_type = 'webhook.test')
UNION
-- the hourly clean-up passes a cutoff; the other ticks pass null
SELECT organisation_id FROM webhook_attempt WHERE cutoff IS NOT NULL AND attempted_at < cutoff
UNION
SELECT organisation_id FROM webhook_delivery WHERE cutoff IS NOT NULL AND status <> 'PENDING' AND created_at < cutoff
$$;
REVOKE ALL ON FUNCTION webhook_orgs_with_work(timestamptz) FROM PUBLIC;

INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'WEBHOOK_MANAGE', 'Add, change, test and remove webhook endpoints, and see and resend their deliveries');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES ('OWNER', 'WEBHOOK_MANAGE'), ('ADMIN', 'WEBHOOK_MANAGE')) AS r (role_code, permission_code);

INSERT INTO notification_type (key, grp, urgency, default_channels, mandatory, digestible, description) VALUES
    ('WEBHOOK_DISABLED', 'SYSTEM', 'HIGH', '{IN_APP,EMAIL}', false, false, 'A webhook endpoint was turned off after failing for 3 days');

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION webhook_orgs_with_work(timestamptz) TO asset_app;
    END IF;
END
$$;
