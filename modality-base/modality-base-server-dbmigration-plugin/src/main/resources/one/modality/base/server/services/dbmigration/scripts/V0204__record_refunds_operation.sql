-- V0204: the RecordRefunds operation - recording a refund is no longer part of recording a payment.
--
-- WHY. A refund is a negative payment (1,910 entered by hand in two years, 1,817 of them Online: local copy of
-- staging, 2026-12-25), and V0184 put it under RecordPayments with everything else the desk records. David wants
-- giving money back to be a right of its own: the desk takes payments, the people who do the refunds record refunds,
-- and neither implies the other.
--
-- WHAT. The payment endpoints (DocumentService recordPayment / editPayment, served by BookingPayments in
-- modality-ecommerce-document-service-server) ask the right by the amount's sign, in the organisation and event that
-- own the booking:
--   * recording: a negative amount asks RecordRefunds, a positive one RecordPayments - one of them, not both;
--   * editing: the right for the amount as stored AND the right for the new one. A refund corrected to another refund
--     asks RecordRefunds alone; a payment turned into a refund, or a refund into a payment, asks both;
--   * transfers between bookings stay under RecordPayments (their negative row is not a refund: the money stays), and
--     deleting stays under DeletePayments, a refund's row included.
--
-- WHO. Granted to NOBODY, as DeletePayments was: an administrator ticks it onto the role that does the refunds. So from
-- this version on, a role holding RecordPayments records no refund until that is done. Super administrators hold it
-- through `operation:*` (it is not explicit_only: a refund recorded by mistake can be edited or deleted).
--
-- Seeded as V0184 seeded the other two: no grant_route (it gates controls, not a page), backend only, and neither public
-- nor guest - either would grant it to every caller, anonymous included.
--
-- RecordPayments' name said it covers refunds; it is corrected only where it still reads as V0184 wrote it.
--
-- Idempotent: an existing operation is not inserted again, and the renaming finds nothing the second time.
--
-- No anonymiser or erasure-manifest change: operation is classified ('*', 'not-pii', 'reference'), and this adds a row,
-- not a column.

INSERT INTO operation (operation_code, name, backend, frontend, public, guest, read_only)
SELECT 'RecordRefunds', 'Record refunds on bookings', true, false, false, false, false
 WHERE NOT EXISTS (SELECT 1 FROM operation o WHERE o.operation_code = 'RecordRefunds');

UPDATE operation SET name = 'Record payments and transfers on bookings'
 WHERE operation_code = 'RecordPayments' AND name = 'Record payments, refunds and transfers on bookings';
