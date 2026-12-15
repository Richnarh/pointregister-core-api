# API gaps: where the code departs from a spec

Each entry names the spec, the section, what the spec says and what was built instead, and why.

## Privacy and legal compliance (Ghana Act 843)

Spec: https://claude.ai/artifact/8jFEAzJSigMR9hRei2A8zf

- **Two kinds of data request.** A person's request about their own account goes to Point Register
  (`/me/data-requests`, table `account_request`, answered in the platform console). A request to an organisation about
  the personal data it holds is that organisation's (`/data-requests`, table `data_request`, tenant RLS). One table
  with a nullable organisation would break `@TenantId` and the tenant policies.
- **Table names.** The copy of a person's data is `account_export` (`/me/data-export`): `data_export` was taken by the
  organisation's whole export (V39).
- **Account erasure is immediate**, not after 30 days: `DELETE /me` (a sign-in within the last 10 minutes)
  de-identifies at once and blocks sign-in. An owner hands ownership over first (409 `OWNER_MUST_HAND_OVER`) rather than
  the organisation being closed with the account. The person shows as "Former member XXXXXXXX" (the last 8 hex digits
  of their id); in records' created-by and updated-by their email becomes `former-member:XXXXXXXX`. The organisation's
  audit log keeps the email (it is the organisation's record of who did what).
- **One legal document: the Terms of Service** (a decision of 2026-12-14). The spec's privacy policy, cookie notice and
  data processing agreement are withdrawn; section 4 of the terms summarises each (how customer data is processed,
  personal data about the account holder, cookies). V99 adds the terms 0.2-draft with that section. The 0.1-draft rows
  of the other three stay on record (published versions never change) but `/legal/privacy`, `/legal/cookies` and
  `/legal/dpa` answer 404, and the console drafts and publishes the terms only (404 for the others).
  - Sign-up, Google/Apple sign-up and invitations ask for `acceptedLegal: [{type: "terms", version}]` only (other
    types sent are ignored); `/me/legal/accept` takes the terms only (400 `LEGAL_DOCUMENT_INVALID` for the others).
  - Every person accepts the terms for themselves; an owner also for the organisation.
  - Legal to confirm that the summary is enough for Act 843 (s.27, informing people; s.30, the written processing
    contract with each customer): the full texts were the spec's way of meeting them.
- **Acceptance at an invitation** asks for the terms, and not again when the person has already accepted the current
  version.
- **The 451 gate** leaves open `/me/legal` and `/me/legal/accept` and every public route (sign-out, the legal pages).
  `GET /me` is gated too: the web app reads what to accept from the 451 body's `data.required`. Support sessions are
  never gated (no person to accept).
- **The drafts.** V98 published the four documents as `0.1-draft` (V99: the terms only, 0.2-draft), effective 2026-12-14, `requiresAcceptance` false, so
  sign-up asks for them but nobody is locked out. Publishing a reviewed version with `requiresAcceptance` gates everyone
  from its effective date (at least 30 days later).
- **What erasure keeps.** The asset history (`asset_event`: its `created_by` and `actor_email`, append-only since V22),
  movement steps' `actor_email` and transfers' `actor_name` keep the person's email or name, like the audit log: they
  are the organisation's evidence of who handled an asset. Their requests about their own data (`account_request`,
  with their email) are kept 3 years after closing. Everything else that identifies them goes: email, name, phone,
  password, linked accounts, second factors, sessions, SMS consents, mail still waiting to go, their invitations'
  address, privacy settings and data exports. Legal to confirm the legal hold.
- **IP addresses in the audit log.** Refresh tokens (sessions, with their IP) are deleted 12 months after they end, but
  the audit log's `SIGN_IN` rows keep `ip` and `user_agent` for the life of the organisation: the log is append-only
  for the API's connection. Blanking them after 12 months needs an owner-run function (a later migration).
- **Routing a request to an organisation.** Point Register staff cannot yet log a request they received directly into
  an organisation's data requests (`source = POINT_REGISTER` exists, nothing writes it): they forward it by email.
- **Platform routes.** Drafting is `POST /platform/legal/{type}/drafts`, then `PATCH /platform/legal/{type}/versions/{v}`
  and `POST .../publish`, rather than one `POST /platform/legal/{type}/versions`.
