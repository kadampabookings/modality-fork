-- V0205: a super administrator may not receive the emails about other people's sign-in devices.
--
-- WHY (David, 30 Dec 2026). Every platform super administrator was emailed each time a member of staff added a passkey
-- or an authenticator app. Some hold the role without being the ones who handle these requests.
--
-- THE CHANGE.
--   1. authorization_super_admin.sign_in_device_emails: whether this super administrator receives them (the request
--      waiting for approval, and the notice of a new login's first device approved automatically). TRUE for every
--      existing and future row, so nothing changes until somebody switches it off on the Sign-in security page. It
--      changes no right: the requests stay on the dashboard, and the super administrator can still decide them.
--      On this table, so that it follows the role when the grant moves to a per-person login (BackofficeLoginRules).
--      Read and written by server SQL only (FactorApprovalNotice, SignInSecurityBoard), and left out of the domain
--      model on purpose: no client query or submit reaches it.
--   2. second_factor_reset.what admits ALERTS_ON and ALERTS_OFF: each change is recorded with who made it, where the
--      page's Activity list reads the other decisions.
--
-- If nobody with the emails on is left to write to, the server writes to every platform super administrator
-- (FactorApprovalNotice): a waiting device is never announced to nobody.
--
-- PERSONAL DATA. A preference attached to a role: not personal data beyond the ids the table already holds. A boolean,
-- so neither the anonymiser's column check nor the erasure manifest asks for a row.
--
-- Lock: a constant default is metadata only; the CHECK validates a small table. Idempotent.

ALTER TABLE public.authorization_super_admin
    ADD COLUMN IF NOT EXISTS sign_in_device_emails boolean NOT NULL DEFAULT true;
COMMENT ON COLUMN public.authorization_super_admin.sign_in_device_emails IS
    'V0205: whether this super administrator receives the emails about other people''s sign-in devices. Changes no right. Read for platform rows (organization_id NULL) only.';

ALTER TABLE public.second_factor_reset DROP CONSTRAINT IF EXISTS second_factor_reset_what_check;
ALTER TABLE public.second_factor_reset ADD CONSTRAINT second_factor_reset_what_check
    CHECK (what IN ('TOTP', 'BACKUP_CODES', 'PASSKEY', 'PASSWORD', 'ACCOUNT', 'ENROLMENT_WINDOW', 'SESSIONS', 'UNBLOCK',
                    'ALERTS_ON', 'ALERTS_OFF'));
