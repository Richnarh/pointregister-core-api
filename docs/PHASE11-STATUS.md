# Phase 11: public API and webhooks (status)

The spec is the "Technical Spec — Phase 11: Enterprise and Integrations" artifact, section "Batch 1: public API and
outgoing webhooks". This session built API keys (V88, the `apikey` module). Outgoing webhooks are the other API
session's work (V89).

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

## Tests

- Unit tests: `ApiScopesTest` (every controller route mapped or blocked; read and write; blocked routes; scope
  normalising), `ApiKeySecretsTest` (format, hashing, rotation, CIDR ranges, the authenticator's checks and the
  rotation grace), `DeveloperDocsControllerTest`, and `ModuleBoundaryTest` (the `apikey` module).
- Release-blocker lists: `RowLevelSecurityTest` (api_key, api_key_usage, api_key_request) and `CrossTenantApiTest`
  (`api-keys/id`, a real key of organisation B). Integration tests were not run in this session.

## Demo data

See DEMO-DATA.md, "API keys (Phase 11)".

## Not done here

- Outgoing webhooks: the other API session (V89).
- The owner UI: an API keys page in Settings (create, with the key shown once; scopes; usage chart; request log) and
  the developer guide in help.
