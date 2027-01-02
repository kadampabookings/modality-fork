-- V0210: saving a room set-up (resource_configuration) without changing its type no longer touches its bookings.
--
-- WHY. on_item_changed_cascade_document_lines is AFTER UPDATE OF item_id, and PostgreSQL fires such a trigger when the column
-- is NAMED in the update, whether or not its value changes. The back office saves a room in place with all its fields, so
-- changing only the capacity ran the whole cascade for every booking line not cancelled on the set-up: the line took the
-- set-up's type, its prices were calculated again, and the booking's history got "Changed 'X' room type from 'Dormitory' to
-- 'Dormitory'". For most lines the type was already the same. A line whose type differs from its set-up's lost its own type,
-- and with it possibly its price and its room (defer_allocate). Measured on staging on 2027-01-02: 6178 active lines differ
-- (5183 meals, 964 teachings, 31 accommodation), and all 51 such history entries since 2026-12-31 were from a type to the same.
--
-- WHAT. The same trigger with a WHEN condition: it fires only when the type really changes. The function is not touched, and a
-- real change of type cascades as before, including the back office's new dated version (inserted with the old type, then given
-- the new one). It holds for every client, KBS2 included.
--
-- NOT DONE HERE. History entries already written stay, and no line is given back a type it lost.
--
-- COST. None: one comparison per row updated.
-- LOCKS. DROP TRIGGER takes ACCESS EXCLUSIVE on resource_configuration until the migration batch commits. No BEGIN/COMMIT: the
-- runner wraps every pending script in one transaction. No table or column changes: scripts/gdpr-anonymise is not concerned.

DROP TRIGGER IF EXISTS on_item_changed_cascade_document_lines ON public.resource_configuration;
CREATE TRIGGER on_item_changed_cascade_document_lines AFTER UPDATE OF item_id ON public.resource_configuration
    FOR EACH ROW WHEN (OLD.item_id IS DISTINCT FROM NEW.item_id)
    EXECUTE FUNCTION public.trigger_resource_configuration_on_item_changed_cascade_document();
