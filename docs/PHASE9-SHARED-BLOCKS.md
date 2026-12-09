# Phase 9: the shared building blocks (status)

My share of Phase 9 is the five shared building blocks. The template foundation and the 16 sector packs are the core
session's. My migrations are V61–V70.

Each block is generic, and a sector switches it on through its features (`SectorFeatures`). An organisation has a
feature when one of its sectors in use (trial or active), released to it, lists it.

- **Keys:** MAP, INSPECTIONS, BOOKINGS, THIRD_PARTY_SITES and BIOLOGICAL_ASSETS.
- **Education** (V58) lists MAP, INSPECTIONS, BOOKINGS and BIOLOGICAL_ASSETS; its pack (V83, template v2) adds PUPIL_LOANS,
  TERM_RETURNS and FUNDING_REPORT.
- **General Business** (V58) lists MAP, INSPECTIONS, BOOKINGS and THIRD_PARTY_SITES; its pack (V84) adds
  EQUIPMENT_REQUESTS, INSURANCE and LEAVER_CLEARANCE.
- **When a feature is off,** each block's create and list entry points answer 404 `FEATURE_NOT_ENABLED`:
  - map: GET /map, features list and create, set position;
  - inspections: checklists list and create, begin, list;
  - bookings: create, list, calendar, availability, utilisation;
  - sites: list, create, place, placements, audit;
  - biological assets: groups list, create, movements, counts, valuations, summary.
- **What stays open:** GETs of existing rows, and the steps that finish work already begun (answers, completion,
  check-out and return, recovery), so nothing in flight is stranded.
- **For the UI:** `GET /organisation/features` lists the organisation's features, so menus can be hidden.

| Block | Module | Migration | Status |
|---|---|---|---|
| Map view | `geo` | V61 | Built |
| Inspection checklists | `inspection` | V62 | Built |
| Booking and rental calendar | `booking` | V63 | Built |
| Assets at third-party sites | `site` | V64 | Built |
| Biological asset counts | `biological` | V65, V66 | Built |

## Map view

- **Points:** branches and locations already carry a point (`gps_lat`, `gps_lng`). Assets get their last known
  position in `asset_position`: set by hand (MANUAL), from a scan with the phone's position (SCAN, through
  `GeoService.seen`), or by import (IMPORT).
- **Features:** `map_feature` holds drawn features (PARCEL, SITE, TOWER, OUTLET, ZONE, OTHER):
  - The geometry is a GeoJSON Point, or a Polygon whose holes are subtracted from its area. Rings are closed when they
    are not.
  - Each feature has a bounding box, a centre of area and an area in m² (on a local flat projection, accurate to well
    under 1% at parcel scale).
  - Each feature belongs to a branch, and optionally to a sector, an asset (the land or tower on the register) and a
    location.
- **Reach and filters:** everything follows reach and the switchers. Features with no sector are visible to every
  sector.

| Method | Path | Permission | What |
|---|---|---|---|
| GET | /map | ASSET_VIEW | A GeoJSON FeatureCollection (`?bbox=minLng,minLat,maxLng,maxLat&layers=branches,locations,assets,features&branchId=&sector=`). Every feature's properties say its `layer`, `id` and `name`; assets also carry `code`, `status`, `categoryId` and `branchId`, features their `kind`, `reference` and `areaM2`. Each layer is capped at 5,000, and `truncated` names the layers that were cut. |
| GET, PUT, DELETE | /assets/{id}/position | ASSET_VIEW / ASSET_EDIT | The asset's position {lat, lng, accuracyM?}. GET answers null when the asset has none. |
| GET | /map/features | ASSET_VIEW | `?bbox=&kind=&branchId=&sector=`, by name. |
| GET, PATCH, DELETE | /map/features/{id} | ASSET_VIEW / MAP_MANAGE | One feature. PATCH takes the version read, and `clearAsset` / `clearLocation` to unlink. |
| POST | /map/features | MAP_MANAGE | {kind, name, branchId, geometry, reference?, sectorCode?, assetId?, locationId?, note?} (Idempotency-Key). |

