-- Phase 9, the Rental and Events pack's own features, on top of the shared bookings block (V63: a booking hires out
-- whole assets, a lot of 200 chairs being one asset with its quantity):
--
--   rnt_return        a return inspection of a checked-out booking: what came back, when and who checked it; it gives
--                     the returned assets back on the booking (RETURN_INSPECTION)
--   rnt_return_line   each asset's count on its return: pieces out, back, damaged and missing, and its condition
--   rnt_charge        a charge to the hirer: damaged or missing pieces, late return, cleaning or other; open, invoiced,
--                     taken from the deposit, paid or waived (DAMAGE_CHARGES)

CREATE TABLE rnt_return (
    id                      uuid PRIMARY KEY,
    organisation_id         uuid NOT NULL REFERENCES organisation (id),
    number                  text NOT NULL,
    booking_id              uuid NOT NULL,
    returned_at             timestamptz NOT NULL,
    inspector_membership_id uuid,
    days_late               integer NOT NULL DEFAULT 0 CHECK (days_late >= 0),
    pieces_out              integer NOT NULL DEFAULT 0 CHECK (pieces_out >= 0),
    pieces_back             integer NOT NULL DEFAULT 0 CHECK (pieces_back >= 0),
    pieces_damaged          integer NOT NULL DEFAULT 0 CHECK (pieces_damaged >= 0),
    pieces_missing          integer NOT NULL DEFAULT 0 CHECK (pieces_missing >= 0),
    note                    text CHECK (note IS NULL OR length(note) <= 1000),
    version                 bigint NOT NULL DEFAULT 0,
    created_at              timestamptz NOT NULL DEFAULT now(),
    created_by              text,
    updated_at              timestamptz,
    updated_by              text,
    deleted_at              timestamptz,
    CONSTRAINT uq_rnt_return_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_rnt_return_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_rnt_return_booking FOREIGN KEY (organisation_id, booking_id) REFERENCES booking (organisation_id, id)
);
CREATE INDEX ix_rnt_return_booking ON rnt_return (organisation_id, booking_id);
CREATE INDEX ix_rnt_return_at ON rnt_return (organisation_id, returned_at) WHERE deleted_at IS NULL;

CREATE TABLE rnt_return_line (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    return_id       uuid NOT NULL,
    asset_id        uuid NOT NULL,
    quantity_out    integer NOT NULL CHECK (quantity_out >= 1),
    returned        integer NOT NULL CHECK (returned >= 0),
    damaged         integer NOT NULL DEFAULT 0 CHECK (damaged >= 0),
    missing         integer NOT NULL DEFAULT 0 CHECK (missing >= 0),
    condition       text CHECK (condition IS NULL OR condition IN ('GOOD', 'FAIR', 'POOR', 'BROKEN')),
    inspection_id   uuid,
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_rnt_return_line UNIQUE (organisation_id, return_id, asset_id),
    CONSTRAINT ck_rnt_return_line_count CHECK (returned + missing = quantity_out AND damaged <= returned),
    CONSTRAINT fk_rnt_return_line_return FOREIGN KEY (organisation_id, return_id) REFERENCES rnt_return (organisation_id, id),
    CONSTRAINT fk_rnt_return_line_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);

CREATE TABLE rnt_charge (
    id                uuid PRIMARY KEY,
    organisation_id   uuid NOT NULL REFERENCES organisation (id),
    number            text NOT NULL,
    booking_id        uuid NOT NULL,
    return_id         uuid,
    asset_id          uuid,
    kind              text NOT NULL CHECK (kind IN ('DAMAGED', 'MISSING', 'LATE_RETURN', 'CLEANING', 'OTHER')),
    quantity          integer NOT NULL DEFAULT 1 CHECK (quantity BETWEEN 1 AND 100000),
    unit_amount       numeric(14, 2) NOT NULL CHECK (unit_amount >= 0),
    amount            numeric(14, 2) NOT NULL CHECK (amount >= 0),
    currency          text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    description       text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 500),
    status            text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'INVOICED', 'DEDUCTED', 'PAID', 'WAIVED')),
    invoiced_on       date,
    settled_on        date,
    receipt_reference text CHECK (receipt_reference IS NULL OR length(receipt_reference) <= 60),
    waived_reason     text CHECK (waived_reason IS NULL OR length(waived_reason) <= 500),
    note              text CHECK (note IS NULL OR length(note) <= 1000),
    version           bigint NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    created_by        text,
    updated_at        timestamptz,
    updated_by        text,
    deleted_at        timestamptz,
    CONSTRAINT uq_rnt_charge_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_rnt_charge_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_rnt_charge_booking FOREIGN KEY (organisation_id, booking_id) REFERENCES booking (organisation_id, id),
    CONSTRAINT fk_rnt_charge_return FOREIGN KEY (organisation_id, return_id) REFERENCES rnt_return (organisation_id, id),
    CONSTRAINT fk_rnt_charge_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id)
);
CREATE INDEX ix_rnt_charge_booking ON rnt_charge (organisation_id, booking_id);
CREATE INDEX ix_rnt_charge_status ON rnt_charge (organisation_id, status, created_at) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['rnt_return', 'rnt_return_line', 'rnt_charge']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
