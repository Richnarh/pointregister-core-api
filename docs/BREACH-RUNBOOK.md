# Breach runbook: a personal data security incident

> **Draft for legal review.** Section 31 of the Data Protection Act, 2012 (Act 843) asks a data controller to tell the
> Data Protection Commission (DPC) and the people affected "as soon as reasonably practicable" after a breach. For our
> customers' data we are the processor: we tell each affected organisation (the controller) **within 48 hours of
> confirming** a breach, as the Data Processing Agreement promises, and help them tell their people. For our own data
> (accounts, billing) we are the controller and tell the DPC and the people ourselves. Legal to confirm every time limit.

Every step is recorded in the platform console under **Incidents** (`/platform/incidents`). The record, its notices
and every change are kept, and each change is in the platform audit log.

## 1. Found (hour 0)

1. Whoever finds it tells the on-call engineer and privacy@pointregister.com at once. Do not discuss it in public
   channels.
2. Record it: **Incidents → New** with a title, when it was found and what is known so far. Leave the affected
   organisations empty until they are known.
3. Name an incident lead. They decide, keep the record and send every notice.

## 2. Contain (hours 0-12)

- Stop the leak first: revoke the exposed keys or tokens, block the address, take the route down or put the
  organisation in maintenance. Rotate any secret that may be known (database, storage, ImageKit, Paystack, email and
  SMS providers, JWT signing keys: all sessions then end).
- Keep evidence: database and request logs, the audit log rows, storage access logs. Do not delete or rewrite them.
- When it is contained, set the status to **CONTAINED** and write what was done under **Actions**.

## 3. Assess and confirm (by hour 24)

Answer, in the record:

- **What data**: which tables or files, and which kinds of personal data (names, emails, phone numbers, photos,
  custody records, ID documents ...).
- **Whose**: which organisations (add them to **Affected organisations**) and about how many people.
- **How bad**: was it seen or taken, or only exposed? Is it encrypted? Can it be used to harm people (fraud, identity
  theft, safety)?

If personal data was, or may have been, read, changed, lost or taken by someone not allowed to, it is a **breach**:
set **Confirmed at**. The 48-hour clock for customers starts then.

## 4. Notify

Use **Send notice** on the incident. Each notice starts from a template (`GET /platform/incidents/notice-templates`);
fill in every bracket. Notices are recorded on the incident and cannot be changed afterwards.

| Who | When | How |
|---|---|---|
| Each affected organisation's owners | Within 48 hours of confirming | Audience **CUSTOMER**, choose the organisations: an in-app notice and an email to every owner (mandatory, not muted by their settings) |
| The DPC | As soon as reasonably practicable (aim: 72 hours), when we are the controller, or when a customer asks us to on their behalf | Audience **DPC**: give the DPC's email to send it there too; the date is kept as **DPC notified** |
| People affected (our own users) | As soon as reasonably practicable, when the breach is likely to harm them | Audience **INDIVIDUAL**, one notice per person, with their email |

Tell customers what we know even when it is incomplete, and send another notice as more is learned.

## 5. Fix and close

1. Fix the cause, and check the fix (tests, a review, the release blockers).
2. Write what changed, and what we do differently from now on, under **Actions**.
3. Send a closing notice to the affected organisations.
4. Set the status to **CLOSED**. A closed incident cannot be changed; open a new one if it comes back.

## Contacts (to fill in)

- Incident lead on call: ___
- Legal: ___
- Data Protection Commission, Ghana: ___ (email), ___ (phone)
- Hosting provider security contact: ___
