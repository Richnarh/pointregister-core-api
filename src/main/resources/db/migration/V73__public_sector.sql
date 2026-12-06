-- Phase 9, the Public Sector pack's features: embossing checks (GV_PLATES: the number embossed or stencilled on an
-- asset, seen or not and matching the register or not) and the board of survey (BOARD_OF_SURVEY: a board convened to
-- inspect a branch's assets, a finding and a recommendation for each, approved, raising the disposals it recommends).
-- The PFM Act register (PFM_REGISTER), the GV vehicles and the Auditor-General's audit pack (AUDIT_PACK) read the
-- register and the books.
--
--   ps_embossing_check  one asset's embossed number checked on a day: what was seen and whether it matches
--   ps_board_survey     a board of survey: its number (BOS-yyyy-nnnnn), branch, chair and members, its state
--   ps_board_survey_item an asset before the board: its finding, the recommendation, the condition seen, the disposal
--                        raised for it on approval

CREATE TABLE ps_embossing_check (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    checked_on      date NOT NULL,
    number_seen     text CHECK (number_seen IS NULL OR length(number_seen) <= 40),
    result          text NOT NULL CHECK (result IN ('MATCH', 'MISMATCH', 'ILLEGIBLE', 'MISSING')),
    checked_by      text CHECK (checked_by IS NULL OR length(checked_by) <= 160),
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_ps_embossing_check_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_ps_embossing_check_asset ON ps_embossing_check (organisation_id, asset_id, checked_on DESC) WHERE deleted_at IS NULL;

CREATE TABLE ps_board_survey (
    id                        uuid PRIMARY KEY,
    organisation_id           uuid NOT NULL REFERENCES organisation (id),
    number                    text NOT NULL CHECK (number ~ '^BOS-[0-9]{4}-[0-9]{5,}$'),
    title                     text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    branch_id                 uuid NOT NULL,
    convened_on               date NOT NULL,
    chair                     text NOT NULL CHECK (length(btrim(chair)) BETWEEN 1 AND 160),
    members                   text[] NOT NULL DEFAULT '{}',
    status                    text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'SUBMITTED', 'APPROVED', 'CANCELLED')),
    summary                   text CHECK (summary IS NULL OR length(summary) <= 4000),
    submitted_at              timestamptz,
    approved_at               timestamptz,
    approved_by_membership_id uuid,
    version                   bigint NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    created_by                text,
    updated_at                timestamptz,
    updated_by                text,
    deleted_at                timestamptz,
    CONSTRAINT uq_ps_board_survey_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_ps_board_survey_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_ps_board_survey_branch FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)
);

CREATE TABLE ps_board_survey_item (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    survey_id       uuid NOT NULL,
    asset_id        uuid NOT NULL,
    finding         text CHECK (finding IN ('SERVICEABLE', 'REPAIRABLE', 'UNSERVICEABLE', 'OBSOLETE', 'MISSING')),
    recommendation  text CHECK (recommendation IN ('KEEP', 'REPAIR', 'DISPOSE_AUCTION', 'DISPOSE_SCRAP', 'TRANSFER', 'WRITE_OFF')),
    condition_seen  text CHECK (condition_seen IN ('NEW', 'GOOD', 'FAIR', 'POOR', 'BROKEN')),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    disposal_id     uuid,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_ps_board_survey_item_survey FOREIGN KEY (organisation_id, survey_id) REFERENCES ps_board_survey (organisation_id, id),
    CONSTRAINT fk_ps_board_survey_item_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE UNIQUE INDEX uq_ps_board_survey_item ON ps_board_survey_item (organisation_id, survey_id, asset_id) WHERE deleted_at IS NULL;
CREATE INDEX ix_ps_board_survey_item_asset ON ps_board_survey_item (organisation_id, asset_id) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['ps_embossing_check', 'ps_board_survey', 'ps_board_survey_item']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
