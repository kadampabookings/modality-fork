-- V0201: household_note — the household team's own short notes on a room ("lamp to replace", "keep the cot in here").
--
-- The team writes and removes them all day, on the rounds' tablet and on the Household pages. They are not
-- resource_configuration.comment, which belongs to Rooms set-up, describes how a room is sold over a period and often
-- names the resident living there. Several notes per room, each with its date and never an author: a note is the
-- team's, and who typed it is a record about a member of staff nobody needs.
--
-- FREE TEXT, SO TREATED AS PERSONAL. The pages ask for no guest name and no health detail, but nothing can prevent one.
-- So the table is deliberately NOT in the domain model: no DQL statement reaches it, and clients cannot send raw SQL. It
-- is read and written only through the four household endpoints of modality-hotel-server-resource-plugin, which ask for
-- a grant at the centre that owns the room. A removed note is deleted, not flagged. DO NOT ADD IT TO THE DOMAIN MODEL.
--
-- organization_id is the centre the note was written at. It is stored, not derived from the room, so a room that moves
-- to another centre (V0200's case) does not show the first centre's notes there.
--
-- Classification: truncated by the staging anonymiser; tied to a room, not to a booking or a person, so the erasure
-- routines do not reach it. No foreign key into person, account or document (check-erasure-fk-guard.py).
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

CREATE TABLE IF NOT EXISTS public.household_note (
    id              serial                 PRIMARY KEY,
    organization_id integer                NOT NULL REFERENCES public.organization(id) ON DELETE CASCADE,
    -- Deleting a room deletes what was noted about it.
    resource_id     integer                NOT NULL REFERENCES public.resource(id) ON DELETE CASCADE,
    note            character varying(200) NOT NULL
        CONSTRAINT household_note_note_chk CHECK (btrim(note) <> ''),
    created_at      timestamptz            NOT NULL DEFAULT now()
);

-- Every read is "the notes of a centre"; the count per room uses both columns.
CREATE INDEX IF NOT EXISTS household_note_organization_resource_idx
    ON public.household_note (organization_id, resource_id);
-- For the cascade when a room is deleted.
CREATE INDEX IF NOT EXISTS household_note_resource_idx
    ON public.household_note (resource_id);

REVOKE ALL ON TABLE public.household_note FROM PUBLIC;
REVOKE ALL ON SEQUENCE public.household_note_id_seq FROM PUBLIC;

COMMENT ON TABLE public.household_note IS
    'The household team''s own short notes on rooms (V0201). Free text, so treated as personal data: read and written '
    'only through the household endpoints, never DQL: keep it out of the domain model. A removed note is deleted.';
COMMENT ON COLUMN public.household_note.organization_id IS
    'The centre the note was written at: a room that moves to another centre does not show it there.';
COMMENT ON COLUMN public.household_note.note IS
    'At most 200 characters. The pages ask for no guest name and no health detail.';
COMMENT ON COLUMN public.household_note.created_at IS
    'When it was written. Who wrote it is deliberately not recorded.';

-- Ownership: hand the table and its sequence to whoever owns public.person, as V0191 does -- warning rather than
-- failing, because a tidy-up must never abort the boot chain.
DO $$
DECLARE
    app_owner name;
BEGIN
    SELECT pg_get_userbyid(c.relowner) INTO app_owner
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
     WHERE n.nspname = 'public' AND c.relname = 'person';

    IF app_owner IS NOT NULL THEN
        BEGIN
            EXECUTE format('ALTER TABLE public.household_note OWNER TO %I', app_owner);
        EXCEPTION WHEN OTHERS THEN
            RAISE WARNING 'V0201: could not realign the owner of public.household_note to % (%)', app_owner, SQLERRM;
        END;
        BEGIN
            EXECUTE format('ALTER SEQUENCE public.household_note_id_seq OWNER TO %I', app_owner);
        EXCEPTION WHEN OTHERS THEN
            RAISE WARNING 'V0201: could not realign the owner of public.household_note_id_seq to % (%)', app_owner, SQLERRM;
        END;
    END IF;
END $$;
