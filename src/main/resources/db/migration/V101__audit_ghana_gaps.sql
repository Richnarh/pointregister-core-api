-- The asset audit features against Ghana's rules (docs/AUDIT-GHANA-GAPS.md, 2026-12-15).
--   Stock-take: the condition seen at a count, codes found that are not on the register (taken on charge or not),
--     and whether the count was closed by the person who reconciled its write-offs (nobody else could).
--   Board of survey (Stores Regulations 1984): the technical member and the one member from the department surveyed;
--     each asset's cause (fair wear and tear or another) and the estimated market value.
--   Disposals (Act 663 s.84, PFM Act s.52): tender, a reserve price, the auctioneer and the witnesses of a destruction.
--   Depreciation: the full-year convention (a full year in the year of acquisition, none in the year of disposal).
--   GRA capital allowances: the share of business use, the cost cap only for non-commercial vehicles, the days of the
--     basis period, repairs above the limit added to the pool, the small and the emptied pool allowed in full.

-- ---- stock-take
ALTER TABLE stocktake ADD COLUMN self_closed boolean NOT NULL DEFAULT false;
ALTER TABLE stocktake_scan ADD COLUMN condition text CHECK (condition IN ('NEW', 'GOOD', 'FAIR', 'POOR', 'BROKEN'));
ALTER TABLE stocktake_variance ADD COLUMN condition_seen text CHECK (condition_seen IN ('NEW', 'GOOD', 'FAIR', 'POOR', 'BROKEN'));

-- a code scanned that matched no asset: taken on charge (the asset registered since) or left with a reason
CREATE TABLE stocktake_extra (
    id                        uuid PRIMARY KEY,
    organisation_id           uuid NOT NULL REFERENCES organisation (id),
    stocktake_id              uuid NOT NULL,
    code                      text NOT NULL CHECK (length(btrim(code)) BETWEEN 1 AND 200),
    resolution                text NOT NULL CHECK (resolution IN ('TAKEN_ON_CHARGE', 'IGNORE')),
    asset_id                  uuid,
    note                      text CHECK (note IS NULL OR length(note) <= 1000),
    resolved_by_membership_id uuid,
    resolved_at               timestamptz NOT NULL DEFAULT now(),
    version                   bigint NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    created_by                text,
    updated_at                timestamptz,
    updated_by                text,
    deleted_at                timestamptz,
    CONSTRAINT uq_stocktake_extra UNIQUE (stocktake_id, code),
    CONSTRAINT ck_stocktake_extra_asset CHECK ((resolution = 'TAKEN_ON_CHARGE') = (asset_id IS NOT NULL)),
    CONSTRAINT fk_stocktake_extra_stocktake FOREIGN KEY (organisation_id, stocktake_id) REFERENCES stocktake (organisation_id, id),
    CONSTRAINT fk_stocktake_extra_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);

-- ---- board of survey
ALTER TABLE ps_board_survey ADD COLUMN technical_member text CHECK (technical_member IS NULL OR length(technical_member) <= 160);
ALTER TABLE ps_board_survey ADD COLUMN department_member text CHECK (department_member IS NULL OR length(department_member) <= 160);
ALTER TABLE ps_board_survey_item ADD COLUMN cause text
    CHECK (cause IN ('FAIR_WEAR_AND_TEAR', 'ACCIDENT', 'THEFT_OR_LOSS', 'NEGLIGENCE', 'OBSOLESCENCE', 'OTHER'));
ALTER TABLE ps_board_survey_item ADD COLUMN estimated_value numeric(16, 2) CHECK (estimated_value >= 0);

-- ---- disposals
ALTER TABLE disposal DROP CONSTRAINT disposal_method_check;
ALTER TABLE disposal ADD CONSTRAINT disposal_method_check
    CHECK (method IN ('SALE', 'AUCTION', 'TENDER', 'SCRAP', 'DONATION', 'TRADE_IN', 'WRITE_OFF', 'DESTROYED', 'TRANSFER'));
