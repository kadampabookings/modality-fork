-- V0190: a back-office login's password-reset code reaches its reset email, not the login.
--
-- THE FAULT (staging and production, 30 Nov 2026). A reset requested with a back-office login (V0187) created its
-- magic link, queued the mail and handed it to the mailer without error - addressed to the login itself
-- (name@centre). A mail carrying a magic link is not addressed by the Java sender: ModalityServerMailServiceProvider
-- leaves it to this trigger, which writes the recipient from magic_link.email. For a login that column holds the
-- login, by design (the link is keyed by the account, and redeeming it finds the account by it). V0187 taught the
-- Java side (AccountMailbox) where a login's mail goes, but not this trigger. Nothing leaked: a login has no dot
-- after the @, so its "domain" is a bare word no mail is delivered to - the mails were lost.
--
-- THE FIX. Only the magic-link branch changes. When the link's address is a login, the recipient is the login
-- account's mailbox, public.account_mailbox() (V0187) - its owner's email, which several logins may share. When
-- the account has no such email the mail is discarded with a warning, as an unreachable guest's letter already is,
-- rather than sent to the login. Every other mail is addressed exactly as before.
--
-- BASED ON the live body: trigger_mail_auto_recipient = V0160, the last migration defining it. Checked identical
-- on kbs_local and staging (30 Nov 2026) before writing this. The function keeps its owner (CREATE OR REPLACE).
-- No new table or column: the staging anonymiser and the erasure manifest are not concerned.

CREATE OR REPLACE FUNCTION public.trigger_mail_auto_recipient() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    ma mail_account%ROWTYPE;
    doc document%ROWTYPE;
    mlink magic_link%ROWTYPE;
    type letter_type%ROWTYPE;
    email recipient.email%type;
    account_email recipient.email%type;
    recipient_person_id recipient.person_id%type;
    recipient_name recipient.name%type; -- V0160
    alert_letter letter%ROWTYPE;        -- V0160
