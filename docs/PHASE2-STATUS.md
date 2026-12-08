# Phase 2: status against the technical spec

Spec: "Technical Spec — Phase 2: Sector Framework and Asset Register" (an outline; the decisions below fill it in).
The Phase 0–1 carry-over items are tracked in [PHASE1-STATUS.md](PHASE1-STATUS.md).

**Done** means built and covered by tests; **Partial** says what is missing; **Not started** is still to build.

## Sectors and templates

- Done: the global catalogue (V18): `sector`, versioned `sector_template` (one current per sector),
  `template_category` (a tree by code) and `template_field`. Read only for `asset_app`.
- Done: seeds (V19), template version 1 of **Education** (19 categories, 23 fields) and **General Business**
  (13 categories, 18 fields). The trial is 30 days. `monthly_price` is NULL until the business sets the prices, and
  the sign-up screen shows no price while it is NULL.
- Done: `GET /sectors` (public, for the sign-up screen) and `GET /sectors/{code}`, which give the template's category
  tree and fields.
- Done: `GET /organisation/sectors` (ORG_VIEW) and `POST /organisation/sectors` `{"sectorCodes": [...]}`
  (SECTOR_MANAGE, opted into `Idempotency-Key`).
  - Enabling a sector copies its current template into the organisation's own `asset_category` tree
    (ltree labels `c1`, `c2`, ... from `org_counter`, depth at most 4), `field_definition` and `category_field`.
  - The sector starts as TRIAL, with `trial_ends_at` set.
  - Errors: 400 `SECTOR_UNKNOWN`; 409 `SECTOR_ALREADY_ENABLED`, also when two requests race. A failed request
    enables nothing.
  - The copy is native SQL, so one `SECTOR_ENABLED` audit event records the counts.
- Done: `GET /categories?sector=` (the trees, hidden ones flagged) and `GET /fields?sector=&categoryId=` (ASSET_VIEW).
  With a category, the answer holds the sector-wide fields, the category's own and those of the categories above it.
  Another organisation's category answers 404 `CATEGORY_NOT_FOUND`.
- Done: a required, non-skippable `sectors` step in `GET /setup/progress`, shown to whoever has SECTOR_MANAGE. The
  onboarding sector step is this step: sign-up itself takes no sectors.
- Done: the Phase 2 permissions and who holds them:

  | Permission | Roles |
  |---|---|
  | `SECTOR_MANAGE` | Owner, Admin |
  | `CATEGORY_MANAGE`, `ASSET_IMPORT` | Owner, Admin, Asset Manager |
  | `ASSET_CREATE`, `ASSET_EDIT`, `LABEL_PRINT` | Owner, Admin, Asset Manager, Field Officer |
  | `ASSET_VIEW` | every role |

  Support sessions (read and read-write) get `ASSET_VIEW` too, so support can see what the organisation
  registers. Nothing more of Phase 2 for now.

- Done: the four new tenant tables are in the V18 RLS loop and in `RowLevelSecurityTest`. `/sectors/{code}` is
  global and is left out of `CrossTenantApiTest`; `SectorCatalogueTest` covers the organisation's own data.
- Done (V28): sector-limited roles.
  - A member reaches every sector (`sector_scope` ALL, the default) or only those in `membership_sector`
    (SELECTED). The Owner always reaches every sector.
  - `AccessService.sectorScope()` and `requireSector()` apply it once per request.
  - Categories, fields, assets, media on assets, asset codes, imports, labels and scans of other sectors answer 404
    (`CATEGORY_NOT_FOUND`, `FIELD_NOT_FOUND`, `ASSET_NOT_FOUND`, `IMPORT_NOT_FOUND`, `SECTOR_NOT_FOUND`).
  - `PATCH /members/{id}` takes `sectorScope` and `sectorCodes`; `MemberView` gains `sectorScope` and
    `sectorCodes`. Errors: 400 `OWNER_ALL_SECTORS`, `SECTORS_REQUIRED`, `SECTOR_NOT_ENABLED`,
    `SECTOR_OUT_OF_SCOPE` (a manager limited to some sectors grants only those, never ALL), `CANNOT_CHANGE_SELF`.
  - Only someone who reaches every sector sets the default code pattern.
  - `membership_sector` has RLS and is in `RowLevelSecurityTest`.
- Done: the sector switcher. `PUT /me/active-sector` takes `{sectorCode}`, or null for All sectors; it is a view
  setting, like the active branch, and not audited. 404 `SECTOR_NOT_FOUND` for a sector that is not enabled or out
  of reach.
  - `SessionView` (`GET /me`, sign-in) gains `activeSector` (null: All sectors) and `accessibleSectors` (code and
    name, in catalogue order). `MembershipView` gains `sectorScope`.
  - When a member's scope no longer reaches their active sector, it goes back to All sectors.
- Done: the All sectors view, `GET /assets/summary` (ASSET_VIEW).
  - For every reachable sector, even one with no assets yet: the assets, the count per status and the cost per
    currency, plus a `total`.
  - Limited to branches and sectors in reach.
- Done (V36): sector scope on invitations. `POST /invitations` takes `sectorScope` (ALL or SELECTED) and
  `sectorCodes`, checked as a member edit is (`SECTORS_REQUIRED`, `SECTOR_NOT_ENABLED`, `SECTOR_OUT_OF_SCOPE`). A
  manager limited to some sectors invites into theirs by default, and sees and manages only invitations within them
  (404 otherwise). Accepting gives the sectors still enabled (none left: 400 `INVITATION_INVALID`), and the inviter
  must still reach them. The invitation view shows `sectorScope` and `sectorCodes`.
