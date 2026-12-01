-- V0192: a new back-office login's first sign-in device may be approved without a super administrator.
--
-- THE RULE (David, 1 Dec 2026). Under `required` with BACKOFFICE_SECOND_FACTOR_GRACE_DAYS set, the FIRST passkey or
-- authenticator app of a per-person back-office login (V0187) that a PLATFORM super administrator created, added inside
-- the login's own grace days (creation day + GRACE_DAYS), is stored APPROVED at once: its creator has already checked
-- the person, so approving its first device a few days later was a second check. Never for a login a centre
-- administrator created, an email account, a super administrator's or data protection officer's login, or an account
-- that ever had a device. Decided in Java (FactorRequest.autoApprovesFirstDevice); the super administrators are told by
-- email, and the account's other sessions end.
--
-- THE CHANGE.
--   1. approval_kind accepts 'NEW_LOGIN' (both V0155 CHECK constraints widened).
--   2. frontend_account.created_by_super_admin: set by the server when the login is created (CreateBackofficeLogin),
--      true when the caller is a platform super administrator. NULL for every account created before, and for any
--      account created another way (KBS2): not eligible.
--   3. frontend_account.first_factor_at: when the account first held a sign-in device of any kind — set once, by
--      trigger, on the first passkey row, the first confirmed authenticator app, or the first super-administrator
--      reset of the account's devices (what = TOTP, BACKUP_CODES, PASSKEY or ACCOUNT — not ending its sessions,
--      reopening setup, unblocking or a password rescue, which say nothing about a device), and never cleared. A device its owner later removes is deleted without trace, so "has a device now" could
--      be emptied and refilled inside the window; this cannot. Backfilled from the rows that exist.
--
-- PERSONAL DATA. created_by_super_admin says how an account was made, not who made it (no person id, so no foreign key
-- into person either: the erasure FK guard stays clear). first_factor_at is a dated fact about a person's account,
-- classified `anonymised` (set NULL on staging, as last_connection_date) in scripts/gdpr-anonymise; the account row,
-- and the column with it, is deleted by person anonymisation (V0153).

ALTER TABLE public.totp_credential DROP CONSTRAINT IF EXISTS totp_credential_approval_kind_check;
ALTER TABLE public.totp_credential ADD CONSTRAINT totp_credential_approval_kind_check
    CHECK (approval_kind IS NULL OR approval_kind IN ('PERSON', 'PROVED', 'GATE_OFF', 'NEW_LOGIN'));

ALTER TABLE public.webauthn_credential DROP CONSTRAINT IF EXISTS webauthn_credential_approval_kind_check;
ALTER TABLE public.webauthn_credential ADD CONSTRAINT webauthn_credential_approval_kind_check
    CHECK (approval_kind IS NULL OR approval_kind IN ('PERSON', 'PROVED', 'GATE_OFF', 'NEW_LOGIN'));

ALTER TABLE public.frontend_account ADD COLUMN IF NOT EXISTS created_by_super_admin boolean;
COMMENT ON COLUMN public.frontend_account.created_by_super_admin IS
    'V0192: true when a platform super administrator created this back-office login (set by the server at creation). Its first sign-in device may then be approved without another super administrator, inside its grace days. NULL: unknown, not eligible.';

ALTER TABLE public.frontend_account ADD COLUMN IF NOT EXISTS first_factor_at timestamptz;
COMMENT ON COLUMN public.frontend_account.first_factor_at IS
    'V0192: when the account first held a sign-in device (passkey, confirmed authenticator app) or a super administrator reset its factors. Set once by trigger, never cleared: an account that ever had a device never counts as a first device again.';

UPDATE public.frontend_account a
   SET first_factor_at = least(
         (SELECT min(c.created_at) FROM public.webauthn_credential c WHERE c.frontend_account_id = a.id),
         (SELECT min(coalesce(t.confirmed_at, t.created_at)) FROM public.totp_credential t
           WHERE t.frontend_account_id = a.id AND t.confirmed_at IS NOT NULL),
         (SELECT min(r.created_at) FROM public.second_factor_reset r WHERE r.frontend_account_id = a.id
           AND r.what IN ('TOTP', 'BACKUP_CODES', 'PASSKEY', 'ACCOUNT')))
 WHERE a.first_factor_at IS NULL
   AND (EXISTS (SELECT 1 FROM public.webauthn_credential c WHERE c.frontend_account_id = a.id)
     OR EXISTS (SELECT 1 FROM public.totp_credential t WHERE t.frontend_account_id = a.id AND t.confirmed_at IS NOT NULL)
     OR EXISTS (SELECT 1 FROM public.second_factor_reset r WHERE r.frontend_account_id = a.id
                AND r.what IN ('TOTP', 'BACKUP_CODES', 'PASSKEY', 'ACCOUNT')));

CREATE OR REPLACE FUNCTION public.trigger_note_first_factor() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    UPDATE public.frontend_account SET first_factor_at = now()
     WHERE id = NEW.frontend_account_id AND first_factor_at IS NULL;
    RETURN NULL;
END
$$;
COMMENT ON FUNCTION public.trigger_note_first_factor() IS
    'V0192: stamps frontend_account.first_factor_at the first time the account holds a sign-in device or is reset.';

DROP TRIGGER IF EXISTS note_first_factor ON public.webauthn_credential;
CREATE TRIGGER note_first_factor AFTER INSERT ON public.webauthn_credential
    FOR EACH ROW EXECUTE FUNCTION public.trigger_note_first_factor();

DROP TRIGGER IF EXISTS note_first_factor ON public.totp_credential;
CREATE TRIGGER note_first_factor AFTER INSERT OR UPDATE OF confirmed_at ON public.totp_credential
    FOR EACH ROW WHEN (NEW.confirmed_at IS NOT NULL) EXECUTE FUNCTION public.trigger_note_first_factor();

DROP TRIGGER IF EXISTS note_first_factor ON public.second_factor_reset;
CREATE TRIGGER note_first_factor AFTER INSERT ON public.second_factor_reset
    FOR EACH ROW WHEN (NEW.what IN ('TOTP', 'BACKUP_CODES', 'PASSKEY', 'ACCOUNT'))
    EXECUTE FUNCTION public.trigger_note_first_factor();
