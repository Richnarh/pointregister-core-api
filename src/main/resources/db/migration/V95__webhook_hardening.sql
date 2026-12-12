-- Webhooks hardening (spec "API keys and webhooks hardening", part A and B for webhooks):
-- receiver signals (410 turns an endpoint off with GONE; 24 hours of only client errors with CLIENT_ERRORS; 429/503 with
-- Retry-After defers a delivery without using a try), a per-endpoint cap on deliveries sent at once, bulk resend of
-- failed deliveries (a new delivery keeps the event id), imported assets optional per endpoint, where an event came
-- from, and an increasing sequence on every event.

ALTER TABLE webhook_endpoint
    ADD COLUMN max_concurrency         integer NOT NULL DEFAULT 4 CHECK (max_concurrency BETWEEN 1 AND 10),
    -- existing endpoints keep receiving asset.created for imported assets; new ones choose (the service defaults to false)
    ADD COLUMN include_imported_assets boolean NOT NULL DEFAULT true,
    -- since when every answer has been 400, 401, 403, 404, 405, 413 or 422; 24 hours of it turns the endpoint off
    ADD COLUMN client_errors_since     timestamptz;

ALTER TABLE webhook_endpoint DROP CONSTRAINT IF EXISTS webhook_endpoint_disabled_reason_check;
ALTER TABLE webhook_endpoint ADD CONSTRAINT webhook_endpoint_disabled_reason_check
    CHECK (disabled_reason IS NULL OR disabled_reason IN ('MANUAL', 'FAILING', 'GONE', 'CLIENT_ERRORS'));

ALTER TABLE webhook_delivery
    -- times the receiver asked to wait (Retry-After) and was waited for: 5 at most
    ADD COLUMN deferrals     integer NOT NULL DEFAULT 0 CHECK (deferrals >= 0),
    -- the failed delivery a bulk resend sent again, with the same event id
    ADD COLUMN redelivery_of uuid;

-- one delivery per event and endpoint, except the resends of failed ones
ALTER TABLE webhook_delivery DROP CONSTRAINT uq_webhook_delivery_event;
CREATE UNIQUE INDEX uq_webhook_delivery_event ON webhook_delivery (endpoint_id, event_id) WHERE redelivery_of IS NULL;
-- a failed delivery is sent again at most once by a bulk resend, even when two resends run at the same time
CREATE UNIQUE INDEX uq_webhook_delivery_redelivery ON webhook_delivery (redelivery_of) WHERE redelivery_of IS NOT NULL;
CREATE INDEX ix_webhook_delivery_failed ON webhook_delivery (endpoint_id, created_at) WHERE status = 'FAILED';

-- every event's "sequence": one sequence for all organisations, so it increases within each (with gaps) and no change
-- waits on another organisation's or its own counter row
CREATE SEQUENCE webhook_event_seq;

ALTER TABLE webhook_outbox
    -- where the change came from: IMPORT, API (an API key), APP (a signed-in person), MOBILE (a device); null: the system
    ADD COLUMN source   text CHECK (source IS NULL OR source IN ('IMPORT', 'API', 'APP', 'MOBILE')),
    ADD COLUMN sequence bigint NOT NULL DEFAULT nextval('webhook_event_seq');

-- The worker's gauges: deliveries waiting for endpoints that are on, across organisations, and the most overdue one.
-- Counts only, no ids: read with no organisation bound (the definer_lookup policies of V92).
CREATE FUNCTION webhook_pending_stats() RETURNS TABLE (pending bigint, oldest_due timestamptz)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT count(*), min(d.next_attempt_at) FILTER (WHERE d.next_attempt_at <= now())
FROM webhook_delivery d JOIN webhook_endpoint e ON e.id = d.endpoint_id
WHERE d.status = 'PENDING' AND e.deleted_at IS NULL AND e.status = 'ACTIVE'
$$;
REVOKE ALL ON FUNCTION webhook_pending_stats() FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION webhook_pending_stats() TO asset_app;
        GRANT USAGE, SELECT ON SEQUENCE webhook_event_seq TO asset_app;
    END IF;
END
$$;