- Done later: plans and billing, trial expiry, and ending a sector (a cancelled or unpaid line becomes read only) in
  Phase 10 (`PHASE10-STATUS.md`); moving an organisation to a newer template version in Phase 9 (upgrade offers,
  `POST /organisation/sectors/{code}/upgrade`).

## Categories and fields

- Done: `FieldRules`, the rules of the eight field types in one place (unit tested in `FieldRulesTest`, the spec's
  "JSONB validation for every field type"):
  - which settings each type takes: `maxLength` and `pattern` for text; `min` and `max` for numbers and dates;
    options for SELECT and MULTI_SELECT;
  - which values an asset's `attributes` may hold: unknown keys and empty required fields are errors, and text is
    trimmed and SELECT values stored as the option is spelt.
  The category and field endpoints and the asset register will use it.
- Done: `POST /categories` and `PATCH /categories/{id}` (CATEGORY_MANAGE):
  - adds a category under a parent of the same sector, or at the top, at most 4 levels deep;
  - the code is given or made from the name (`Smart boards` becomes `SMART_BOARDS`, then `SMART_BOARDS_2`);
  - a PATCH renames, hides or reorders and sends the `version` it read;
  - the code never changes; categories are not moved or deleted yet.
- Done: `POST /fields` and `PATCH /fields/{id}` (CATEGORY_MANAGE):
  - custom fields with a key given or made from the label;
  - a PATCH changes the label, required flag, options, unit, settings (checked by `FieldRules`), help text, order,
    hidden flag and the categories the field belongs to (an empty list means the whole sector);
  - the key and type never change, so stored attributes stay readable.
- Errors: 400 `SECTOR_NOT_ENABLED`, `CATEGORY_TOO_DEEP`, `CODE_INVALID`, `KEY_INVALID`, `FIELD_SETTINGS_INVALID`,
  `VERSION_REQUIRED`; 404 `CATEGORY_NOT_FOUND`, `FIELD_NOT_FOUND`; 409 `CATEGORY_CODE_TAKEN`, `FIELD_KEY_TAKEN`
  (also when two requests race), `VERSION_CONFLICT`.
- Done: both create endpoints opted into `Idempotency-Key`. `CrossTenantApiTest` covers both PATCH endpoints with
  organisation B's ids. Saves go through JPA, so the audit log has the field diffs.
- For the asset register to decide: a hidden field is left out of the form and not required; whether options in use
  can be removed; whether moving or deleting a category is needed.

## Locations

- Done: `location` (V21), a tree per branch of four types, SITE > BUILDING > FLOOR > ROOM. A child is always of a
  later type than its parent, and levels may be skipped (a site may hold rooms), so a tree is at most four deep.
  - `path` is an ltree of location labels (`l1.l7`, from `org_counter`) within the branch, so moving a branch
    leaves its locations alone. A location never changes branch.
  - Fields: name, optional code (unique in the organisation, any case), Ghana Post GPS digital address (stored as
    `GA-183-8164`; `ga 183 8164` and `GA1838164` are accepted), GPS (both or neither, in range), notes.
  - `UNIQUE (organisation_id, id)` is there for the asset register's foreign key. The table is under RLS and in
    `RowLevelSecurityTest`.
- Done: the endpoints.

  | Endpoint | Permission | What it does |
  |---|---|---|
  | `GET /locations?view=tree&branchId=` | BRANCH_VIEW | One branch's tree; `includeClosed` |
  | `GET /locations` | BRANCH_VIEW | Paged over reachable branches; `branchId`, `type`, `status`, `q` (name or code), `sort` |
  | `GET /locations/{id}`, `/{id}/ancestors` | BRANCH_VIEW | One location; its breadcrumbs from the top of the branch |
  | `POST /locations` | LOCATION_MANAGE | `branchId`, or `parentId` (its branch is taken); opted into `Idempotency-Key` |
  | `PATCH /locations/{id}` | LOCATION_MANAGE | Name, code, type, digital address, GPS (`clearGps`), notes; sends `version` |
  | `POST /locations/{id}/move` | LOCATION_MANAGE | `{newParentId, version}`, within the branch; the subtree moves in one statement, audited as `LOCATION_MOVED` |
  | `POST /locations/{id}/close`, `/reopen` | LOCATION_MANAGE | Close one that holds no open locations; reopen when its parent is open |

  - Reach: a location is found only when its branch is reachable; anything else answers 404 `LOCATION_NOT_FOUND`.
  - The locations of a closed branch are read only (409 `BRANCH_CLOSED`).
  - Errors: 400 `BRANCH_REQUIRED`, `NAME_REQUIRED`, `TYPE_REQUIRED`, `LOCATION_TYPE_ORDER`, `LOCATION_BRANCH_MISMATCH`,
    `LOCATION_CYCLE`, `DIGITAL_ADDRESS_INVALID`, `GPS_INVALID`; 409 `LOCATION_CODE_TAKEN`, `LOCATION_CLOSED`,
    `LOCATION_HAS_OPEN_CHILDREN`, `PARENT_CLOSED`, `VERSION_CONFLICT`.
  - Changes to one branch's tree are serialised by a transaction-scoped advisory lock on the branch (not a row
    lock, so they never deadlock with branch changes or block inserts that reference the branch).
