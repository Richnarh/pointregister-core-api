-- Privacy and legal (Data Protection Act, 2012 (Act 843)): the public legal documents and their versions, every
-- acceptance of them, a person's privacy settings and requests about their own account data, an organisation's
-- requests about the content it holds, personal data exports, and the platform's security incident records.
--
--   legal_document     global: terms, privacy, cookies, dpa; every version kept; published ones never change
--   legal_acceptance   who accepted which version, when, from where (for themselves, or for an organisation)
--   privacy_setting    one row a person: product-news consent (s.40)
--   account_request    a person's request about their account data (Point Register is the controller): platform staff answer
--   data_request       tenant: a request to an organisation about its register content (the organisation is the controller)
--   account_export     a person's own data, zipped, downloadable for 7 days
--   security_incident  platform only: breaches and suspected breaches (s.31), with every notice sent

-- ---- legal documents
CREATE TABLE legal_document (
    id                  uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    type                text NOT NULL CHECK (type IN ('TERMS', 'PRIVACY', 'COOKIES', 'DPA')),
    -- the effective date (2027-01-15), or a numbered draft before legal review (0.1-draft)
    version             text NOT NULL CHECK (version ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' OR version ~ '^[0-9]{1,3}\.[0-9]{1,3}-draft$'),
    effective_at        date NOT NULL,
    requires_acceptance boolean NOT NULL DEFAULT false,
    summary             text NOT NULL DEFAULT '' CHECK (length(summary) <= 2000),
    body_md             text NOT NULL CHECK (length(btrim(body_md)) BETWEEN 1 AND 200000),
    published_at        timestamptz,
    published_by        text,
    lock_version        bigint NOT NULL DEFAULT 0,
    created_at          timestamptz NOT NULL DEFAULT now(),
    created_by          text,
    updated_at          timestamptz,
    updated_by          text,
    CONSTRAINT uq_legal_document_version UNIQUE (type, version),
    CONSTRAINT ck_legal_document_published CHECK ((published_at IS NULL) = (published_by IS NULL))
);
CREATE INDEX ix_legal_document_current ON legal_document (type, effective_at DESC) WHERE published_at IS NOT NULL;

-- a published version is a legal record: it is never changed or removed (a correction is a new version)
CREATE FUNCTION legal_document_published_is_final() RETURNS trigger LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.published_at IS NOT NULL THEN
        RAISE EXCEPTION 'legal_document %/% is published and cannot change', OLD.type, OLD.version;
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;
CREATE TRIGGER tg_legal_document_final BEFORE UPDATE OR DELETE ON legal_document
    FOR EACH ROW EXECUTE FUNCTION legal_document_published_is_final();

-- ---- acceptances (append-only for the API)
CREATE TABLE legal_acceptance (
    id              uuid PRIMARY KEY,
    user_id         uuid NOT NULL REFERENCES app_user (id),
    -- set when an owner accepted for the organisation (terms, dpa); null when the person accepted for themselves
    organisation_id uuid REFERENCES organisation (id),
    type            text NOT NULL,
    version         text NOT NULL,
    accepted_at     timestamptz NOT NULL DEFAULT now(),
    ip              text,
    user_agent      text CHECK (user_agent IS NULL OR length(user_agent) <= 512),
    channel         text NOT NULL CHECK (channel IN ('WEB', 'MOBILE', 'API')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT fk_legal_acceptance_document FOREIGN KEY (type, version) REFERENCES legal_document (type, version)
);
CREATE INDEX ix_legal_acceptance_user ON legal_acceptance (user_id, type);
CREATE INDEX ix_legal_acceptance_org ON legal_acceptance (organisation_id, type) WHERE organisation_id IS NOT NULL;

ALTER TABLE legal_acceptance ENABLE ROW LEVEL SECURITY;
ALTER TABLE legal_acceptance FORCE ROW LEVEL SECURITY;
-- a person reads their own; an organisation reads the acceptances made for it (did an owner accept the terms?)
CREATE POLICY legal_acceptance_read ON legal_acceptance FOR SELECT
    USING (user_id = app_current_user() OR organisation_id = app_current_org());
-- a person records only their own, and for an organisation only the one they are signed in to
CREATE POLICY legal_acceptance_write ON legal_acceptance FOR INSERT
    WITH CHECK (user_id = app_current_user() AND (organisation_id IS NULL OR organisation_id = app_current_org()));
-- the retention purge (legal_acceptance_purge) runs as the owner: it reads and deletes rows of erased accounts only
CREATE POLICY definer_lookup ON legal_acceptance FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY definer_purge ON legal_acceptance FOR DELETE TO CURRENT_USER USING (true);

-- ---- a person's privacy settings and account-data requests (global, like app_user: reached by the token's person)
ALTER TABLE app_user ADD COLUMN erased_at timestamptz;

CREATE TABLE privacy_setting (
    id                       uuid PRIMARY KEY,
    user_id                  uuid NOT NULL UNIQUE REFERENCES app_user (id),
    marketing_consent        boolean NOT NULL DEFAULT false,
    marketing_consent_at     timestamptz,
    marketing_consent_source text CHECK (marketing_consent_source IN ('SIGNUP', 'INVITATION', 'SETTINGS', 'REQUEST')),
    version                  bigint NOT NULL DEFAULT 0,
    created_at               timestamptz NOT NULL DEFAULT now(),
    created_by               text,
    updated_at               timestamptz,
    updated_by               text,
    deleted_at               timestamptz
);

CREATE TABLE account_request (
    id              uuid PRIMARY KEY,
    user_id         uuid NOT NULL REFERENCES app_user (id),
    -- who asked, as they were when they asked (the platform console cannot read app_user)
    requester_email citext NOT NULL,
    requester_name  text,
    type            text NOT NULL CHECK (type IN ('ACCESS', 'CORRECTION', 'DELETION', 'OBJECTION', 'MARKETING_OPT_OUT')),
    details         text CHECK (details IS NULL OR length(details) <= 4000),
    status          text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'DONE', 'REFUSED')),
    due_at          timestamptz NOT NULL,
    handled_by      text,
    closed_at       timestamptz,
    outcome         text CHECK (outcome IS NULL OR length(outcome) <= 4000),
    -- when the privacy mailbox was reminded (set by the daily job, once each, whichever instance runs it first)
    reminded_7_at   timestamptz,
    reminded_2_at   timestamptz,
    reminded_late_at timestamptz,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT ck_account_request_closed CHECK ((status IN ('DONE', 'REFUSED')) = (closed_at IS NOT NULL))
);
CREATE INDEX ix_account_request_user ON account_request (user_id, created_at DESC);
CREATE INDEX ix_account_request_open ON account_request (due_at) WHERE status IN ('OPEN', 'IN_PROGRESS');

