-- Label templates: an organisation's own label designs (layout, symbol, logo and which lines it prints). POST /labels
-- takes one by id, or uses the organisation's default; without any it prints the standard label.

CREATE TABLE label_template (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    name            text NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 60),
    layout          text NOT NULL CHECK (layout IN ('A4_3X8', 'A4_2X7', 'THERMAL_50X25', 'THERMAL_62X29')),
    symbol          text NOT NULL CHECK (symbol IN ('QR', 'CODE128')),
    -- the organisation's logo in the label's top corner (none printed while the organisation has no logo)
    show_logo       boolean NOT NULL DEFAULT false,
    -- the text lines, top to bottom (LabelLines): ORGANISATION, NAME, CODE (always one), BRANCH_CATEGORY, BRANCH,
    -- CATEGORY, LOCATION, TAG_CODE, SECTOR or field:<key>
    lines           text[] NOT NULL CHECK (cardinality(lines) BETWEEN 1 AND 4),
    is_default      boolean NOT NULL DEFAULT false,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_label_template_org_id UNIQUE (organisation_id, id)
);
CREATE UNIQUE INDEX uq_label_template_name ON label_template (organisation_id, lower(btrim(name))) WHERE deleted_at IS NULL;
-- at most one default per organisation
CREATE UNIQUE INDEX uq_label_template_default ON label_template (organisation_id) WHERE is_default AND deleted_at IS NULL;

ALTER TABLE label_template ENABLE ROW LEVEL SECURITY;
ALTER TABLE label_template FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON label_template USING (organisation_id = app_current_org())
    WITH CHECK (organisation_id = app_current_org());

INSERT INTO permission (id, code, description) VALUES
    (gen_random_uuid(), 'LABEL_TEMPLATE_MANAGE', 'Create, change and remove label templates, and choose the default one');

INSERT INTO role_permission (id, role_code, permission_code)
SELECT gen_random_uuid(), r.role_code, r.permission_code
FROM (VALUES ('OWNER', 'LABEL_TEMPLATE_MANAGE'), ('ADMIN', 'LABEL_TEMPLATE_MANAGE'), ('ASSET_MANAGER', 'LABEL_TEMPLATE_MANAGE'))
    AS r (role_code, permission_code);
