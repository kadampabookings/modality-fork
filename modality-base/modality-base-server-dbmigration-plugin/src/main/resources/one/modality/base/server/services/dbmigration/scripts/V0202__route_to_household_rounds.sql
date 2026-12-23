-- V0202: RouteToHouseholdRounds — opens the back office's housekeeping rounds (/household/rounds) and nothing else of
-- Household.
--
-- The rounds go on a tablet shared by the housekeeping team, signed in with a login of its own. RouteToHousehold would
-- have opened the Day plan and the occupancy Gantt with them. The page marks rooms cleaned, checked and set up, so the
-- operation is not read_only. RouteToHousehold still opens the rounds too, so nobody loses a page. Granted to nobody by
-- this script; until a role ticks it in the role editor, only RouteToHousehold and super administrators open the page.
--
-- Opening the page is all this grants, with the household notes and the "same guest stays" marks at that centre (the
-- endpoints of V0201 accept either route). It is not a wall round the data: a back-office login of the centre can still
-- read, through DQL, whatever its read scope allows.
--
-- No table or column is added: scripts/gdpr-anonymise and scripts/gdpr-erasure need no change.
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

INSERT INTO operation (operation_code, name, grant_route, read_only, backend, frontend, public, guest)
SELECT 'RouteToHouseholdRounds', 'Household rounds', '/household/rounds', false, true, false, false, false
 WHERE NOT EXISTS (SELECT 1 FROM operation o WHERE o.operation_code = 'RouteToHouseholdRounds');
