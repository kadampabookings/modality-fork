package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.submit.ClientWriteDenyList;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * What no client may write: the sign-in links, and the account columns that decide who can sign in as whom and what
 * an account is allowed to be.
 *
 * <p>Every control on sessions and passwords sits on top of these: the password change proves the current
 * password, the email change proves it too, "stop my password working" closes the password. A client able to write
 * {@code frontend_account.password} or {@code username} directly would step round all of them in one statement —
 * the hash is MD5 salted with the email, so computing one to write is trivial — and one able to write
 * {@code disabled} could undo the control that stops a stolen session. So no client writes them; the server does,
 * through the flows that prove who is asking.
 *
 * <p>{@code invitation}'s authorship is closed for the same reason one step removed: an invitation is
 * the evidence PersonService accepts that somebody asked for a link to their bookings, and evidence a
 * client can author is not evidence. Denying {@code token} — which is NOT NULL — is what stops a client
 * creating one at all.
 *
 * <p>A mail's DELIVERY RECORD is closed for a third reason: it is the mailer's own state, and a client
 * able to write it can make the mailer act again on a mail that was already dealt with. What a client may
 * do to the mail itself — compose one, and nothing to anybody else's — is a row rule rather than a column
 * list, and lives in {@code MailWritePolicy}.
 *
 * <p>{@code document.trigger_send_letter_id} is closed because writing it SENDS a letter: the send_letter
 * trigger composes it and the database addresses it, and the standard letters carry the booking's cart link,
 * a bearer token for the booking, payment included. The send is a named, granted act now
 * (SendDocumentLetterEndpoint, SendDocumentLetter), and the column is how a client would step round it.
 *
 * <p>{@code letter_type}, {@code mail_account} and {@code event_type.registration_mail_account_id} are closed because,
 * since V0160, they decide where a staff alert goes — and a type flag flipped on an ordinary booking letter
 * would send its cart link to that address instead of the booker. See the block in {@link #declare()}.
 *
 * <p>{@code magic_link} is closed entirely: a client able to insert a row there could mint a sign-in link for any
 * account and follow it. No client writes it; the server creates, stamps and retires every row.
 *
 * <p><b>{@code person} is CLOSED to clients as of 2026-09-24 — step 2b of the plan.</b> No client writes a
 * person row now: not a field, not an insert, not an update. The React apps reached this point first, by
 * moving every person write to an endpoint that takes the caller's identity from the session rather than
 * from the payload — UpdatePersonDetails, AddMember, UpdateCustomer, CreateAccountOwner, SetResident,
 * UpdateResident, RemoveCustomers, MergeDuplicatePersons, MergeIntoAccount, UpdateUser. What kept the table
 * open after that was the legacy JavaFX back office: its reception and registration modals INSERT people
 * with an address, and its customers view UPDATES an existing person's email. Those three screens are now
 * refused, which the one remaining user of that client accepted on 2026-09-24 — it is being retired, and
 * they do not use it to write people.
 *
 * <p><b>What closing it actually shuts, because the hole was subtle.</b> It did not take a raw or
 * hand-crafted statement: the owner rule that used to stand here guarded only an OWNER's email, and every row a claim
 * targets is a non-owner — so an ORDINARY client write, the shape a change set produces, could point a
 * stranger's member row at the caller's own address, after which {@code claimMembers} would link it
 * legitimately. Two steps rather than one, and easy to miss precisely because each step looked lawful. The
 * table being shut is what ends it; the person-ownership rule the plan lists as item C is no longer the only
 * way there.
 *
 * <p>The two link columns stay listed below even though the table now covers them. That is deliberate
 * belt-and-braces: they are what the claim and the invitation depend on, and if somebody ever reopens the
 * table for one legitimate field they should not silently reopen those. {@code backoffice} is NOT here and
 * never was on this table — the super-admin toggle writes it on {@code frontend_account}, governed by its own
 * rule in {@link ProtectedEntityWritesJob} (ManageBackofficeAccess), enforced since FrontendAccount joined its
 * ENFORCED_ENTITIES on 2026-10-23.
 *
 * <p>Enforced on every client write regardless of the per-entity switch in {@link ProtectedEntityWritesJob}: that
 * switch protects legitimate screens from a rule nobody has watched yet, and none exists here. On frontend_account
 * the clients write only {@code backoffice} (the customers page's toggle, React and legacy, governed by its own
 * rule) and {@code lang} (the legacy JavaFX front office only; checked 2026-12-11), and create accounts through the
 * server. The legacy JavaFX sign-up form did write a username and password, and is no longer used.
 *
 * @author Claude Code
 */
final class ClientWriteSecrets {

    private ClientWriteSecrets() {}

    static void declare() {
        // Sign-in links: a client that could write one could sign in as anybody
        denyTable("magic_link");
        // People. Every legitimate person write is an endpoint now, on both apps; see the class note.
        // This is step 2b of the front-office write-authorization plan, and it is what finally closes
        // the two-step claim: point a stranger's member row at your own address, then claim it.
        denyTable("person");
        // Where payments go and how they are made. Found 2026-10-10: a caller with NO identity at all —
        // never signed in, or a back-office tab whose session had lapsed — could rewrite a gateway's
        // parameters (secrets included), the URL a payer is sent to after paying, and which gateway a
        // money account uses: nothing on the client path asked who was writing, and neither gateway
        // table was even on the observe-only per-entity list. Payment fraud and phishing in one write.
        //
        // No live client writes any of them: no screen in either React app names these entities outside
        // the generated type files, and production recorded no client write of any of the three in
        // the 30 days of logs available. The legacy GWT back office can create a money account
        // (AddNewMoneyAccountExecutor) and loses that, by the same decision that closed `person` to it:
        // one user, who accepted it. KBS2 writes to the database itself and is unaffected. So the
        // tables close outright rather than behind a permission — and any refusal here is an attempt,
        // so it pages the critical alarm on purpose.
        //
        // PassTemplate was on the same list and is NOT here: the back-office pass designer writes it
        // (2 inserts, 5 updates by staff in those 30 days), so it stays behind EditPassTemplate in
        // ProtectedEntityWritesJob instead.
        for (String table : new String[] { "gateway_parameter", "gateway_company", "money_account" })
            denyTable(table);
        // The LINK between a person and an account, which says "this row, in somebody else's account,
        // IS this human". Setting it hands that account the row's bookings, and TAKES its recordings
        // (the media screens stop listing a linked row in its own account). Any client could set it on
        // any row until now, which is the single worst thing a client could still do to a person.
        //
        // The four legitimate writers are all server operations: approving an invitation, revoking a
        // link, the customer merge, and the claim. The one client that still wrote it — the sign-up
        // and /members claim — became `claimMembers`, which takes no arguments and derives the rows
        // from the caller's own verified sign-in address.
        //
        // The revoked date goes with it. Writable alone, it is an un-revoke: a withdrawn link reads as
        // live again the moment that column is cleared, without touching the link itself.
        for (String column : new String[] { "account_person_id", "account_person_revoked_date" })
            denyColumn("person", column);
        // Signing in: the password, its salt, the name it is checked against, and the reset route
        for (String column : new String[] { "password", "salt", "username", "pwdreset_token", "pwdreset_expires" })
            denyColumn("frontend_account", column);
        // Whether the account works at all, and which organisation's sign-in it answers to
        denyColumn("frontend_account", "disabled");
        denyColumn("frontend_account", "corporation_id");
        // Privilege and legacy flags no member sets for themselves — KBS2 reads some of them
        for (String column : new String[] { "admin", "developer", "security", "tester", "translator",
                                            "trigger_send_password", "trigger_send_password_event_id" })
            denyColumn("frontend_account", column);
        // An invitation is what PersonService accepts as evidence that somebody asked for a link, and
        // approving one gives an account sight of another person's bookings and recordings. It is only
        // evidence if the client cannot author it: a client able to set `inviter_id` could name anybody
        // as the asker and approve it as itself. `token` is the capability the email carries, and it is
        // NOT NULL — denying it is therefore what stops a client inserting an invitation at all, which
        // is the point rather than a side effect. Invitations are created by
        // modality/service/person/createInvitation, which takes the inviter from the session.
        //
        // Checked against both apps before being listed, as the account columns were: the React front
        // office creates invitations through the endpoint, and the React back office writes none. The
        // legacy JavaFX front office DOES still insert them (InvitationLinkService), and would be
        // refused — but only the back-office GWT app is built and deployed, so nothing live reaches it.
        for (String column : new String[] { "token", "inviter_id", "invitee_id" })
            denyColumn("invitation", column);
        // ...and now the whole table (V0157). `pending` and `accepted` were left open while declining was a
        // client write, on the grounds that closing an invitation establishes no link. True, but nothing
        // asked whose invitation it was: any member could close anybody's by id. Once a decline is SHOWN
        // to the inviter ("Kiran declined on 7 Nov"), a forged one is a false statement about a real
        // person. Declining, cancelling and the inviter's "seen" mark are endpoints now
        // (InvitationAnswerRules), each checking the caller is the right party, and the React front
        // office writes invitations nowhere else — so the table closes: no update, no delete, no insert.
        // The column rules above stay, for the reason recorded with them, and so a reopened table would
        // still not reopen authorship.
        denyTable("invitation");
        // A mail's delivery record, and the sign-in link a mail can be pointed at.
        //
        // `transmitted` is what stops a mail being sent twice, so a client able to clear it can make the
        // mailer deliver an already-sent mail again. `transmission_date` and `error` are the same record
        // of what happened. `magic_link_id` is worse than a record: the auto_recipient trigger reads the
        // LINK's own address to address the mail, so setting it aims a mail the caller wrote at the owner
        // of a sign-in link, from a verified Kadampa address.
        //
        // Checked against both apps before being listed: every client reference to the three delivery
        // columns is a READ (the delivery badge, the booking mail column, the volunteering status field
        // lists), and no client sets a mail's magic link at all. The only writers are MailTransmitter and
        // WebPushMailTransmitter, both server-side, which never reach this guard.
        //
        // What a client may still do to a mail is bounded by MailWritePolicy, not by this list: compose
        // its own, and nothing to anybody else's.
        for (String column : new String[] { "transmitted", "transmission_date", "error", "magic_link_id" })
            denyColumn("mail", column);
        // The trigger that SENDS a booking's letter. Writing it fires send_letter, which composes the letter
        // and leaves the database to address it, from document.person_email for every letter carrying the
        // cart link ([yourCart]): a bearer token for the booking, payment included. So a client able to set
        // person_email and then this could mail itself any booking's cart, by sequential id. Sending is
        // a named act now: modality/service/document/sendLetter, granted by SendDocumentLetter (V0128,
        // V0129) and scoped to the booking's organization, which writes this column server-side
        // (ServerWrite.asServerActingFor), where this guard never looks.
        //
        // Last of three steps, in this order on purpose: the React clients moved to the endpoint (live
        // 2026-10-16), the operation was granted to the roles that open Programs (V0129), and only then this.
        // Earlier, every legitimate send would have been refused, and a refusal here pages the critical tier.
        //
        // The legacy JavaFX back office still writes it when confirming a booking with a letter
        // (ToggleConfirmDocumentExecutor) and is refused from now on. It cannot use the endpoint instead,
        // which requires a verified back-office token that client never obtains. It is being retired.
        //
        // What this does NOT close: a holder of SendDocumentLetter can still edit person_email and then
        // send. Only a letter without a bearer token in it ends that.
        denyColumn("document", "trigger_send_letter_id");
        // Payments. A successful money_transfer row (successful defaults to true) makes the
        // defer_compute_document_deposit trigger recompute the booking's paid amount from it, and the client
        // chose the document, the amount and the method — so a member could mark their own booking paid, or
        // flip somebody's pending online payment to successful. Found 2026-10-19.
        //
        // Closed outright because nothing legitimate writes it from a client: the React apps never write it
        // through the generic API, and the payment service records payments server-side, where this list is
        // never consulted (its writes appear in the write census only because they run on the caller's
        // thread). The legacy JavaFX reception and registration payment screens do write it, and are refused
        // from now on: confirmed 2026-10-19 that they are not used for payments.
        denyTable("money_transfer");
        // Where a booking's letters go. Since V0160 a letter of a `letter_type.staff_alert` type is addressed to
        // the mail account it is sent from (the letter's own, else the event type's registration account, else the
        // organisation's) instead of the booker. So two values that only ever chose a SENDER now choose a
        // RECIPIENT, and both were open to any client, anonymous included (security review, 2026-11-12):
        //   - letter_type: flip `staff_alert` on the Confirmation or Event letter type and every automated
        //     booking letter of every centre — the booker's details and the cart link, a bearer token for the
        //     booking, payment included — goes to the type's sending account instead of the booker;
        //   - mail_account.email: point that account at yourself and receive them.
        // Closed outright, like the payment configuration above: letter types are reference rows only migrations
        // write, and no client writes a mail account (checked 2026-11-12: kbs3-react and the legacy Java UI only
        // READ both; KBS2 writes the database itself and never reaches this list). Any refusal is an attempt.
        // The whole mail_account row rather than its email: its name is the recipient's display name, and its
        // organisation and SMTP account decide whose mail it carries.
        denyTable("letter_type");
        denyTable("mail_account");
        // And the SMTP account a mail account sends through (found 2026-12-10 by the CLI's write sweep, which UPDATEd and
        // DELETEd a row as an ordinary back-office caller on staging: mail_account had been closed and its sister left
        // open). Its host, username and password decide which server carries the organisation's mail — magic links and
        // password resets included — so rewriting them hands that mail to whoever runs the new server, and deleting the
        // row stops it silently. Reading the password is already denied (ClientReadSecrets); writing it was not.
        // Closed outright: no client writes an SMTP account (checked 2026-12-10: kbs3-react has no writer, and its
        // "kbsSmtpMailAccount" is a mail_account reference; the legacy Java UI only reads it; MailTransmitter reads it
        // server-side). SMTP accounts are set by hand-run SQL. Any refusal is an attempt.
        denyTable("smtp_account");
        // Videos, published by the server alone (decided 2026-12-12). VideosImportJob inserts them when it imports the
        // news, server-side, where this list is never consulted; no client writes one (React and the legacy Java UI
        // only read). Writable, any back-office client could set Video.public and publish a video to anyone, as the
        // write sweep showed. Any refusal is an attempt.
        denyTable("video");
        // Deprecated in KBS3 (decided 2026-12-12): asking a site's bookers for their passport starts collecting a
        // government identity document, and no KBS3 screen reads or offers it. The field stays in the domain model,
        // which is generated from KBS2, so it is closed here instead: no client sets it, and a decision to collect
        // passports again is a deliberate database change, not a switch any back-office client can flip. The one
        // client writer, the legacy recurring-events "add site", wrote the column's default (false) and no longer does.
        denyColumn("site", "asks_for_passport");
        // The code of a room's door (V0199): written by SaveRoomAccessEndpoint alone, which asks for Rooms set-up at the
        // centre that owns the room. In no domain model either, so a refusal here means somebody added it.
        denyColumn("resource", "door_code");
        // The account change log (decided 2026-12-12, flagged four times by the write sweep). person_account_move records
        // every move of a person between accounts and whether they owned the one they left — the trail a support or
        // data-protection question about "why can this account see that person" is answered from. A trigger on person
        // (V0063) writes it; the person merge and anonymisation rewrite it server-side, where this list is never
        // consulted. No client writes it: the back office's customer history only READS it. Writable, any back-office
        // client could add, rewrite or delete entries. Closed outright, as History's update and delete are
        // (RecordKeepingWritePolicy). Any refusal is an attempt.
        denyTable("person_account_move");
        // What letters are FILLED IN with (security review, 2026-11-25). bracket_pattern.replacement and .condition are
        // SQL: interpret_brackets EXECUTEs `select (<replacement>) from document d where ... and (<condition>)` as the
        // application's database role, for every letter every centre sends, and since the back office's letter preview
        // (modality/service/document/previewLetter) the result comes straight back to the caller. Writable by any
        // back-office client, that is arbitrary SQL for anyone who can send one booking a letter — read
        // frontend_account's password hashes through a preview, or plant a write that fires on every send. Closed
        // outright: bracket patterns are reference rows changed by hand-run SQL (scripts/*bracket*.sql in the
        // aggregate) or migrations, and no client writes them (checked 2026-11-25: kbs3-react's letter editor only
        // READS them for its chips; KBS2 writes the database itself and never reaches this list). Any refusal is an
        // attempt.
        denyTable("bracket_pattern");
        // The event type's link to its registration account is the second step of the same resolution: pointing it
        // at an account someone else reads redirects that type's staff alerts in every centre. Only the column:
        // nothing writes event types from a client today, but an event-type editor may, and its other columns
        // choose no recipient. organization.registration_mail_account_id, the third step, is behind
        // EditOrganizationDetails in ProtectedEntityWritesJob; letter.account_id, the first, behind
        // EditLetterProperties.
        denyColumn("event_type", "registration_mail_account_id");
        int columns = DENIED_COLUMNS.values().stream().mapToInt(Set::size).sum();
        Console.log("🛡 Client writes may not touch people, payments, payment configuration, sign-in links or invitation"
                    + " authorship, a mail's delivery record, a booking's letter trigger, where letters are addressed, what they are filled in with, nor the account's"
                    + " sign-in, status or privilege"
                    + " columns (" + String.join(", ", DENIED_TABLES) + " entirely, plus " + columns
                    + " columns across " + DENIED_COLUMNS.size() + " tables)");
    }

    /*
     * What this class has closed, recorded as it closes it, so the boot line above says what was
     * actually declared. It used to be fixed text, and went stale the day the payment tables were
     * added: a line operators read to learn what is closed must not be able to disagree with the list.
     * Same names as ClientWriteDenyList's on purpose — PersonLinkCheck reads this file for
     * denyTable("person"), denyColumn("invitation" and denyTable("invitation").
     */
    private static final Set<String> DENIED_TABLES = new LinkedHashSet<>();
    private static final Map<String, Set<String>> DENIED_COLUMNS = new LinkedHashMap<>();

    private static void denyTable(String sqlTableName) {
        ClientWriteDenyList.denyTable(sqlTableName);
        DENIED_TABLES.add(sqlTableName);
    }

    private static void denyColumn(String sqlTableName, String sqlColumnName) {
        ClientWriteDenyList.denyColumn(sqlTableName, sqlColumnName);
        DENIED_COLUMNS.computeIfAbsent(sqlTableName, t -> new LinkedHashSet<>()).add(sqlColumnName);
    }
}