ALTER TABLE disposal ADD COLUMN reserve_price numeric(16, 2) CHECK (reserve_price >= 0);
ALTER TABLE disposal ADD COLUMN auctioneer text CHECK (auctioneer IS NULL OR length(auctioneer) <= 200);
ALTER TABLE disposal ADD COLUMN witnesses text[] NOT NULL DEFAULT '{}' CHECK (cardinality(witnesses) <= 10);

-- ---- depreciation
ALTER TABLE finance_settings DROP CONSTRAINT finance_settings_convention_check;
ALTER TABLE finance_settings ADD CONSTRAINT finance_settings_convention_check
    CHECK (convention IN ('MID_MONTH', 'FULL_MONTH', 'DAILY', 'FULL_YEAR'));

-- ---- GRA capital allowances
ALTER TABLE asset_book ADD COLUMN business_use_percent numeric(5, 2) NOT NULL DEFAULT 100
    CHECK (business_use_percent > 0 AND business_use_percent <= 100);
-- the cost cap of class 2 applies to these only (cars not used commercially), not to trucks, buses or plant
-- books already there keep the cap they had (every class 2 book was capped); new books are not capped until marked
ALTER TABLE asset_book ADD COLUMN non_commercial_vehicle boolean NOT NULL DEFAULT true;
ALTER TABLE asset_book ALTER COLUMN non_commercial_vehicle SET DEFAULT false;

ALTER TABLE tax_pool_year ADD COLUMN basis_days integer CHECK (basis_days BETWEEN 1 AND 731);
ALTER TABLE tax_pool_year ADD COLUMN repairs numeric(16, 2) NOT NULL DEFAULT 0 CHECK (repairs >= 0);
ALTER TABLE tax_pool_year ADD COLUMN repairs_added numeric(16, 2) NOT NULL DEFAULT 0 CHECK (repairs_added >= 0);
ALTER TABLE tax_pool_year ADD COLUMN allowance_note text CHECK (allowance_note IN ('SMALL_POOL', 'POOL_EMPTIED'));

-- the amounts of the Third Schedule besides the rates (global, versioned like gra_class_rate: a change in the law is
-- a new row). Secondary sources: a tax adviser confirms them.
CREATE TABLE gra_rule (
    id          uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    code        text NOT NULL CHECK (code IN ('REPAIRS_LIMIT_PERCENT', 'SMALL_POOL_LIMIT')),
    description text NOT NULL,
    amount      numeric(16, 2) NOT NULL CHECK (amount >= 0),
    valid_from  date NOT NULL,
    valid_to    date,
    CONSTRAINT ck_gra_rule_period CHECK (valid_to IS NULL OR valid_to >= valid_from)
);
INSERT INTO gra_rule (code, description, amount, valid_from) VALUES
    ('REPAIRS_LIMIT_PERCENT', 'Repairs and improvements deductible up to this % of the pool''s written-down value; the excess joins the pool', 5,
     '2016-01-01'),
    ('SMALL_POOL_LIMIT', 'A pool whose written-down value is below this amount (GHS) is allowed in full', 500, '2016-01-01');

DO $$
BEGIN
    ALTER TABLE stocktake_extra ENABLE ROW LEVEL SECURITY;
    ALTER TABLE stocktake_extra FORCE ROW LEVEL SECURITY;
    CREATE POLICY tenant_isolation ON stocktake_extra USING (organisation_id = app_current_org())
        WITH CHECK (organisation_id = app_current_org());
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'asset_app') THEN
        REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON gra_rule FROM asset_app;
        GRANT SELECT ON gra_rule TO asset_app;
    END IF;
END
$$;

-- ---- the person an asset is assigned to, on the register (CAGD: staff ID and position)
ALTER TABLE membership ADD COLUMN staff_number text CHECK (staff_number IS NULL OR length(staff_number) <= 40);
ALTER TABLE membership ADD COLUMN job_title text CHECK (job_title IS NULL OR length(job_title) <= 120);
