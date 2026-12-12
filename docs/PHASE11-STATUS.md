# Phase 11: public API and webhooks (status)

The spec is the "Technical Spec — Phase 11: Enterprise and Integrations" artifact, section "Batch 1: public API and
outgoing webhooks". API keys came first (V88, the `apikey` module); outgoing webhooks
followed (V92, the `webhook` module).

**Phase 11 closed on 2026-12-09 with batch 1.** The other items (single sign-on, data warehouse export, accounting
integrations, GIFMIS exports, organisation groups, GPS tracker feeds, RFID and NFC, hosting in Ghana) are on request:
each gets a short spec and a migration number when a paying customer needs it. The spec's "After Phase 11" section
says what brings each one back.

## What is built

- **Keys work on the existing `/api/v1` routes.** A key is sent as `Authorization: Bearer pr_live_<prefix>_<secret>`.
  The 8-character prefix is stored and shown; only the SHA-256 of the whole key is stored. The full key is shown once,
  when the key is created or rotated.
- **A key acts as a service member.** Each key has an `app_user` and a `membership`, both with `service = true`. The
  user has status DISABLED, no password, and an `.invalid` address, so it can never sign in.
  - The membership has a role (never Owner), a branch reach and a sector reach, checked as for an invitation. Every
    permission check, branch and sector reach check, and row-level security policy applies unchanged.
  - Service members are left out of the member list, `/members/pick`, notification recipients, `AccessService`
    recipients and assignees, global search, the member export and the 2FA policy notice.
  - `/members/{id}` (get, change, remove) and ownership transfer answer 404 for a service member. Banking, booking,
    fleet driver, leaver clearance and labour-rate inputs refuse a service member's id.
- **How a request with a key is checked.** `JwtAuthenticationFilter` hands any bearer token starting `pr_live_` to the
  key path, never to the JWT parser.
  - `ApiKeyAuthenticator` finds the key through the SECURITY DEFINER function `api_key_lookup(prefix)`. It compares
    the hash in constant time, then checks: revoked (401 KEY_REVOKED), expired (401 KEY_EXPIRED) and the IP allow-list
    (403 KEY_IP_REFUSED). A malformed or unknown key, or a wrong secret, is 401 KEY_INVALID.
  - `MembershipGuard.keyDenial` checks that the membership is active and still a service membership, that its role is
    unchanged and that the organisation is not suspended. Two-factor policy and sign-in sessions do not apply to keys.
  - The context has `amr = [apikey]` and no `authTime`, so anything that needs a recent sign-in refuses a key.
- **Rate limit.** One upsert per request on `api_key_usage` (key and minute) gives the minute's count. Over the key's
  limit the answer is 429 RATE_LIMITED with Retry-After. Every response to a key carries `X-RateLimit-Limit`,
  `X-RateLimit-Remaining` and `X-RateLimit-Reset`.
- **Scopes.** `ApiScopes` maps a route's first path segment to an area. GET and HEAD need `<area>:read`; other
  methods need `<area>:write`, which also covers read.
  - The areas are register, movements, maintenance, stocktake, finance, reports, sectors, organisation and audit.
  - Organisation, members, roles, sectors and the audit log are read only.
  - A report also needs read on what it reports on: `/reports/finance/*` needs finance:read, `/reports/maintenance/*`
    maintenance:read, movements and stocktake reports their area, the audit pack register, movements and audit, the
    others register.
  - Blocked: sign-in, me, invitations, billing, api-keys, webhook endpoints, devices, sync, notifications, setup,
    platform, saved views, the public routes, whole-organisation exports (`/exports`) and the global search (`/search`;
    keys search assets with `/assets/search`). A blocked route answers 403 KEY_ROUTE_BLOCKED; a route outside the
    key's scopes answers 403 KEY_SCOPE_MISSING with data {scope}.
  - Deny by default: `ApiScopesTest` fails when a controller route is in no area and not blocked.
- **Usage log.** Every request past the membership check is written to `api_key_request`, refusals and 429s included:
  method, route pattern, path, status, duration, IP, request id. A 4xx or 5xx also counts in the minute's errors.
  - Over the rate limit, only the minute's first refusal is logged, so a looping client cannot fill the log.
  - The log and the counts are kept 90 days. The organisation's old rows (every key's) are pruned on any key's first
    request of a minute; no background job could do it, since row-level security shows a job no rows.
  - `last_used_at` is written at most once a minute.
