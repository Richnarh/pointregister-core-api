-- The Terms of Service 1.0: the first final version (2026-12-15). The owner UI session relayed the user's approval:
-- "remove Draft for legal review, I'm okay with the terms". Built from 0.3-draft (V100), with the same effective
-- date. It is published later, so it is the current version.
-- - The draft banner at the top is removed: the document starts at its heading.
-- - Section 4's two open blanks (the hosting and backup providers) are worded without names; a later version may name
--   them.
-- The checks at the end fail if a blank ("___") or the banner is left anywhere. The drafts stay on record.

DO $$
DECLARE
    b text;
BEGIN
    SELECT body_md INTO b FROM legal_document WHERE type = 'TERMS' AND version = '0.3-draft';
    IF b IS NULL THEN
        RAISE EXCEPTION 'V103: the 0.3-draft terms were not found';
    END IF;
    -- a checkout may have turned this file's line endings into CRLF: normalise both sides
    b := replace(b, chr(13), '');

    -- the draft banner and the blank line after it
    b := replace(b, '> **Draft for legal review.** This text is not final and must be reviewed by a Ghanaian lawyer before launch.', '');
    b := ltrim(b, E'\n ');

    -- section 4: the providers not named yet
    b := replace(b, 'hosting ___ (___);', 'hosting: a cloud hosting provider;');
    b := replace(b, 'encrypted backups ___.', 'encrypted backups: a storage provider separate from our hosting.');

    IF left(b, length('# Terms of Service')) <> '# Terms of Service' THEN
        RAISE EXCEPTION 'V103: the terms do not start at their heading';
    END IF;
    IF position('___' in b) > 0 THEN
        RAISE EXCEPTION 'V103: a blank (___) is left in the terms';
    END IF;
    IF position('Draft for legal review' in b) > 0 THEN
        RAISE EXCEPTION 'V103: the draft banner is left in the terms';
    END IF;
    IF position('hosting: a cloud hosting provider;' in b) = 0 OR position('encrypted backups: a storage provider separate from our hosting.' in b) = 0 THEN
        RAISE EXCEPTION 'V103: a replacement in section 4 was not made';
    END IF;

    INSERT INTO legal_document (type, version, effective_at, requires_acceptance, summary, body_md, published_at, published_by, created_by)
    SELECT 'TERMS', '1.0', effective_at, false, 'First published version.', b, clock_timestamp(), 'V103', 'V103'
    FROM legal_document WHERE type = 'TERMS' AND version = '0.3-draft';
END $$;
