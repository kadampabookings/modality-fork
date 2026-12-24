-- V0200: a door code does not follow a room to another centre.
--
-- LoadRoomAccessEndpoint and SaveRoomAccessEndpoint (V0199) answer for the rooms of the caller's own centre: resource ->
-- site -> organization. Those links are ordinary columns that a back-office client can write through DQL, so somebody
-- with the Reception right at one centre could have moved another centre's room to their own site, read its door code
-- there, and moved it back. The same move would have let them plant a code.
--
-- So the code and the key are cleared, in the same statement, whenever a room's owning centre changes: because the room
-- goes to a site of another centre, or because its site does. A move between two sites of one centre keeps them. A room
-- that really changes centre needs its code entered again, which is right: the new centre has not been told it.
--
-- The third link, organization.global_site_id, needs no trigger: the endpoints ask that the site belongs to the centre too.
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

CREATE OR REPLACE FUNCTION public.trigger_resource_clear_access() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = public, pg_temp
    AS $$
BEGIN
    IF (SELECT s.organization_id FROM site s WHERE s.id = OLD.site_id)
        IS DISTINCT FROM (SELECT s.organization_id FROM site s WHERE s.id = NEW.site_id) THEN
        NEW.door_code := NULL;
        NEW.needs_key := false;
    END IF;
    RETURN NEW;
END
$$;

CREATE OR REPLACE FUNCTION public.trigger_site_clear_access() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = public, pg_temp
    AS $$
BEGIN
    UPDATE resource SET door_code = NULL, needs_key = false
    WHERE site_id = NEW.id AND (door_code IS NOT NULL OR needs_key);
    RETURN NEW;
END
$$;

DROP TRIGGER IF EXISTS clear_access ON resource;
CREATE TRIGGER clear_access BEFORE UPDATE OF site_id ON resource
    FOR EACH ROW WHEN (OLD.site_id IS DISTINCT FROM NEW.site_id)
    EXECUTE FUNCTION public.trigger_resource_clear_access();

DROP TRIGGER IF EXISTS clear_access ON site;
CREATE TRIGGER clear_access AFTER UPDATE OF organization_id ON site
    FOR EACH ROW WHEN (OLD.organization_id IS DISTINCT FROM NEW.organization_id)
    EXECUTE FUNCTION public.trigger_site_clear_access();
