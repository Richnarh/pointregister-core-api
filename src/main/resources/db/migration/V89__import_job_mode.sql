-- Updating existing assets from a sheet: an import job is CREATE (each row registers a new asset, as before) or
-- UPDATE (each row changes an existing asset, found by its code, through the asset form's own edit).

ALTER TABLE import_job
    ADD COLUMN mode text NOT NULL DEFAULT 'CREATE' CHECK (mode IN ('CREATE', 'UPDATE'));
