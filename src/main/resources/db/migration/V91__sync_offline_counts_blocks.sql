-- Offline counting and the Phase 9 blocks on the phone: these tables join the change feed of V42 (the same columns,
-- triggers and index), so a device downloads a stock-take's places and lines, checklists, open inspections, customer
-- sites with their placements and biological groups, then only what changed. No new table and no RLS change.
-- stocktake_variance holds the stock-take's lines: the feed (and its tombstones) call them stocktake_line.

DO $$
DECLARE
    t text;
    entity text;
BEGIN
    FOREACH t IN ARRAY ARRAY['stocktake_scope', 'stocktake_variance', 'inspection_template', 'inspection', 'customer_site',
                             'site_placement', 'bio_group']
    LOOP
        entity := CASE WHEN t = 'stocktake_variance' THEN 'stocktake_line' ELSE t END;
        -- the volatile defaults number the rows already there (the table is rewritten once)
        EXECUTE format('ALTER TABLE %I ADD COLUMN change_seq bigint NOT NULL DEFAULT nextval(''sync_change_seq'')', t);
        EXECUTE format('ALTER TABLE %I ADD COLUMN change_txid bigint NOT NULL DEFAULT txid_current()', t);
        EXECUTE format('CREATE TRIGGER sync_mark_change BEFORE INSERT OR UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION sync_mark_change()', t);
        EXECUTE format('CREATE INDEX %I ON %I (organisation_id, change_txid, change_seq)', 'ix_' || t || '_sync_feed', t);
        EXECUTE format('CREATE TRIGGER sync_mark_delete AFTER DELETE ON %I FOR EACH ROW EXECUTE FUNCTION sync_mark_delete(%L)', t, entity);
    END LOOP;
END
$$;