Errors:
- 400: `POSITION_INVALID`, `GEOMETRY_INVALID`, `BBOX_INVALID`, `LAYER_INVALID`.
- 404: `FEATURE_NOT_FOUND`.

MAP_MANAGE goes to Owner, Admin and Asset Manager.

## Inspection checklists

- **Checklists** (`inspection_template`) have a kind and a list of items:
  - The kind is a code: ROOM, HSE, ENCROACHMENT, OUTLET_AUDIT, CHECK_OUT, RETURN, GENERAL ...
  - Each item has a key, a label, a type, `required`, `photoRequired` and `raiseFault`.
  - Types: CHECK (ticked passes), PASS_FAIL (PASS, FAIL or NA), NUMBER (fails outside `min`..`max`), CHOICE (one of
    `options`; fails when in `failValues`), TEXT and PHOTO.
  - A checklist can be limited to a sector and point at a category.
- **Inspections:**
  - An inspection is of one asset, location or map feature in reach.
  - It copies its checklist's items when it begins, so later changes to the checklist don't touch it.
  - Answers can be sent again as often as needed. The latest value stands; photos are added to those already there,
    up to 10 an item.
  - Completing needs every required item and every photo asked for. Otherwise: 400 `ANSWERS_MISSING`, data.keys.
  - It ends PASS, or FAIL when any item failed.
  - A failed `raiseFault` item reports a fault on the asset inspected, if the asset is still on the register and in
    the completer's reach.
- **Use by other blocks:** they start inspections with a `contextType` and `contextId` (BOOKING, a site audit) and
  read them back by context.
- **Photos** are media of target `inspection`. Uploading needs INSPECTION_PERFORM.

| Method | Path | Permission | What |
|---|---|---|---|
| GET | /inspection-templates, /inspection-templates/{id} | ASSET_VIEW | Checklists (`?kind=&active=`). |
| POST, PATCH | /inspection-templates[/{id}] | INSPECTION_MANAGE | A checklist {name, kind, sectorCode?, categoryId?, items}; PATCH with its version, `clearCategory`. |
| GET | /inspections | ASSET_VIEW | `?status=&result=&kind=&templateId=&assetId=&contextType=&contextId=&branchId=&sector=&from=&to=`, newest first. |
| GET | /inspections/{id} | ASSET_VIEW | Items, answers with photos, what is still `missing`, the result. |
| POST | /inspections | INSPECTION_PERFORM | Begin {templateId, assetId \| locationId \| featureId, contextType?, contextId?}. |
| PUT | /inspections/{id}/answers | INSPECTION_PERFORM | {answers: [{key, value?, note?, mediaIds?}]}. |
| POST | /inspections/{id}/complete, /cancel | INSPECTION_PERFORM | {version, note?, lat?, lng?} / {note?}. |

INSPECTION_PERFORM goes to Owner, Admin, Asset Manager, Field Officer and Technician. INSPECTION_MANAGE goes to Owner,
Admin and Asset Manager.

## Booking and rental calendar

- **Who it's for:** a booking reserves assets for a third party, a customer by name (and phone), or a member, from
  `startsAt` to `endsAt`.
- **Charges:** each asset has a rate per day. Every started 24 hours counts as a day, so the rental is rate × days.
  The deposit and damage charges are kept apart; the total is rental plus damage.
- **Statuses:**
  - REQUESTED.
  - CONFIRMED: the assets are promised. No other confirmed or checked-out booking may overlap; otherwise 409
    `BOOKING_CONFLICT` with data.conflicts. The asset rows are locked while this is checked.
  - CHECKED_OUT: the assets go with the customer. They must be free of custody and of other holds, and while out
    they are held against moves, custody, counts and exits.
  - RETURNED: assets come back (all of them, or some at a time) with any damage charge.
  - CANCELLED: only before check-out.
- **Inspections:** check-out and return can each start an inspection of every asset (context BOOKING) from a
  checklist.