BEGIN
    RAISE NOTICE 'Entering trigger %.%(%)', TG_RELNAME, TG_NAME, NEW.id;
    IF (NOT EXISTS(select * from recipient where mail_id=NEW.id)) THEN
        IF (NEW.out) THEN -- outgoing email => sent to the person
            -- Magic-link mails first: the link's own address is authoritative even when
            -- the mail also carries a document_id (the document branch used to shadow it).
            select into mlink * from magic_link where id=NEW.magic_link_id;
            IF FOUND AND nullif(mlink.email, '') IS NOT NULL THEN
                IF public.is_backoffice_login(mlink.email) THEN
                    -- V0190: a back-office login (V0187) is keyed by its login, which is not an address. Its codes
                    -- go to the account's mailbox, the owner's email - the same rule as AccountMailbox in Java.
                    email := (select public.account_mailbox(fa.id) from frontend_account fa
                               where fa.corporation_id = 1 and lower(fa.username) = lower(mlink.email)
                                 -- implied by the link's address; lets the planner use V0187's partial index
                                 and public.is_backoffice_login(fa.username)
                               order by fa.id limit 1);
                    IF email IS NULL THEN
                        -- No reset email to write to: discarded, as an unreachable guest's letter is below,
                        -- rather than sent to a login nobody can receive mail at.
                        RAISE WARNING 'auto_recipient: back-office login of magic link % has no reset email, mail % discarded', mlink.id, NEW.id;
                        DELETE FROM mail WHERE id = NEW.id;
                    ELSE
                        INSERT INTO recipient (mail_id, email) values (NEW.id, email);
                    END IF;
                ELSE
                    INSERT INTO recipient (mail_id, email) values (NEW.id, mlink.email);
                END IF;
            ELSE
                select into doc * from document d where d.id=NEW.document_id;
                IF FOUND THEN -- email sent for a specific booking
                    -- The account login mailbox (NULL for guest bookings — no person row / no account).
                    account_email := (select fa.username from person p join frontend_account fa on fa.id=p.frontend_account_id where p.id=doc.person_id);
                    select into type lt.* from letter l join letter_type lt on lt.id=l.type_id where l.id=NEW.letter_id;
                    recipient_person_id := doc.person_id;
                    if (type.staff_alert) then
                        -- V0160: staff alerts go to the letter's own account, else the event type's,
                        -- else the organisation's registration account - never to the booker, and
                        -- never to the "closest" account the sender resolution falls back to.
                        -- Unreachable when none applies or it has no address: recorded as failed below.
                        select into alert_letter * from letter where id=NEW.letter_id;
                        select into ma * from mail_account
                         where id=letter_staff_alert_account_id(alert_letter, doc.organization_id, doc.event_id);
                        recipient_person_id := null;
                        recipient_name := ma.name;
                        email := nullif(btrim(ma.email), '');
                    elsif (type.payer and doc.payer_id is not null) then
                        -- V0109: payment requests go to whoever pays for the booking: their own
                        -- address, else their account login. Read live, never captured. No
                        -- fallback to the attendee: a payer's cart can hold other attendees'
                        -- bookings, so an unreachable payer discards the mail (below) instead.
                        recipient_person_id := doc.payer_id;
                        email := (select coalesce(nullif(p.email, ''), nullif(fa.username, ''))
                                    from person p
                                             left join frontend_account fa on fa.id = p.frontend_account_id
                                   where p.id = doc.payer_id);
                    elsif (type.order) then
                        -- Order letters carry booking access: address the account that owns the
                        -- booking (deliberate since the stage-1 guest-access arc); guests fall
                        -- back to the email typed on the booking form.
                        email := coalesce(nullif(account_email, ''), nullif(doc.person_email, ''));
                    else
                        -- All other letters target the attendee: their own address first, the
                        -- account owner's when they have none (person_email NULL = "reach them
                        -- via their account owner").
                        email := coalesce(nullif(doc.person_email, ''), nullif(account_email, ''));
                    end if;
                    IF email IS NULL AND type.staff_alert THEN
                        -- V0160: a staff alert nobody can receive is KEPT, as a failed mail (transmitted,
                        -- with the reason), not deleted. Deleting it would make KBS2's automation, which
                        -- sends a letter to a booking once there is no mail of it, compose and discard it
                        -- again every minute, for every matching booking, forever. Kept, it shows as
                        -- failed in the booking's mails; transmitted, no mailer picks it up, so the
                        -- missing recipient row is never met.
                        RAISE WARNING 'auto_recipient: no staff mail account with an address for staff alert mail % (document %), recorded as failed', NEW.id, doc.id;
                        UPDATE mail SET transmitted = true, transmission_date = now(),
                                        error = 'Staff alert not sent: no mail account with an address (letter, event type or organisation)'
                         WHERE id = NEW.id;
                    ELSIF email IS NULL THEN
                        -- Truly unreachable (guest with no usable email): discard the mail
                        -- instead of violating recipient.email NOT NULL and rolling back the
                        -- enclosing transaction (booking confirm, system-letter batch, ...).
                        -- The mail row is deleted (not left recipient-less) so the mailers
                        -- never meet an address-less mail — KBS2's JavaMailSender indexes
                        -- getRecipients(TO)[0] unguarded. Same self-delete pattern as the
                        -- existing discard trigger on mail.
                        RAISE WARNING 'auto_recipient: no address resolvable for mail % (document %), mail discarded', NEW.id, doc.id;
                        DELETE FROM mail WHERE id = NEW.id;
                    ELSE
                        INSERT INTO recipient (mail_id, person_id, name, email) values (NEW.id, recipient_person_id, recipient_name, email); -- V0160: name
                    END IF;
                END IF;
            END IF;
        ELSE -- incoming email => sent to the mail_account
            SELECT INTO ma * FROM mail_account where id=NEW.account_id LIMIT 1;
            IF FOUND THEN
                INSERT INTO recipient (mail_id, name, email) values (NEW.id, ma.name, ma.email);
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END $$;
