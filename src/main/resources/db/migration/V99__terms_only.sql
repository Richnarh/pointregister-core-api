-- One legal document: the Terms of Service (a decision of 2026-12-14). The privacy policy, the cookie notice and the
-- data processing agreement are withdrawn; the terms now carry a short summary of each (personal data about the
-- account holder, cookies, and how customer data is processed). Their 0.1-draft rows stay as the record of what was
-- shown before (published versions never change, tg_legal_document_final); the API no longer serves them.
--
-- The terms' new wording is 0.2-draft, built from 0.1-draft by replacing section 4. Same effective date, published
-- later: it is the current version.

INSERT INTO legal_document (type, version, effective_at, requires_acceptance, summary, body_md, published_at, published_by, created_by)
SELECT 'TERMS', '0.2-draft', effective_at, false,
       'Privacy, cookies and the processing of customer data are now summarised in these terms; the separate documents are withdrawn.',
       -- line endings normalised on both sides: a checkout may have turned either migration's into CRLF
       replace(replace(body_md, chr(13), ''), replace($old$## 4. Your data
- Your organisation owns its register and everything it puts into Point Register ("customer data").
- We process customer data only to provide the service, under the Data Processing Agreement, which forms part of these terms.$old$, chr(13), ''),
replace($new$## 4. Your data and privacy

### Your organisation's data
- Your organisation owns its register and everything it puts into Point Register ("customer data"), and is its controller. We process it as your processor: only to provide the service, on your instructions (the product's features and the settings you choose).
- Our staff reach it only through a time-limited support grant that you give. We protect it with encryption in transit and at rest, each organisation isolated in the database, two-step verification and audit logs (s.28).
- Our service providers: hosting ___ (___); email Resend or Postmark; text messages SMSOnlineGH; file storage ImageKit; payments Paystack; sign-in Google and Apple; encrypted backups ___. We give 30 days' notice by email before adding one.
- We tell you of a breach affecting your data within 48 hours of confirming it (s.31), and help you answer requests from the people in your register.
- When the agreement ends you can export your data for 30 days. Then it is deleted, and backups expire within 35 days.

### Personal data about you
- To run your account we keep your name, email, organisation and region, your password as a hash (or your Google or Apple identifier) and, if you add it, your phone number. For security we record sign-in times, IP addresses and devices. Payments go through Paystack; we never see card numbers.
- We use it to provide the service, keep it secure and keep billing records. We send product news only if you ticked the box for it, and you can stop it at any time (s.40). We never sell personal data.
- We keep sign-in history and IP addresses for 12 months, invoices for 6 years, and the record of your accepting these terms for the life of the account plus 6 years.
- You can ask to see, correct or delete your data, or object to its use (ss.32, 33, 39, 40): in the app (Account › Privacy) or at privacy@pointregister.com. We answer within 40 days (21 for an objection), free of charge. You may also complain to the Data Protection Commission, Ghana.

### Cookies
The web app uses only the cookies it needs: one keeps you signed in (asset_rt, 30 days), one completes a Google or Apple sign-in (asset_nb, a few minutes). There are no analytics or advertising cookies.$new$, chr(13), '')),
       now(), 'V99', 'V99'
FROM legal_document WHERE type = 'TERMS' AND version = '0.1-draft';

-- the drafts said it, and the summary above replaces them: a check that section 4 was found
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM legal_document WHERE type = 'TERMS' AND version = '0.2-draft' AND body_md LIKE '%### Cookies%') THEN
        RAISE EXCEPTION 'V99: section 4 of the 0.1-draft terms was not found';
    END IF;
END $$;