- **Announcing a change.** Owners are told in the app and by email when the daily job first sees a published change
  that is not in effect yet (normally the day it is published, at least 30 days ahead), not exactly 30 days before.
- **Not built yet:**
  - closing an organisation and deleting its data at the end of the subscription plus 30 days, with backups gone
    within 35 days (there is no organisation deletion yet);
  - deleting unconfirmed sign-ups after 30 days;
  - invoices kept 6 years (billing keeps them; nothing deletes them yet); support tickets (none in the API);
  - product-news emails and their unsubscribe link: consent is recorded (`PrivacySettings.marketingRecipients`
    is ready), but nothing sends product news yet.
- **The data export** lists the assets held in the organisation the person is signed in to only; their organisations,
  sessions, acceptances and requests are complete.
- **Minimisation hints** on free-text fields are the UI's (no API change).

## API keys and webhooks hardening, plus developer docs page

Spec: https://claude.ai/artifact/184YNjyfy7tZ5AdFiWF3zX

- **C2, the contract's path.** The spec asks to move `GET /developer/openapi.json` to `GET /api/v1/developer/openapi.json`
  and to answer 410 `DOCS_MOVED` on the old path for 30 days. The API's context path is already `/api/v1`, so the
  public route was `/api/v1/developer/openapi.json` all along: the path stays, it is simply no longer public. There is
  no old path, so no 410.
  - Any API key may read it, whatever its scopes (`ApiScopes.OPEN_TO_EVERY_KEY`), and so may a member with
    `API_KEY_MANAGE` or `WEBHOOK_MANAGE`. Any other member gets 404, without a token 401.
  - `GET /developer/webhook-events` is open to every key the same way.
- **A6, the job's function.** The spec names `api_key_orgs_with_old_rows(cutoff)`. One daily job does both the
  clean-up (A6) and the expiry reminders (B4), so its function is `api_key_orgs_with_work(cutoff, horizon)`: the
  organisations with old log rows, or a key to remind its owners of.
- **B4, idle keys.** The spec flags keys unused for 90 days "weekly". The list computes it on every read instead
  (`idle` on each key: active, and not used for 90 days, or never used since it was created 90 days ago), so the flag
  is never stale. The one-click revoke is the existing `POST /api-keys/{id}/revoke`.
- **B6, plan gating.** The spec's numbers are stored on `plan_tier` and changed in the platform console's tiers, not
  fixed in code:
  - the columns are `api_key_limit`, `webhook_endpoint_limit` and `api_rate_limit`;
  - the seeded values are Free 0/0/0, Starter 0/0/0, Growth 2/2/120 and Enterprise 20/20/600;
  - an organisation gets the best of its sectors' tiers in use (trial, active or in grace). A trial is on Growth.
  - Over the limit is 402 `PLAN_LIMIT`, with data `{limit, allowed, tier}`. `tier` is the first tier that allows it,
    or null.
  - Only creating a key, raising a key's rate limit and adding a webhook endpoint are checked. Keys and endpoints
    already there keep working.
  - A key counts while it is in use: revoked and expired keys don't count, so an expired key can be replaced. A key
    created without a rate limit gets the default (120), or the plan's most if that is lower.
  - The webhook service's own cap of 20 endpoints still applies above the plan's number.
- **Done with the webhooks commit (V95):** `GET /developer/webhook-events` (the reader rule above), and the plan check
  (`BillingGuard.requireWebhookEndpointRoom`) at the start of the webhook endpoint create.
