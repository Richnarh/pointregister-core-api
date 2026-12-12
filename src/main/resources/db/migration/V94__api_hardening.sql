-- API keys hardening and the developer docs (spec "API keys and webhooks hardening, plus developer docs page": A6, B4,
-- B6, C4; the webhook parts come in their own migration):
--
--   plan_tier               api_key_limit, webhook_endpoint_limit, api_rate_limit: what an organisation on the tier may
--                           have (0: none). An organisation gets the best of its sectors' tiers in use
--   api_key_orgs_with_work  the daily key job's organisations: key log rows before the cutoff, or a key expiring
--                           between expired_since and the horizon to remind its owners of (the job passes its own clock)
--   notification_type       API_KEY_EXPIRING (14 and 3 days before), API_KEY_EXPIRED
--   developer_share_link    a link that shows the developer docs, read only, to someone outside the organisation until
--                           it expires (1 to 30 days) or is revoked; only the SHA-256 of its token is kept
--   developer_share_link_lookup  the link by its token's hash, before any organisation is bound (ids and dates only)

-- ---- plan gating (B6): the proposed allowance, changed in the platform console's tiers
ALTER TABLE plan_tier
    ADD COLUMN api_key_limit          integer NOT NULL DEFAULT 0 CHECK (api_key_limit BETWEEN 0 AND 1000),
    ADD COLUMN webhook_endpoint_limit integer NOT NULL DEFAULT 0 CHECK (webhook_endpoint_limit BETWEEN 0 AND 1000),
    ADD COLUMN api_rate_limit         integer NOT NULL DEFAULT 0 CHECK (api_rate_limit BETWEEN 0 AND 600);

UPDATE plan_tier SET api_key_limit = 2, webhook_endpoint_limit = 2, api_rate_limit = 120, updated_at = now(), updated_by = 'V94'
WHERE code = 'GROWTH';
UPDATE plan_tier SET api_key_limit = 20, webhook_endpoint_limit = 20, api_rate_limit = 600, updated_at = now(), updated_by = 'V94'
WHERE code = 'ENTERPRISE';

-- ---- the daily key job (A6, B4)
-- The function reads the key log and counts as the owner (V69): it needs their read-only policies too.
CREATE POLICY definer_lookup ON api_key_usage FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON api_key_request FOR SELECT TO CURRENT_USER USING (true);

CREATE FUNCTION api_key_orgs_with_work(cutoff timestamptz, expired_since timestamptz, horizon timestamptz) RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT organisation_id FROM api_key_request WHERE created_at < cutoff
UNION
SELECT organisation_id FROM api_key_usage WHERE minute < cutoff
UNION
SELECT organisation_id FROM api_key
WHERE status = 'ACTIVE' AND deleted_at IS NULL AND expires_at > expired_since AND expires_at <= horizon
$$;
REVOKE ALL ON FUNCTION api_key_orgs_with_work(timestamptz, timestamptz, timestamptz) FROM PUBLIC;

INSERT INTO notification_type (key, grp, urgency, default_channels, mandatory, digestible, description) VALUES
    ('API_KEY_EXPIRING', 'SYSTEM', 'HIGH', '{IN_APP,EMAIL}', false, false, 'An API key expires in 14 days, and again 3 days before'),
    ('API_KEY_EXPIRED', 'SYSTEM', 'HIGH', '{IN_APP,EMAIL}', false, false, 'An API key has expired: calls made with it are refused');

-- ---- share links for outside developers (C4)
CREATE TABLE developer_share_link (
    id               uuid PRIMARY KEY,
    organisation_id  uuid NOT NULL REFERENCES organisation (id),
    label            text NOT NULL CHECK (length(btrim(label)) BETWEEN 1 AND 80),
    token_hash       text NOT NULL UNIQUE,
    expires_at       timestamptz NOT NULL,
    revoked_at       timestamptz,
    revoked_by       text,
    last_opened_at   timestamptz,
    open_count       integer NOT NULL DEFAULT 0,
    version          bigint NOT NULL DEFAULT 0,
    created_at       timestamptz NOT NULL DEFAULT now(),
    created_by       text,
    updated_at       timestamptz,
    updated_by       text,
    deleted_at       timestamptz
);
CREATE INDEX ix_developer_share_link_org ON developer_share_link (organisation_id, created_at) WHERE deleted_at IS NULL;

ALTER TABLE developer_share_link ENABLE ROW LEVEL SECURITY;
ALTER TABLE developer_share_link FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON developer_share_link USING (organisation_id = app_current_org())
    WITH CHECK (organisation_id = app_current_org());
CREATE POLICY definer_lookup ON developer_share_link FOR SELECT TO CURRENT_USER USING (true);

CREATE FUNCTION developer_share_link_lookup(hash text)
    RETURNS TABLE (id uuid, organisation_id uuid, expires_at timestamptz, revoked_at timestamptz)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT l.id, l.organisation_id, l.expires_at, l.revoked_at FROM developer_share_link l
WHERE l.token_hash = hash AND l.deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION developer_share_link_lookup(text) FROM PUBLIC;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION api_key_orgs_with_work(timestamptz, timestamptz, timestamptz) TO asset_app;
        GRANT EXECUTE ON FUNCTION developer_share_link_lookup(text) TO asset_app;
    END IF;
END
$$;
