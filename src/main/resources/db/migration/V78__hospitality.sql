-- Phase 9, the Hospitality pack's own features:
--
--   htl_room          a guest room: a ROOM location with its room number and type, its beds, and how often it is
--                     checked (ROOM_CHECKLISTS; the checks themselves are inspections of the location, kind ROOM)
--   htl_damage        damage a guest did in a room, and its charge to the guest: open, charged to the bill, paid or
--                     waived; on an item of the room, with the item's damage report (GUEST_DAMAGE)
--   htl_stock_entry   the linen's count: a count, linen discarded, bought or damaged by a guest; each sets the lot's
--                     quantity, kept against its par level (PAR_STOCK)

CREATE TABLE htl_room (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    location_id     uuid NOT NULL,
    room_number     text NOT NULL CHECK (length(btrim(room_number)) BETWEEN 1 AND 20),
    room_type       text NOT NULL DEFAULT 'STANDARD' CHECK (room_type IN ('STANDARD', 'DELUXE', 'SUITE', 'EXECUTIVE', 'FAMILY')),
    beds            integer NOT NULL DEFAULT 1 CHECK (beds BETWEEN 1 AND 10),
    checklist_days  integer NOT NULL DEFAULT 7 CHECK (checklist_days BETWEEN 1 AND 90),
    note            text CHECK (note IS NULL OR length(note) <= 1000),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT uq_htl_room_org_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_htl_room_location FOREIGN KEY (organisation_id, location_id) REFERENCES location (organisation_id, id)
);
CREATE UNIQUE INDEX uq_htl_room_location ON htl_room (organisation_id, location_id) WHERE deleted_at IS NULL;

CREATE TABLE htl_damage (
    id                uuid PRIMARY KEY,
    organisation_id   uuid NOT NULL REFERENCES organisation (id),
    number            text NOT NULL,
    room_id           uuid NOT NULL,
    asset_id          uuid,
    damage_report_id  uuid,
    quantity          integer CHECK (quantity IS NULL OR quantity BETWEEN 1 AND 1000),
    guest_name        text NOT NULL CHECK (length(btrim(guest_name)) BETWEEN 1 AND 160),
    stay_reference    text CHECK (stay_reference IS NULL OR length(stay_reference) <= 60),
    found_on          date NOT NULL,
    description       text NOT NULL CHECK (length(btrim(description)) BETWEEN 1 AND 1000),
    amount            numeric(14, 2) NOT NULL CHECK (amount >= 0),
    currency          text NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status            text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CHARGED', 'PAID', 'WAIVED')),
    charged_on        date,
    paid_on           date,
    receipt_reference text CHECK (receipt_reference IS NULL OR length(receipt_reference) <= 60),
    waived_reason     text CHECK (waived_reason IS NULL OR length(waived_reason) <= 500),
    note              text CHECK (note IS NULL OR length(note) <= 1000),
    version           bigint NOT NULL DEFAULT 0,
    created_at        timestamptz NOT NULL DEFAULT now(),
    created_by        text,
    updated_at        timestamptz,
    updated_by        text,
    deleted_at        timestamptz,
    CONSTRAINT uq_htl_damage_org_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_htl_damage_number UNIQUE (organisation_id, number),
    CONSTRAINT fk_htl_damage_room FOREIGN KEY (organisation_id, room_id) REFERENCES htl_room (organisation_id, id),
    CONSTRAINT fk_htl_damage_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_htl_damage_report FOREIGN KEY (organisation_id, damage_report_id) REFERENCES damage_report (organisation_id, id)
);
CREATE INDEX ix_htl_damage_room ON htl_damage (organisation_id, room_id) WHERE deleted_at IS NULL;

CREATE TABLE htl_stock_entry (
    id              uuid PRIMARY KEY,
    organisation_id uuid NOT NULL REFERENCES organisation (id),
    asset_id        uuid NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('COUNT', 'DISCARD', 'PURCHASE', 'DAMAGED')),
    entry_on        date NOT NULL,
    quantity_before integer NOT NULL CHECK (quantity_before >= 0),
    quantity_after  integer NOT NULL CHECK (quantity_after >= 0),
    damage_id       uuid,
    note            text CHECK (note IS NULL OR length(note) <= 500),
    version         bigint NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    created_by      text,
    updated_at      timestamptz,
    updated_by      text,
    deleted_at      timestamptz,
    CONSTRAINT fk_htl_stock_asset FOREIGN KEY (organisation_id, asset_id) REFERENCES asset (organisation_id, id),
    CONSTRAINT fk_htl_stock_damage FOREIGN KEY (organisation_id, damage_id) REFERENCES htl_damage (organisation_id, id)
);
CREATE INDEX ix_htl_stock_asset ON htl_stock_entry (organisation_id, asset_id, entry_on) WHERE deleted_at IS NULL;

DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['htl_room', 'htl_damage', 'htl_stock_entry']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (organisation_id = app_current_org()) '
                       'WITH CHECK (organisation_id = app_current_org())', t);
    END LOOP;
END
$$;
