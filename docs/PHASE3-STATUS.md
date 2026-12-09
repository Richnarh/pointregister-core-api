# Phase 3 status: custody, movements, stock-take and inventory

Spec: [Technical Spec — Phase 3](https://claude.ai/artifact/NAtR54mj8aEmEbpRTpXFrk). Phase 2 is in
[PHASE2-STATUS.md](PHASE2-STATUS.md).

**Done** means built and covered by unit tests (integration tests are neither written nor run, by instruction);
**Partial** says what is missing; **Not started** is still to build.

## Who builds what

| Area | Session |
|---|---|
| Foundation (below), custody, moves within a branch, condition and damage, exits and approvals, Phase 2 carry-overs, then stock-take | API session "Fixed register API implementation" |
| Movements (all types), third parties, gate pass and transfer note, movements summary, overdue alerts, receipt differences; re-claiming a BRANCH-scoped code on receipt | API session "Item 16 continuation" |
| Inventory and "as at", asset flow report, dashboard, reports and exports | whichever API session is free first |

## Foundation (V31)

- Done: two statuses for an asset that is away, `IN_TRANSIT` and `WITH_THIRD_PARTY`, set by movements only.
  - Allowed status moves are in `AssetRules.TRANSITIONS`; `DISPOSED` is final.
  - `DISPOSED` is set by the exit workflow only. The asset form may not set the three workflow statuses (400
    `STATUS_NOT_ALLOWED`), nor bring an asset that is away back (409 `ASSET_AWAY`). Any other move must be allowed
    (409 `STATUS_TRANSITION_NOT_ALLOWED`).
- Done: the ledger's event types are the `AssetEventType` enum; the database checks only their form, so a workflow
  adds its types without a migration.
- Done: `AssetLedger`, the one way other modules change an asset's place, holder, status or condition.
  - `apply(assetId, type, change, data)` locks the row, checks the transition, the branch, location and custodian,
    and appends the event (with `changes`) in the caller's transaction.
  - `record(...)` appends an event that changes nothing; `reachable(...)` and `find(...)` read an asset.
- Done: holds. A module that can hold assets (an open movement, a pending exit, an open stock-take) implements
  `AssetHold`; `AssetLedger.requireFree(ids, purpose, exceptKind, exceptRef)` answers 409 `ASSET_HELD` with the holds
  in `data`. The asset form's change of place or status is checked too.
- Done: approval rules and approvals (`approval` module).
  - A rule: subject (`MOVEMENT` or `EXIT`), kind (a movement or exit type, or any), minimum value, level 1 to 5, and an
    approver role (or any role with the subject's approve permission).
  - A request gets one step per level that applies. Of several rules on one level, the highest minimum decides,
    then a kind-specific rule. No rule applying means approved at once.
  - `ApprovalService.open / decide / cancel / state` for the workflows. Never your own request (409 `SELF_APPROVAL`);
    a step with a role is for that role or the Owner (403 `APPROVER_ROLE_REQUIRED`); a rejection needs a note and
    cancels the later steps.
  - `GET, POST /approval-rules`, `PATCH /approval-rules/{id}` (`APPROVAL_RULE_MANAGE`; reading also for approvers),
    `GET /approvals/waiting` (my inbox).
- Done: the Phase 3 permissions, seeded with their role grants: `CUSTODY_MANAGE`, `CONDITION_REPORT`,
  `MOVEMENT_VIEW`, `MOVEMENT_CREATE`, `MOVEMENT_APPROVE`, `MOVEMENT_DISPATCH`, `MOVEMENT_RECEIVE`,
  `THIRD_PARTY_MANAGE`, `STOCKTAKE_MANAGE`, `STOCKTAKE_COUNT`, `EXIT_REQUEST`, `EXIT_APPROVE`,
  `APPROVAL_RULE_MANAGE`, `INVENTORY_VIEW`, `REPORT_VIEW`.
- Tests: `AssetRulesTest`, `AssetLedgerTest`, `ApprovalRulesTest`, `ModuleBoundaryTest`. `RowLevelSecurityTest` lists
  `approval_rule` and `approval` (not run).

## Custody, moves within a branch, condition and damage (V32)

- Done: custody (`custody_assignment`, one table for both kinds; the spec names `custody_assignment` and `checkout`).
  - `POST /assets/{id}/assign` and `/checkout` (`CUSTODY_MANAGE`) take `{version, membershipId, dueAt (check-out
    only), condition?, note?, signatureMediaId?}`. The asset must be in use or in store (409 `ASSET_NOT_AVAILABLE`),
    free of holds (409 `ASSET_HELD`) and held by nobody (409 `ASSET_IN_CUSTODY`). It becomes in use with that
    custodian: ASSIGNED or CHECKED_OUT. A check-out is due in the future and within two years (400
    `DUE_DATE_REQUIRED`, `DUE_DATE_PAST`, `DUE_DATE_TOO_FAR`).
  - `POST /assets/{id}/return` and `/checkin` take `{version, condition?, status? (IN_USE, IN_STORE, UNDER_REPAIR),
    note?, signatureMediaId?}`: RETURNED or CHECKED_IN. Returning a check-out (or checking in an assignment) is 409
    `CUSTODY_KIND_MISMATCH`; nobody holding it is 409 `NOT_IN_CUSTODY`. A custodian set on the asset form, with no
    record, can be returned too.
  - The responses carry `{asset, custody}`.
  - The signed acknowledgement: the signature image captured at hand-over or return is attached, locked, to that
    event. The custodian also acknowledges from their own account: `POST /custody/{id}/acknowledge` (anyone else's
    record is 404 `CUSTODY_NOT_FOUND`).
  - `GET /assets/{id}/custody` (history), `GET /custody?membershipId=&kind=&overdue=true` (held now, soonest due
    first), `GET /custody/mine`.
  - The asset form can no longer change a holder that has a custody record (409 `ASSET_IN_CUSTODY`).
  - Every step locks the asset row and checks the version read (`AssetLedger.lock`).
- Done: `POST /assets/{id}/move` (`MOVEMENT_CREATE`), the single-scan move within a branch: `{version, locationId,
  note?}`. Only an asset on site moves (409 `ASSET_NOT_MOVABLE`); another branch's location is 400
  `LOCATION_BRANCH_MISMATCH` (that is a movement). MOVED.
- Done: condition.
  - `POST /assets/{id}/condition` (`CONDITION_REPORT`): `{version, condition?, status?, note?}`; allowed transitions
    only. CONDITION_CHANGED, or STATUS_CHANGED when only the status changes.
  - The age band: the asset's `inServiceDate` (else acquisition date) and useful life (`usefulLifeMonths` on the
    asset, else on its category; both editable). `ageBand` on the asset: NEW (under a quarter of the life), MID_LIFE,
    LATE_LIFE, BEYOND_LIFE, UNKNOWN.
- Done: damage reports (`damage_report`).
  - `POST /assets/{id}/damage-reports` (`CONDITION_REPORT`): `{version, occurredOn?, cause, severity, description,
    costEstimate?, currency?, responsibleMembershipId?, responsibleName?, insuranceReference?, condition?, status?,
    mediaIds, confirmDuplicate?}`.
  - Evidence is required (400 `EVIDENCE_REQUIRED`); the files are locked on the DAMAGE_REPORTED event.
  - The duplicate check: an open report of the same cause within 7 days is 409 `DAMAGE_REPORT_DUPLICATE` (its id in
    `data`) unless `confirmDuplicate`.
  - Without a condition sent, the severity sets one when worse than now (moderate: fair, major: poor, total loss:
    broken).
  - `POST /damage-reports/{id}/resolve` `{version, resolution (REPAIRED, CLAIMED, WRITTEN_OFF, NO_ACTION), note?,
    condition?, status?}`: DAMAGE_RESOLVED. `GET /assets/{id}/damage-reports`, `GET /damage-reports?status=&all=true&severity=` (open by default; `all` lists both),
    `GET /damage-reports/{id}`.
- Done (Phase 2 carry-over): evidence rules may name the workflow events (assigned, returned, checked out and in,
  moved, condition and status changes, damage reported and resolved, found, movement dispatch and receipt, third
  party out and back, reported short, exit requested, disposed).
- Tests: `CustodyConditionRulesTest`, `EvidenceRulesTest`, `AssetRulesTest`. `RowLevelSecurityTest` lists
  `custody_assignment` and `damage_report`; `CrossTenantApiTest` has B's custody record, damage report and approval
  rule. Neither run.
- Done (V38): overdue check-out reminders. An hourly job emails, once per check-out past its due date, the member
  holding the asset and the members with `CUSTODY_MANAGE` who reach its branch and sector. Like the movements' job it
  finds the organisations through a function that returns only their ids (`custody_orgs_with_overdue`), then works in
  each with the organisation bound.
- Done: `Idempotency-Key` on `POST /assets/{id}/damage-reports` (a path pattern in `IdempotencyFilter.CREATE_PATTERNS`).

## Exits (V33)

- Done: `asset_exit`, numbered `EX-2026-00001` per organisation. Types: SOLD, DONATED, SCRAPPED, DESTROYED, LOST,
  STOLEN, RETURNED_TO_LESSOR (the spec's "lost or stolen" is two types, so reports can tell them apart).
  - `POST /asset-exits` (`EXIT_REQUEST`): `{assetId, version, type, reason, exitDate?, proceeds?, currency?,
    counterparty?, reference?, mediaIds}`.
  - Evidence is required (400 `EVIDENCE_REQUIRED`); the files are locked on the EXIT_REQUESTED event.
  - The asset must not be disposed of (409 `ASSET_DISPOSED`) or away (409 `ASSET_AWAY`); a missing asset leaves only
    as lost or stolen (409 `EXIT_TYPE_NOT_ALLOWED`); nobody may hold it (409 `ASSET_IN_CUSTODY`); no movement,
    stock-take or other exit may hold it (409 `ASSET_HELD`).
  - Proceeds only for a sale or scrapping (400 `PROCEEDS_NOT_ALLOWED`); the date at most 30 days ahead.
  - Approval: subject EXIT, kind the exit type, value the asset's cost (its book value until Phase 7). No rule
    applying, or the last step approved, completes it: the asset is DISPOSED (final), DISPOSED in the ledger, and its
    code RETIRED in the registry (`AssetLedger` retires the code of any asset it disposes of).
  - `POST /asset-exits/{id}/approve` (`EXIT_APPROVE`) `{approve, note}`; a rejection needs a note: EXIT_REJECTED.
    `POST /asset-exits/{id}/cancel` (the requester, or an approver): EXIT_CANCELLED. A closed exit is 409 `EXIT_CLOSED`.
  - `GET /asset-exits?status=&type=`, `GET /asset-exits/{id}` (with the approval steps).
  - A pending exit holds its asset against every other step.
- Done: archiving. `GET /assets` leaves disposed assets out unless `status=DISPOSED` is asked for.
- Tests: `ExitRulesTest`, `AssetLedgerTest`. `RowLevelSecurityTest` lists `asset_exit`; `CrossTenantApiTest` has B's
  pending exit. Neither run.
- Done: a requester may approve their own exit when no other active member could decide the step (its role or the
  Owner, or any role with `EXIT_APPROVE`, reaching the asset's branch and sector), so a one-person organisation is
  never stuck; the step's note says "Approved by the requester: nobody else can approve this step."
  `ApprovalService.decide(..., branchIds, sectorCodes)` offers the same to movements.

## Movements and third parties (V34)

- Done: third parties (`third_party`), the organisation's register of repairers, customers, contractors, lessors,
  government agencies and individuals outside the platform.
  - `GET /third-parties?q=&type=&active=` and `GET /{id}` (`MOVEMENT_VIEW` or `THIRD_PARTY_MANAGE`), with what each
    holds now (`assetsHeld`, `valueHeld`). `POST` (opted into `Idempotency-Key`), `PATCH /{id}` with the version,
    `POST /{id}/close` and `/reopen` (`THIRD_PARTY_MANAGE`).
  - Name unique per organisation ignoring case (409 `THIRD_PARTY_NAME_TAKEN`); email, phone and GhanaPost digital
    address checked (400 `EMAIL_INVALID`, `PHONE_INVALID`, `DIGITAL_ADDRESS_INVALID`). A closed one takes no new
    movement (409 `THIRD_PARTY_CLOSED`).
- Done: movements (`movement`, `movement_item`, `movement_step`), numbered `MV-2026-00042` per organisation and year.
  Types: WITHIN_BRANCH (to a location of the branch), BRANCH_TO_BRANCH, THIRD_PARTY (purpose, expected return date),
  DISPOSAL. To another organisation comes in Phase 4.

  | Step | Endpoint (permission) | Status |
  |---|---|---|
  | Request | `POST /movements` (`MOVEMENT_CREATE`) | REQUESTED, or APPROVED at once when no approval rule applies |
  | Approve, reject | `POST /{id}/approve`, `/reject` (`MOVEMENT_APPROVE`, sending branch) | APPROVED once every level is approved; a rejection (note required) cancels |
  | Dispatch scan | `POST /{id}/dispatch` (`MOVEMENT_DISPATCH`, sending branch) | IN_TRANSIT, or WITH_THIRD_PARTY |
  | Receive scan | `POST /{id}/receive` (`MOVEMENT_RECEIVE`, receiving branch) | COMPLETED when all arrived; RECEIVED while a difference is open |
  | Differences | `POST /{id}/report-difference` (`MOVEMENT_RECEIVE`), `POST /{id}/items/{itemId}/resolve` (`MOVEMENT_APPROVE`) | SHORT: the asset becomes MISSING; DAMAGED: its condition changes; resolved as FOUND, REPAIRED, CLAIMED or WRITTEN_OFF |
  | Extend, recall | `POST /{id}/extend`, `/recall` (`MOVEMENT_CREATE`) | a later expected date; a recall is recorded on the third party's assets |
  | Complete | `POST /{id}/complete` (`MOVEMENT_RECEIVE`) | a received movement with no open difference; a disposal once every asset's exit is done |
  | Cancel | `POST /{id}/cancel` (`MOVEMENT_CREATE`, sending branch) | before dispatch only; the assets are released |

  - Every step sends the movement's `version` (409 `VERSION_CONFLICT`); a step in the wrong status is 409
    `MOVEMENT_STATUS`. Phones may send `latitude`/`longitude` (400 `GPS_INVALID`); they go on the timeline.
  - Dispatch scans every item, or `dropUnscanned` leaves the rest behind (400 `ITEMS_NOT_SCANNED`, the asset ids in
    `data`). A dispatch with no expected date gets the route's days (below).
  - On receipt each asset is placed in the receiving branch and location (`toLocationId`, else the movement's; back
    from a third party, its old location) with the status it had before. Under branch-scoped codes its code follows
    it into the new branch (the old one stays its alias); a code already used there stops the receipt before any
    asset moves (409 `ASSET_CODE_TAKEN`).
  - A disposal does not change the asset's status: its exit (`POST /asset-exits`) disposes of it and retires its
    code, then the movement completes. Assets with a custodian are taken back first (409 `ASSET_IN_CUSTODY`).
  - Ledger events: MOVEMENT_DISPATCHED, SENT_TO_THIRD_PARTY, MOVEMENT_RECEIVED, RETURNED_FROM_THIRD_PARTY,
    REPORTED_SHORT, DAMAGE_REPORTED, FOUND, MOVEMENT_RECALLED, MOVEMENT_DIFFERENCE_RESOLVED.
  - Holds: an asset in an open movement (requested, on its way, or short and unresolved) cannot be moved, handed
    over, disposed of, adjusted or edited (409 `ASSET_HELD`); the database lets it be in one open movement only. An
    asset dispatched in a disposal may be disposed of.
  - Each step is one transaction and rolls back on any error, so a step over many assets never stops halfway.
- Done: reading. `GET /movements` (`MOVEMENT_VIEW`), open ones unless `status` or `includeClosed`; filters `type`,
  `status`, `branchId` with `direction` INCOMING or OUTGOING (the branch and those below it), `thirdPartyId`,
  `overdue`, `withExceptions`, `requestedFrom`/`To`, `valueMin`/`Max`, `categoryId`, `q` (number, reference, waybill);
  sorts `requestedAt`, `number`, `expectedOn`, `totalValue`, `status`. `GET /movements/{id}`: header, assets with
  condition out and in and their difference, approval steps, timeline.
  - A movement is seen by the members who reach its origin or destination branch (others 404). A member limited to
    some sectors sees the movements carrying their assets, and only those assets, counts and value; acting on one
    needs all its assets in their sectors (403 `MOVEMENT_OUT_OF_SCOPE`).
- Done: `GET /movements/summary?level=organisation|branch&branchId=&asAt=`: totals (away, in transit, with third
  parties, leaving the organisation, each count and value; overdue; expected today; open exceptions; short or
  damaged this month), the branch tree with counts rolled up, routes with average days in transit, age bands (0-2,
  3-7, 8-30, 31+ days), the top overdue movements and third parties, and the weekly trend (12 weeks). `asAt` rebuilds
  it from the movements' own dates at the end of that day (with today's expected dates).
- Done: `GET /movements/exceptions?branchId=`, the open differences, oldest first.
- Done: evidence. `POST /movements/{id}/media {mediaId}` attaches an uploaded file (waybill, photos, signed hand-over,
  receipt), locked; `GET /movements/{id}/media`.
- Done: `GET /movements/{id}/gate-pass` (approved or on its way; a QR code opening `<web>/movements/{id}/gate`) and
  `GET /movements/{id}/transfer-note` (a hand-over note for a third party, a disposal note), A4 PDFs with signature lines.
- Done: expected days in transit, `GET /movements/route-settings` and `PUT` (`APPROVAL_RULE_MANAGE`)
  `{fromBranchId?, toBranchId?, days}`: the organisation's default (3 when unset) or one route's; `days` null removes it.
- Done: overdue alerts. An hourly job emails the requester and the members who approve movements at either branch
  (and cover all its sectors), once per expected date; extending re-arms it. It runs without a signed-in person:
  `movement_orgs_with_overdue(date)` (SECURITY DEFINER, owner-only read policy, EXECUTE for `asset_app` only) tells it
  which organisations have something to announce, and returns their ids only; each organisation is then processed
  bound under row-level security.
- Done (Phase 2 carry-over): re-claiming a BRANCH-scoped asset code when the asset changes branch (on receipt).
- Tests: `MovementRulesTest`, `ThirdPartyRulesTest`, `MovementListSqlTest`, `MovementDocumentsTest`,
  `MovementServiceTest`, `ModuleBoundaryTest`. `RowLevelSecurityTest` lists the five tables; `CrossTenantApiTest` has
  B's third party, movement and item. Neither run, nor a database test of `movement_orgs_with_overdue` (integration
  tests are off).
- Done with the reports: Excel and PDF of the overview (`GET /reports/movements`).
- Done: "As at" a past day uses each movement's expected date as it stood at the end of that day (an extension made
  later is undone from its `EXTENDED` step). Values by currency: every `Amount` of the overview (totals, branches) and
  each third party carry `byCurrency`, a movement carries `valueByCurrency` and each item its `currency` (the asset's).
  `value` and `totalValue` still add the currencies as one, for older clients.

## Stock-take (V35)

- Done: `stocktake`, `stocktake_scope`, `stocktake_variance` (one line per asset, found ones too) and `stocktake_scan`,
  in a new `stocktake` module. Numbered `ST-2026-00001`.
  - `POST /stocktakes` (`STOCKTAKE_MANAGE`) drafts a count of a branch: `{name, branchId, locationIds?, note?}`; each
    location counts with the rooms below it, none means the whole branch. `PATCH /stocktakes/{id}` changes a draft.
  - `POST /stocktakes/{id}/start` `{version}` lists the assets expected there (not those away or disposed of), one
    line each, PENDING. One open count per branch (409 `STOCKTAKE_OPEN_IN_BRANCH`).
  - `POST /stocktakes/{id}/scans` (`STOCKTAKE_COUNT`): up to 500 scans `{clientId, code}` or ticks `{clientId,
    assetId}`, with the `locationId` where found. FOUND, WRONG_LOCATION (elsewhere, or in a room when it had none),
    UNEXPECTED (not expected here; a line is added), REPEAT, UNKNOWN_CODE. A resent client id returns its first answer.
  - `POST /stocktakes/{id}/finish-count` `{version}`: what is still pending becomes MISSING; reconciling starts.
  - `POST /stocktakes/{id}/reconcile` `{lines: [{lineId, resolution, note?}]}`: MARK_MISSING (the asset becomes
    missing), RELOCATE (it gets the location where it was found; a missing one is back in use), MARK_FOUND (a missing
    asset found where expected), IGNORE (a reason is required). Another branch's unexpected asset is only ignored: it
    moves by a movement. Each adjustment goes through the ledger (STOCKTAKE_MISSING, STOCKTAKE_RELOCATED, FOUND) and is
    refused while a movement or exit holds the asset (409 `ASSET_HELD`).
  - `POST /stocktakes/{id}/close` `{version}` needs every difference reconciled (409 `STOCKTAKE_UNRECONCILED`, the
    count in `data`) and records STOCKTAKE_COUNTED on each asset seen: its last verification.
  - `POST /stocktakes/{id}/cancel` `{version}`; adjustments already made stay.
  - `GET /stocktakes?status=&branchId=`, `GET /stocktakes/{id}` (counts by result, how many to reconcile),
    `GET /stocktakes/{id}/lines?result=&toReconcile=true` (each line lists the resolutions that fit it),
    `GET /stocktakes/{id}/variance` (counts and cost by result, unknown codes, how differences were settled).
  - While counting or reconciling the stock-take holds its assets against moves, exits, other adjustments and edits of
    status or place; custody is not held.
  - Starting, finishing, reconciling and closing need someone who reaches every sector (403 `SECTOR_OUT_OF_SCOPE`);
    lines of other sectors are left out of the line list, the counts, the number to reconcile and the variance
    report. A counter limited to some sectors who scans or ticks an asset of another sector (or out of their
    branches) gets UNKNOWN_CODE and no line is added.
- Done (from the UI session's review): media uploads are open to every role that sends evidence (`CUSTODY_MANAGE`,
  `CONDITION_REPORT`, `EXIT_REQUEST`, `MOVEMENT_DISPATCH`, `MOVEMENT_RECEIVE`), and `/assets/search` leaves disposed
  assets out unless asked for by status, as `GET /assets` does.
- Tests: `StocktakeRulesTest`, `AssetSearchSqlTest`, `ModuleBoundaryTest`. `RowLevelSecurityTest` lists the four
  tables; `CrossTenantApiTest` has B's draft stock-take. Neither run.
- Done with the reports: the variance report as PDF or Excel (`GET /reports/stocktake?id=`).
- Done (V91): a mobile offline count. A device whose member may count, run or read stock-takes (STOCKTAKE_COUNT,
  STOCKTAKE_MANAGE or INVENTORY_VIEW, as the web) downloads the stock-takes being counted in its reach, with their places
  (`stocktake_scope`) and their lines (`stocktake_line`, from `stocktake_variance`). A line is what the count
  expects of an asset of a sector the device sees, and what every counter has found so far; it carries `assetCode`
  and `assetName`, because a line may be of an asset found here from another branch. How each difference was settled
  stays on the server. A stock-take that enters the feed (counting started after the draft synced) brings its places
  and lines. Scans are pushed as `STOCKTAKE_SCAN`, as before. When counting ends, the stock-take leaves the
  feed and its places and lines go with it. A scan that finds an asset also records the asset's position from the
  phone's gps (see `PHASE9-SHARED-BLOCKS.md`).

## Inventory and "as at" (V37)

- Done: `GET /inventory?level=&id=&branchId=&sector=&asAt=` (`INVENTORY_VIEW`), within the person's branches and sectors.

  | Level | Lines | `id` |
  |---|---|---|
  | `organisation` (default) | every reachable branch, as a tree | none |
  | `branch` | the branch and the branches below it | the branch (required) |
  | `location` | a branch's locations as a tree, and "No location" | a location (or `branchId` for the whole branch) |
  | `custodian` | one per holder, and "Nobody" | none |
  | `sector` | one per sector | none |
  | `category` | the category tree (per sector) | a category |

  - Each line has `own` and, in a tree, `rolledUp` (the line and everything below it): `assets`, `cost` per currency
    (currencies are never added together) and `byStatus`; plus `total`. `branchId` narrows any level to that branch and
    those below it; `sector` to one sector (404 `SECTOR_NOT_FOUND` out of reach; 400 `CATEGORY_SECTOR_MISMATCH`).
  - Assets in transit or with a third party count where they belong; disposed assets do not. Removed branches,
    locations and categories show only while they hold assets.
- Done: "as at" a past day (`asAt`, 400 `DATE_INVALID` in the future): rebuilt from the asset ledger at the end of that
  day (UTC). Every event records what it changed as `{field: [old, new]}` (under `changes`, or at the top of an
  `UPDATED` event); a field's value then is the old value of its first change after that moment, else its value now.
  Assets registered after the day are left out. Branch, location and category trees are drawn as they are now.
- Done: `GET /inventory/assets` (`INVENTORY_VIEW`): the assets behind a number, paged, with the same `asAt`; filters
  `branchId`, `locationId` (and below) or `noLocation`, `custodianMembershipId` or `noCustodian`, `sector`,
  `categoryId` (and below), `status`. Each asset has its branch, location, holder, status, condition, cost and
  `whereNow`: `{kind: LOCATION | IN_TRANSIT | WITH_THIRD_PARTY | LEAVING | MISSING, text, movementId, movementNumber}`
  ("In transit to Tema Depot", "Held by Kofi Repairs", "Room 4, Accra"), from the movements at that moment.
- Done: month-end snapshots (`inventory_snapshot_run`, `inventory_snapshot`; the app may only add them). A job takes
  each active organisation's inventory just after midnight UTC on the 1st, and every hour after that for one missed
  (`takenAt` says when). It runs with no signed-in person: `inventory_orgs_due(date)` (SECURITY DEFINER; owner-only read
  policies on `organisation` and `inventory_snapshot_run`; EXECUTE for `asset_app` only) gives it the ids of the
  organisations still without the month's snapshot, and each is taken in one statement with that organisation bound.
  - `GET /inventory/snapshots` and `GET /inventory/snapshots/{period}/check` (`INVENTORY_VIEW`, members who reach every
    branch and sector, else 403 `WHOLE_ORGANISATION_ONLY`). The check rebuilds the inventory as at the month's end and
    compares it with the snapshot asset by asset: `matches`, `unexplained`, and up to 200 differences with the fields
    that differ; one marked `changedAfterMonthEnd` is explained by a change made between the month's end and the
    snapshot. 404 `SNAPSHOT_NOT_FOUND`, 400 `PERIOD_INVALID` (not a month's last day).
- Tests: `InventorySqlTest` (the rebuild SQL, reach, roll-up, currencies, periods, "where now"), `ModuleBoundaryTest`.
  `RowLevelSecurityTest` lists the two tables; `CrossTenantApiTest` covers the check. Neither run, nor a database test
  of the rebuild against a snapshot (integration tests are off).
- Done with the reports: inventory export (`GET /reports/inventory`, Excel or PDF). The asset flow report and the
  dashboard are below.

## Asset flow report and dashboard

- Done: `GET /reports/asset-flow?from=&to=&level=organisation|branch|sector|category&id=&sector=` (`REPORT_VIEW` or
  `INVENTORY_VIEW`). The opening is the inventory at the start of `from`, the closing at the end of `to` (default
  today), both rebuilt from the ledger as the inventory's "as at" is. Between them, each asset falls on one line:
  ADDITION, TRANSFER_IN, RECLASSIFIED_IN (sector or category), TRANSFER_OUT, RECLASSIFIED_OUT, the exit types (SOLD,
  DONATED, SCRAPPED, DESTROYED, LOST, STOLEN, RETURNED_TO_LESSOR), REMOVED (gone without an exit), and VALUE_CHANGE (cost
  or currency changed). Count and cost per currency for each line; `balances` checks opening + in - out + value changes
  = closing.
  - Always within the person's branches and sectors. An asset moved to a branch out of their reach is a transfer out,
    not a disappearance.
  - `GET /reports/asset-flow/assets?line=` lists the assets behind a line (OPENING and CLOSING too), with their branch
    and cost at both ends.
  - An asset registered and disposed of within the period (at neither moment) shows on both lines: an ADDITION and
    its exit, with its cost at disposal.
  - At most five years at a time (400 `PERIOD_TOO_LONG`); 400 `FROM_REQUIRED`, `PERIOD_INVALID`, `DATE_INVALID`.
- Done: `GET /dashboard?branchId=&verifyDays=365` (`INVENTORY_VIEW`): the totals and the branch tree with counts (the
  inventory now); what needs attention: missing, under repair, broken, assets with open damage reports, and assets
  due for verification (not counted by a stock-take within `verifyDays`, and older than that); with `MOVEMENT_VIEW`,
  the movement tiles from `MovementOverview.dashboard` (in transit, with third parties, leaving, overdue, expected
  today, open exceptions, the latest movements).
- Tests: `AssetFlowRulesTest` (each line, a mixed period that balances, an unbalanced one caught), `ModuleBoundaryTest`.
  The SQL runs only against the database (integration, not run).
- Reports and exports (PDF and Excel, the asset passport, the full export with a media ZIP) are the other API
  session's.

## Reports, the asset passport and data exports (V39)

- Done: `GET /reports/{type}?format=pdf|xlsx` (`REPORT_VIEW`), each built from the services the screens use, so it
  shows only the person's branches and sectors. PDF: A4 landscape, header repeated per page, at most 5,000 rows a table
  (it says how many it left out; Excel has them all). Excel: a sheet per table, real numbers and dates, header frozen.

  | Type | Narrowed by | Contents |
  |---|---|---|
  | `register` | `asAt`, `branchId`, `sector`, `status` | every asset: code, name, sector, category, branch, location, custodian, status, condition, acquired, cost, where now |
  | `by-branch` | `asAt`, `branchId`, `sector` | the branch tree, own and rolled up, cost per currency, by status |
  | `by-location` | `branchId` or `locationId`, `asAt`, `sector` | the location tree, and the assets by location |
  | `by-custodian` | `asAt`, `branchId`, `sector` | by holder, and the held assets by holder |
  | `missing` | `asAt`, `branchId`, `sector` | the missing assets and when each went missing |
  | `stocktake` | `id` | the result per outcome with cost, every line, the unknown codes |
  | `movements` | `from`, `to`, `status`, `branchId`, `asAt` | the overview (totals, by branch, routes, age, top overdue, third parties, weekly trend) and the movements |
  | `inventory` | `level`, `id`, `branchId`, `sector`, `asAt` | the inventory at any level |
  | `audit-pack` | `from`, `to` (required), `branchId`, `sector` | a ZIP of Excel workbooks: register, by branch and missing at the period's end; movements, exits, damage and stock-takes of the period |

  - Errors: 404 `REPORT_NOT_FOUND`; 400 `FORMAT_INVALID`, `BRANCH_REQUIRED`, `STOCKTAKE_REQUIRED`, `PERIOD_REQUIRED`,
    `PERIOD_INVALID`, `TOO_MANY_ASSETS` (over 50,000), `TOO_MANY_ROWS` (over 20,000).
- Done: `GET /assets/{id}/passport` (`ASSET_VIEW`): one PDF with the asset's details and fields, its first photo (a PNG
  or JPEG up to 4,000 pixels a side), the QR code its label opens, every ledger event with what it changed, custody,
  movements and damage reports.
- Done: full data exports (`data_export`). `POST /exports {includeMedia?}` (`REPORT_VIEW`, members who reach every
  branch and sector, else 403 `WHOLE_ORGANISATION_ONLY`) answers 202 and builds the ZIP in the background: one CSV per
  table (UTF-8, formula-like text guarded), and the files by record unless `includeMedia: false`. The audit log comes
  only for a requester with `AUDIT_VIEW`, the members (name, email, role) only with `USER_MANAGE`. Secrets (sessions,
  codes, tokens, invitations) are never exported.
  - `GET /exports`, `GET /exports/{id}` (QUEUED, RUNNING, DONE, FAILED with a reason), `GET /exports/{id}/download-url`
    (a 15-minute link; 409 `EXPORT_NOT_READY`). One at a time per organisation (409 `EXPORT_RUNNING`); at most 200 MB
    (FAILED: ask without the files). The worker re-checks the requester's access when it starts; one lost in a
    restart shows FAILED after 2 hours (6 if it never started) and a new one can be asked for.
- Movements (from the spec check): each item has the asset's `photoMediaId`; the movement has `dispatchedBy` and
  `receivedBy`; the totals have `overdueReturns`. `GET /movements/destinations` lists every open branch to send to.
  Approve and reject pass the movement's branches and sectors, so a requester alone in the organisation may approve
  their own request.
- Tests: `ReportWriterTest` (Excel cells, sheet names, PDF paging and the left-out note, photos, CSV, report names,
  paging, the passport's change text), `ModuleBoundaryTest`. `RowLevelSecurityTest` lists `data_export`;
  `CrossTenantApiTest` covers the export and the passport (`/reports/{type}` is a name, skipped). Neither run.
- The audit pack's exits, damage and stock-take sheets narrow by `branchId` (and below); exits and damage also by the
  chosen sector, in the lists' own SQL (stock-takes span sectors). Not yet: they read every page of those lists and
  filter the period in memory. A ZIP is stored in one piece, hence the 200 MB limit.

## The PDFs: JasperReports designs, watermark and preview

- Done (at the user's request): every PDF the API prints is a JasperReports 7 design in one house style: the reports
  (`/reports/{type}`), the asset passport, the gate pass and the transfer note.
  - First page: a navy brand band, the organisation, the title, when it was made, the facts (as at, branch, sector
    ...) and, where it applies, the asset's photo and a QR code. Later pages: a running header.
  - Tables: navy headers repeated on every page, striped rows, numbers right-aligned; at most 5,000 rows a table in
    the PDF, with a note saying how many were left out (the Excel workbook has them all).
  - Every page: the organisation's name as a faint diagonal watermark; the footer "Point Register · organisation ·
    made ..." and "Page x of y". Signature lines on the gate pass and transfer note.
  - DejaVu fonts (jasperreports-fonts), embedded: accented names and the cedi sign print.
- Done: `disposition=inline` on every PDF endpoint (`/reports/{type}`, `/assets/{id}/passport`,
  `/movements/{id}/gate-pass`, `/movements/{id}/transfer-note`) shows it in a preview pane; without it the file
  downloads (the gate pass and transfer note used to open inline by default). Excel stays `format=xlsx`.
- How the designs are made: each table is defined once (`ReportLayouts`) and feeds both the Excel sheet and the PDF;
  `ReportDesigns` turns the layouts into JasperReports designs; the developer tool `ReportDesignTool`
  (`./mvnw test -Dtest=ReportDesignTool -Dpointregister.designReports=true`) writes them to
  `src/main/resources/reports` as `.jrxml` (open them in Jaspersoft Studio) and compiles the `.jasper` the app loads.
  The app never compiles a design (the JDK compiler cannot see Jasper's classes inside the Spring Boot jar).
  `JasperPdfTest` fails while the committed designs are out of date.
- Not in Jasper: label sheets (`/labels`), printed on exact label stock with PDFBox.
- Tests: `JasperPdfTest` (designs current, every layout prints, a long register branded, watermarked, numbered, cut
  short with its note, accents and the cedi sign, the gate pass's QR code and signatures, the watermark), plus the
  report tests.
