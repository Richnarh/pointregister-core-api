-- "Changed since" lists (?updatedSince= on GET /assets, /movements, /work-orders, /stocktakes): rows are filtered and
-- ordered by (coalesce(updated_at, created_at), id) within the organisation, and the next page starts after the last
-- (time, id). updated_at is null on rows written by native SQL that never set it, hence the coalesce; the expression
-- must match the queries' (SyncCursor.sqlTime / jpqlTime) for the planner to use these indexes.
-- No CONCURRENTLY: Flyway runs each migration in a transaction.

CREATE INDEX ix_asset_sync ON asset (organisation_id, (coalesce(updated_at, created_at)), id);
CREATE INDEX ix_movement_sync ON movement (organisation_id, (coalesce(updated_at, created_at)), id);
CREATE INDEX ix_work_order_sync ON work_order (organisation_id, (coalesce(updated_at, created_at)), id);
CREATE INDEX ix_stocktake_sync ON stocktake (organisation_id, (coalesce(updated_at, created_at)), id);