CREATE TABLE account_export (
    id          uuid PRIMARY KEY,
    user_id     uuid NOT NULL REFERENCES app_user (id),
    status      text NOT NULL CHECK (status IN ('READY', 'EXPIRED', 'FAILED')),
    -- kept under the organisation the person asked from (Uploads.store); never an incoming/ key
    storage_key text CHECK (storage_key IS NULL OR storage_key ~ '^org/[0-9a-f-]{36}/account-exports/[^/]+$'),
    size_bytes  bigint CHECK (size_bytes IS NULL OR size_bytes >= 0),
    expires_at  timestamptz NOT NULL,
    version     bigint NOT NULL DEFAULT 0,
    created_at  timestamptz NOT NULL DEFAULT now(),
    created_by  text,
    updated_at  timestamptz,
    updated_by  text,
    deleted_at  timestamptz
);
CREATE INDEX ix_account_export_user ON account_export (user_id, created_at DESC);
CREATE INDEX ix_account_export_expiry ON account_export (expires_at) WHERE status = 'READY';

-- ---- an organisation's data requests (tenant)
CREATE TABLE data_request (
    id                      uuid PRIMARY KEY,
    organisation_id         uuid NOT NULL REFERENCES organisation (id),
    requester_name          text NOT NULL CHECK (length(btrim(requester_name)) BETWEEN 1 AND 160),
    requester_contact       text CHECK (requester_contact IS NULL OR length(requester_contact) <= 254),
    -- the member the request is about, when it is one of them (a custodian)
    requester_membership_id uuid REFERENCES membership (id),
    type                    text NOT NULL CHECK (type IN ('ACCESS', 'CORRECTION', 'DELETION', 'OBJECTION')),
    details                 text CHECK (details IS NULL OR length(details) <= 4000),
    -- DIRECT: the organisation received it; POINT_REGISTER: sent on by Point Register staff
    source                  text NOT NULL DEFAULT 'DIRECT' CHECK (source IN ('DIRECT', 'POINT_REGISTER')),
    status                  text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'DONE', 'REFUSED')),
    received_at             timestamptz NOT NULL,
    due_at                  timestamptz NOT NULL,
    assigned_membership_id  uuid REFERENCES membership (id),
    closed_at               timestamptz,
    outcome                 text CHECK (outcome IS NULL OR length(outcome) <= 4000),
    version                 bigint NOT NULL DEFAULT 0,
    created_at              timestamptz NOT NULL DEFAULT now(),
    created_by              text,
    updated_at              timestamptz,
    updated_by              text,
    deleted_at              timestamptz,
    CONSTRAINT ck_data_request_closed CHECK ((status IN ('DONE', 'REFUSED')) = (closed_at IS NOT NULL))
);
CREATE INDEX ix_data_request_org ON data_request (organisation_id, status, due_at);
CREATE INDEX ix_data_request_closed ON data_request (closed_at) WHERE closed_at IS NOT NULL;