- **Calendar, availability and utilisation** read the same rows, within reach and the switchers.

| Method | Path | Permission | What |
|---|---|---|---|
| GET | /bookings, /bookings/{id} | ASSET_VIEW | `?status=&assetId=&from=&to=&branchId=&sector=`; one booking with its items, amounts and inspections. |
| GET | /bookings/calendar | ASSET_VIEW | Every booked asset in `?from=&to=` (ISO date-times), with `?assetId=&branchId=&sector=`. |
| GET | /bookings/availability | ASSET_VIEW | `?assetIds=&from=&to=&excludeBookingId=`: free, or the bookings in the way. |
| GET | /bookings/utilisation | ASSET_VIEW | Per booked asset: bookings, hours, % of the period, rental. |
| POST | /bookings | BOOKING_MANAGE | {thirdPartyId? \| customerName (+ customerPhone) \| memberId, startsAt, endsAt, items: [{assetId, ratePerDay?}], branchId?, purpose?, deposit?, currency?, note?, confirm?}. |
| PATCH | /bookings/{id} | BOOKING_MANAGE | Before check-out, {version, ...}. |
| POST | /bookings/{id}/confirm, /check-out, /return, /cancel | BOOKING_MANAGE | {version} / {version, inspectionTemplateId?} / {version, items?: [{assetId, damageCharge?, damageNote?}], inspectionTemplateId?, note?} / {note?}. |

BOOKING_MANAGE goes to Owner, Admin, Asset Manager and Field Officer.

## Assets at third-party sites

- **Sites:** a site (`customer_site`) is a customer outlet, a customer site or customer premises.
  - It has a unique code and a name, and is served by a branch.
  - Optionally it has a customer (a third party), a sector, an address and contact, a point, and a map feature.
  - Closing a site needs nothing placed there (409 `SITE_HAS_ASSETS`).
- **Placing assets** at an active site:
  - Each asset must be in use or in store, held by nobody, and free of other holds (a movement, count, booking,
    disposal, another site).
  - At a site of a sector, the asset must be of that sector (409 `SECTOR_MISMATCH`).
  - It becomes WITH_THIRD_PARTY (event SENT_TO_THIRD_PARTY).
  - The placement (`site_placement`: agreement reference, deposit) holds it against moves, custody, counts and exits.
    An asset is at one site at a time. Views show only the placed assets the viewer reaches.
- **Recovery:**
  - It can be requested first, with a reason and a due date, or closed straight away.
  - Then RECOVERED: back to a branch in reach (the site's by default) and a location there, in store (event
    RETURNED_FROM_THIRD_PARTY).
  - Or LOST: the asset is MISSING (event STATUS_CHANGED).
