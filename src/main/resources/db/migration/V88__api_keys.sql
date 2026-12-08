-- Phase 11 public API: API keys. A key works on the same /api/v1 routes as the app. It acts as a service member (an
-- app_user and a membership marked service), so roles, branch and sector reach, row-level security and the audit log
-- apply unchanged; its scopes narrow it further.
--
--   api_key          the key: its prefix (shown) and the SHA-256 of the whole key (the key itself is never kept), its
--                    scopes, rate limit, optional expiry and IP allow-list, and the service membership it acts as
--   api_key_usage    requests and errors per key and minute: the rate limit's counter, daily usage and last use
--   api_key_request  one row per request made with a key (route, status, duration, address), kept 90 days

-- service users never sign in (no password, status DISABLED); service memberships are left out of member lists,
-- pickers, notification recipients, search and the member export
ALTER TABLE app_user ADD COLUMN service boolean NOT NULL DEFAULT false;
ALTER TABLE membership ADD COLUMN service boolean NOT NULL DEFAULT false;

CREATE TABLE api_key (
    id                  uuid PRIMARY KEY,
    organisation_id     uuid NOT NULL REFERENCES organisation (id),
    membership_id       uuid NOT NULL,
    name                text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 80),
    description         text CHECK (description IS NULL OR length(description) <= 500),
    -- the 8 characters after pr_live_: how a request finds its key, and how people tell keys apart
    prefix              text NOT NULL UNIQUE CHECK (prefix ~ '^[A-Za-z0-9]{8}$'),
    key_hash            text NOT NULL CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    -- after a rotation the old secret may keep working for a grace period
    previous_hash       text CHECK (previous_hash IS NULL OR previous_hash ~ '^[0-9a-f]{64}$'),
    previous_expires_at timestamptz,
    status              text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED')),
    -- area:read or area:write (ApiScopes)
    scopes              text[] NOT NULL CHECK (cardinality(scopes) BETWEEN 1 AND 20),
    rate_limit          integer NOT NULL DEFAULT 120 CHECK (rate_limit BETWEEN 1 AND 600),
    -- CIDR ranges; empty: any address
    allowed_ips         text[] NOT NULL DEFAULT '{}' CHECK (cardinality(allowed_ips) <= 50),
    expires_at          timestamptz,
    last_used_at        timestamptz,
    revoked_at          timestamptz,
    revoked_by          text CHECK (revoked_by IS NULL OR length(revoked_by) <= 254),
    version             bigint NOT NULL DEFAULT 0,
    created_at          timestamptz NOT NULL DEFAULT now(),
    created_by          text,
    updated_at          timestamptz,
    updated_by          text,
    deleted_at          timestamptz,
    CONSTRAINT uq_api_key_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_api_key_membership UNIQUE (membership_id),
    CONSTRAINT fk_api_key_membership FOREIGN KEY (organisation_id, membership_id) REFERENCES membership (organisation_id, id),
    CONSTRAINT ck_api_key_revoked CHECK ((status = 'REVOKED') = (revoked_at IS NOT NULL)),
    CONSTRAINT ck_api_key_previous CHECK ((previous_hash IS NULL) = (previous_expires_at IS NULL))
);
CREATE INDEX ix_api_key_org ON api_key (organisation_id, created_at) WHERE deleted_at IS NULL;

CREATE TABLE api_key_usage (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    api_key_id      uuid NOT NULL,
    minute          timestamptz NOT NULL,
    requests        integer NOT NULL DEFAULT 0 CHECK (requests >= 0),
    errors          integer NOT NULL DEFAULT 0 CHECK (errors >= 0),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_api_key_usage_minute UNIQUE (api_key_id, minute),
    CONSTRAINT fk_api_key_usage_key FOREIGN KEY (organisation_id, api_key_id) REFERENCES api_key (organisation_id, id)
);
CREATE INDEX ix_api_key_usage_org ON api_key_usage (organisation_id, minute);

CREATE TABLE api_key_request (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    api_key_id      uuid NOT NULL,
    method          text NOT NULL CHECK (length(method) BETWEEN 1 AND 10),
    -- the matched route (/assets/{id}); null when none matched (a 404, a refusal before the controller)
    route           text CHECK (route IS NULL OR length(route) <= 300),
    path            text NOT NULL CHECK (length(path) <= 500),
    status          integer NOT NULL CHECK (status BETWEEN 100 AND 599),
    duration_ms     integer NOT NULL CHECK (duration_ms >= 0),
    ip              text CHECK (ip IS NULL OR length(ip) <= 64),
    request_id      text CHECK (request_id IS NULL OR length(request_id) <= 100),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_api_key_request_key FOREIGN KEY (organisation_id, api_key_id) REFERENCES api_key (organisation_id, id)
);
CREATE INDEX ix_api_key_request_key ON api_key_request (organisation_id, api_key_id, created_at);
CREATE INDEX ix_api_key_request_created ON api_key_request (organisation_id, created_at);

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['api_key', 'api_key_usage', 'api_key_request']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

-- The key filter's lookup (as V69): the key by its prefix, before any organisation is bound, with the user and role of
-- its service membership. The filter compares the hash itself; MembershipGuard then checks the membership and the
-- organisation inside the tenant transaction.
CREATE POLICY definer_lookup ON api_key FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_lookup ON membership FOR SELECT TO CURRENT_USER USING (true);

CREATE FUNCTION api_key_lookup(key_prefix text)
    RETURNS TABLE (id uuid, organisation_id uuid, membership_id uuid, user_id uuid, role_code text, key_hash text,
                   previous_hash text, previous_expires_at timestamptz, status text, expires_at timestamptz,
                   scopes text[], rate_limit integer, allowed_ips text[])
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT k.id, k.organisation_id, k.membership_id, m.user_id, m.role_code, k.key_hash, k.previous_hash,
       k.previous_expires_at, k.status, k.expires_at, k.scopes, k.rate_limit, k.allowed_ips
FROM api_key k JOIN membership m ON m.id = k.membership_id
WHERE k.prefix = key_prefix AND k.deleted_at IS NULL
$$;
REVOKE ALL ON FUNCTION api_key_lookup(text) FROM PUBLIC;

INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'API_KEY_MANAGE', 'Create, change, rotate and revoke API keys, and see their usage');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES ('OWNER', 'API_KEY_MANAGE'), ('ADMIN', 'API_KEY_MANAGE')) AS r (role_code, permission_code);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        GRANT EXECUTE ON FUNCTION api_key_lookup(text) TO asset_app;
    END IF;
END
$$;
