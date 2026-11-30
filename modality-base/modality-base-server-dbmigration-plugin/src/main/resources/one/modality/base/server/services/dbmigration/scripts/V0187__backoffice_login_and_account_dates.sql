-- V0187: per-person back-office logins (tsalden@manjushri), and when each account was created and last connected.
--
-- Managers' decision (November 2026): back-office staff sign in with a login of their own, not an email address,
-- and the account stays linked to an email for password reset. Several logins may share one reset email (a
-- centre's office address). Design: docs/security/backoffice-logins.md.
--
-- 1. WHAT A LOGIN ACCOUNT IS. A frontend_account whose username has the shape of a login: something@centre, with
--    no dot after the @. That shape cannot be an email address anybody can receive mail at, and measured on
--    staging (2026-11-30) none of the 49,664 usernames has it, nor lacks an @. So the shape IS the flag: there is
--    no boolean column that could disagree with the username, and nothing for a client to write. The server
--    creates these accounts only through createBackofficeLogin, which also enforces the stricter spelling
--    (lower case, [a-z0-9._-], at most 64 characters — magic_link.email is varchar(64)).
--
--    The account's mailbox — where codes and notices go — is then NOT the username but the owner person's email,
--    which may be shared and so cannot live in the unique username column. account_mailbox() below is the one
--    definition; the Java side mirrors it (AccountMailbox).
--
-- 2. THREE TRIGGER FUNCTIONS LEARN ABOUT IT (CREATE OR REPLACE; no trigger is created or dropped on
--    frontend_account, whose lock a boot migration should not take twice — see V0098):
--    * trigger_person_on_email_change_update_frontend_username (V0097): an owner's email change used to be
--      copied onto the username. For a login account that would replace the login with an address, so it is
--      skipped: the email of a login account's owner is just the reset mailbox.
--    * trigger_frontend_account_on_username_change_update_bookings (V0080): a login is not an address, so it
--      never becomes a booking's captured email.
--    * trigger_frontend_account_generate_password_email (V0098): KBS2's reset makes no token and sends nothing
--      for a login account. These accounts are for the KBS3 back office only, and KBS3 has its own recovery.
--
-- 3. CASE-INSENSITIVE UNIQUENESS OF LOGINS. frontend_account_corporation_id_username is case-sensitive, while
--    the sign-in compares lower(); a partial unique index on lower(username) for login-shaped rows closes that
--    gap for logins (the existing email rows keep their case variants, as before — V0173).
--
-- 4. ACCOUNT DATES (David, 2026-11-30: "a date creation and a date of last connection on the accounts, both for
--    front office and back office").
--    * creation_date: added NULL and only then given DEFAULT now(). Adding it with the default would stamp every
--      existing account with this migration's time, which is a wrong value rather than an unknown one. Existing
--      accounts stay NULL = "created before 2026-12". Every insert path — the KBS3 gateway, KBS2, the new
--      endpoint — then gets the date from the default, without any of them having to set it.
--    * last_connection_date: maintained by a trigger on auth_session, because every way into KBS3 (password,
--      emailed code, passkey, device approval, back-office view) mints a session row there, and every renewal
--      updates last_renewed. One place instead of one per gateway, and no gateway can forget it. KBS2 sign-ins
--      do not reach auth_session and are not counted. To keep frontend_account from being rewritten on every
--      renewal, the date only moves when it is more than an hour behind. Backfilled from the sessions still
--      held (partial: expired sessions are purged).
--    PERSONAL DATA: last_connection_date is a record of when someone used the system. It is anonymised to NULL
--    on staging (scripts/gdpr-anonymise) and goes with the account when anonymise_person deletes it; it is kept
--    for the life of the account, which is also what makes a dormant-account review possible later.
--
-- Idempotent throughout. No BEGIN/COMMIT.

CREATE OR REPLACE FUNCTION public.is_backoffice_login(p_username text) RETURNS boolean
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
AS $$ SELECT coalesce(p_username ~ '^[^@]+@[^@.]+$', false) $$;

COMMENT ON FUNCTION public.is_backoffice_login(text) IS
    'Is this frontend_account.username a back-office login (name@centre, no dot after the @) rather than an email '
    'address? V0187. Mirrored by BackofficeLogins.isLogin in Java and isBackofficeLogin in kbs3-react.';

-- Where mail for an account goes: the username for an email account, the owner person's email for a login
-- account. NULL when a login account's owner has no email (then nothing can be sent, which callers must accept).
CREATE OR REPLACE FUNCTION public.account_mailbox(p_account_id integer) RETURNS text
    LANGUAGE sql STABLE
AS $$
    SELECT CASE WHEN public.is_backoffice_login(fa.username)
                THEN (SELECT nullif(btrim(p.email), '')
                        FROM public.person p
                       WHERE p.frontend_account_id = fa.id AND p.owner AND p.removed IS NOT TRUE
                       ORDER BY p.id LIMIT 1)
                ELSE fa.username END
      FROM public.frontend_account fa
     WHERE fa.id = p_account_id
$$;

CREATE UNIQUE INDEX IF NOT EXISTS frontend_account_backoffice_login_unique
    ON public.frontend_account (lower(username))
    WHERE public.is_backoffice_login(username);

-- V0097's body with one more condition: never onto a login account.
CREATE OR REPLACE FUNCTION public.trigger_person_on_email_change_update_frontend_username() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.owner IS TRUE AND NEW.email IS NOT NULL AND NEW.email IS DISTINCT FROM OLD.email
       AND NOT EXISTS (SELECT 1 FROM frontend_account fa
                        WHERE fa.id = NEW.frontend_account_id AND public.is_backoffice_login(fa.username)) THEN
        UPDATE frontend_account SET username = NEW.email WHERE id = NEW.frontend_account_id;
    END IF;
    RETURN NEW;
END $$;

-- V0080's body with an early return for a login.
CREATE OR REPLACE FUNCTION public.trigger_frontend_account_on_username_change_update_bookings() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    -- V0187: a back-office login is not an address; it must never become a booking's captured email.
    IF public.is_backoffice_login(NEW.username) THEN
        RETURN NEW;
    END IF;

    update document du
    set person_email = NEW.username
    from document d
             join person p on p.id = d.person_id
             join person pa on pa.id = coalesce(p.account_person_id, p.id)
             join event e on e.id = d.event_id
    where du.id = d.id
      and pa.frontend_account_id = NEW.id
      -- only bookings relying on the fallback; a person with their own email
      -- is unaffected by an account login change
      and nullif(pa.email, '') is null
      and e.end_date > now()
      -- no-op when the captured address is already right: avoids a row lock,
      -- a dead tuple and two index writes per booking on every username edit
      and du.person_email is distinct from NEW.username;

    return NEW;
END
$$;

-- V0098's body with the login-account case joined to its restriction branch: no token, no mail, flags spent.
CREATE OR REPLACE FUNCTION public.trigger_frontend_account_generate_password_email()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
DECLARE
	lt letter%ROWTYPE;
	ml mail%ROWTYPE;
	ma mail_account%ROWTYPE;
	subject letter.subject_en%TYPE;
	body letter.en%TYPE;
	lang text;
	eventid event.id%TYPE := NEW.trigger_send_password_event_id;
	organizationid organization.id%TYPE := null;
	pwdrst_token frontend_account.pwdreset_token%TYPE;
BEGIN
  	RAISE NOTICE 'Entering trigger %.%(%)', TG_RELNAME, TG_NAME, NEW.id;
	-- V0098: an account whose owner stopped their password working gets no reset link, and keeps none.
	-- V0187: nor does a back-office login account — it is for the KBS3 back office, which has its own recovery.
	-- The flags are cleared as below, so the request is spent rather than left pending.
	IF public.is_backoffice_login(NEW.username)
	   OR EXISTS (SELECT 1 FROM account_sign_in_restriction r
	               WHERE r.frontend_account_id = NEW.id AND r.method = 'password' AND r.lifted_at IS NULL) THEN
		UPDATE frontend_account SET trigger_send_password=false, trigger_send_password_event_id=null,
		       pwdreset_token=null, pwdreset_expires=null WHERE id=NEW.id;
		RETURN NEW;
	END IF;
  	select into pwdrst_token md5(random()::text || clock_timestamp()::text)::uuid;
   	if (eventid is not null) then
		select into organizationid organization_id from event where id=eventid limit 1;
	end if;
	-- Letters of the caller's org or NKT (org 1), scope-ranked against the event
	-- context; within a rank the caller's own letter beats the NKT fallback. A
	-- suppressing winner sends nothing (V0043).
	SELECT INTO lt l.* FROM letter l JOIN letter_type t ON l.type_id=t.id
	LEFT JOIN event e ON e.id = eventid
	WHERE t.send_password AND l.active
	  AND (l.organization_id = 1 OR organizationid IS NOT NULL AND l.organization_id = organizationid)
	  AND letter_scope_rank(l.event_id,l.site_id,l.event_type_id,eventid,e.venue_id,e.type_id) IS NOT NULL
	ORDER BY letter_scope_rank(l.event_id,l.site_id,l.event_type_id,eventid,e.venue_id,e.type_id),
	         CASE WHEN l.organization_id = 1 AND organizationid IS DISTINCT FROM 1 THEN 1 ELSE 0 END,
	         l.id
	LIMIT 1;
	IF FOUND AND NOT lt.suppresses_sending THEN
			SELECT INTO ma * FROM mail_account a where eventid is not null and a.organization_id=organizationid or eventid is null and exists(select * from event e where e.corporation_id=NEW.corporation_id and a.organization_id=e.organization_id) order by case when event_id=eventid then 0 else 1 end,case when a.event_id is null and a.organization_id=organizationid then 0 else 1 end,case when a.event_id is null and a.organization_id=1 then 0 else 1 end,id LIMIT 1;
			IF FOUND THEN
				-- V0053: an unsupported/NULL account lang falls back to English instead of raising
				lang := letter_lang_or_default(NEW.lang);
				EXECUTE 'SELECT ($1).' || lang INTO body USING lt;
				EXECUTE 'SELECT ($1).subject_' || lang INTO subject USING lt;
				IF (body is null) THEN
					body := lt.en;
					subject := lt.subject_en;
				END IF;
				-- V0053: mail.subject/content are NOT NULL — skip rather than raise
				IF body IS NULL OR subject IS NULL THEN
					RAISE WARNING 'Password letter % has no usable subject/content (lang %) — nothing sent for account %', lt.id, lang, NEW.id;
				ELSE
					body := replace(body, '[username]', NEW.username);
					body := replace(body, '[pwdResetToken]', pwdrst_token);
					INSERT INTO mail (account_id,letter_id,background,subject,content) values (ma.id, lt.id, true, subject, body);
					INSERT INTO recipient (mail_id, email) values (currval('mail_id_seq'), NEW.username);
				END IF;
			END IF;
	END IF;
	UPDATE frontend_account SET trigger_send_password=false, trigger_send_password_event_id=null, pwdreset_token=pwdrst_token, pwdreset_expires = now() + interval '1 day' WHERE id=NEW.id;
	RETURN NEW;
END $function$;

-- 3b. Back-office access is given to login accounts only, from now on. An email account that has it keeps it until
--     its member of staff is moved onto a login (createBackofficeLogin turns it off then), but no account gains it
--     except a login: that is what makes "a login per person" true rather than optional. In the database, not in
--     the server's write policy, because KBS2 and hand-run SQL write this flag too. Turning it OFF is never refused.
--     To give an email account access in an emergency, a person with database rights disables this trigger.
CREATE OR REPLACE FUNCTION public.frontend_account_backoffice_needs_login() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.backoffice IS TRUE AND (TG_OP = 'INSERT' OR OLD.backoffice IS NOT TRUE)
       AND NOT public.is_backoffice_login(NEW.username) THEN
        RAISE EXCEPTION 'Back-office access is given to back-office logins only (V0187): account % signs in with an email address. Create a back-office login for this person instead.', NEW.id
              USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS frontend_account_backoffice_needs_login ON public.frontend_account;
CREATE TRIGGER frontend_account_backoffice_needs_login
    BEFORE INSERT OR UPDATE OF backoffice ON public.frontend_account
    FOR EACH ROW EXECUTE FUNCTION public.frontend_account_backoffice_needs_login();

-- 4. Account dates.
ALTER TABLE public.frontend_account ADD COLUMN IF NOT EXISTS creation_date timestamptz;
ALTER TABLE public.frontend_account ALTER COLUMN creation_date SET DEFAULT now();
ALTER TABLE public.frontend_account ADD COLUMN IF NOT EXISTS last_connection_date timestamptz;

COMMENT ON COLUMN public.frontend_account.creation_date IS
    'When the account was created (V0187). NULL for accounts created before 2026-12, whose date is unknown.';
COMMENT ON COLUMN public.frontend_account.last_connection_date IS
    'When the account last signed in or renewed a KBS3 session, to the hour (V0187, maintained by the auth_session '
    'trigger). KBS2 sign-ins are not counted. Personal data: NULL on staging; deleted with the account.';

CREATE OR REPLACE FUNCTION public.trigger_auth_session_touch_account() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    UPDATE public.frontend_account fa
       SET last_connection_date = NEW.last_renewed
     WHERE fa.id = NEW.account_id
       AND (fa.last_connection_date IS NULL OR fa.last_connection_date < NEW.last_renewed - interval '1 hour');
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS auth_session_touch_account ON public.auth_session;
CREATE TRIGGER auth_session_touch_account
    AFTER INSERT OR UPDATE OF last_renewed ON public.auth_session
    -- Not tier 'sv': a support or back-office view is stored under the TARGET's person and account, and a member of
    -- staff looking at somebody's account is not that person connecting. (Device-login sessions share the tier and
    -- go uncounted too; the back-office session that approved them already counted.)
    FOR EACH ROW WHEN (NEW.account_id IS NOT NULL AND NEW.tier IS DISTINCT FROM 'sv')
    EXECUTE FUNCTION public.trigger_auth_session_touch_account();

UPDATE public.frontend_account fa
   SET last_connection_date = s.last_seen
  FROM (SELECT account_id, max(last_renewed) AS last_seen
          FROM public.auth_session WHERE account_id IS NOT NULL AND tier IS DISTINCT FROM 'sv' GROUP BY account_id) s
 WHERE fa.id = s.account_id
   AND fa.last_connection_date IS DISTINCT FROM s.last_seen
   AND (fa.last_connection_date IS NULL OR fa.last_connection_date < s.last_seen);

-- Ownership of the functions this migration created (the replaced ones keep their owner) — V0064/V0098 pattern.
DO $$
DECLARE
    schema_owner name;
    fn record;
BEGIN
    SELECT pg_get_userbyid(c.relowner) INTO schema_owner FROM pg_class c WHERE c.oid = 'public.frontend_account'::regclass;
    FOR fn IN
        SELECT p.oid::regprocedure AS signature
          FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
         WHERE n.nspname = 'public'
           AND p.proname IN ('is_backoffice_login', 'account_mailbox', 'trigger_auth_session_touch_account',
                             'frontend_account_backoffice_needs_login')
           AND pg_get_userbyid(p.proowner) <> schema_owner
    LOOP
        BEGIN
            EXECUTE format('ALTER FUNCTION %s OWNER TO %I', fn.signature, schema_owner);
        EXCEPTION WHEN OTHERS THEN
            RAISE WARNING 'V0187: could not realign the owner of % (%)', fn.signature, SQLERRM;
        END;
    END LOOP;
END $$;