- Done: `LOCATION_MANAGE` for Owner, Admin and Asset Manager. Support sessions get nothing new.
- Done: for the asset register, `LocationService.requireReachable(id)` gives a `LocationRef` (id, branch, path,
  type, open) or 404, and `requireUnderBranch(locationId, branchId)` adds 400 `LOCATION_BRANCH_MISMATCH`.
- Tests: unit tests only (`LocationRulesTest`, `LocationServiceTest`, `ModuleBoundaryTest`). Integration tests are
  not written or run, by instruction; `CrossTenantApiTest` and `RowLevelSecurityTest` got their location entries
  but were not run.
- Done: closing a location that still holds assets (not disposed of) is 409 `LOCATION_HAS_ASSETS` (`AssetOccupancy`).
- Done later: the map view, in Phase 9 (`PHASE9-SHARED-BLOCKS.md`).

## Asset register and event ledger

- Done: `asset` (V22), with the common columns (sector, category, branch, optional location and custodian, code, tag code (a
  pre-printed barcode or RFID tag, unique per organisation), name,
  description, status, acquired and current condition, acquisition date, cost, currency, supplier, invoice number)
  and `attributes` jsonb.
  - Every reference is an `(organisation_id, ...)` pair. The location's reference carries the branch too, so an
    asset is never placed in another branch's room, and its category must be of the asset's sector.
  - RLS is on, and the table is in `RowLevelSecurityTest`.
- Done: `asset_event`, the append-only ledger: `asset_app` may insert and read it, never change it.
  - Events are numbered 1, 2, 3 ... per asset (unique), and written in the same transaction as the asset row.
  - REGISTERED holds the asset as registered; UPDATED holds `{"field": [old, new]}`, with one entry per attribute
    (`attributes.serial_number`).
  - An edit that changes nothing writes no event and keeps the version.
- Done: `GET /assets` (ASSET_VIEW, paged).
  - Filters: `sector`, `categoryId` (the categories below included), `branchId`, `status` and `q` (name, code or tag code).
  - Only known columns can be sorted on. Only reachable branches are listed.
- Done: `POST /assets` (ASSET_CREATE, `Idempotency-Key`).
  - The branch is picked automatically when the person reaches only one open branch, else 400 `BRANCH_REQUIRED`.
  - The location must be open and of that branch (`LocationService.requireUnderBranch`). The custodian must be an
    active member.
  - The attributes are checked against the category's visible fields by `FieldRules`. 400 `ATTRIBUTES_INVALID`
    lists the errors by field in `data`, through the new optional `data` of `ApiError`.
- Done: `GET /assets/{id}` and `GET /assets/{id}/events` (ASSET_VIEW), and `PATCH /assets/{id}` (ASSET_EDIT).
  - A PATCH sends the `version` it read, names values to empty in `clear`, and replaces `attributes` whole.
  - The attributes are checked again when they or the category change; the category stays within the asset's sector.
  - The branch is not changed here: a transfer is its own workflow.
  - `DISPOSED` is not settable by an edit, and a disposed asset is read only.
- Errors:
  - 404: `ASSET_NOT_FOUND` (also out of reach or another organisation), `CATEGORY_NOT_FOUND`, `BRANCH_NOT_FOUND`,
    `LOCATION_NOT_FOUND`, `NOT_FOUND` (custodian).
  - 400: `CATEGORY_REQUIRED`, `CATEGORY_HIDDEN`, `CATEGORY_SECTOR_MISMATCH`, `BRANCH_REQUIRED`, `NO_OPEN_BRANCH`,
    `LOCATION_BRANCH_MISMATCH`, `CUSTODIAN_INACTIVE`, `STATUS_NOT_ALLOWED`, `CODE_INVALID`, `NAME_REQUIRED`,
    `COST_INVALID`, `CURRENCY_INVALID`, `CLEAR_NOT_ALLOWED`, `VERSION_REQUIRED`, `SORT_INVALID`.
  - 409: `SECTOR_INACTIVE`, `BRANCH_CLOSED`, `LOCATION_CLOSED`, `ASSET_CODE_TAKEN`, `TAG_CODE_TAKEN` (concurrent requests
    too),
    `ASSET_DISPOSED`, `VERSION_CONFLICT`.
- Done: media on assets. `AssetMediaTargets` tells the media module that a file on an asset or one of its events
  is seen by whoever reaches the asset's branch; it depends on no service, so there is no bean cycle.
  - `GET /assets/{id}/media` and `GET /assets/{id}/events/{eventId}/media` (ASSET_VIEW) list the files.
  - `POST /assets/{id}/media` and `POST /assets/{id}/events/{eventId}/media` (ASSET_EDIT) take
    `{mediaId, lock?}`: an uploaded, confirmed file of one's own. `lock` (default false on an asset, true on an
    event) makes it evidence.
  - Each new attachment is a `MEDIA_ATTACHED` event in the ledger (V25): `{mediaId, kind, fileName, locked,
    eventId?}`. Attaching a file already on the same record changes nothing.
  - Errors: 404 `ASSET_NOT_FOUND`, `EVENT_NOT_FOUND` (an event of another asset too), `MEDIA_NOT_FOUND`; 400
    `MEDIA_REQUIRED`; 409 `MEDIA_ATTACHED` (on another record), `ASSET_DISPOSED`.
  - `CrossTenantApiTest` gets B's event id for the event media routes (not run).
- Done, for the label module: `AssetService.labelInfo(ids)`, the label data of up to 500 reachable assets in the
  order asked (404 if any one is out of reach), and `AssetService.scan(code)`, the reachable assets a current code,
  former code or tag code stands for.
