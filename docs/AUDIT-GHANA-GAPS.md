# Asset audit features against Ghana's rules: gaps (2026-12-15)

This review covers the stock-take, the board of survey, embossing checks, both audit packs, the finance reports and the
GRA tax pools. They were checked against:

- PFM Act 2016 (Act 921) s.52 and s.80;
- PFM Regulations 2019 (L.I. 2378) regs 155–158, as quoted by others (the text itself was not read);
- the Stores Regulations 1984;
- the Public Procurement Act (Act 663) ss.83–84;
- CAGD's Fixed Assets Guidelines (2018), as quoted by the Auditor-General;
- the MOH Financial Instructions 2024;
- GRA's capital allowance rules (Act 896, Third Schedule);
- IAS 16 / IPSAS 17;
- the ISA 500 existence and completeness tests.

The strength of each source is marked: P means primary text was read, S means secondary only. The marks below refer to
the sources a rule comes from.

## What already fits

- **GRA tax pools.** Classes 1–5 are seeded at 40/30/20% reducing balance, 10% straight line and useful life. Mining
  and petroleum are pooled per operation. The schedule shows opening WDV + additions − proceeds, the allowance, the
  balancing charge and the closing WDV.
- **IAS 16 / IPSAS 17 schedule.** It reconciles opening, additions, depreciation, revaluation, impairment, disposals
  and closing, with gross cost and accumulated depreciation.
- **Public sector.** The system has:
  - a PFM register by PFM class with embossed numbers and cost, depreciation and NBV;
  - an Auditor-General pack (additions, disposals, movements, exceptions, surveys);
  - a board of survey with the findings serviceable, repairable, unserviceable, obsolete and missing;
  - recommendations that raise disposals;
  - embossing checks.
- **Stock-take.** It is scoped by location, with scans or ticks, found, wrong-location, unexpected and missing results,
  a reconciliation of each difference, and a report.

## Gaps

### High: an auditor or the Auditor-General would raise these

1. **Stock-take sign-off.** The stock-take report has no signature lines and no counters' names. Auditors expect count
   sheets signed by the counters and a supervisor. The scanner is stored per scan but never printed.
2. **No segregation of duties on a stock-take.** One person with STOCKTAKE_MANAGE can create, count, reconcile and close
   a stock-take. Write-offs and IGNORE resolutions need nobody's approval. A difference can be closed as IGNORE with a
   note, so differences are left unexplained.
3. **Board of survey make-up** (Stores Regs, P):
   - The rules want at least three members, one of them technically qualified, and at most one member from the
     department concerned. The chair and members are free text, and nothing checks their number or independence.
   - The PDF prints signature lines for the chair and only the first two members (`limit(2)`), so later members cannot
     sign.
4. **Board of survey lines lack value and cause** (Stores Regs, P):
   - Each line has no cost or NBV, no estimated market value (needed for plant) and no location.
   - Losses by fair wear and tear and losses by other causes must go on separate forms, but the survey has no cause
     field.
   - There is no layout in the style of Form SMM10.
5. **The general audit pack has no finance.** The ZIP holds the register, inventory, missing assets, movements, exits,
   damage and stock-takes. It has no fixed-asset schedule (the IAS 16 reconciliation), NBV register, depreciation,
   disposals with gain or loss, capital allowance or revaluations. All of these exist as separate finance reports.
6. **Approvals from outside the system.** PFM Act s.52(7)–(9) (P) says:
   - writing off worn-out stores needs the Minister's approval;
   - loss or theft needs Parliament's approval.

   A disposal cannot record the outside authority, its reference or the date. In the public sector, a MISSING asset can
   be written off on internal approval alone.
7. **Embossing before issue** (L.I. 2378 reg 155, S): an asset must be embossed before it is issued. The system only
   reports NOT_EMBOSSED and does not stop an unembossed asset from being issued or moved.

### Medium: format and data gaps

8. **Register fields** (CAGD 2018 and MOH 2024):
   - Serial number, model and chassis number exist only as category custom fields, so the register reports do not show
     them.
   - Missing as standard fields: manufacturer, engine number, usage type (assigned or pool), and the assigned person's
     staff ID and position.
   - Land has title documents, but the PFM register does not show tenure, area, conveyance reference or GPS.
9. **Condition and status words.**
   - CAGD condition values are good, needs repairs, unserviceable and not sighted. The system's are new, good, fair, poor
     and broken.
   - CAGD status values are work in progress, in use, not in use, retired and disposed. The system's are in use, in
     store, under repair, missing and so on.
   - There is no mapping to the CAGD terms in the PFM register.
10. **The stock-take does not record condition.** The CAGD/MOH verification updates condition and marks assets "not
    sighted", but the stock-take only records presence and location.
11. **Excess items** (Stores Regs, P): unknown codes found in a count should be taken on charge. The system only lists
    them, with no path to register them from the stock-take.
12. **Public-sector depreciation convention** (MOH, P): the rule is a full year in the year of acquisition and none in
    the year of disposal. The conventions offered are mid-month, full month and daily. There are no default useful
    lives for the PFM classes (buildings 50 years, vehicles 5–10, and so on).
13. **Disposal methods** (Act 663 s.84, P): tender against a reserve price is missing, and there is no reserve price
    field for auction or tender. There is no certificate of sale (SMM11) or certificate of destruction (SMM12).

### GRA capital allowances (S: confirm with a tax adviser)

14. **Short or long basis periods.** The allowance should be A × rate × days ÷ 365. A first or change-over year that is
    not 365 days gets a full year's allowance.
15. **Rules not built:**
    - the GHS 75,000 cost cap for non-commercial vehicles;
    - pooling only the business-use share;
    - repairs above 5% of the pool's WDV added to the pool;
    - a residual pool under GHS 500 allowed in full;
    - the remaining WDV allowed when every asset in a pool has been sold.
16. **Act 896 amendments after 2016 were not checked against the seeded rates.** A rate change is a new
    `gra_class_rate` row.

### Low

17. **Retention.** Tax records must be kept for at least 6 years (Act 915, S), and MOH keeps value books for 7 years.
    Check that no purge or erasure job removes asset, finance or disposal records sooner.
18. **Statement of assets.** Act 921 s.80 (P) requires a statement of assets signed by the Principal Spending Officer.
    The PFM register PDF has no signature block.

## Not verified

- The text of L.I. 2378.
- The exact columns of Form SMM10.
- Whether Act 914 changed disposal approvals (an Entity Tender Committee).
- Any GRA return format.
- Whether Ghana has adopted IPSAS 45.
