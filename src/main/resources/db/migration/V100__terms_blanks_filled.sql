-- The Terms of Service 0.3-draft: the blanks the user has decided are filled (2026-12-15). These are the company
-- name, refunds, support hours and channels, the liability limits, disputes and contact. Built from 0.2-draft
-- (V99), with the same effective date; published later, so it is the current version.
-- Still open: in section 4, the hosting provider and the encrypted backups. The check at the end fails if any other
-- blank ("___") is left.

DO $$
DECLARE
    b text;
BEGIN
    SELECT body_md INTO b FROM legal_document WHERE type = 'TERMS' AND version = '0.2-draft';
    IF b IS NULL THEN
        RAISE EXCEPTION 'V100: the 0.2-draft terms were not found';
    END IF;
    -- a checkout may have turned this file's line endings into CRLF: normalise both sides
    b := replace(b, chr(13), '');

    -- 1. who the agreement is with
    b := replace(b, 'between ___ (', 'between Khoders Technologies (');

    -- 7. refunds (a sub-heading: the owner UI's renderer does not nest lists)
    b := replace(b, replace($o$- Refunds: ___ (Legal).
$o$, chr(13), ''), replace($n$
### Refunds
- You can cancel at any time. Cancelling stops the next renewal; the plan stays active until the end of the period you paid for. We don't refund the rest of a period you've already started.
- If you move to a cheaper plan, the difference is credited to your next invoices, not paid back.
- If we charge you twice or by mistake, we refund the wrong amount in full, through Paystack, within 14 days of your telling us.
- If we end the agreement without cause, or close the service, we refund the unused part of the period you paid for.
$n$, chr(13), ''));

    -- 8. support
    b := replace(b, '- Support hours and channels: ___.', replace($n$- Support hours: 8am to 5pm, Monday to Saturday, except public holidays in Ghana.
- Support channels: call or WhatsApp +233 54 129 8897, or email support@pointregister.com. Messages sent outside these hours are answered on the next working day.$n$, chr(13), ''));

    -- 12. ending the agreement: the privacy policy is withdrawn, section 4 holds the retention
    b := replace(b, 'as set out in the retention schedule of the Privacy Policy.', 'as set out in section 4.');

    -- 13. liability
    b := replace(b, '___ (Legal): limits and exclusions. Nothing in these terms limits what the Data Protection Act, 2012 (Act 843) or consumer law does not allow to be limited.',
                 replace($n$- Point Register keeps records and calculates figures (such as depreciation) from what you enter. It does not give accounting, tax or legal advice, and you are responsible for the decisions you make with it.
- Neither side is liable for indirect or consequential loss, or for lost profits, revenue or goodwill.
- Our total liability to you in any 12 months is limited to the fees you paid us in the 12 months before the claim.
- These limits don't apply to fraud, wilful misconduct, death or personal injury caused by negligence, or your duty to pay fees. Nothing in these terms limits anything that Ghana's Data Protection Act, 2012 (Act 843) or other law doesn't allow to be limited.$n$, chr(13), ''));

    -- 15. disputes
    b := replace(b, 'Disputes go to ___ (Legal: the courts of Ghana, or arbitration under the Alternative Dispute Resolution Act, 2010 (Act 798)).',
                 'We first try to settle a dispute in good faith for 30 days. If that fails, it goes to the courts of Ghana.');

    -- 16. contact
    b := replace(b, '___, ___, Ablekuma, Accra. Email: support@pointregister.com.',
                 'Khoders Technologies, Ablekuma, Accra. Call or WhatsApp +233 54 129 8897. Email: support@pointregister.com.');

    -- every blank outside section 4 must be gone (section 4 runs from its heading to section 5's)
    IF position('## 4. ' in b) = 0 OR position('## 5. ' in b) = 0 THEN
        RAISE EXCEPTION 'V100: sections 4 and 5 of the terms were not found';
    END IF;
    IF position('___' in substr(b, 1, position('## 4. ' in b) - 1) || substr(b, position('## 5. ' in b))) > 0 THEN
        RAISE EXCEPTION 'V100: a blank (___) is left outside section 4 of the terms';
    END IF;
    IF position('### Refunds' in b) = 0 OR position('Support hours: 8am' in b) = 0 OR position('Our total liability' in b) = 0
            OR position('as set out in section 4.' in b) = 0 OR position('Draft for legal review' in b) = 0 THEN
        RAISE EXCEPTION 'V100: a replacement in the terms was not made';
    END IF;

    INSERT INTO legal_document (type, version, effective_at, requires_acceptance, summary, body_md, published_at, published_by, created_by)
    SELECT 'TERMS', '0.3-draft', effective_at, false,
           'Company name, refunds, support hours and channels, liability, disputes and contact filled in.',
           b, clock_timestamp(), 'V100', 'V100'
    FROM legal_document WHERE type = 'TERMS' AND version = '0.2-draft';
END $$;
