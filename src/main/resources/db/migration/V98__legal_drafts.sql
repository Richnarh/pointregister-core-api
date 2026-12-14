-- The first versions of the four legal documents, 0.1-draft, written from the outlines of the privacy and legal spec.
-- They are drafts for legal review: each starts with that notice, and the blanks (___) are filled when the entity,
-- the Data Protection Commission registration and the hosting are settled. The reviewed wording is published from the
-- platform console as a dated version; these rows then stay as the record of what was shown before.
--
-- The subprocessors are the services the code uses (mail: Resend or Postmark; SMS: SMSOnlineGH; files: ImageKit, or
-- Cloudflare R2 / Amazon S3; payments: Paystack; sign-in: Google and Apple; off-site encrypted backups). There is no
-- error-monitoring service.

INSERT INTO legal_document (type, version, effective_at, requires_acceptance, summary, body_md, published_at, published_by, created_by)
VALUES
('TERMS', '0.1-draft', DATE '2026-12-14', false, 'First draft, for legal review.', $md$
> **Draft for legal review.** This text is not final and must be reviewed by a Ghanaian lawyer before launch.

# Terms of Service

## 1. Who this agreement is with
These terms are an agreement between ___ ("Point Register", "we") and the organisation that signs up ("you", "the customer"). The person who creates the account accepts these terms on the organisation's behalf and confirms they have authority to bind it. People the organisation invites use the service under these terms as its users.

## 2. The service
Point Register is a fixed asset register: a web app, a mobile app and an API. What each sector and plan includes is described on the pricing page.

## 3. Accounts and security
- Keep your sign-in details safe and do not share them.
- Use two-step verification where your organisation requires it.
- Tell us at once if you think your account has been misused.
- Owners manage the organisation's members and their roles.

## 4. Your data
- Your organisation owns its register and everything it puts into Point Register ("customer data").
- We process customer data only to provide the service, under the Data Processing Agreement, which forms part of these terms.

## 5. Your responsibilities as controller
Your organisation is the data controller of the personal data in its register. You must:
- have a lawful basis for the personal data you enter, including staff and custodian details and photos of people;
- tell your staff and other people whose details you record;
- answer their requests about their data;
- not record special personal data (health, religion, ethnicity, criminal records and similar, Data Protection Act, 2012, s.37) without a lawful basis;
- not upload unlawful or infringing content.

## 6. Acceptable use
You must not:
- reverse engineer, copy or resell the service, or give others access to it;
- attack, overload or probe the service, or scrape it beyond the API's limits;
- share API keys or put them where others can read them.

## 7. Plans, trials and payment
- New organisations get a 30-day trial.
- Prices are in Ghana cedis and are billed through Paystack. Plans renew automatically until cancelled.
- Changes of plan in a billing period are prorated.
- If a payment fails, the organisation becomes read-only and, after notice, is suspended, as set out in our billing notices.
- Refunds: ___ (Legal).

## 8. Availability and support
- Support hours and channels: ___.
- We give notice of planned maintenance.
- We do not guarantee a level of uptime below the Enterprise plan unless agreed in writing (Legal).

## 9. Transfers between organisations
Assets move only between verified organisations. Each side is responsible for the data it sends.

## 10. Intellectual property
We keep all rights in our software. You keep all rights in your data. We may use feedback you give us to improve the service.

## 11. Confidentiality
Each side keeps the other's confidential information confidential and uses it only for this agreement.

## 12. Ending the agreement
- You may cancel at any time.
- You can export your data for 30 days after the agreement ends. After that it is deleted, as set out in the retention schedule of the Privacy Policy.

## 13. Liability
___ (Legal): limits and exclusions. Nothing in these terms limits what the Data Protection Act, 2012 (Act 843) or consumer law does not allow to be limited.

## 14. Changes to these terms
We give 30 days' notice of a material change. To keep using the service after it takes effect, the organisation's owner must accept the new terms.

## 15. Governing law and disputes
These terms are governed by the laws of Ghana. Disputes go to ___ (Legal: the courts of Ghana, or arbitration under the Alternative Dispute Resolution Act, 2010 (Act 798)).

## 16. Contact
___, ___, Ablekuma, Accra. Email: support@pointregister.com.
$md$, now(), 'V98', 'V98'),