ALTER TABLE data_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE data_request FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON data_request USING (organisation_id = app_current_org())
    WITH CHECK (organisation_id = app_current_org());
CREATE POLICY definer_lookup ON data_request FOR SELECT TO CURRENT_USER USING (true);

-- ---- security incidents (platform only)
CREATE TABLE security_incident (
    id              uuid PRIMARY KEY,
    title           text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    found_at        timestamptz NOT NULL,
    -- when it was confirmed as a breach: the 48-hour clock for telling the organisations starts here
    confirmed_at    timestamptz,
    description     text NOT NULL CHECK (length(description) BETWEEN 1 AND 20000),
    data_affected   text CHECK (data_affected IS NULL OR length(data_affected) <= 4000),
    affected_orgs   uuid[] NOT NULL DEFAULT '{}',
    people_affected integer CHECK (people_affected IS NULL OR people_affected >= 0),
    status          text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CONTAINED', 'CLOSED')),
    actions         text CHECK (actions IS NULL OR length(actions) <= 20000),
    dpc_notified_at timestamptz,
    closed_at       timestamptz,
    lock_version    bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    CONSTRAINT ck_security_incident_closed CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL))
);

CREATE TABLE security_incident_notice (
    id              uuid PRIMARY KEY,
    incident_id     uuid NOT NULL REFERENCES security_incident (id),
    audience        text NOT NULL CHECK (audience IN ('DPC', 'CUSTOMER', 'INDIVIDUAL')),
    organisation_id uuid,
    recipient       text CHECK (recipient IS NULL OR length(recipient) <= 254),
    subject         text NOT NULL CHECK (length(subject) BETWEEN 1 AND 200),
    body            text NOT NULL CHECK (length(body) BETWEEN 1 AND 20000),
    sent_at         timestamptz NOT NULL DEFAULT now(),
    sent_by         text NOT NULL
);
CREATE INDEX ix_security_incident_notice ON security_incident_notice (incident_id, sent_at);

-- ---- lookups for the daily jobs and the platform console (owner, before any organisation is bound)

-- organisations with data requests to remind of (due within 7 days, or overdue) or to purge (closed before cutoff)
CREATE FUNCTION data_request_orgs_with_work(horizon timestamptz, cutoff timestamptz) RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT organisation_id FROM data_request WHERE status IN ('OPEN', 'IN_PROGRESS') AND due_at <= horizon AND deleted_at IS NULL
UNION
SELECT organisation_id FROM data_request WHERE closed_at < cutoff
$$;
REVOKE ALL ON FUNCTION data_request_orgs_with_work(timestamptz, timestamptz) FROM PUBLIC;

-- the platform dashboard's overdue organisation requests: no requester details, only that one is late
CREATE FUNCTION data_requests_overdue() RETURNS TABLE (id uuid, organisation_id uuid, organisation_name text, type text,
                                                       status text, received_at timestamptz, due_at timestamptz)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$
SELECT r.id, r.organisation_id, o.name, r.type, r.status, r.received_at, r.due_at
FROM data_request r JOIN organisation o ON o.id = r.organisation_id
WHERE r.status IN ('OPEN', 'IN_PROGRESS') AND r.due_at < now() AND r.deleted_at IS NULL
ORDER BY r.due_at
$$;
REVOKE ALL ON FUNCTION data_requests_overdue() FROM PUBLIC;

-- the active organisations, for telling owners of a coming change to the terms or the dpa
CREATE FUNCTION legal_notice_orgs() RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, pg_temp AS
$$ SELECT id FROM organisation WHERE status = 'ACTIVE' $$;
REVOKE ALL ON FUNCTION legal_notice_orgs() FROM PUBLIC;

