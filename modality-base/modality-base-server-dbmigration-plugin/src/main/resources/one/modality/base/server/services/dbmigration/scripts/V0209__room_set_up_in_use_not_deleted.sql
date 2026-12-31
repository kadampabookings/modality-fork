-- V0209: a room set-up (resource_configuration) that a booking still uses cannot be deleted.
--
-- WHY. document_line.resource_configuration_id is ON DELETE SET NULL, so deleting a set-up in use did not fail: it took the
-- guest out of the room. The column's own trigger (defer_allocate) then allocated the booking again, and a back-office
-- transaction does not check the beds: rehearsed on 2026-12-31, the guest went to another room that was already full, and a
-- guest whose allocation is locked ended with no room. The pages move the bookings they read before they delete. Once staff
-- read only the bookings of their own events, they no longer read them all (aggregate repo,
-- docs/design/rooms-administration-other-events.md).
--
-- WHAT. Deleting a set-up that has a booking line not cancelled -> ROOM_SETUP_IN_USE. It holds for every client and for a
-- deletion that cascades from the room. Past stays count: their room is part of the booking's record.
-- Cancelled lines do not count: they are allocated again, as before, and take no bed.
-- A booking placed on the set-up at the same moment is not missed: its foreign key locks the set-up, the deletion waits for
-- it, and only then runs this check.
--
-- WHO DELETES SET-UPS. The back office moves the bookings first: event room set-up, not-bookable periods. The meal sittings
-- page refuses a sitting in use. RoomCascade refuses a room with any booking. KBS2's rooms graphic: "Revert to global
-- configuration" moves the bookings in a save of its own, then deletes; "Delete room..." deletes whatever is in the room, and
-- is now refused while it has guests. No database function deletes one (checked 2026-12-31).
--
-- NO OVERRIDE: move or cancel the bookings first.
--
-- COST. One look-up on document_line_rc_covering_idx per set-up deleted. No data is read or changed here.
-- LOCKS. CREATE TRIGGER takes SHARE ROW EXCLUSIVE on resource_configuration until the migration batch commits. No BEGIN/COMMIT:
-- the runner wraps every pending script in one transaction. No table or column changes: scripts/gdpr-anonymise is not concerned.

CREATE OR REPLACE FUNCTION public.trigger_resource_configuration_refuse_delete_in_use() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = public, pg_temp
    AS $$
BEGIN
    IF EXISTS(SELECT 1 FROM document_line WHERE resource_configuration_id = OLD.id AND NOT cancelled) THEN
        RAISE EXCEPTION 'ROOM_SETUP_IN_USE resource_configuration % still has bookings: move them to another set-up first', OLD.id;
    END IF;
    RETURN OLD;
END
$$;

DROP TRIGGER IF EXISTS refuse_delete_in_use ON public.resource_configuration;
CREATE TRIGGER refuse_delete_in_use BEFORE DELETE ON public.resource_configuration
    FOR EACH ROW EXECUTE FUNCTION public.trigger_resource_configuration_refuse_delete_in_use();