- Done: a location still holding assets that are not disposed of cannot be closed (409 `LOCATION_HAS_ASSETS`). This
  goes through a `LocationOccupancy` hook that the asset module implements, so the location module knows nothing of
  assets.
- Tests: unit tests only (`AssetRulesTest`, `AssetControllerTest`, `ModuleBoundaryTest`, `LocationServiceTest`).
  Integration tests were neither written nor run, by instruction. `CrossTenantApiTest` (B's asset and its events) and
  `RowLevelSecurityTest` (asset, asset_event) got their entries but were not run.
- Done in Phase 3: the workflow event types (custody, moves, condition, damage, movements, stock-take, exits);
  search and saved views (below).
- Done: removing an option of a choice field that assets (not disposed of) still hold is 409 `OPTION_IN_USE`, with
  how many assets hold each option in `data` (`PATCH /fields/{id}`). The asset module answers through the
  catalogue's `FieldUsage` hook.

## Media

- Done: `media` (V23), photos, short videos and documents. A row exists only after the upload is confirmed.

  | Kind | Types (by the file's first bytes) | At most |
  |---|---|---|
  | PHOTO | PNG, JPEG, WebP, HEIC | 15 MB |
  | VIDEO | MP4, QuickTime | 25 MB |
  | DOCUMENT | PDF, PNG, JPEG | 20 MB |

  - Upload: `POST /media/upload-url` `{kind, contentType, size}` gives a pre-signed ticket; the client PUTs the
    file and then sends `POST /media` `{kind, key, fileName?, caption?, sha256?}` (opted into `Idempotency-Key`).
    The API checks the key's prefix, size and signature, computes the SHA-256, and with a client `sha256` the bytes
    must match (400 `CHECKSUM_MISMATCH`). Every confirm copies to a fresh final key, so a reused upload link can
    never overwrite a confirmed file (this also fixes the logo and verification uploads). The storage work runs
    outside the database transaction; the row is written in a short one and the object removed if that fails.
  - Reading: `GET /media/{id}` and `GET /media/{id}/download-url` (a link for five minutes); the storage key is never
    sent. `GET /media/unattached` lists your own files not yet attached.
  - Changing: `PATCH /media/{id}` `{caption, version}` and `DELETE /media/{id}?version=` (the object goes after the
    commit); both need the version (400 `VERSION_REQUIRED`, 409 `VERSION_CONFLICT`).
  - Who sees a file: unattached, only its uploader; attached, whoever can see the record it is on, as the owning
    module answers through `MediaTargets`. Anything else is 404 `MEDIA_NOT_FOUND`.
  - Permissions: upload, caption and delete need `ASSET_CREATE` or `ASSET_EDIT` (a file on a record needs
    `ASSET_EDIT`, else 403); reading needs `ASSET_VIEW`.
  - Locking: a locked file is evidence (409 `MEDIA_LOCKED`), and a trigger refuses any update or delete of its row.
- Done: for the asset register, `MediaService.attach(mediaId, targetType, targetId, lock)` (`asset` or
  `asset_event`; 404 for a file that is not the caller's own unattached upload or is on a record they cannot see,
  409 `MEDIA_ATTACHED` if it is on another one) and `listFor(targetType, targetId)`. The asset module implements
  `MediaTargets` and adds `/assets/{id}/media`.
- Tests: unit tests only (`MediaServiceTest`, `MediaRulesTest`, `UploadsSniffTest`, `ModuleBoundaryTest`).
  `media` is in `RowLevelSecurityTest` (a photo seeded per organisation) and in `CrossTenantApiTest` (B uploads and
  confirms a photo through the local store); both compile but were not run, by instruction.
- Not yet:
  - Confirming reads the whole file into memory: streaming, ranged sniffing and a server-side copy would allow
    longer videos.
- Done: a rate limit on uploads, per member: upload tickets and confirmations together, 120 a minute by default
  (`pointregister.rate-limits.uploads-per-minute`), 429 with `Retry-After`.
- Done: uploading is open to every role that sends evidence (custody, condition, exits, movement dispatch and
  receipt), not only asset creators and editors.

## Asset codes

- Done (V24): `asset_code_alias`, the code registry. It holds every code an asset has had: CURRENT, ALIAS (a former
  code that scans still find) or RETIRED (a disposed asset's).
  - `UNIQUE (organisation_id, scope_key, code)` covers all three kinds, so no code is ever given to two assets, at once
    or later. Each asset has one CURRENT code.
  - The app may not delete registry rows. `asset.code` keeps the current code for lists and search, and the old
    org-wide `uq_asset_code` index is gone.
- Done: the uniqueness scope (`asset_code_setting`): ORGANISATION (default), SECTOR or BRANCH.
  `PUT /asset-codes/scope` (ORG_MANAGE) can change it only before the first code exists (409 `CODE_SCOPE_LOCKED`).
- Done: code patterns (`code_pattern`), per sector or a default for all, set with `PUT /asset-codes/patterns`
  (CATEGORY_MANAGE); a blank pattern removes it.
  - Tokens: `{SECTOR}`, `{BRANCH}` (its code, else its label), `{CAT}`, `{YYYY}`, `{YY}`, and exactly one `{SEQ:n}`.
  - The built-in default is `{CAT}-{SEQ:5}` (STUDENT_FURNITURE-00001).
  - Patterns are checked: known tokens, the code alphabet, starting with a letter or digit, and at most 60 characters
    even with 20-character codes and a 10-digit count. A bad one is 400 `CODE_PATTERN_INVALID`.
- Done: locked counters (`code_counter`), one per scope and rendered prefix, taken with a row-locked upsert. A number
  already typed by hand is skipped.
- Done: on `POST /assets` the code is typed or, when left out, generated. It is claimed in the same transaction by an
  insert that skips a taken code, so concurrent registrations never share one.
  - Codes are stored in capitals, 1 to 60 of `A-Z 0-9 - _ / .`.
  - Errors: 400 `ASSET_CODE_INVALID`; 409 `ASSET_CODE_TAKEN` (also for a former or retired code),
    `CODE_PATTERN_EXHAUSTED`.
- Done: on `PATCH /assets/{id}` a new `code` makes the old one an alias. Going back to one of its own aliases is
  allowed. A code can no longer be cleared.
- Done: `GET /asset-codes/settings` (ASSET_VIEW), `POST /asset-codes/generate` (ASSET_CREATE) and
  `GET /asset-codes/check` (ASSET_VIEW).
  - `generate` takes `{categoryId, branchId?}` and returns `{code}`, the code the next asset would get; nothing is
    reserved.
  - `check` takes `?code=&categoryId=&branchId=` and returns `{code, valid, available, message}`. With `&assetId=`
    (an edit), the asset's own current code and aliases count as available, and its category and branch are the
    defaults.
- Ready for later work: `AssetCodeService.resolve(code)` (current or alias, for scan) and `retire(assetId)` (for
  disposal).
- Tests: unit tests only (`AssetCodesTest`, `AssetRulesTest`, `ModuleBoundaryTest`). Integration tests were neither
  written nor run, by instruction. `RowLevelSecurityTest` got the four tables but was not run. The concurrency test in
  the spec ("code uniqueness under concurrency for each scope") needs the database and is left to the integration
  suite.
- Done in Phase 3 (the movements work): under BRANCH scope a received asset's code follows it to the new branch
  (the old one stays its alias); a code taken there stops the receipt first.

## Labels and scan

- Done: `POST /labels` (LABEL_PRINT) `{assetIds, layout?, symbol?, skip?}` answers a PDF (`asset-labels.pdf`,
  headers `X-Label-Count` and `X-Page-Count`), drawn with Apache PDFBox and ZXing. No migration.

  | Layout | Labels | Size |
  |---|---|---|
  | `A4_3X8` (default) | 24 per A4 sheet | 63.5 x 33.9 mm |
  | `A4_2X7` | 14 per A4 sheet | 99.1 x 38.1 mm |
  | `THERMAL_50X25` | one per page | 50 x 25 mm |
  | `THERMAL_62X29` | one per page | 62 x 29 mm |

  - Each label: a QR code (default) or a Code 128 barcode with its quiet zone, then the organisation, the asset's
    name, its code (shrunk to fit, never cut) and branch - category. The code is the asset code, or else its tag
    code.
  - The QR holds `<APP_WEB_URL>/scan/<code>?o=<organisation code>`, so a phone camera opens the web app. `o` only
    lets the app offer to switch organisation; lookups never use it.
  - `skip` leaves used positions empty on the first A4 sheet. An asset listed twice gets one label.
  - Errors:
    - 400 `ASSETS_REQUIRED`, `TOO_MANY_ASSETS` (past 500), `SKIP_OUT_OF_RANGE`;
    - 400 `ASSET_CODE_MISSING`, `CODE_NOT_BARCODABLE` (Code 128 holds printable ASCII only),
      `BARCODE_TOO_DENSE` (bars under 0.19 mm on A4 or 0.25 mm on thermal: use QR or a wider label); these three
      name the assets in `data`;
    - 404 `ASSET_NOT_FOUND` when any asset is out of reach.
  - The PDF is drawn outside any transaction; each print is audited as `LABELS_PRINTED` (count, layout, symbol,
    asset ids).
  - Errors from any endpoint are now always JSON, whatever the `Accept` header, so a PDF client still gets its
    error code.
- Done: `GET /scan/{code}` and `GET /scan?value=` (ASSET_VIEW): the reachable assets a code stands for (current
  code, former code or tag code; more than one under sector or branch scope), or 404 `SCAN_NOT_FOUND`.
  - `value` also takes the whole URL a QR holds. Codes with `/` or `%` must use `?value=`, since the firewall
    refuses them in a path.
- Tests: unit tests only (`LabelSheetTest`, `LabelServiceTest`, `LabelRulesTest`, `ModuleBoundaryTest`).
  `CrossTenantApiTest` gets B's asset code for `/scan/{code}`; it compiles but was not run.
- Done: a rate limit on `POST /labels`, per member, 10 sheets a minute by default
  (`pointregister.rate-limits.labels-per-minute`).
- Done (V90): label templates per organisation, `label_template` (RLS; `RowLevelSecurityTest`), at `/label-templates`.
  - A template has a name, a layout, a symbol, `showLogo` (the organisation's logo in the top right corner; none
    while it has no logo, and one that can't be read is left out) and 1 to 4 `lines`, top to bottom (`LabelLines`):
    ORGANISATION, NAME, CODE (always exactly once), BRANCH_CATEGORY, BRANCH, CATEGORY, LOCATION, TAG_CODE, SECTOR or
    `field:<key>` (printed "Label: value"; lists joined with ", ", yes/no as Yes or No).
  - Reading: `GET /label-templates` (the default first), `GET /label-templates/{id}` and `GET /label-templates/lines`
    (the fixed lines and a `field:<key>` per visible field of the organisation's sectors) take LABEL_PRINT.
  - Changing takes LABEL_TEMPLATE_MANAGE (new; Owner, Admin and Asset manager):
    - `POST` (opted into `Idempotency-Key`);
    - `PATCH /{id}` with the version;
    - `POST /{id}/default {version}`;
    - `DELETE /{id}?version=`.
  - The first template is the default, and there is at most one default (a partial unique index). Removing the
    default makes the oldest template left the default; two defaults set at the same moment answer 409
    `VERSION_CONFLICT` to one of them. Names are unique
    ignoring case; an organisation keeps at most 30 templates. Changes are logged by the audit listener.
  - Errors: 400 `NAME_REQUIRED`, `NAME_TOO_LONG`, `LINES_INVALID`, `TOO_MANY_TEMPLATES`, `VERSION_REQUIRED`; 404
    `TEMPLATE_NOT_FOUND`; 409 `VERSION_CONFLICT`, `TEMPLATE_NAME_TAKEN`.
  - `POST /labels {templateId?}` prints with the template named, else the default, else the standard label. A layout
    or symbol sent wins over the template's. A field line whose field was removed since is left out, and
    `LABELS_PRINTED` records the `templateId`.
  - Without templates nothing changes: the standard lines are ORGANISATION, NAME, CODE, BRANCH_CATEGORY.
  - Demo: Ridgeview has "Asset sheet" (the default), "Thermal with logo" and "Barcode with serial" (`DemoLabels`).
  - `/label-templates` is in the API keys' register area (`ApiScopes`).
  - Tests: `LabelLinesTest`, `LabelServiceTest` (a template's lines and logo in the PDF). `CrossTenantApiTest` needs
    an idsOfB line for `/label-templates/{id}` (sent to the core session).
- Done: barcode bars snapped to whole thermal dots. On thermal layouts every module (Code 128 bars and QR cells) is
  rounded down to whole 203 dpi dots (0.125 mm), so bars of one width print alike. `BARCODE_TOO_DENSE` compares the
  snapped width, so a code needs at least 2 dots a bar.

## Excel import

- Done (V26): `import_job` (VALIDATED, INVALID or IMPORTED, with the row, error and import counts) and
  `import_row_error` (row, column key, message). RLS is on; both are in `RowLevelSecurityTest`. The code registry's
  reference to the asset is now `DEFERRABLE INITIALLY DEFERRED`, so an imported row claims its code before its
  asset row is written.
- Done: `GET /imports/template?sector=` (ASSET_IMPORT), the sector's workbook (Apache POI 5.5.1).
  - Sheet Assets, row 1: the column names people read (`*` marks a required column, a comment gives the format).
  - Sheet Assets, row 2: the keys the import reads: `category`, `name`, `code`, `tag_code`, `branch`, `location`,
    `status`, `acquired_condition`, `current_condition`, `acquisition_date`, `acquisition_cost`, `currency`,
    `supplier`, `invoice_number`, `description`, then `f.<field key>` for each visible field of the sector.
  - Data starts on row 3. Drop-down lists are offered for categories, branches, statuses, conditions, options and
    yes/no.
  - Help sheets: Categories (code and path), Fields (type, options, unit, limits) and Branches.
- Done: `POST /imports/upload-url` takes `{size}`: an .xlsx of at most 10 MB. `Uploads` now recognises a workbook
  by its ZIP signature and its `xl/workbook.xml` part. `Uploads.read` reads a confirmed file again.
- Done: `POST /imports` (`Idempotency-Key`) takes `{sectorCode, key, fileName?}`. It checks every row and answers
  201 with the job and its report: `problems` holds the first 1000, by row and column, and `errorCount` all of them.
  - File problems are reported on row 0: not a workbook, no keys in row 2, a key twice, an unknown column, a
    missing `category` or `name` column, no rows, or more than 10,000 rows.
  - Row checks:
    - the category must be one of the sector's visible categories;
    - the branch is matched by code, label or a name no other branch shares, among the open branches the importer
      reaches, and may be empty when there is only one;
    - the location is matched by code and must be open and of that branch;
    - status and conditions are read as people write them ("under repair"), and DISPOSED is refused;
    - dates may be date cells, yyyy-mm-dd or dd/mm/yyyy;
    - cost, currency, codes and tag codes may not repeat within the file or match one already in use;
    - each field value is converted for its type (MULTI_SELECT is split on `;` or `,`) and then checked by
      `FieldRules`.
  - The checks are pure (`ImportCheck`, `ImportRules`, `ImportSheet`). The organisation's categories, fields,
    branches, locations, tags and typed codes are loaded once per file.
- Done: `GET /imports` (the latest 50) and `GET /imports/{id}` (with its report).
- Done: `POST /imports/{id}/commit` reads and checks the file again.
  - If the register changed so that a row no longer fits, nothing is imported and the job is INVALID with the new
    report (200).
  - Otherwise every row is registered in one transaction, all or nothing. Rows with typed codes go first; the others
    get generated codes. Each row is a code claim, the asset row and its REGISTERED event (with `importRow`), written
    with native SQL. One `ASSETS_IMPORTED` audit event stands for the batch.
  - 409 `IMPORT_DONE` and `IMPORT_NOT_VALIDATED`; 404 `IMPORT_NOT_FOUND`; 400 `SECTOR_NOT_ENABLED`; 409
    `SECTOR_INACTIVE`. A concurrent commit of the same job waits on its row lock and then sees IMPORTED.
- Tests: unit tests only (`ImportRulesTest`, `ImportSheetTest`, `ImportCheckTest`, `ModuleBoundaryTest`). Integration
  tests were neither written nor run, by instruction. `CrossTenantApiTest` gets B's import (a one-row workbook) and
  `RowLevelSecurityTest` the two tables, neither run. The spec's "10,000 rows in under 2 minutes" needs the database
  and is not measured yet.
- Done: a `custodian` column, the email of an active member (else "No active member has the email ...").
- Done: updating existing assets from a sheet (`import_job.mode` CREATE | UPDATE; UPDATE needs ASSET_EDIT too, else
  403 `FORBIDDEN`).
  - `GET /imports/template?sector=&mode=UPDATE&branchId=` is the update sheet. It is filled with the sector's assets
    in reach (a branch and below when given; not those that left the organisation), at most 5,000, by code. A "Read
    me" sheet says how it works, and whether assets were left out (then make a sheet per branch). Each row shows its
    current values and its `version`; multi-select fields are joined with "; " and yes/no fields read Yes or No.
  - `POST /imports {mode: "UPDATE"}` checks each row (`ImportUpdateCheck`, pure). A row finds its asset by code, and
    by branch when the code is used in two. A blank cell keeps the value, and `(clear)` empties one the form may
    empty, fields included. A cell equal to the asset's value is no change, so a row sent back untouched changes
    nothing and is not checked again (even with a hidden category, or a field that became required since). Changed
    fields merge onto the stored ones and are checked against the (new) category; a field the new category lacks is
    dropped.
  - Refused:
    - a missing or older `version` (the column and each row's value are required: the asset changed since the sheet
      was made, so stale cells never overwrite newer values);
    - a branch other than the asset's (a branch changes by a movement);
    - the code or currency columns;
    - the same asset twice;
    - a tag another asset has (so moving a tag between assets takes two uploads: clear it, then give it);
    - a status the form refuses;
    - an asset that left the organisation.
  - The commit checks the file again, then applies each row through `AssetService.change`, the asset form's own edit:
    holds, custody, billing and the UPDATED event with its diff. An edit that a row's asset now refuses undoes the
    whole update; the error's message starts "Row n (CODE):" with data `{row, assetCode, assetId}` (`RowFailed`, the one
    ApiError the commit rolls back on). Rows that change nothing are skipped. The assets read for the check are kept out
    of the persistence context, and the edited ones are flushed and cleared every 200, so 5,000 rows stay linear.
    `importedCount` is the assets that changed. One `ASSETS_UPDATED_BY_IMPORT`
    audit event stands for the batch. `ImportUpdateCheckTest`.
  - Demo data: the update sheet is made from the demo register itself, so nothing new is seeded.
- Not yet: Nginx's proxy timeout for the commit request (a large import may take over a minute).

## Search and saved views

- Done: `POST /assets/search` (ASSET_VIEW) `{filter, page, size, sort?, descending?}` gives a page of assets, within
  the person's reach. All parts of the filter hold together:

  | Filter | Matches |
  |---|---|
  | `q` | name, code, tag code or description containing it (ignoring case, `%` and `_` literal) |
  | `sector`, `categoryId`, `branchId`, `locationId` | that one and everything below it |
  | `custodianMembershipId` | that custodian |
  | `statuses`, `conditions` | any of them (current condition) |
  | `acquiredFrom`/`acquiredTo`, `costMin`/`costMax` | inclusive ranges |
  | `hasCode`, `hasPhoto` | with (true) or without (false) |
  | `attributes` | by field key of the sector: TEXT contains, numbers and dates `{min, max}`, BOOLEAN true or false, SELECT and MULTI_SELECT any of the given options |

  - Sorts: name, code, createdAt, updatedAt, acquisitionDate, acquisitionCost or status; newest first by default.
  - One native query (AssetSearchSql): values, attribute keys and patterns are all parameters, and the sort comes
    from a fixed list. Field keys are checked against the sector's definitions; options are matched as the field
    spells them, ignoring case.
  - Errors: 400 `FILTER_INVALID`, `FIELD_UNKNOWN`, `SECTOR_REQUIRED` (attributes without a sector); 404
    `BRANCH_NOT_FOUND`, `LOCATION_NOT_FOUND`, `CATEGORY_NOT_FOUND` for one out of reach or of another
    organisation.
- Done: saved views (V27, `saved_view`), at `/saved-views` (ASSET_VIEW).
  - `GET` lists your views first, then the shared ones; `POST` `{name, shared?, filter?, columns?, sort?,
    descending?}` (opted into `Idempotency-Key`); `GET /{id}`; `PATCH /{id}` with the version; `DELETE /{id}?version=`.
  - `GET /{id}/assets?page&size` runs the view with the runner's own reach. Something it names that the runner
    cannot reach gives an empty page, not 404; a stored filter that can no longer be read gives 409
    `VIEW_FILTER_UNREADABLE`.
  - A view is its owner's. A private one is 404 to others, and only the owner changes it (403). A shared view left
    behind can also be removed by an Owner or Admin (SECTOR_MANAGE). Support sessions read shared views and keep
    none (403 `NOT_IN_SUPPORT_SESSION`).
  - Columns are the list's own keys or `attr:<field key>`, at most 30. Names are unique per owner, ignoring case
    (409 `VIEW_NAME_TAKEN`), and an owner keeps at most 50 views.
  - Errors: 400 `NAME_REQUIRED`, `NAME_TOO_LONG`, `COLUMN_UNKNOWN`, `TOO_MANY_COLUMNS`, `TOO_MANY_VIEWS`,
    `VERSION_REQUIRED`; 404 `VIEW_NOT_FOUND`; 409 `VERSION_CONFLICT`.
- Tests: unit tests only (`AssetSearchSqlTest`, `SavedViewServiceTest`, `SavedViewRulesTest`, `ModuleBoundaryTest`).
  `saved_view` is in `RowLevelSecurityTest`, and `CrossTenantApiTest` gets B's view; they compile but were not run.
- Done: the sector limit of members (V28). Search finds only assets of the sectors the member reaches. A filter
  naming another sector answers 404 `SECTOR_NOT_FOUND`, and naming a category of one 404 `CATEGORY_NOT_FOUND`;
  its fields are never read. A saved view of such a sector still lists, and running it gives an empty page.
- Done: full-text ranking.
  - A search of several words also matches every word as a prefix of a word of the name or description, in any
    order: "dell laptop" finds "Dell Latitude laptop". That is `to_tsvector('simple', ...) @@ to_tsquery` of letters
    and digits only, so nothing typed reaches the query syntax. One term ("DSK-1") is matched as text, as before.
  - With `q` and no sort, results come by relevance:
    1. the asset whose code or tag is the text;
    2. then codes or names starting with it;
    3. then `ts_rank` on the name and description;
    4. then the newest.
  - `sort: "relevance"` asks for it explicitly; any other sort wins.
  - No index: the text match already reads the filtered rows. A GIN index waits for a measured need (V91 is held).

## Required evidence

- Done (V29, V30): `evidence_rule`. A rule says that events of a type (`REGISTERED` or `UPDATED`; transfers, checks
  and disposal join with their workflows) need at least `min_count` (1 to 10) locked files of a kind (PHOTO, VIDEO,
  DOCUMENT) or of any kind.
  - It applies to every sector, one sector, or one category and the categories below it. The category reference
    carries the sector. RLS is on.
  - One active rule per sector, category, event type and kind (unique index; 409 `EVIDENCE_RULE_EXISTS`).
- How rules work:
  - Evidence is the locked files on a ledger event; files on the asset itself are its photos and documents.
  - Every covering rule must hold on its own; they are not added up. An any-kind rule counts every locked file, also
    those that meet a kind rule.
  - A rule covers events from its creation on (`occurred_at >= created_at`), so a new rule never turns past events
    incomplete. It uses the asset's sector and category as they are now.
  - A rule whose category was removed covers nothing.
  - A rule never blocks an event: a photo is often taken after registering, and the status shows what is missing.
- Done: `GET /evidence-rules` (ASSET_VIEW) and `POST` / `PATCH /evidence-rules/{id}` (CATEGORY_MANAGE; version;
  `active: false` switches a rule off, `anyKind: true` drops the kind). Every input is checked before anything is
  written.
  - Rules of sectors out of reach do not exist for the person. Reach is checked before whether the sector is enabled,
    so a limited member cannot tell the two apart.
  - A rule for every sector is set or changed only by someone who reaches them all (403 `SECTOR_OUT_OF_SCOPE`).
  - Errors: 400 `EVENT_TYPE_INVALID`, `MIN_COUNT_INVALID`, `DESCRIPTION_TOO_LONG`, `SECTOR_REQUIRED`,
    `SECTOR_NOT_ENABLED`, `VERSION_REQUIRED`; 404 `SECTOR_NOT_FOUND`, `CATEGORY_NOT_FOUND`, `EVIDENCE_RULE_NOT_FOUND`;
    409 `SECTOR_INACTIVE`, `VERSION_CONFLICT`, `EVIDENCE_RULE_EXISTS`.
- Done: `GET /assets/{id}/evidence` (ASSET_VIEW) answers `{assetId, complete, closed, events: [{eventId, seq, type,
  occurredAt, checks: [{ruleId, description, kind, minCount, have, met}], files: [{mediaId, kind, fileName, sha256,
  lockedAt}], complete}]}`.
  - Only REGISTERED and UPDATED events are listed.
  - A disposed asset is `closed` and counts as complete: nothing more can be added.
- Done: `POST /evidence` (ASSET_EDIT) takes `{eventId, mediaId}` and attaches the file to a REGISTERED or UPDATED event,
  locked. It goes through the same checks as `POST /assets/{id}/events/{eventId}/media`.
  - Errors: 400 `EVENT_REQUIRED`, `MEDIA_REQUIRED`, `EVENT_TYPE_INVALID`; 404 `EVENT_NOT_FOUND` (also for another
    organisation's event, or one on an asset out of reach).
- Done: a file locked later (attached unlocked, then locked as evidence) gets a `MEDIA_LOCKED` ledger event.
- Tests: unit tests only (`EvidenceRulesTest`, `EvidenceServiceTest`, `ModuleBoundaryTest`). Integration tests were
  neither written nor run. `CrossTenantApiTest` does not cover `POST /evidence`, whose ids are in the body: B's event
  with A's token, and A's event with B's file, should both answer 404.
- Done: `GET /evidence/missing?sector=&branchId=` (ASSET_VIEW), a page of the reachable assets (not disposed of)
  with an event whose required evidence falls short, by name. One query per active rule.
- Done in Phase 3: evidence rules may name the workflow events (assigned, damage reported, disposed ...).
## Not started

Nothing else of the spec's outline. What is left is in the "Not yet" lines of each section above.