-- acceptances of accounts erased before cutoff (kept for the account's life plus 6 years)
CREATE FUNCTION legal_acceptance_purge(cutoff timestamptz) RETURNS integer
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, pg_temp AS
$$
DECLARE
    n integer;
BEGIN
    DELETE FROM legal_acceptance a USING app_user u
    WHERE a.user_id = u.id AND u.erased_at IS NOT NULL AND u.erased_at < cutoff;
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN n;
END
$$;
REVOKE ALL ON FUNCTION legal_acceptance_purge(timestamptz) FROM PUBLIC;

-- An erased account's email, in the created_by / updated_by columns of the bound organisation's records, becomes the
-- alias ("former-member:<id>"). Runs as the caller (asset_app), so row-level security keeps it to the organisation
-- bound. Tables the caller may not change (the append-only audit log, the asset ledger) are left as they are: each
-- table is its own subtransaction, and one that refuses is skipped.
CREATE FUNCTION deidentify_actor(actor text, alias text) RETURNS integer
    LANGUAGE plpgsql SECURITY INVOKER SET search_path = public, pg_temp AS
$$
DECLARE
    t     record;
    n     integer;
    total integer := 0;
BEGIN
    IF actor IS NULL OR btrim(actor) = '' OR app_current_org() IS NULL THEN
        RETURN 0;
    END IF;
    FOR t IN
        SELECT c.table_name, c.column_name
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.column_name IN ('created_by', 'updated_by') AND c.table_name <> 'audit_log'
          AND EXISTS (SELECT 1 FROM information_schema.columns o
                      WHERE o.table_schema = 'public' AND o.table_name = c.table_name AND o.column_name = 'organisation_id')
          AND has_table_privilege(current_user, format('public.%I', c.table_name), 'UPDATE')
        ORDER BY c.table_name, c.column_name
    LOOP
        BEGIN
            EXECUTE format('UPDATE %I SET %I = $2 WHERE %I = $1 AND organisation_id = app_current_org()',
                           t.table_name, t.column_name, t.column_name)
                USING actor, alias;
            GET DIAGNOSTICS n = ROW_COUNT;
            total := total + n;
        EXCEPTION WHEN OTHERS THEN
            -- an immutable table (a ledger trigger): its rows keep the email, as a record the organisation may need
            NULL;
        END;
    END LOOP;
    RETURN total;
END
$$;
REVOKE ALL ON FUNCTION deidentify_actor(text, text) FROM PUBLIC;

-- ---- notifications and the new permission
INSERT INTO notification_type (key, grp, urgency, default_channels, mandatory, digestible, description) VALUES
    ('DATA_REQUEST_DUE', 'REMINDERS', 'HIGH', '{IN_APP,EMAIL}', true, false,
     'A data request is due in 7 days, and again 2 days before (the law gives 40 days, 21 for an objection)'),
    ('DATA_REQUEST_OVERDUE', 'REMINDERS', 'CRITICAL', '{IN_APP,EMAIL}', true, false, 'A data request is past its due date'),
    ('LEGAL_DOCUMENT_CHANGING', 'SYSTEM', 'NORMAL', '{IN_APP,EMAIL}', true, false,
     'The terms of service or the data processing agreement change soon, and must be accepted again'),
    ('SECURITY_INCIDENT', 'SECURITY', 'CRITICAL', '{IN_APP,EMAIL}', true, false,
     'Point Register tells the organisation about a security incident that affects its data');

INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'DATA_REQUEST_MANAGE', 'Log, assign and close data requests about the organisation''s records');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES ('OWNER', 'DATA_REQUEST_MANAGE'), ('ADMIN', 'DATA_REQUEST_MANAGE')) AS r (role_code, permission_code);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        -- legal documents: read only (the platform console publishes them)
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON legal_document FROM asset_app;
        GRANT SELECT ON legal_document TO asset_app;
        -- acceptances: append-only (the retention purge runs as the owner)
        REVOKE UPDATE, DELETE, TRUNCATE ON legal_acceptance FROM asset_app;
        GRANT SELECT, INSERT ON legal_acceptance TO asset_app;
        -- incidents are the platform's own records
        REVOKE ALL ON security_incident, security_incident_notice FROM asset_app;
        GRANT EXECUTE ON FUNCTION data_request_orgs_with_work(timestamptz, timestamptz), legal_notice_orgs(),
            legal_acceptance_purge(timestamptz), deidentify_actor(text, text) TO asset_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_platform') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON legal_document TO asset_platform;
        GRANT SELECT, INSERT, UPDATE ON security_incident TO asset_platform;
        GRANT SELECT, INSERT ON security_incident_notice TO asset_platform;
        -- staff answer requests about account data: they read them and record the outcome, nothing else
        GRANT SELECT ON account_request TO asset_platform;
        GRANT UPDATE (status, handled_by, closed_at, outcome, version, updated_at, updated_by) ON account_request TO asset_platform;
        GRANT EXECUTE ON FUNCTION data_requests_overdue() TO asset_platform;
    END IF;
END
$$;