- **Webhooks (V95), where the build departs from the spec:**
  - **A1.** The spec keeps "only addresses that pass" the check. That is what is built: a host with some addresses inside
    a network and some on the internet is reached on the internet ones only. Before, such a host was refused outright.
  - **A2.** 24 hours of only client errors turns the endpoint off with `disabled_reason` **CLIENT_ERRORS** (the spec
    names only GONE). Both use the existing `WEBHOOK_DISABLED` notification, with their own wording. A deferral
    (429/503 with Retry-After) still counts as a failure for the 3-day rule; it does not count as a client error. Test
    events never change an endpoint's health, a 410 included.
  - **A3.** The cap holds within one API instance; two instances could each send up to the cap. A batch also claims at
    most 3 times the cap from one endpoint, so its sends end well within the 2-minute lease.
  - **A4.** The answer is `{matching, queued}`, not `{queued}`, and the body takes `dryRun: true` to only count. That is
    what the "N deliveries failed while this was off" prompt needs. A delivery already sent again is left out, and a unique index on
    `redelivery_of` keeps two resends at the same time from doubling up. Codes: 400 `SINCE_REQUIRED` and `SINCE_INVALID` (more than 30 days back, or
    ahead), and `EVENTS_INVALID`. New delivery fields: `deferrals`, `redeliveryOf`. New endpoint fields:
    `maxConcurrency`, `includeImportedAssets` and `clientErrorsSince`; 400 `MAX_CONCURRENCY_INVALID`.
  - **A5.** `import.completed` has `branchId: null` (an import has no single branch), plus `rows` and `fileName`.
    `failed` is always 0, because an import is all or nothing. An update import's rows are marked IMPORT too, but only
    `asset.created` is filtered by `includeImportedAssets`.
  - **A7.** The run time is the timer `webhooks.worker.run` (Prometheus: `webhooks_worker_run_seconds`). Showing the
    meters on an internal actuator port is deployment configuration, not part of this commit.
  - **B1.** Which branch and sector endpoints filter on, per event:
    - movements: the branch the assets leave from (approved, dispatched) or arrive at (received);
    - movements and stock-takes: the sector only when all their assets are of one sector;
    - `depreciation.posted` and `journal.exported`: no branch or sector, so an endpoint that filters on either does
      not get them;
    - `transfer.incoming`: the suggested receiving branch, when there is one.
  - **B1, other changes:**
    - `depreciation.posted` names its journal as `{sourceType: "RUN", sourceId, date}`, because journal lines have no
      id of their own.
    - `journal.exported` carries `link` (`/api/v1/finance/journal-exports/{id}`, scope and GL_EXPORT as usual), not a
      pre-signed `downloadUrl`: a delivery can be sent days after the event (retries, Retry-After waits, a bulk resend
      30 days back), and the stored body would otherwise hold a bearer link to the file. The export's answer has a
      fresh download link.
    - `transfer.incoming` is written in the receiving organisation once the sender's step has committed, in a
      transaction of its own, not in the sender's.
    - `asset.updated` also comes from the ledger's own events (CONDITION_CHANGED, STATUS_CHANGED, VALUE_ADJUSTED)
      whenever the changed fields include status, condition, cost, category, name or a custom field.
  - **B2.** `sequence` comes from one global database sequence (`webhook_event_seq`). It increases within each
    organisation, with gaps, and no change waits on a per-organisation counter. Test events carry one too.
  - **C2.** The sample bodies are fixed (modelled on the demo data, the same for every organisation), not read from an
    organisation's data.
- **C4, share links.**
  - Revoking is `POST /developer/share-links/{id}/revoke {version}`, as for keys.
  - A token that is not a link answers 404 `NOT_FOUND`; an expired or revoked one answers 410 `SHARE_LINK_EXPIRED`.
    The page shows "This link has expired" for both.
  - The shared view's contract is `GET /developer/shared/{token}/openapi.json`.
  - The link's URL is `<app.web-url>/developers/shared/<token>`, shown only once, when the link is created.
- **B3, changed since.** `?updatedSince=&cursor=&size=` on GET /assets, /movements, /work-orders and /stocktakes.
  - A row's change time is `coalesce(updated_at, created_at)`; order is (that time, id); `data.nextCursor` is the next
    page (null on the last). `page` and `sort` are not read. `count` and `totalPages` describe this page only: counting
    the rest would rescan the window on every page.
  - Changes of the last 5 seconds wait for the next pull, so a change stamped before it commits is never passed by a
    cursor. Clients should still start each pull a minute before their last `updatedSince` and keep each id's latest.
  - Soft-deleted rows are left out (the views cannot show a deletion); closed, cancelled, completed and disposed rows
    are included with their final status.
  - Not covered: changes that don't touch the listed row itself. A stock-take's scan counts, a movement's item counts
    and overdue days, and the native updates of `asset.sync_review`, `work_order.sla_alerts` and
    `movement.overdue_alerted_on` don't move its change time.

