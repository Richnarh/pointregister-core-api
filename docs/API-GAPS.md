# API gaps: where the code departs from a spec

Each entry names the spec, the section, what the spec says and what was built instead, and why.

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
