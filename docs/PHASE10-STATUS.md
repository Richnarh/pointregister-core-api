# Phase 10: subscriptions and billing (status)

The spec is the "Technical Spec — Phase 10: Subscriptions and Billing" artifact. This session built the billing core
(V86, the `billing` module). The payments side is the other session's (V87, `billing/payment`): Paystack checkout and
verify, the webhook, cards, recurring charges, payment links, bank transfers marked paid, and
`/platform/billing/summary`.

## What is built

- **Plans:** four tiers (FREE: General Business only, 50 assets, 1 GB; STARTER: 500 assets, 5 GB; GROWTH: 5,000
  assets, 50 GB; ENTERPRISE: no asset limit, 500 GB). Prices are set by sector, tier, interval and currency. Coupons
  can be a percent or an amount; ONCE, REPEATING or FOREVER; for some sectors; with a maximum and a last day.
- **Subscriptions:** one per organisation, with one line per enabled sector. Enabling a sector makes its line
  (`SectorEnabled` hook); billing then moves the sector's status:
  - TRIAL stays TRIAL;
  - ACTIVE and GRACE are ACTIVE;
  - READ_ONLY is SUSPENDED;
  - CANCELLED is CANCELLED.

  V86 backfills a line on GROWTH for every sector already enabled.
- **Pricing:** whole days of the cycle. The dearest paid line pays in full and the others get 10, 15 then 20% off
  (`billing.discount_steps`). The coupon comes after that discount, then taxes (VAT when on), then the credit balance.
- **Changes:**
  - Upgrading a tier bills now: a proration invoice credits the old tier's unused days.
  - Downgrading waits for the renewal. It is refused (409 OVER_TIER_LIMIT) while usage is over the new tier's limit.
  - Monthly to yearly switches now, crediting the unused month. Yearly to monthly waits for the renewal.
  - A cancelled line stops at the end of the cycle; resume undoes the cancellation.
- **Renewal job** (06:00 Accra):
  - trial reminders at 7 and 1 days; at the trial's end the line is billed;
  - the renewal invoice is made 3 days ahead, and the cycle rolls on its last day;
  - card charges through `PaymentGateway`, retried on days 1, 3 and 5;
  - overdue lines go into grace (14 days), then become read only;
  - a usage snapshot each day, with a warning at 90% of a limit.
- **Limits:** `BillingGuard` answers 402:
  - ASSET_LIMIT_REACHED when creating, importing or receiving a transfer would pass the limit;
  - STORAGE_LIMIT_REACHED when attaching a file would pass the storage limit;
  - SECTOR_READ_ONLY for asset changes (`AssetLedger`, update) in a read-only or cancelled sector.

  Reads and exports always work.
- **Invoices:** numbered PR-INV-YYYY-000001; a PDF with the bank details and TIN. The platform can void an open
  invoice (any credit it used is returned) and give a credit note (PR-CN-...) against a paid one, which is used on the
  next invoices.
- **Changes after the renewal invoice is made:** the renewal is made 3 days ahead. If the subscription changes
  before the cycle rolls, the open renewal invoice is voided ("Replaced: ...", with its credit and coupon given back)
  and the job issues it again the next morning. Changes that do this:
  - a tier change or a cancellation;
  - a resume, or a trial that ends;
  - the interval;
  - the coupon.

  A void by the platform is not issued again.
- **Credits** for unused time are what the paid invoice line cost (after discount and coupon), for the days left.
  An unpaid cycle gives no credit.
- **Amount-off coupons** come off the lines of the coupon's sectors only, once a cycle, on the renewal.
- **A read-only line paid late** is billed again from the next run if no invoice covers today. A cancelled line
  with an overdue invoice can't be resumed (409 INVOICE_OVERDUE).
- **The roll day:** the cycle rolls before trials end, so a trial ending that day joins the new cycle. If a price
  is missing, the renewal is not made and the cycle doesn't roll; it is tried again the next day. Until the job
  has rolled the cycle, tier, interval and resume changes answer 409 RENEWAL_DUE.
- **Seam for payments:** `BillingLedger.payable / paid / failed`, and `PaymentGateway.collect(InvoiceDue)`, which the
  payments side implements (a no-op until then).

## Endpoints

| Method | Path | Permission |
|---|---|---|
| GET | /prices | public |
| GET | /billing | BILLING_VIEW |
| PATCH | /billing | BILLING_MANAGE |
| GET | /billing/quote?sector=&tier= | BILLING_VIEW |
| PATCH | /billing/items/{sectorCode} | BILLING_MANAGE |
| POST | /billing/items/{sectorCode}/cancel, /resume | BILLING_MANAGE |
| POST, DELETE | /billing/coupon | BILLING_MANAGE |
| GET | /billing/invoices?status=, /billing/invoices/{id}, /billing/invoices/{id}/pdf | BILLING_VIEW |
| GET, PUT | /platform/billing/tiers | platform |
| GET, POST | /platform/billing/prices; DELETE /platform/billing/prices/{id} | platform |
| GET, POST | /platform/billing/coupons; PATCH /platform/billing/coupons/{id} | platform |
| GET, PUT | /platform/billing/settings | platform |
| GET | /platform/billing/invoices, /platform/billing/invoices/{id} | platform |
| POST | /platform/billing/invoices/{id}/void, /credit-notes | platform |

BILLING_VIEW is held by OWNER, ADMIN and FINANCE; BILLING_MANAGE by OWNER and ADMIN.

## Tenancy

- Seven tenant tables, under RLS and in `RowLevelSecurityTest`: subscription, subscription_item, invoice,
  invoice_line, credit_note, coupon_redemption and usage_snapshot.
- Platform tables:
  - plan_tier, price and coupon: asset_app reads them; asset_platform writes them;
  - billing_counter.
- The platform role reads the tenant billing tables through `platform_billing` policies. It voids invoices and issues
  credit notes through the app connection, bound to the invoice's organisation.
- The job finds organisations through `billing_orgs()` (SECURITY DEFINER).

## Not done, or different from the spec

- Billing settings are `billing.*` keys in `platform_setting`, not a table of their own.
- Credit notes have no PDF yet. They are shown on their invoice.
- Storage counts the files on assets and on their events. Files on work orders, disposals, inspections and
  transfers are not counted yet.
- A renewal invoice that is already paid ahead (a bank transfer paid early) is not replaced by a later change. The
  change shows on the renewal after it.
- `GET /billing/quote` takes `sector` and `tier` only. It has no `interval`: switching the interval is not quoted
  yet.
- The lifecycle (trial, renewal, grace, read only, paid again) has no unit tests of its own yet. `BillingRules` (the
  arithmetic) is tested; the job and the services are not.
- Payments (Paystack, bank transfer marked paid, receipts) are the other session's, V87.

## Tests

- `BillingRulesTest`: periods, proration, the multi-sector discount, coupons then taxes, upgrade credits, credit
  balance, retries and limits.
- `AssetLedgerTest` and `AssetServiceTest` were updated for the guard.
- The release blockers run V86: `RowLevelSecurityTest`, `CrossTenantApiTest` (the billing `{id}` and `{sectorCode}`
  routes) and `ApiFlowTest`.