('PRIVACY', '0.1-draft', DATE '2026-12-14', false, 'First draft, for legal review.', $md$
> **Draft for legal review.** This text is not final and must be reviewed by a Ghanaian lawyer before launch.

# Privacy Policy

## Who we are
Point Register is run by ___, of ___, Ablekuma, Accra, Ghana. We are registered with the Data Protection Commission, Ghana, registration number ___. For anything about your personal data, write to privacy@pointregister.com. Data Protection Supervisor: ___.

## Our two roles
- **Controller** of account and service data: what you give us to sign up and use the service, and what we record when you use it.
- **Processor** of what organisations put in their register (assets, custodians, photos, documents, locations, movements, audit logs). The organisation is the controller of that data.

If your details are in an organisation's register (for example, you hold one of its assets), contact that organisation first. If you contact us, we pass your request on to the organisation within 5 working days and help it answer.

## What we collect
- **Account** (required to create an account): name, email, organisation, region, password (stored only as a hash) or your Google or Apple identifier. Optional: phone number, two-step verification settings.
- **Usage and security**: sign-in times, IP address, device and browser, session records, audit log entries.
- **Billing**: billing contact, plan, invoices and the Paystack payment reference. We never see or store card numbers.
- **Support**: the messages and attachments you send to support.
- **Mobile app**: a device identifier; your location only while you capture an asset in the app; the photos you take.
- **Website**: cookies, as described in the Cookie Notice.

## Why we use it, and on what basis
- To provide the service: contract.
- Security and fraud prevention: our legitimate interest.
- Billing and tax records: legal duty.
- Service emails (verification, security notices, reminders you set up): contract.
- Product news and tips: only with your consent, which you can withdraw at any time (s.40).
- Improving the product with aggregated statistics that identify no one: our legitimate interest.

## Required and optional details
You need a name, email, organisation name, region and a password (or Google or Apple sign-in) to create an account. Without them we cannot create it. A phone number is optional; without it you cannot get sign-in codes by text message.

## Who we share it with
We use these service providers, each bound by a written contract to process data only on our instructions:
- Hosting: ___ (location ___).
- Email delivery: Resend or Postmark.
- Text messages: SMSOnlineGH.
- File storage: ImageKit.
- Payments: Paystack.
- Sign-in: Google and Apple, when you choose to sign in with them.
- Encrypted off-site backups: ___.

We give data to authorities only when the law requires it. We never sell personal data (s.88, s.89).

## Where it is stored
Your data is stored with ___ in ___. Where a provider is outside Ghana, ___ (Legal: the safeguards for transfers).

## How long we keep it
- Your organisation's register and content: for the life of the subscription, plus 30 days to export it. Then it is deleted; backups expire within 35 days.
- Account data of a closed account: 30 days, then deleted or de-identified.
- Sign-in history, sessions and IP addresses: 12 months.
- The organisation's audit log: for the life of its subscription.
- API key request logs: 90 days. Webhook delivery attempts: 30 days.
- Invoices and payments: 6 years.
- Records of accepting these documents: the life of the account plus 6 years.
- Data request records: 3 years after they are closed.
- Support tickets: 2 years after they are closed.
- Sign-ups that never verified their email: 30 days.

When the period ends, data is deleted or de-identified so that it cannot be rebuilt.

## How we protect it
Encryption in transit (TLS) and at rest; each organisation's data is isolated in the database; two-step verification; role-based access; audit logs; our staff reach an organisation's data only through a time-limited support grant the organisation gives; and we review these measures regularly (s.28).

## Your rights
You can ask to:
- see the personal data we hold about you (s.32);
- correct it, or delete what is wrong or held unlawfully (s.33);
- stop processing that causes you unwarranted damage or distress (s.39);
- stop direct marketing at any time (s.40);
- not be subject to a significant decision made only by automated means (s.41).

You may also claim compensation for damage caused by a breach of the Act (s.43).

Make a request in the app (Account › Privacy) or by email to privacy@pointregister.com. We may ask for proof of identity. We answer within 40 days, or 21 days for an objection, and we charge no fee.

## Special personal data
We do not ask for health, religious, ethnic or criminal record details. Organisations must not record them in free-text fields without a lawful basis (s.37). Religious organisations may hold their members' particulars as s.38 allows.

## Automated decisions
Point Register makes no significant decisions about people by automated means.

## Children
The service is for organisations and is not directed at children. Accounts are for people aged 18 and over. Schools record assets, not pupils' personal data (Legal: wording for the Education sector).

## Breaches
If a breach affects your data, we contain it, assess it, and tell the Data Protection Commission and the organisations and people affected as soon as practicable (s.31).

## Complaints
Contact us first at privacy@pointregister.com. You also have the right to complain to the Data Protection Commission, Ghana (contact details on its website).

## Changes to this policy
We publish every version, with its date and what changed. For a material change we tell you in the app and by email before it takes effect.
$md$, now(), 'V98', 'V98'),

