-- Hand device_login_attempt (and its serial sequence) to whoever owns public.person.
--
-- WHAT WENT WRONG. V0181 created the table with a plain CREATE TABLE and no ownership
-- realignment, so it stayed owned by the role the migration ran as — the application
-- role — while all 190 other tables and 179 other sequences in public are owned by the
-- schema owner. Measured on staging 2026-12-01: exactly one table and one sequence out
-- of step, and they are this pair.
--
-- WHAT IT COST. pg_dump takes an ACCESS SHARE lock on EVERY table even with
-- --schema-only, so one table the dumping role can neither own nor select refuses the
-- whole dump:
--
--     pg_dump: error: query failed: ERROR: permission denied for table device_login_attempt
--     pg_dump: detail: Query was: LOCK TABLE public.attendance, public.document, ... IN ACCESS SHARE MODE
--
-- That is scripts/refresh-schema-dump.sh failing against production on 2026-12-01, which
-- in turn is why scripts/kbs-database-structure.sql sat at 2026-10-22 (V0139) with 48
-- migrations and 27 schema items missing from it. One unaligned owner stopped the schema
-- dump being refreshable at all.
--
-- THE THIRD TIME, which is why this is a migration and not another hand-repair. The same
-- omission has been fixed by hand twice before and both notes are still in the tree:
-- V0109 ("Run ALTER TABLE public.series OWNER TO kbs, as an owner-capable role") and the
-- dev_issue migration ("repaired by hand on prod with ALTER TABLE public.dev_issue OWNER
-- TO kbs"). A hand-repair fixes the database it is run against and nothing else —
-- production was repaired on 2026-12-01, and staging and every database built by running
-- these migrations were still wrong an hour later. V0146, V0165, V0172, V0176 and V0185
-- all carry the realignment inline for exactly this reason; V0181 is the one that did not.
--
-- THE OWNER IS NOT HARD-CODED, following V0176. It is read from public.person, so this
-- works on production, on staging, on a developer's database and on any future clone
-- without any of them needing to agree on a role name.
--
-- IDEMPOTENT AND NON-FATAL. Already-correct databases — production, since the hand repair
-- — do an ALTER that changes nothing. A database whose migration role cannot give the
-- table away raises a WARNING rather than failing: this is tidying, and it must never be
-- the reason a deploy stops on /health "WAITING: db-migration". The same shape V0176 uses.
--
-- No table, column, constraint or index is added, renamed or dropped, so there is nothing
-- here for scripts/gdpr-anonymise/ or scripts/gdpr-erasure/manifest.tsv to classify.
-- Ownership is not data.

DO $$
DECLARE
    app_owner name;
BEGIN
    SELECT pg_get_userbyid(c.relowner) INTO app_owner
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public' AND c.relname = 'person';

    IF app_owner IS NULL THEN
        RAISE WARNING 'V0191: public.person not found, so no owner to align device_login_attempt to';
        RETURN;
    END IF;

    IF to_regclass('public.device_login_attempt') IS NOT NULL THEN
        BEGIN
            EXECUTE format('ALTER TABLE public.device_login_attempt OWNER TO %I', app_owner);
        EXCEPTION WHEN OTHERS THEN
            RAISE WARNING 'V0191: could not realign the owner of public.device_login_attempt to % (%)', app_owner, SQLERRM;
        END;
    END IF;

    -- The sequence is a separate object and was equally out of step. A dump refused on it
    -- would fail just as completely, so it is not an afterthought.
    IF to_regclass('public.device_login_attempt_id_seq') IS NOT NULL THEN
        BEGIN
            EXECUTE format('ALTER SEQUENCE public.device_login_attempt_id_seq OWNER TO %I', app_owner);
        EXCEPTION WHEN OTHERS THEN
            RAISE WARNING 'V0191: could not realign the owner of public.device_login_attempt_id_seq to % (%)', app_owner, SQLERRM;
        END;
    END IF;
END $$;