- **Endpoints** (`API_KEY_MANAGE`, Owner and Admin). Every change needs a recent sign-in and is refused in a support
  session.
  - `GET /api-keys?status=ACTIVE|REVOKED|EXPIRED&q=`
  - `GET /api-keys/scopes`
  - `POST /api-keys` answers `{apiKey, key}`. It is not on the Idempotency-Key list, because the response holds the key.
  - `GET` and `PATCH /api-keys/{id}` (PATCH sends version)
  - `POST /api-keys/{id}/clear-expiry`, `/rotate` (version, graceHours 0-24) and `/revoke` (version)
  - `GET /api-keys/{id}/requests?status=2xx&method=&from=&to=`
  - `GET /api-keys/{id}/usage?days=30`
  - A key whose member reaches beyond the actor's branches or sectors answers 404.
  - A change of role, branches or sectors alone still moves the key's version.
  - Audit: API_KEY_CREATED, API_KEY_ROTATED and API_KEY_REVOKED, plus the listener's field changes. Changes made with a
    key have `created_by` / `updated_by` set to `api-key:<prefix>`.
- **Developer contract.** `GET /developer/openapi.json` (public) is springdoc's document limited to the routes a key
  can reach, each operation carrying `x-scope` (and `x-scopes`, every scope the call needs). It has no `servers`
  entry (never one taken from a request's Host header) and only the schemas its operations use. Production now builds springdoc's document at `/internal/openapi`, and
  the filter answers 404 there to every request. Swagger UI stays off in production.

## Outgoing webhooks (V92)

- **Events.** `asset.created` (registered, imported, from a request, or received from another organisation),
  `asset.moved` (branch or location changes), `asset.transferred` (the holder changes, or the asset leaves through an
  org-transfer), `asset.disposed` (a disposal or exit completes), `work_order.closed`, and `webhook.test` (the test
  button only). `WebhookRules.eventsOf` maps each ledger event; one event can raise moved and transferred together.
- **Outbox.** `AssetLedger.append` (and the import, which writes its events itself) and the work order's CLOSED step
  (`WorkOrderWebhooks`, a `WorkOrderListener`) write a `webhook_outbox` row in the same transaction, only when an active
  endpoint of the organisation asks for the event. The body is `{id, type, createdAt, organisationId, data}`; `data` is
  `{asset: {id, code, name, status, sectorCode, categoryId/Name, branchId/Name, locationId/Name, holderMembershipId/Name},
  cause: {ledgerEventId, ledgerEventType, movementId, exitId, ...}, changes}` or `{workOrder: {...}}`.
- **Worker** (`WebhookWorker`, every 10 s on its own virtual thread, never the shared scheduler's; 8 organisations at
  once; `webhook_orgs_with_work` is a SECURITY DEFINER lookup with `definer_lookup`
  policies on the outbox, delivery and attempt tables): fans each event out to the endpoints that want it (event,
  branches with their sub-branches, sectors), claims due deliveries `FOR UPDATE SKIP LOCKED` with a 2-minute lease,
  sends them on virtual threads outside the transaction, and records each try in its own transaction. Deliveries of a
  turned-off endpoint wait (enabling sends them); enabling or redelivering never pulls in one being sent.
- **Sending** (`WebhookSender`): POST, 10 s timeout, no redirects, any 2xx is a success; the 10 s covers the answer's body,
  of which only the first 2 KB is read (control characters dropped). https only (http to localhost on the local
  profile only). The host is resolved at every try, and a private, loopback, link-local (metadata), shared,
  multicast or reserved address (IPv4 inside IPv6 included) is refused. Headers `PointRegister-Event`,
  `PointRegister-Event-Id`, `PointRegister-Signature: t=<unix>,v1=<hex HMAC-SHA256 of "<t>.<body>">` (a second `v1`
  with the previous secret for 24 hours after a rotation).
- **Retries** after 1m, 5m, 30m, 2h, 6h, 12h and 24h, then FAILED. An endpoint with no success for 3 days is turned off
  (`disabled_reason` FAILING), audited WEBHOOK_DISABLED, and those with WEBHOOK_MANAGE get the WEBHOOK_DISABLED
  notification. Attempts keep the time, status, duration and first 2 KB of the answer; attempts and finished deliveries
  are cleared after 30 days (an hourly pass), fanned-out events after 7.
- **Endpoints** (WEBHOOK_MANAGE, Owner and Admin; never a support session for changes; never an API key):
  `GET/POST /webhook-endpoints` (POST answers the secret once; 20 endpoints at most), `GET /webhook-endpoints/events`
  (types, descriptions, sample bodies), `GET/PATCH/DELETE /webhook-endpoints/{id}` (version), `POST /{id}/enable`,
  `/disable`, `/rotate-secret` (the secret once), `/test`, `GET /{id}/deliveries` (paged; status, event, from, to),
  `GET /webhook-deliveries/{id}` (body and tries), `POST /webhook-deliveries/{id}/redeliver`. Not idempotency-keyed (the
  create and rotate answers hold a secret). Secrets are SecretBox-encrypted and `@AuditIgnore`; the rotation is audited
  WEBHOOK_SECRET_ROTATED.

## Webhooks hardening (V95)

The webhook part of the spec "API keys and webhooks hardening, plus developer docs page"; differences are in
API-GAPS.md.

- **A1, the connection is pinned.** The host is resolved once per try, and the addresses inside a network are dropped.
  The try connects (Apache HttpClient 5) through a resolver that answers only those checked addresses. SNI and the
  certificate check keep the host name.
- **A2, the receiver's answer decides what follows:**
  - 410 fails the delivery and turns the endpoint off (GONE);
  - 429 or 503 with Retry-After waits as asked: 30 s to 24 h, without using a try, 5 times at most;
  - 24 hours of only 400, 401, 403, 404, 405, 413 or 422 turns the endpoint off (CLIENT_ERRORS).
- **A3, a cap per endpoint.** `maxConcurrency` is 1 to 10 (default 4). A batch claims at most 3 times the cap from one
  endpoint.
- **A4, bulk resend.** `POST /webhook-endpoints/{id}/redeliver-failed {since, eventTypes?, dryRun?}` answers
  `{matching, queued}`. Each failed delivery is sent again as a new delivery with the same event id, 10,000 at most,
  30 days back at most. It is audited WEBHOOK_REDELIVER_BULK.
- **A5, imports.** `import.completed` is sent once per import. `includeImportedAssets` (false for new endpoints, true
  for those made before V95) decides whether an import's assets also send `asset.created`. The outbox records each
  event's `source`: IMPORT, API, APP or MOBILE.
- **A7, metrics.** `webhooks.pending.count`, `webhooks.pending.oldest.seconds`, the timer `webhooks.worker.run`, and
  `webhooks.delivery.result{outcome}` (success, retry, failed, gone, deferred).
- **B1, new events.** Each is raised in the change's transaction, except `transfer.incoming`:
  - `asset.updated`: from the ledger;
  - `movement.approved`, `movement.dispatched`, `movement.received`: through the new `MovementListener`;
  - `stocktake.completed`;
  - `work_order.created`;
  - `depreciation.posted`;
  - `journal.exported`: with a link to the export, whose answer holds a fresh download link;
  - `transfer.incoming`: in the receiving organisation, after the sender's step commits;
  - `import.completed`.
- **B2, ordering.** Every body has `sequence` (from `webhook_event_seq`), and asset events have `data.asset.version`.
- **C2, the event list.** `GET /developer/webhook-events` lists every event with its description and a sample body.
  Any API key may read it, or a member with API_KEY_MANAGE or WEBHOOK_MANAGE. The same list is behind
  `GET /webhook-endpoints/events`.
- **B6, plan gating.** Creating an endpoint first calls `BillingGuard.requireWebhookEndpointRoom`: 402 PLAN_LIMIT.

## Tests

- Webhooks: `WebhookRulesTest` (signature against a known HMAC, retry schedule, 3-day cut-off, address refusals
  including mapped IPv6, NAT64 and 169.254.169.254, URL checks, ledger event mapping, event lists).
- Webhooks hardening:
  - `WebhookRulesTest`: Retry-After deferral and its clamps, client errors, `asset.updated`, a sample of every event
    with its sequence and the asset's version, the timeline steps, and the IMPORT source;
  - `WebhookSenderTest`: a resolver that changes its answer never reaches the private address; private addresses are
    dropped; a real local POST keeps 2 KB and the Retry-After;
  - `WebhookWorkerTest`: 20 deliveries to one endpoint never exceed its cap of 4.
- Unit tests: `ApiScopesTest` (every controller route mapped or blocked; read and write; blocked routes; scope
  normalising), `ApiKeySecretsTest` (format, hashing, rotation, CIDR ranges, the authenticator's checks and the
  rotation grace), `DeveloperDocsControllerTest`, and `ModuleBoundaryTest` (the `apikey` module).
- Release-blocker lists: `RowLevelSecurityTest` (api_key, api_key_usage, api_key_request, webhook_endpoint, webhook_outbox,
  webhook_delivery, webhook_attempt) and `CrossTenantApiTest` (`api-keys/id`, a real key of organisation B;
  `webhook-endpoints/id` and `webhook-deliveries/id`, organisation B's endpoint and its test delivery, 8e617cc).
  Integration tests were not run in this session.

## Demo data

See DEMO-DATA.md, "API keys (Phase 11)" and "Webhooks (Phase 11)".

## Not done here

- The owner UI: the Webhooks page in Settings is built (owner UI 81fd8e5); the API keys page in Settings (create, with the key shown once; scopes; usage chart; request log) and
  the developer guide in help.
