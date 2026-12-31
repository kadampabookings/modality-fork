-- V0208: a device login may be approved as a restricted-read session.
--
-- WHY (Bruno and David, 30 Dec 2026; docs/security/no-personal-data-accounts.md in the aggregate). A restricted-read
-- session is a device login whose answers leave the organisation: it may read only a short list of configuration
-- tables, column by column, and no row about a person or a booking. Sending data out is a decision not every
-- back-office user may take, so the right to approve one is a flag on the approver's account.
--
-- THE CHANGE.
--   1. frontend_account.restricted_device_login: whether this account may approve a restricted-read device login.
--      It means nothing unless device_login is also true, and the guard below refuses enabling it otherwise, and on
--      an account several people share (the rule V0181 gives for device_login, for the same reason).
--      FALSE for every row. Setting it is the privilege: it is set by a migration naming the account, never by a
--      client (AccountFieldsWritePolicy lets a client write backoffice and lang only) and it is left out of the
--      domain model on purpose, read by server SQL only (ModalityDeviceLoginAuthenticationGateway).
--   2. device_login_attempt.restricted_read: whether the decision was about a restricted-read session, so the audit
--      row can tell the two kinds apart.
--
-- This migration enables NOBODY. The accounts are named in a later one, once the feature is accepted on staging.
--
-- PERSONAL DATA. Two booleans, about an account's rights and about a session's kind: not personal data beyond the
-- ids their tables already hold. Booleans, so neither the anonymiser's column check nor the erasure manifest asks
-- for a row. In classification.tsv: frontend_account.restricted_device_login has its own row (not-pii);
-- device_login_attempt.restricted_read is covered by that table's whole-table row (truncated).
--
-- Lock: a constant default is metadata only on both tables. Idempotent.

ALTER TABLE public.frontend_account
    ADD COLUMN IF NOT EXISTS restricted_device_login boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN public.frontend_account.restricted_device_login IS
    'V0208: whether this account may approve a restricted-read device login (configuration tables only). Requires device_login. Set by migration only; guarded by frontend_account_restricted_device_login_guard.';

CREATE OR REPLACE FUNCTION public.frontend_account_restricted_device_login_guard() RETURNS trigger AS $$
DECLARE
    live_persons integer;
BEGIN
    -- Judged on every write that leaves the flag true, not only on the write that sets it: device_login switched
    -- off afterwards must not leave this one standing.
    IF NEW.restricted_device_login IS TRUE THEN
        IF NEW.device_login IS NOT TRUE THEN
            RAISE EXCEPTION 'restricted_device_login needs device_login on frontend_account %', NEW.id;
        END IF;
        SELECT count(*) INTO live_persons
        FROM public.person p
        WHERE p.frontend_account_id = NEW.id AND p.removed IS NOT TRUE;
        IF live_persons <> 1 THEN
            RAISE EXCEPTION 'restricted_device_login cannot be enabled on frontend_account %: % live persons share it. '
                            'The session is approved as one person, so the account must belong to exactly one.',
                            NEW.id, live_persons;
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS frontend_account_restricted_device_login_guard ON public.frontend_account;
CREATE TRIGGER frontend_account_restricted_device_login_guard
    BEFORE INSERT OR UPDATE OF restricted_device_login, device_login ON public.frontend_account
    FOR EACH ROW EXECUTE FUNCTION public.frontend_account_restricted_device_login_guard();

ALTER TABLE public.device_login_attempt
    ADD COLUMN IF NOT EXISTS restricted_read boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN public.device_login_attempt.restricted_read IS
    'V0208: true when the decision was about a restricted-read session (configuration tables only).';
