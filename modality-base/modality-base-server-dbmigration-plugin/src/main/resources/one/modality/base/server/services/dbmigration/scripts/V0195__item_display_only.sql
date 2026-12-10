-- V0195: item.display_only — an item that is shown on the program and never booked.
--
-- Some sessions are announced for information only: the Offering to the Spiritual Guide puja on the
-- evening before a weekend course (event 1993, Thursday) is open to whoever is there, and nobody
-- books it. Until now a scheduled item was either bookable — and then the booking form offered it as
-- an option, or booked it with the stay, and counted it when deciding who an event part is for — or
-- it was a program session under a day's teaching ticket, which a day without a ticket cannot have.
--
-- The flag is on the item because it is a property of the thing itself: an "OSG" item is display-only
-- in every event it is scheduled in. It names the exception, so it is NOT NULL DEFAULT false and every
-- existing item stays as it is.
--
-- The booking form sets the scheduled items of such an item aside when it receives the policy: they
-- give a day card its title and time, and nothing else reads them. This is a rule of the form, not a
-- constraint — nothing here stops a line being written on a display-only item.

-- One ALTER on `item` — read by every policy query. Adding a column with a constant default is
-- catalog-only; like V0162 it takes ACCESS EXCLUSIVE under the runner's 5 s lock_timeout, so deploy
-- outside a busy moment.
alter table public.item
    add column if not exists display_only boolean default false not null;

COMMENT ON COLUMN item.display_only IS
    'True when the item is only shown on the program (e.g. a puja announced for information) and is never booked.';
