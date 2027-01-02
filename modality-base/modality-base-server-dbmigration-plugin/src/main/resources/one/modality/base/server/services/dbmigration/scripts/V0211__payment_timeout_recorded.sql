-- V0211: the history entry of a payment that timed out says what changed, like any other payment change.
--
-- WHY. money_transfer_timeout() marks the payments still pending after gateway_company.notification_timeout as failed, and
-- writes "Payment N timed out" in the history of each booking, without history.changes. The booking replay cannot know what
-- such an entry did, so it marks it "details not recorded" and warns on every later step. Counted in production on
-- 2027-01-02, on the 3000 bookings made since October 2026 that can be replayed: 853 such entries, on 291 bookings.
--
-- WHAT.
--   1. The function also writes the event the server records when a payment fails (UpdateMoneyTransferEvent), in the same
--      shape: a payment of one booking names the booking; a payment shared by several names the whole payment and no booking,
--      the entry itself pointing to the booking's own part (money_transfer_id). Nothing else of the function changes: which
--      payments, the comment, the author, the number returned. Its caller (KBS2's server, every 5 minutes) needs no change.
--   2. The entries already written get the same event, on KBS3 events only (the others are never replayed). A timeout has only
--      one outcome, so nothing is guessed. Left as they are: an entry whose payment is gone, has moved to another booking, or
--      no longer has the amount the comment says.
--
-- PERSONAL DATA. None: ids, an amount and two booleans. No table or column changes: scripts/gdpr-anonymise and
-- scripts/gdpr-erasure are not concerned.
-- COST. Part 2 reads the history of the bookings of KBS3 events by index (about 34000 bookings) and updates about 8600 rows.
-- LOCKS. Row locks on these history rows until the migration batch commits. No BEGIN/COMMIT: the runner wraps every pending
-- script in one transaction.

CREATE OR REPLACE FUNCTION public.money_transfer_timeout() RETURNS integer
    LANGUAGE plpgsql
    AS $$
	declare
		updated integer;
	begin

with
payments as (
	-- select the timed out money_transfers
	select
		case
			when mt2.id is not null then mt2.id
			else mt.id
		end as id,
		case
			when mt2.document_id is not null then mt2.document_id
			else mt.document_id
		end as document_id,
		case
			when mt.document_id is null then mt2.amount
			else mt.amount
		end as amount,
		mt.id as whole_id,
		mt.amount as whole_amount
	from
		money_transfer mt
	left join money_transfer mt2 on
		mt2.parent_id = mt.id or mt2.id = mt.id	-- join on money_transfer to get the children to update. Join the parent with itself to update it as well.
	join money_account ma on
		mt.to_money_account_id = ma.id
	join gateway_company gc on
		ma.gateway_company_id = gc.id
	where
		mt.pending
		and gc.notification_timeout is not null
		and mt.date + make_interval(0,0,0,0,0,0,gc.notification_timeout) < now()
	order by mt.id
),
updated as (
	-- update the money_transfers
	update
		money_transfer
	set
		pending = false,
		successful = false,
		"comment" = 'Timeout - No notification received from gateway'
	from
		payments
	where
		money_transfer.id = payments.id
)
-- insert record in history of all money_transfer with a document_id. The event in "changes" has the shape the server writes:
-- the whole payment, with the booking only when the payment is that booking's alone.
insert into history (document_id, "comment", "date", username, money_transfer_id, changes)
select document_id, 'Payment ' || (amount/100) || ' timed out', now(), 'system', id,
	'[{"$codec":"UpdateMoneyTransferEvent",' || case when id = whole_id then '"document":' || document_id || ',' else '' end
		|| '"moneyTransfer":' || whole_id || ',"amount":' || whole_amount || ',"pending":false,"successful":false}]'
from payments where document_id is not null
;

-- return the number of timed out money_transfers
GET DIAGNOSTICS updated = ROW_COUNT;
return updated;

	END;
$$;

UPDATE history h
SET changes = '[{"$codec":"UpdateMoneyTransferEvent",' || CASE WHEN own.parent_id IS NULL THEN '"document":' || h.document_id || ',' ELSE '' END
    || '"moneyTransfer":' || whole.id || ',"amount":' || whole.amount || ',"pending":false,"successful":false}]'
FROM event e
JOIN document d ON d.event_id = e.id
JOIN money_transfer own ON own.document_id = d.id
JOIN money_transfer whole ON whole.id = coalesce(own.parent_id, own.id)
WHERE e.kbs3
  AND h.document_id = d.id
  AND h.money_transfer_id = own.id
  AND h.username = 'system'
  AND h.comment = 'Payment ' || (own.amount / 100) || ' timed out'
  AND (h.changes IS NULL OR h.changes = '');
