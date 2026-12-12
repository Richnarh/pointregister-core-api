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
- **Pending, with the webhooks session (V95):** `GET /developer/webhook-events`, and the plan check
  (`BillingGuard.requireWebhookEndpointRoom`) in the webhook endpoint create. Both come with that session's commits.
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
