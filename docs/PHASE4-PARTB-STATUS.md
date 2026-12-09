# Phase 4 Part B status: the mobile sync API

Spec: [Technical Spec — Phase 4](https://claude.ai/artifact/1k93NMpzRmwmWPHsUS6g2N), "Part B — Mobile sync API". Part A
(transfers between organisations) is built by other sessions and tracked separately.

**Done** means built and covered by unit tests. Integration tests are neither written nor run, by instruction; the
fake-device suite comes after Phase 4. **Partial** says what is missing; **Not started** is still to build.

Module `sync` (devices, change feed, push, conflicts); migration `V42__mobile_sync.sql`. Web screens are not part
of this work (the owner UI was not asked to build them yet).

## Goal and done when

| Requirement | Status |
|---|---|
| A device registers, downloads its first sync (branches, locations, categories, fields, assets in branch reach and sector), then only changes | Done (API); proved by the fake-device suite later |
| 50 offline registrations with block codes, photos after; no duplicates or clashing codes, even when the push is sent twice | Done (API): idempotency keys, block codes checked against the registry, `EVIDENCE_ATTACH`; at most 200 actions per push |
| An asset edited on the web and on the device at once shows on the conflict review | Done (API: `/sync/conflicts`); the screen is UI work |
| An admin revokes a lost device and its next request is refused | Done for requests with `X-Device-Id` (see limits) |

## Data model (V42)

- Done: `device` (+ `synced_scope`: the branches and sectors last synced, to spot a change of reach).
- Done: `device_code_block` (+ `prefix`, `suffix`, `width`: the device renders the same codes as the server).
- Done: `sync_conflict` (+ `resolved_value`).
- Done: `change_seq` on every syncable table, from one sequence (`sync_change_seq`), set by a trigger on insert and
  update (a soft delete is an update). Added: `change_txid` (the writing transaction). The feed reads in
  `(change_txid, change_seq)` order and only rows of transactions older than the oldest still running
  (`pg_snapshot_xmin`), so a slow transaction holding a lower number is never skipped. Hard deletes write
  `sync_tombstone`.
- Added: `device_sync_item` (what each device holds: a delete is sent only for a row the device had, so nothing out of
  reach is ever named) and `sync_action` (each pushed action by its idempotency key).
- Added: `asset_event.asset_version` (the asset's version after each event), to tell which fields changed on the server
  since an offline edit's `baseVersion`.
- Done: RLS on all six new tables; they are in `RowLevelSecurityTest`'s list. Its seed rows for them are still to add
  with the integration pass (an organisation B device, block, held item, action, conflict and tombstone).
- Syncable tables: organisation (code, name, settings), `asset_code_setting`, `organisation_sector`, `code_pattern`,
  `evidence_rule`, `branch`, `location`, `asset_category`, `field_definition`, `category_field`, `asset`, `media`
  (without its storage key; files of an asset, its events or a movement), open `movement` carrying an asset of the
  device's sectors and its items of those sectors, and stock-takes being counted (added: a device needs them to scan).
  Files, movement items and transfer items arrive and leave with their asset, movement or transfer.
- Done (V45): open transfers (`org_transfer`, `org_transfer_item`, accepted or in transit) for the member's branches
  and sectors. Two-sided: each side's device sees its own part. The sender: its branch, the movement, its own asset
  per item. The receiver: its branch, the shared snapshot and its own mapping, never the sender's asset id. The other
  organisation shows by the name and code stored on the transfer.

## Endpoints

| Endpoint | Status |
|---|---|
| `POST /devices` | Done. Body `{ name, platform: ANDROID \| IOS, appVersion }`; Idempotency-Key opt-in |
| `GET /devices` | Done. Own devices; every member's with `DEVICE_MANAGE` (new permission: Owner, Admin). `?membershipId=&includeRevoked=` |
| `DELETE /devices/{id}` | Done. Own, or any with `DEVICE_MANAGE`; 404 otherwise. Closes its open code blocks; audit `DEVICE_REVOKED` |
| `POST /devices/{id}/code-blocks` | Done, **changed body**: `{ categoryId, branchId, size }` (default 50, at most 500, 20 open blocks). The server works out the scope key and counter from the category's pattern, so a device can never reserve from a counter it does not render. The answer carries `scopeKey`, `counterName`, `prefix`, `suffix`, `width`, `rangeFrom`, `rangeTo`, `expiresAt` (30 days) |
| `POST /devices/{id}/code-blocks/{blockId}/return` | Done. `{ usedUpTo }`; when nothing else drew on the counter since, the unused numbers go back to it |
| `GET /sync/changes?since=&limit=` | Done. `{ changes: [{ entity, op, id, version, data }], cursor, hasMore, reset }`; data in camelCase; limit default 500, at most 1000 |
| `POST /sync/push` | Done. One result per action: `applied`, `duplicate`, `conflict` (with `conflictIds`) or `rejected` (with `errorCode`) |
| `GET /sync/conflicts`, `POST /sync/conflicts/{id}/resolve` | Done. List follows the switchers (`branchId`, `sector`) and reach; also `GET /sync/conflicts/{id}`. Resolve `{ version, resolution: KEEP_SERVER \| KEEP_DEVICE \| MERGE, value }` |
| Added: `GET /sync/held` | Done. Actions rejected with `CODE_IN_USE` and held for review, with what the device sent: own devices'; every member's with `DEVICE_MANAGE` and reach over every branch and sector |

## Push actions

| Action | Status |
|---|---|
| `ASSET_CREATE` | Done. `entityId` = the asset's UUID v7; `data` = the web's create fields, plus `codeBlockId` for a block code |
| `ASSET_UPDATE` | Done. `baseVersion` required; `data` = the web's edit fields (`attributes` key by key, `clear`) |
| `EVIDENCE_ATTACH` | Done. `data { mediaId, eventId \| eventType, lock }`; `eventType` picks the asset's latest event of that type |
| `STOCKTAKE_SCAN` | Done. `entityId` = the stock-take; `data { code \| assetId, locationId, method }`. Added (V91): a usable gps gives the asset found its position (source SCAN); the stock-take's places and lines are in the feed |
| `INSPECTION_START`, `INSPECTION_ANSWERS`, `INSPECTION_COMPLETE`, `SITE_AUDIT`, `BIOLOGICAL_COUNT` | Done (V91). See `PHASE9-SHARED-BLOCKS.md` |
| `MOVEMENT_DISPATCH_SCAN`, `MOVEMENT_RECEIVE_SCAN` | Done. `entityId` = the movement; `data` = the web's dispatch / receipt, at the movement's current version; gps fills latitude and longitude |
| `CONDITION_REPORT` | Done. `data { condition, status, note }`, or `{ damage: { ...the web's damage report } }` |
| `TRANSFER_DISPATCH_SCAN` | Done. `entityId` = the transfer; `data` = the web's dispatch (`items: [{ itemId \| code, condition, note }]`, carrier, waybill ...), at the transfer's current version; gps fills latitude and longitude. Part A's `TransferHandoverService.dispatch` |
| `TRANSFER_RECEIVE_SCAN` | Done. `entityId` = the transfer; `data { items: [{ itemId \| code, outcome: RECEIVED \| SHORT \| REFUSED, condition, note }] }`, in batches; the last line completes the transfer. The receipt runs in transactions of its own (`TransferHandoverService.receive`), so the key is claimed first as pending and the result recorded after. The same key sent while its receipt runs answers `ACTION_IN_PROGRESS` (try again); a try cut short is checked against the transfer (every line already holding its outcome, or the transfer complete: `duplicate`; otherwise it runs again) |

Each action carries `idempotencyKey` (8 to 128 characters), `entityId`, `baseVersion`, `data`, `occurredAt`, `gps`.

## Rules

- Done: same rules as the web: every action goes through the web's application services, after the web's permission
  for it (`ASSET_CREATE`, `ASSET_EDIT`, `STOCKTAKE_COUNT`/`MANAGE`, `MOVEMENT_DISPATCH`, `MOVEMENT_RECEIVE`,
  `CONDITION_REPORT`, `TRANSFER_DISPATCH`, `TRANSFER_RECEIVE`). Each action runs in its own transaction; one failing does not stop the others.
- Done: time. `occurredAt` is stored with the event as well as the server time: in the event's data
  (`device.occurredAt`, with the device, action key and gps; `DeviceContext`) and on `sync_action`. Only events of the
  device's own organisation record it: a transfer's completion also writes the other organisation's ledger. The event's own
  `occurred_at` stays the server time, because "as at" inventory replays events by it. More than 24 hours ahead:
  rejected `OCCURRED_AT_IN_FUTURE`.
- Done: conflicts. Creates and scans never conflict. An edit whose fields did not change on the server since
  `baseVersion` is applied; overlapping fields keep the server value and open a `sync_conflict` each (none when both
  sides hold the same value); the other fields of the edit are applied. The device's own earlier edits in the same push do not count as server
  changes. History from before V42 has no versions on
  its events: every field then counts as changed.
- Done (V45): the asset is flagged for review (`asset.sync_review`, `syncReview` on the asset and in the feed) while it
  has open conflicts; settling the last one clears it. Not an edit: no version, no event.
- Done: asset codes. A block code must render a number of one of the device's blocks (`CODE_BLOCK_INVALID`); every
  code is claimed in the registry. A clash is rejected `CODE_IN_USE` and held for review.
- Done: files. Records sync first; files upload through the Phase 2 tickets and link with `EVIDENCE_ATTACH`.
- Done: a revoked device gets 401 `DEVICE_REVOKED` (`DEVICE_UNKNOWN` for a device not the member's).
- Done (V43): revoking a device ends its sign-in session.
  - Access tokens name their session (`sid`, the refresh-token family): sign-in, refresh, the refresh retry,
    re-authentication and switching organisation all carry it; enrol-only and support tokens have none.
  - A device holds the session it registered on, one device per session. It moves to a new session only once its old
    one has ended (it signed in again), so a second sign-in naming the device cannot pull it away from revocation.
  - Revoking records the session in `revoked_session` (not a tenant table, like `refresh_token`: a session can move
    to another organisation) and revokes its refresh tokens. Any request with an access token of that session, in
    any organisation, answers 401 `DEVICE_REVOKED` at once, with or without `X-Device-Id`.
  - Switching organisation with a token that names its session continues that session (rotates its newest token),
    never starts a new one; an ended session answers 401 `SESSION_ENDED`.
  - Tokens issued before this change carry no `sid` and end at their expiry (15 minutes).
- Done (V45): `X-App-Version` below the minimum answers 426 `UPGRADE_REQUIRED` (sign-in included). The minimum is
  set in the platform console (`GET`/`PUT /platform/settings/mobile` `{ minAppVersion }`, in the platform audit log;
  table `platform_setting`, written only by the platform role) and applies within a minute; unset, the server setting
  `pointregister.mobile.min-app-version` (env `MOBILE_MIN_APP_VERSION`) applies.
- Done: the existing tokens apply, unchanged.
- Done: scope changes, by branch id (a branch moved into or out of the member's part of the tree counts). When the
  member's reach shrinks, the next `/sync/changes` sends deletes for what they lost
  (paged); when it grows, it answers `reset: true` with the start cursor and the device downloads again.

### Limits

- A device that signs in again moves to its new session on its next sync; revoked before that, it ends the old
  session only. The app syncs right after signing in.
- Every signed-in request now checks its session against `revoked_session` (one key lookup).
- A long transaction anywhere on the database holds the feed back (never loses rows) until it ends.
- Done (V45): a daily job clears tombstones older than 90 days (a device away longer gets `reset` and downloads
  again) and revoked sessions older than 31 days (every token of them has expired). A reset also clears the server's
  record of what the device holds.
- Done (V45): a hard delete outside a tenant transaction still writes its tombstone (a policy lets the trigger's
  owner insert it).
- `ASSET_CREATE` with the id of an asset out of reach answers `ASSET_EXISTS` (ids are UUID v7 made on the device).

## Web screens

- Not started (UI): Settings > Devices and Sync conflicts. The API above serves both.

## Tests

- Done: an independent review of the diff; its findings were fixed (sector filter on movements, branch moves,
  the device's own edits, reach on held actions, no audit row per sync page, event time) or are listed under limits.
- Done: a review of the V45 round; fixed: clearing the minimum version (platform role DELETE), a reset whose answer
  was lost is sent again until the device asks from the start, the review flag decided under the asset's row lock,
  per-side indexes for the transfer feed.
- Done: a review of the transfer scans; fixed: the receiver's device no longer recorded on the sender's events, a lost
  answer decided from the transfer's state (the completing batch included), the same key sent twice at once answers
  `ACTION_IN_PROGRESS`, the device time checked on every path.
- Done (unit): `DeviceSessionTest` (the `sid` claim, the device following its session, revoking ends it, the filter
  refuses a revoked session without the header, 426 for an old app), `SyncRulesTest` (cursors, app versions, device times, offline edits, scope changes, block codes) and
  `SyncPushServiceTest` (results per action and in order, duplicates, held codes, bad data). `ModuleBoundaryTest`
  knows the `sync` module.
- Not started (by instruction, after Phase 4): the fake-device integration suite (first sync then changes, a push
  sent twice, out-of-order and failed actions, code blocks, conflicts, a revoked device, an old app version, losing
  branch access, cross-tenant), the RLS seed rows above, and the 5,000-asset first-sync timing.