('COOKIES', '0.1-draft', DATE '2026-12-14', false, 'First draft, for legal review.', $md$
> **Draft for legal review.** This text is not final and must be reviewed by a Ghanaian lawyer before launch.

# Cookie Notice

This notice lists the cookies and browser storage that the Point Register website, web app and developer docs use.

## Strictly necessary (no consent needed)
- **asset_rt** (first party, cookie): keeps you signed in to the web app. HttpOnly, Secure, SameSite=Strict, sent only to the sign-in endpoints. Lasts 30 days, or until you sign out.
- **asset_nb** (first party, cookie): ties a Google or Apple sign-in to the browser that started it. HttpOnly, Secure, SameSite=Strict. Lasts a few minutes.
- **Theme and display settings** (first party, browser storage): remember your light or dark theme and similar choices. Kept until you clear them. Keys: ___.

## Analytics
There are no analytics cookies today. If we add any, they stay off until you accept them in a banner that has equal "Accept" and "Reject" buttons.

## Advertising
We use no advertising cookies.

## Third parties
The map in the app is loaded from Google Maps, which may set its own cookies when you open it.

## Changes
We update this notice when the cookies we use change.
$md$, now(), 'V98', 'V98'),

('DPA', '0.1-draft', DATE '2026-12-14', false, 'First draft, for legal review.', $md$
> **Draft for legal review.** This text is not final and must be reviewed by a Ghanaian lawyer before launch.

# Data Processing Agreement

This agreement forms part of the Terms of Service between ___ ("Point Register", the processor) and the customer organisation (the controller), under sections 29 and 30 of the Data Protection Act, 2012 (Act 843).

## 1. The processing
- **Subject matter and purpose:** providing the Point Register asset register to the customer.
- **Duration:** the term of the agreement, plus the 30-day export window.
- **Nature:** storing, organising, displaying, transmitting, exporting and deleting.
- **Types of personal data:** names, work contact details, roles, custody of assets, photos and documents the customer uploads, locations captured with assets, audit records.
- **People concerned:** the customer's staff, custodians, contractors and contacts.

## 2. Instructions
Point Register processes customer data only on the customer's documented instructions. The product's features and the settings the customer chooses count as instructions.

## 3. Confidentiality
Point Register staff are bound to confidentiality. They reach customer data only through an audited, time-limited support grant that the customer gives.

## 4. Security
Point Register keeps the technical and organisational measures in Annex 2 (s.28) and reviews them regularly.

## 5. Subprocessors
- The current subprocessors are listed in Annex 1 and at /dpa#subprocessors.
- Point Register gives 30 days' notice by email of any change, and the customer may object.

## 6. Data subject requests
Point Register helps the customer answer requests from the people whose data it holds, within 10 working days, so the customer can meet its 40-day deadline.

## 7. Breaches
Point Register tells the customer of a breach affecting its data without undue delay, and within 48 hours of confirming it, with what is known at the time (s.31). Legal to confirm the 48 hours.

## 8. End of the agreement
The customer can export its data for 30 days after the end. Point Register then deletes it; backups expire within 35 days.

## 9. Audit
On request, Point Register provides a written summary of its security measures. Enterprise customers may carry out an on-site audit, at their own cost.

## 10. Acceptance
The organisation's owner accepts this agreement at sign-up, as part of the Terms of Service. A copy can be downloaded from Settings.

## Annex 1: Subprocessors {#subprocessors}
- Hosting: ___ (location ___).
- Email delivery: Resend or Postmark.
- Text messages: SMSOnlineGH (Ghana).
- File storage: ImageKit.
- Payments: Paystack.
- Sign-in: Google and Apple.
- Encrypted off-site backups: ___.

## Annex 2: Security measures
- TLS for all traffic; encryption of the database and backups at rest; backups encrypted before they leave the server.
- Each organisation's data isolated by row-level security in the database.
- Two-step verification, enforceable by the organisation; account lock after repeated failed sign-ins.
- Role-based access and branch and sector limits within the organisation.
- An audit log of changes and security events.
- Staff access only through time-limited support grants given by the customer, each request logged.
- Regular review of these measures.
$md$, now(), 'V98', 'V98');