- **Field audits** (`site_audit`):
  - Record which of the site's placed assets were found. Those not listed count as not found.
  - Each placement keeps its last audit and whether the asset was found.
  - With a checklist, each found asset is inspected (context SITE_AUDIT, with the site's id).
  - An auditor judges only the placed assets they reach; the others are left out of the audit, not marked missing.
  - `GET /site-placements?notAuditedDays=90` lists what has gone unaudited.

| Method | Path | Permission | What |
|---|---|---|---|
| GET | /sites, /sites/{id} | ASSET_VIEW | `?q=&status=&branchId=&sector=`; a site with its open placements, the number placed and its last audit. |
| POST, PATCH | /sites[/{id}] | SITE_MANAGE | {code, name, branchId, thirdPartyId?, sectorCode?, address?, contactName?, contactPhone?, lat?, lng?, featureId?, note?}; PATCH with its version, `status` CLOSED, `clearThirdParty`, `clearPosition`, `clearFeature`. |
| POST | /sites/{id}/placements | SITE_MANAGE | {assetIds, agreementRef?, deposit?}. |
| GET, POST | /sites/{id}/audits | ASSET_VIEW / SITE_AUDIT | {lines: [{assetId, found?, note?}], lat?, lng?, note?, inspectionTemplateId?}. |
| GET | /site-placements | ASSET_VIEW | `?status=&siteId=&notAuditedDays=&branchId=&sector=`. |
| POST | /site-placements/{id}/recovery-request, /recover | SITE_MANAGE | {reason, dueDate?} / {outcome RECOVERED \| LOST, branchId?, locationId?, note?}. |

SITE_MANAGE goes to Owner, Admin and Asset Manager. SITE_AUDIT goes to them and to Field Officers.

## Biological assets (IAS 41)

- **Groups:** a group (`bio_group`) is a flock, a herd, a pond, or a block of crops or trees.
  - It is counted in a unit (head, bird, kg, tree) and kept by a branch, optionally at a location and in a sector.
  - It opens with a quantity and, optionally, its value on the day it starts.
  - Closing a group needs a quantity of 0.
- **Movements** (`bio_movement`): BIRTH, PURCHASE, DEATH, SALE, CULL, HARVEST and TRANSFER_OUT are recorded by people.
  - Purchases, sales and harvests must carry a unit price or an amount (400 `AMOUNT_REQUIRED`). A cull may carry one
    (meat sold) or not (destroyed).
  - A transfer to another group of the same unit makes its TRANSFER_IN, at the source's last value per unit.
  - Taking more than the group holds is refused (409 `QUANTITY_INSUFFICIENT`).
  - Each movement keeps the quantity after it.
- **Counts** (`bio_count`) compare what was counted with the quantity held. A difference becomes a COUNT_ADJUST
  movement.
- **Valuations** (`bio_valuation`) give the price per unit and the costs to sell (%), on a date no earlier than the
  last one.
  - The fair value less costs to sell is quantity × price × (1 − costs %).
  - The gain or loss is the change in value since the last valuation, less what came in at a price (purchases,
    transfers in), plus what left at a value (sales, culls, harvests, transfers out). So births and deaths are part of
    the gain or loss, as IAS 41 has it.
- **The books** (V66): the general ledger mapping has two more accounts, `biologicalAssets` and `fairValueGainLoss`
  (`PUT /finance/gl-mapping`). `BiologicalJournal` journals, in the same transaction:
  - a valuation's gain: Dr biological assets, Cr fair value gain or loss (a loss the other way round);
  - a purchase: Dr biological assets, Cr proceeds clearing;
  - a sale, cull or harvest at a value: Dr proceeds clearing, Cr biological assets.

  So the account follows the groups' carrying amount after their opening values. As for other assets, opening values
  are not journalled. The default mapping gives the accounts, since groups have no category.
- **Summary:** `GET /biological-groups/summary` reconciles each group's quantity over a period:
  - opening, then what each kind of movement did, then closing;
  - with the value at the start and the end, and the gain or loss of the valuations in the period.

| Method | Path | Permission | What |
|---|---|---|---|
| GET | /biological-groups, /biological-groups/{id} | ASSET_VIEW | `?kind=&status=&branchId=&sector=`. |
| GET | /biological-groups/summary | ASSET_VIEW | `?from=&to=&branchId=&sector=` (the year so far by default). |
| POST, PATCH | /biological-groups[/{id}] | BIOLOGICAL_MANAGE | {code, name, kind, branchId, unit?, species?, locationId?, sectorCode?, startedOn?, openingQuantity?, openingValue?, note?}; PATCH with its version, `status` CLOSED, `clearLocation`. |
| GET, POST | /biological-groups/{id}/movements | ASSET_VIEW / BIOLOGICAL_MANAGE | {kind, quantity, movedOn?, unitPrice?, amount?, counterparty?, reason?, toGroupId?}. |
| GET, POST | /biological-groups/{id}/counts | ASSET_VIEW / BIOLOGICAL_MANAGE | {counted, countedOn?, note?}. |
| GET, POST | /biological-groups/{id}/valuations | ASSET_VIEW / BIOLOGICAL_VALUE | {pricePerUnit, costToSellPercent?, valuedOn?, source?, note?}. |

BIOLOGICAL_MANAGE goes to Owner, Admin, Asset Manager and Field Officer. BIOLOGICAL_VALUE goes to Owner, Admin and
Finance.

## Mobile sync (V91)

- **The feed** (`GET /sync/changes`) now also carries:
  - `inspection_template`: active checklists of no sector or of a sector the device sees;
  - `inspection`: inspections in progress in reach. The answers given so far stay on the server, so an inspection
    begun on the web and finished on the phone sends its remaining answers;
  - `customer_site`: active sites in reach;
  - `site_placement`: what is placed (or asked back) at those sites, of an asset in the member's branches and sectors
    (as the web), with `assetCode` and `assetName`. A site that enters the feed brings its placements; one that
    leaves takes them with it;
  - `bio_group`: active groups in reach, without the valuation (price, costs to sell, fair value, valued on). The
    web shows it; the phone has no use for it, so it stays on the server.
- **Push actions** (`POST /sync/push`), each with the web's permission and rules:
  - `INSPECTION_START`: `entityId` is the inspection's id, made on the device. `data` is the web's start
    `{templateId, assetId | locationId | featureId, contextType?, contextId?}`. The id of an inspection the member
    sees answers `duplicate`; one they cannot see is rejected 409 `ID_IN_USE`. Needs INSPECTION_PERFORM.
  - `INSPECTION_ANSWERS`: `data` is `{answers: [{key, value, note, mediaIds}]}`; the latest answer stands.
  - `INSPECTION_COMPLETE`: `data` is `{note?}`. It runs at the inspection's current version; gps fills lat and lng
    (unless the device sent either) and gives an inspected asset still in reach its position. It completes on the
    answers the server holds: the app sends it only once its answers were applied.
  - `SITE_AUDIT`: `entityId` is the site. `data` is the web's audit `{lines: [{assetId, found, note}], note?,
    inspectionTemplateId?}`; gps fills lat and lng. The audit is dated `occurredAt`, and only placements made by then
    are judged: an asset placed after the phone last synced is not marked missing. A later audit already recorded
    stays the placement's last. Needs SITE_AUDIT.
  - `BIOLOGICAL_COUNT`: `entityId` is the group. `data` is `{counted, countedOn?, note?}`; `countedOn` defaults to
    the day of `occurredAt`. Needs BIOLOGICAL_MANAGE.
- **Positions from scans:** a `STOCKTAKE_SCAN` that finds an asset, and a completed inspection of an asset, record the
  asset's position from the phone's gps (source SCAN), as of `occurredAt`. A position recorded later (set by hand
  meanwhile, or a newer scan) stays. Only a usable fix counts: a latitude and longitude in range, and an accuracy
  (when sent) of 0 to 1000 metres. Anything else leaves the position as it was, and the action still applies.
- **Limits:** the feed does not follow the sector packs' feature switches: a block switched off keeps syncing what it
  already holds (the push actions answer 404 `FEATURE_NOT_ENABLED`, as the web). A line or placement whose asset
  moves to another branch or sector is refreshed only when the line or placement itself changes (as movement items).
- **Tests:** `SyncPushServiceTest` (the actions, the positions, the permissions) and `SyncRulesTest` (a usable fix,
  the feed's tables).
- **Demo:** Kofi Adjei's phone at Ridgeview ("Kofi's Galaxy A15") has pushed the scans of the Annex term-end count,
  and the assets it found carry its positions (`DemoMobile`).

## Names, currency and idempotency

- **Names in the views:**
  - Inspections carry `subjectCode`, `subjectName`, `branchName` and `inspectorName`.
  - Bookings carry `thirdPartyName` and `memberName`; booking lists leave out `inspectionIds` (one booking has them).
- **Currency:** utilisation rows carry the bookings' `currency`.
- **Idempotency-Key** works on every create, including those under a record: `POST /biological-groups/{id}/movements`,
  `/counts`, `/valuations`, and `POST /sites/{id}/placements`, `/audits`.
