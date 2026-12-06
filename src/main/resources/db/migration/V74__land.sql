-- Phase 9, the Land pack's features. The parcels are assets of the pack's Parcels category; their boundary, tenure,
-- lease, ground rent, rates and court dates are fields of the template, and the tracked ones (lease end, ground rent,
-- rates, next court date) are reminded by the tracked-date reminders. These tables hold what a field cannot:
--
--   land_document     a parcel's document (indenture, title, site plan, search report, court order, receipt) with its file
--   land_payment      ground rent or property rates paid for a year; paying moves the parcel's due date on a year
--   land_hearing      a court hearing of a parcel's suit, its outcome and the date it was adjourned to; the parcel's next
--                     court date follows the hearings still to come
--   land_patrol       a visit to a parcel: pillars, signboard, what was seen, with its photos
--   land_encroachment an encroachment found (a structure, farming, sand winning, a fence), its encroacher, the actions
--                     taken (warning, police, court) and whether it is resolved; the parcel shows it while one is open

CREATE TABLE land_document (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    doc_type        text NOT NULL CHECK (doc_type IN ('INDENTURE', 'LAND_TITLE', 'SITE_PLAN', 'SEARCH_REPORT', 'COURT_ORDER', 'LEASE_AGREEMENT',
                                                      'GROUND_RENT_RECEIPT', 'RATES_RECEIPT', 'VALUATION', 'SURVEY', 'OTHER')),
    title           text NOT NULL CHECK (length(btrim(title)) BETWEEN 1 AND 200),
    reference       text CHECK (reference IS NULL OR length(reference) <= 100),
    issued_on       date,
    expires_on      date,
    media_id        uuid NOT NULL,
    notes           text CHECK (notes IS NULL OR length(notes) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT ck_land_document_dates CHECK (expires_on IS NULL OR issued_on IS NULL OR expires_on >= issued_on),
    CONSTRAINT fk_land_document_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_land_document_asset ON land_document (organisation_id, asset_id) WHERE deleted_at IS NULL;

CREATE TABLE land_payment (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('GROUND_RENT', 'PROPERTY_RATE')),
    period_year     integer NOT NULL CHECK (period_year BETWEEN 1900 AND 2200),
    amount          numeric(14, 2) NOT NULL CHECK (amount > 0),
    currency        text NOT NULL DEFAULT 'GHS' CHECK (currency ~ '^[A-Z]{3}$'),
    paid_on         date NOT NULL,
    paid_to         text CHECK (paid_to IS NULL OR length(paid_to) <= 160),
    reference       text CHECK (reference IS NULL OR length(reference) <= 100),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_land_payment_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
-- one payment of a kind for a parcel's year
CREATE UNIQUE INDEX uq_land_payment ON land_payment (organisation_id, asset_id, kind, period_year) WHERE deleted_at IS NULL;

CREATE TABLE land_hearing (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    suit_number     text CHECK (suit_number IS NULL OR length(suit_number) <= 60),
    court           text NOT NULL CHECK (length(btrim(court)) BETWEEN 1 AND 160),
    hearing_on      date NOT NULL,
    purpose         text CHECK (purpose IS NULL OR length(purpose) <= 200),
    lawyer          text CHECK (lawyer IS NULL OR length(lawyer) <= 160),
    outcome         text CHECK (outcome IS NULL OR length(outcome) <= 2000),
    adjourned_to    date,
    status          text NOT NULL DEFAULT 'SCHEDULED' CHECK (status IN ('SCHEDULED', 'HEARD', 'ADJOURNED', 'JUDGMENT', 'STRUCK_OUT', 'SETTLED')),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_land_hearing_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_land_hearing_date ON land_hearing (organisation_id, hearing_on) WHERE deleted_at IS NULL;

CREATE TABLE land_patrol (
    id                 uuid PRIMARY KEY,
    organisation_id    uuid NOT NULL REFERENCES organisation (id),
    asset_id           uuid NOT NULL,
    visited_on         date NOT NULL,
    visited_by         text CHECK (visited_by IS NULL OR length(visited_by) <= 160),
    pillars_intact     boolean,
    signboard_standing boolean,
    encroachment_found boolean NOT NULL DEFAULT false,
    note               text CHECK (note IS NULL OR length(note) <= 2000),
    latitude           numeric(9, 6) CHECK (latitude BETWEEN -90 AND 90),
    longitude          numeric(9, 6) CHECK (longitude BETWEEN -180 AND 180),
    version            bigint NOT NULL DEFAULT 0,
    created_at         timestamptz NOT NULL DEFAULT now(),
    created_by         text,
    updated_at         timestamptz,
    updated_by         text,
    deleted_at         timestamptz,
    CONSTRAINT fk_land_patrol_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_land_patrol_asset ON land_patrol (organisation_id, asset_id, visited_on DESC) WHERE deleted_at IS NULL;

CREATE TABLE land_encroachment (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    patrol_id       uuid,
    found_on        date NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('STRUCTURE', 'FARMING', 'SAND_WINNING', 'FENCE', 'DUMPING', 'OTHER')),
    description     text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 1000),
    encroacher      text CHECK (encroacher IS NULL OR length(encroacher) <= 160),
    -- [{"on": "2026-11-02", "action": "WARNING_LETTER", "note": "..."}]
    actions         jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(actions) = 'array'),
    status          text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    resolved_on     date,
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT ck_land_encroachment_resolved CHECK ((status = 'RESOLVED') = (resolved_on IS NOT NULL)),
    CONSTRAINT fk_land_encroachment_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_land_encroachment_asset ON land_encroachment (organisation_id, asset_id) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['land_document', 'land_payment', 'land_hearing', 'land_patrol', 'land_encroachment']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;

-- a document's file and a patrol's photos are their own media targets
DO $$
DECLARE
    def text;
BEGIN
    SELECT pg_get_constraintdef(c.oid) INTO def FROM pg_constraint c
    WHERE c.conrelid = 'media'::regclass AND c.conname = 'media_target_type_check';
    IF def IS NOT NULL AND position('''land_document''' IN def) = 0 THEN
        EXECUTE 'ALTER TABLE media DROP CONSTRAINT media_target_type_check';
        EXECUTE 'ALTER TABLE media ADD CONSTRAINT media_target_type_check '
                || replace(def, 'ARRAY[', 'ARRAY[''land_document''::text, ''land_patrol''::text, ');
    END IF;
END
$$;
