-- V0199: resource.door_code and resource.needs_key — how a guest gets into a room.
--
-- Reception writes both in the welcome letters it prepares each morning: the code of the room's door, where it has a
-- code lock, and whether a key has to go with the letter. Neither was recorded anywhere. They sit on resource, not on
-- resource_configuration, because they belong to the physical door and not to how the room is sold over a period: a
-- new version of a room's set-up, or an event's own set-up, keeps the same lock (setup_beds, V0142, is the precedent).
--
-- door_code IS A SECRET: it opens a room somebody sleeps in. Resource is readable by every back-office user of every
-- centre, so these two columns are deliberately NOT in the domain model: no DQL statement can name them. They are read
-- and written only by LoadRoomAccessEndpoint and SaveRoomAccessEndpoint, which ask for a grant at the centre that owns
-- the room, and door_code is on the client deny lists besides. DO NOT ADD THEM TO THE DOMAIN MODEL.
--
-- NULL door_code means no code is recorded; blank is refused, so there is one way to say it. The code is not
-- necessarily digits ("C1470Y"), hence text. needs_key defaults to false: nothing is said about a room nobody filled in.
--
-- record_changes_for_notification_resource() and trigger_resource_duplicate() both list their columns by name, so a
-- change of code is not logged to sys_log and a duplicated room does not inherit another door's code.
-- The constant default makes ADD COLUMN metadata only.
--
-- Classification: door_code secret, not personal, nulled by the staging anonymiser; needs_key neither.
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

ALTER TABLE resource
    ADD COLUMN IF NOT EXISTS door_code character varying(20),
    ADD COLUMN IF NOT EXISTS needs_key boolean DEFAULT false NOT NULL;

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                   WHERE conname = 'resource_door_code_check' AND conrelid = 'public.resource'::regclass) THEN
        ALTER TABLE resource
            ADD CONSTRAINT resource_door_code_check CHECK (door_code IS NULL OR btrim(door_code) <> '');
    END IF;
END
$do$;

COMMENT ON COLUMN resource.door_code IS
    'SECRET. The code that opens the room''s door; NULL when none is recorded. Read and written only through '
    'LoadRoomAccessEndpoint / SaveRoomAccessEndpoint, never DQL: keep it out of the domain model.';

COMMENT ON COLUMN resource.needs_key IS
    'Whether a guest needs a key for the room. Travels with door_code, through the same two endpoints.';
