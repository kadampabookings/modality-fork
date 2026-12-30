-- V0206: a site keeps its centre, a room keeps its site, and an event keeps its venue once it has one.
--
-- WHY. Reads that hand one centre's data to its own staff find that centre by following these links: resource.site_id ->
-- site.organization_id, and event.venue_id. They are ordinary columns that a back-office client can write through DQL, so
-- somebody granted one centre could point a link at another, read what is there, and point it back. V0200 met this for the
-- door codes and clears them when a room changes centre. The coming read of a hosted festival's rooms (aggregate repo,
-- docs/design/site-occupancy-endpoint.md) would meet it again. None of the links has a reason to change (decided on
-- 2026-12-30), so a change is refused here, below every client: React, the legacy Java back office, KBS2 and raw SQL.
--
-- WHAT.
--   site.organization_id     NOT NULL, and never changes   -> SITE_ORGANIZATION_FIXED
--   resource.site_id         (already NOT NULL) never changes -> RESOURCE_SITE_FIXED
--   event.venue_id           may be empty at first; once set, never changes and is never emptied -> EVENT_VENUE_FIXED
-- An UPDATE that writes the value already there passes, so a form that saves every column still works. INSERT and DELETE
-- are not concerned: no foreign key empties these columns when the row they point at is deleted.
--
-- WHO WROTE THEM. Of the React screens, only the recurring event form, which let users pick another site for an existing
-- event: its field is locked in the same release. The legacy JavaFX recurring events screen still offers the choice, and
-- its save fails if the site is changed. No database function writes any of the three (checked on staging, 2026-12-30).
--
-- V0200's two clear_access triggers stay. They no longer fire in normal use, but a DBA who moves a room by hand, with the
-- trigger below disabled, still gets its door code cleared.
--
-- NO OVERRIDE, as in V0147: correcting a wrong link is a DBA's job, in a reviewed session (ALTER TABLE ... DISABLE TRIGGER
-- fixed_link; the fix; ENABLE TRIGGER).
--
-- DATA. On staging, 2026-12-30: no site without an organization, of 2,217. With one, SET NOT NULL fails and the server does
-- not start, so production must be counted first: select count(*) from site where organization_id is null
--
-- LOCKS. SET NOT NULL takes ACCESS EXCLUSIVE on site, a small table, and CREATE TRIGGER takes SHARE ROW EXCLUSIVE on
-- resource and event, until the migration batch commits. No BEGIN/COMMIT: the runner wraps every pending script in one
-- transaction.

ALTER TABLE public.site ALTER COLUMN organization_id SET NOT NULL;

-- One function for the three: the trigger's argument is the error the client gets, its WHEN clause the rule.
CREATE OR REPLACE FUNCTION public.trigger_refuse_link_change() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = public, pg_temp
    AS $$
BEGIN
    RAISE EXCEPTION '%', TG_ARGV[0];
END
$$;

DROP TRIGGER IF EXISTS fixed_link ON public.site;
CREATE TRIGGER fixed_link BEFORE UPDATE OF organization_id ON public.site
    FOR EACH ROW WHEN (OLD.organization_id IS DISTINCT FROM NEW.organization_id)
    EXECUTE FUNCTION public.trigger_refuse_link_change('SITE_ORGANIZATION_FIXED');

DROP TRIGGER IF EXISTS fixed_link ON public.resource;
CREATE TRIGGER fixed_link BEFORE UPDATE OF site_id ON public.resource
    FOR EACH ROW WHEN (OLD.site_id IS DISTINCT FROM NEW.site_id)
    EXECUTE FUNCTION public.trigger_refuse_link_change('RESOURCE_SITE_FIXED');

DROP TRIGGER IF EXISTS fixed_link ON public.event;
CREATE TRIGGER fixed_link BEFORE UPDATE OF venue_id ON public.event
    FOR EACH ROW WHEN (OLD.venue_id IS NOT NULL AND OLD.venue_id IS DISTINCT FROM NEW.venue_id)
    EXECUTE FUNCTION public.trigger_refuse_link_change('EVENT_VENUE_FIXED');
