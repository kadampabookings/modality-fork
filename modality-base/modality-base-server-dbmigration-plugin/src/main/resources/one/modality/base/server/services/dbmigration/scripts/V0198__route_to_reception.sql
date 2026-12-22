-- V0198: RouteToReception — opens the back office's Reception page (/reception), the front desk's to-do list of the day.
--
-- The page lists who did not arrive, who arrives and who leaves today, and marks bookings arrived, checked out or
-- "did not come" (flagged for the registration team). It writes, so the operation is not read_only. Its own operation
-- rather than RouteToRegistration (V0179's reasoning): the desk needs this page without the whole registration folder,
-- and the registration roles should not receive it unasked. Granted to nobody by this script; until a role ticks it in
-- the role editor, only super administrators (route:*) open the page.
--
-- Opening the page is all this grants. The names shown stay limited to the bookings the caller's grants reach, marking
-- a booking needs SubmitBookings (V0138) and taking a payment needs RecordPayments (V0184), each asked by the server.
--
-- No table or column is added: scripts/gdpr-anonymise and scripts/gdpr-erasure need no change.
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

INSERT INTO operation (operation_code, name, grant_route, read_only, backend, frontend, public, guest)
SELECT 'RouteToReception', 'Reception', '/reception', false, true, false, false, false
 WHERE NOT EXISTS (SELECT 1 FROM operation o WHERE o.operation_code = 'RouteToReception');