## Ghana audit gaps (docs/AUDIT-GHANA-GAPS.md)

- **Separate closer, with a fallback.** The gap asks for segregation of duties on a stock-take. When nobody else with
  STOCKTAKE_MANAGE reaches the branch, the count may be closed by whoever settled its differences, and it is flagged
  `selfClosed` (and named in the report). This works like approvals when nobody else can approve. A small organisation
  can't stop counting because it has one manager.
- **Default lives are the low end.** The MOH ranges (e.g. ICT 7–10 years) map to one default: the lower bound.
  Infrastructure has no default. Defaults apply only when neither the asset nor its category gives a life.
- **The vehicle cap is set per tax book** (`nonCommercialVehicle`). Before this change, every class 2 asset was
  capped. Existing books keep the cap; new ones are capped only when marked.
- **Embossing holds only the hand-over to a person** (custody). Moves between stores, transfers and bookings stay free.
- **Minister or Parliament is chosen by status.** A public-sector write-off with a missing asset needs PARLIAMENT;
  otherwise it needs MINISTER. A loss found some other way may be given the PARLIAMENT step by hand.

## Pricing changes (Enterprise quotes, setup fees, founding offer, custom work)

Spec: https://claude.ai/artifact/Hrtvcn7c3wxpVjTLDoDB1b (V102)

- **Public prices** are `GET /prices` (the endpoint that already served the pricing page), not a new
  `GET /billing/public-prices`. Each tier gains `quoted` and `fromAmount` (its lowest monthly GHS price across sectors;
  null when none is set).
- **Enquiry attachments** (up to 3 × 10 MB) are not built: uploads go through `storage.Uploads`, which writes under an
  organisation's prefix, and the public form has no organisation. The form asks for a message instead; sales asks for
  files by email. Also kept: `organisation_name`, `contact_time` and `source` (LANDING, BILLING, HELP).
- **A signed-in enquiry** is `POST /billing/enquiries` (BILLING_VIEW), the same form linked to the organisation; the
  public one is `POST /enquiries`. Both share the 5-an-hour limit per network (`ENQUIRY_RATE_LIMITED`, 429).
- **FOUNDING30 is platform-only** (`coupon.platform_only`): typing it in Billing answers 409 `COUPON_INVALID`. A
  repeating coupon's cycles count months for every coupon: a yearly plan takes one cycle per started twelve
  (FOUNDING30: 1 yearly cycle), not only for FOUNDING30. The cycles left are converted when the interval changes (12 monthly = 1 yearly, a
  part year counting whole), and switching to yearly mid-coupon spends one on the new year's invoice.
- **A quoted tier** (`plan_tier.quoted`, Enterprise) is refused to the owner's tier change and quote (409
  `ENTERPRISE_BY_QUOTE`) unless the line is on it already; the platform moves a sector to it with
  `POST /platform/organisations/{id}/items/{sector}/tier {version, tier}` (not named in the spec).
- **Agreed prices** apply from a line's first day: a cycle that starts on or before `ends_on` is billed at the agreed
  price, a cycle starting after it at the list price. The multi-sector discount ranks still use list prices. Ending an
  agreement early sets `ends_on` to yesterday, so a replacement can start today (one starting today or later is
  withdrawn). An agreement is in the subscription's currency (400 `CURRENCY_MISMATCH` otherwise). The day after an agreement ends is audited
  in the organisation's log (`PRICE_AGREEMENT_ENDED`, by the renewal job); creating and ending one are in the platform
  audit log.
- **Manual invoices**: the draft's number is `DRAFT-<id>` until it is sent (the PR-INV number is given then, so drafts
  leave no gaps); the owner never sees drafts (404). A sent manual invoice is never charged to a saved card by the
  renewal job; the owner pays it from Billing. No credit balance is used on it. Reminders
  (`BILLING_INVOICE_OVERDUE`) 7 and 14 days after its due date; it never moves a sector into grace.
- **Asset grace** notifies once per line and tier (`ASSET_LIMIT_GRACE`), on the asset that first passes the limit.
