-- V0207: an event keeps its organization.
--
-- WHY. The read rules give staff the bookings of the events they are granted, and an organization-wide grant covers the
-- events whose event.organization_id is that organization (ChatReadScope.GRANTED_EVENTS and the scopes built on it). The
-- column is an ordinary one that a back-office client can write through DQL. So somebody granted one centre could move
-- another centre's event to their own, read its bookings with the names, and move it back. The rooms occupancy endpoint
-- (modality/service/resource/siteOccupancy) relies on the same column. Found by the security review of 2026-12-30.
--
-- WHAT. event.organization_id (already NOT NULL) never changes -> EVENT_ORGANIZATION_FIXED. An UPDATE that writes the value
-- already there passes, so a form that saves every column still works. INSERT and DELETE are not concerned.
-- The function is V0206's; this is a script of its own because V0206 has already run on staging.
--
-- WHO WRITES IT. Only inserts: the React event forms and series duplication, the residents' rents, the legacy JavaFX event
-- creator and recurring events screen (on a new event), and copy_event(), whose UPDATE leaves the column alone. No database
-- function updates it. On staging, 2026-12-30, no booking has another organization than its event's, so there is no trace of
-- a change ever made.
--
-- NO OVERRIDE, as in V0206: a DBA corrects a wrong one in a reviewed session (ALTER TABLE event DISABLE TRIGGER
-- fixed_organization; the fix, with the event's bookings; ENABLE TRIGGER).
--
-- LOCKS. CREATE TRIGGER takes SHARE ROW EXCLUSIVE on event until the migration batch commits. No BEGIN/COMMIT: the runner
-- wraps every pending script in one transaction.

DROP TRIGGER IF EXISTS fixed_organization ON public.event;
CREATE TRIGGER fixed_organization BEFORE UPDATE OF organization_id ON public.event
    FOR EACH ROW WHEN (OLD.organization_id IS DISTINCT FROM NEW.organization_id)
    EXECUTE FUNCTION public.trigger_refuse_link_change('EVENT_ORGANIZATION_FIXED');
