package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.spi.ConsoleProvider;
import dev.webfx.platform.service.SingleServiceProvider;

import java.util.ArrayList;
import java.util.List;

/**
 * The chat read rules themselves — which entities are scoped, by what, and which are left alone.
 *
 * <p>Asserted as DQL text rather than through the compiler, deliberately. What the sql comes out as is
 * pinned in webfx-stack-fork's {@code ChatReadScopeCheck}, against the compiler and both injection points;
 * what is pinned HERE is the rule — that a message is bounded by its conversation and not by its author,
 * that the centre boundary is the event and not the organisation, and that an entity nobody named is
 * untouched. Those are the decisions a reader would want to argue with, and they are the ones that do not
 * need a domain model to state.
 *
 * <p>It also means these hold while {@code ENFORCING} is false, which is now. A check that could only run
 * after the flag flipped would be written after the flag flipped.
 *
 * @author Claude Code
 */
public class ChatReadScopeCheck {

    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        // ── The member: their own conversations, and everything hanging off them ─────────────────────────
        check("a member's conversations are their own",
              "viewerPerson=CALLER_PERSON", dql("Conversation", ChatReadScope.MEMBER));
        check("a member's messages are bounded by the conversation, not by who wrote them",
              "conversation in (select id from Conversation where viewerPerson=CALLER_PERSON)",
              dql("ChatMessage", ChatReadScope.MEMBER));
        check("and reactions two hops out, still by conversation",
              "message in (select id from ChatMessage where conversation in"
            + " (select id from Conversation where viewerPerson=CALLER_PERSON))",
              dql("ChatMessageReaction", ChatReadScope.MEMBER));
        // Agents' presence, AND the member's own heartbeat row: use-presence-heartbeat looks it up before
        // updating it, and the rule that was `agent` alone hid it -- every heartbeat would have inserted anew.
        check("a member reads agents' presence and their own heartbeat, never another viewer's last-seen",
              "agent or person=CALLER_PERSON", dql("ChatPresence", ChatReadScope.MEMBER));
        check("and only their own participant row",
              "person=CALLER_PERSON", dql("ConversationParticipant", ChatReadScope.MEMBER));

        // ── The back office: the centres it is granted, expressed as EVENTS ──────────────────────────────
        // BOTH kinds of grant, and the second arm is why the inbox still works. A grant row names an event,
        // an event type, or neither, and an organisation-wide one never widens into eventIds — 33 of 43
        // staging rows are organisation-wide and 18 of 25 users hold no event grant at all, so the granted-
        // events arm alone binds an empty array for most operators and returns nothing. Measured before the
        // flip, which is the only time it is worth measuring.
        // ONE subquery rather than two arms joined by a top-level `or`, since 2026-11-29: the same rows,
        // because event_id is a foreign key to event.id, but a disjunction on the SCOPED table defeats its
        // index. For a NARROW grant that is Document 1,609 -> 34 buffers and Person 15,346 -> 2,042; for an
        // organisation-wide one it is a wash (1,736 -> 1,735), since the subquery then returns hundreds of
        // event ids. Equal at worst. The measurements are on ChatReadScope.GRANTED_EVENTS.
        String grantedEvents = "event in (select id from Event where id in CALLER_GRANTED_EVENTS"
            + " or organization in CALLER_GRANTED_ORGANIZATIONS)";
        check("a back office is bounded by its granted events OR its granted organisations",
              grantedEvents, dql("Conversation", ChatReadScope.BACKOFFICE));
        check("and its messages through those conversations",
              "conversation in (select id from Conversation where " + grantedEvents + ")",
              dql("ChatMessage", ChatReadScope.BACKOFFICE));
        check("presence too", grantedEvents, dql("ChatPresence", ChatReadScope.BACKOFFICE));
        // NOT the caller's own row: the back office reads the MEMBER's participant row, the read cursor that
        // says how far the member has read (use-viewer-read-cursor). The rule that was person=CALLER_PERSON
        // here too would have blanked it. So the boundary is the conversation, as for its messages.
        check("and participants through those conversations, the member's read cursor included",
              "conversation in (select id from Conversation where " + grantedEvents + ")",
              dql("ConversationParticipant", ChatReadScope.BACKOFFICE));
        // The organisation arm must be a SUBQUERY: event.organization is a path, and a path in a scope
        // condition is refused at both injection points.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction",
                                           "ConversationParticipant", "ChatPresence"})
            check("the organisation arm never navigates (" + entity + ")",
                  !String.valueOf(dql(entity, ChatReadScope.BACKOFFICE)).contains("event.organization"));

        // THE ONE WORTH ARGUING WITH: conversation.organization_id is NULL on every production row, and the
        // front office sets it only when a config resolves one. A rule on it would match nothing today and
        // some rows later, silently. So no rule mentions it.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction",
                                           "ConversationParticipant", "ChatPresence"})
            for (String scope : new String[] {ChatReadScope.MEMBER, ChatReadScope.BACKOFFICE,
                                              ChatReadScope.GUEST}) {
                String rule = dql(entity, scope);
                // The prohibition is on the SCOPED ROW's own organization column — conversation.
                // organization_id, NULL on every production row — not on the word. The back-office arm
                // reaches an organisation through `select id from Event where organization in …`, which is
                // Event's column and is how most operators are granted anything at all. So the sanctioned
                // subquery is removed first and nothing named organization may remain: this still fails the
                // rule it was written to fail, and no longer fails the one that replaced it.
                String outsideEventSubquery = rule == null ? "" : rule.replace(
                    "(select id from Event where id in CALLER_GRANTED_EVENTS"
                  + " or organization in CALLER_GRANTED_ORGANIZATIONS)", "");
                check("no rule leans on the conversation's own organization (" + entity + "/" + scope + ")",
                      !outsideEventSubquery.contains("organization"));
                // A path in a condition is refused at both injection points; a subquery is not. Every hop
                // these rules take is inside a select, so none of them contains a dotted navigation.
                check("and none of them navigates (" + entity + "/" + scope + ")",
                      rule == null || !rule.matches(".*\\b[a-z][A-Za-z]*\\.[a-z].*"));
            }

        // Person and Document carry the same prohibition, in a loop of their own. The organisation rule
        // above is about the CONVERSATION's own column and must not be applied to them: Person's
        // back-office arm tests `organization in CALLER_GRANTED_ORGANIZATIONS` against Person's own
        // column on purpose — it is the entire left-hand arm, and the 2026-11-29 measurement says it
        // carries 3,504 of org 151's people that no booking would reach.
        for (String entity : new String[] {"Person", "Document"})
            for (String scope : new String[] {ChatReadScope.MEMBER, ChatReadScope.BACKOFFICE,
                                              ChatReadScope.GUEST}) {
                String rule = dql(entity, scope);
                // The account subquery is a comma join, `from Person p, Person o`, so it carries ALIAS
                // qualifiers (p.id, o.frontendAccount) that this text test cannot tell from a path. It is
                // removed whole, as the granted-events subquery is above; that it navigates nowhere is
                // proved where it can be — compiled through the injection path, whose join-count guard
                // throws on a navigating rule, by scripts/checks/account-read-scope.
                String outsideAccountSubquery = rule == null ? null
                    : rule.replace(PersonReadScope.myAccountPersonIds(), "");
                // Non-null is part of the assertion: both roots now have a rule under both scopes, so a
                // null here is a rule that has gone missing rather than a rule that has no paths.
                check("a rule exists and takes no path (" + entity + "/" + scope + ")",
                      rule != null && !outsideAccountSubquery.matches(".*\\b[a-z][A-Za-z]*\\.[a-z].*"));
            }

        // ── The guest arm (2026-11-29) ───────────────────────────────────────────────────────────────────
        // A guest is admitted by a booking cart and holds no account and no person. The arm exists because
        // treating them as a member with a null account emptied every one of their reads, including the
        // cart read that a caller with NO session keeps.

        // THE REGRESSION THIS LOOP EXISTS FOR, found while writing the arm: an unknown token returns null
        // from conditionDql, null means no predicate, and no predicate is the UNRESTRICTED answer. Adding
        // GUEST without routing it would therefore have handed a guest every row of every enforced root —
        // the opposite of the change's purpose, and silent. Every enforced root must answer non-null.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction",
                                           "Person", "Document"})
            check("a guest gets a RULE, never a free pass (" + entity + ")",
                  dql(entity, ChatReadScope.GUEST) != null);

        // The two cart-keyed roots, asserted as text: these are the arm.
        check("a guest's bookings are their cart's, not their address's",
              "cart in (select id from Cart where uuid = CALLER_CART_UUID)",
              dql("Document", ChatReadScope.GUEST));
        check("and the people they may read hang off that same cart",
              "id in (select person from Document where cart in (select id from Cart where uuid = CALLER_CART_UUID))",
              dql("Person", ChatReadScope.GUEST));

        // NEVER the email. The address on a guest principal is whatever the booker typed, and
        // authenticateWithCart mints a guest from a cart uuid the booker's own browser already holds — so
        // an address-keyed rule is "book anything, type someone else's address, read their history".
        // Asserted as the absence of the term rather than as a comment, because the email rule is the one
        // that reads naturally and keeps being proposed.
        for (String entity : new String[] {"Person", "Document"})
            check("no guest rule keys on the caller's address (" + entity + ")",
                  !dql(entity, ChatReadScope.GUEST).contains("CALLER_EMAIL")
                  && !dql(entity, ChatReadScope.GUEST).contains("person_email"));

        // Member-like everywhere a cart means nothing, which is what makes the arm provably no wider than
        // what shipped: a guest WAS a member until this arm existed.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction",
                                           "ConversationParticipant", "ChatPresence"})
            check("a guest is member-like outside the cart roots (" + entity + ")",
                  dql(entity, ChatReadScope.MEMBER), dql(entity, ChatReadScope.GUEST));

        // ── History: the booking audit trail, which is also the event-sourced booking stream ───────────
        // `changes` is what ServerDocumentServiceProvider replays to rebuild a booking, so every value a
        // booking ever held passes through this table, plus two 1024-char free-text columns. The
        // anonymiser truncates it whole. Unscoped until now.
        check("a back office reads the history of bookings in its granted events, through the booking",
              "document in (select id from Document where event in (select id from Event"
              + " where id in CALLER_GRANTED_EVENTS or organization in CALLER_GRANTED_ORGANIZATIONS))",
              dql("History", ChatReadScope.BACKOFFICE));

        // NOTHING rather than a narrower predicate, because no front-office client statement reads this
        // root at all -- the front office rebuilds a booking through the server document service, which
        // carries its own ownership check and which no client scope reaches.
        for (String scope : new String[] {ChatReadScope.MEMBER, ChatReadScope.GUEST, ChatReadScope.ANONYMOUS})
            check("a " + scope + " reads no history at all", ChatReadScope.NOTHING, dql("History", scope));

        // THE RULE THAT MUST NEVER BE "WHO ACTED". History records who made a change; an append-only log
        // cannot revoke, so keying a read on the actor hands a staff member a permanent claim on every
        // booking they ever touched. The /resume-payment arm was written that way and had to be moved to
        // accountCanAccessPersonOrders. Asserted as the absence of the terms, because -- like the guest
        // email rule above -- the wrong version is the one that reads naturally.
        check("the back-office rule keys on the booking, never on who acted",
              !dql("History", ChatReadScope.BACKOFFICE).contains("username")
              && !dql("History", ChatReadScope.BACKOFFICE).contains("userPerson")
              && !dql("History", ChatReadScope.BACKOFFICE).contains("CALLER_PERSON"));

        // A scope condition that NAVIGATES is refused when its entity was reached by a join, so the rule
        // has to go through a subquery and not through document.event.
        check("and reaches the event by subquery, never by navigating from the history row",
              !dql("History", ChatReadScope.BACKOFFICE).contains("document."));

        // OBSERVED, NOT ENFORCED -- and this assertion is HALF the tripwire. staging truncates `history`,
        // so the rehearsal that cleared Person and Document cannot be run for this root and the evidence
        // has to come from the production census. Flipping it must break this line, so that the flip is a
        // decision somebody takes rather than something a merge carries.
        //
        // The message names the branch ON PURPOSE, and that is the other half. Identical text on both
        // branches merges clean: a flip made on staging would carry the constant AND this assertion down
        // to prod with nothing to conflict on, so the "must come back through this check" above would be
        // satisfied on staging and never asked again. HistoryReadScope.ENFORCED_ROOTS diverges the same
        // way and for the same reason. Do not align the two messages.
        check("History is OBSERVED on prod, not enforced: flipping it must come back through this check",
              !ChatReadScope.isEnforced("History"));

        // ── What hangs off a booking: DocumentLine, Attendance, MediaConsumption ─────────────────────────
        // Unscoped until 2026-12-07: a member counted every line (1.39M), attendance day (6.7M) and play
        // record (416k) on staging. The member's own rows, plus the lines whose ROOM the member owns.
        String myDocs = "(select id from Document where person in " + PersonReadScope.myAccountPersonIds() + ")";
        check("a member reads their own lines and the lines of the room-mates whose room they own",
              "id in (select l.id from DocumentLine l, DocumentLine m where m.document in " + myDocs
              + " and (l.id=m.id or l.share_mate_ownerDocumentLine=m.id))",
              dql("DocumentLine", ChatReadScope.MEMBER));
        check("a member reads the attendance of their own lines only",
              "documentLine in (select id from DocumentLine where document in " + myDocs + ")",
              dql("Attendance", ChatReadScope.MEMBER));
        check("a member reads the play state of their own attendance only",
              "attendance in (select id from Attendance where documentLine in (select id from DocumentLine where document in "
              + myDocs + "))",
              dql("MediaConsumption", ChatReadScope.MEMBER));
        // THE OR TRAP, asserted as the absence of the shape: `document in (...) or share_mate_ownerDocumentLine
        // in (...)` timed out at 60 s for the heaviest staging account. The room-mate half is a join.
        check("the room-mate half is a join on the member's own line, never an `or` across two columns",
              !dql("DocumentLine", ChatReadScope.MEMBER).contains(") or share_mate_ownerDocumentLine in"));
        // A guest is keyed on the cart its link names, for the reason the guest Document rule gives.
        for (String entity : new String[] {"DocumentLine", "Attendance"})
            check("a guest's " + entity + " is keyed on the cart, never on an account or an address",
                  dql(entity, ChatReadScope.GUEST).contains("uuid = CALLER_CART_UUID")
                  && !dql(entity, ChatReadScope.GUEST).contains("CALLER_ACCOUNT")
                  && !dql(entity, ChatReadScope.GUEST).contains("email"));
        check("a guest reads no play state (the guest tier refuses the class first)",
              ChatReadScope.NOTHING, dql("MediaConsumption", ChatReadScope.GUEST));
        for (String entity : new String[] {"DocumentLine", "Attendance", "MediaConsumption"}) {
            check("a caller with no session reads no " + entity, ChatReadScope.NOTHING, dql(entity, ChatReadScope.ANONYMOUS));
            check("a platform super administrator is not narrowed on " + entity, dql(entity, ChatReadScope.UNRESTRICTED) == null);
        }
        // ENFORCED on prod since 2026-12-09, after a week of prod census (every member/guest shape WOULD SCOPE,
        // no rule failing to compile) -- the other half of BookingLineReadScope's tripwire. The message names
        // the branch on purpose, for the reason the History assertion above gives. Do not align it with staging's.
        check("DocumentLine, Attendance and MediaConsumption are ENFORCED on prod",
              ChatReadScope.isEnforced("DocumentLine") && ChatReadScope.isEnforced("Attendance")
              && ChatReadScope.isEnforced("MediaConsumption"));

        // ── Small tables a member reads about themselves: Invitation, SupportReport, PushSubscriptionRecipient ─
        // Unscoped until 2026-12-07: a member counted 268 invitations, 95 support reports and 24 push
        // recipients on staging. A party to the row is on the caller's account.
        String mine = PersonReadScope.myAccountPersonIds();
        check("a member reads the invitations they sent or received, as any person of their account",
              "inviter in " + mine + " or invitee in " + mine, dql("Invitation", ChatReadScope.MEMBER));
        check("a member reads the support reports of the people on their account",
              "person in " + mine, dql("SupportReport", ChatReadScope.MEMBER));
        String recipient = dql("PushSubscriptionRecipient", ChatReadScope.MEMBER);
        check("a member reads the push recipients of the people on their account",
              recipient.startsWith("person in " + mine + " or (person=null and ("));
        // A row with no person is matched by address, and ONLY a proved one: the login or the owner's email,
        // the line PushSubscriptionWritePolicy draws. A typed address (a member's, a booking's) never counts.
        check("and a recipient with no person only by an address the account has PROVED",
              recipient.contains("lower(email) in (select lower(username) from FrontendAccount where id=CALLER_ACCOUNT)")
              && recipient.contains("lower(email) in (select lower(email) from Person where frontendAccount=CALLER_ACCOUNT and owner)")
              && !recipient.substring(recipient.indexOf("person=null")).contains("person_email")
              && !recipient.substring(recipient.indexOf("person=null")).contains("accountPerson"));
        for (String entity : new String[] {"Invitation", "SupportReport", "PushSubscriptionRecipient"}) {
            check("a guest reads no " + entity + " (the guest tier refuses it first)", ChatReadScope.NOTHING, dql(entity, ChatReadScope.GUEST));
            check("a caller with no session reads no " + entity, ChatReadScope.NOTHING, dql(entity, ChatReadScope.ANONYMOUS));
            check("the back office is not narrowed on " + entity + " by this change", dql(entity, ChatReadScope.BACKOFFICE) == null);
            check("and nor is a platform super administrator", dql(entity, ChatReadScope.UNRESTRICTED) == null);
        }
        check("PushSubscription has no row scope: it has no owner, and is `bo` instead (its lookup is an endpoint)",
              dql("PushSubscription", ChatReadScope.MEMBER) == null
              && !TokenBoundReadPolicy.TOKEN_FIELD_BY_ROOT.containsKey("PushSubscription"));
        // ENFORCED on prod since 2026-12-09, on the same census -- the other half of MemberRecordsReadScope's
        // tripwire. The message names the branch on purpose. Do not align it with staging's.
        check("Invitation, SupportReport and PushSubscriptionRecipient are ENFORCED on prod",
              ChatReadScope.isEnforced("Invitation") && ChatReadScope.isEnforced("SupportReport")
              && ChatReadScope.isEnforced("PushSubscriptionRecipient"));

        // ── Cart: a cart uuid is a bearer credential (2026-12-08) ───────────────────────────────────────────
        // Unscoped until then: a member, a guest AND a caller with no session each read all 247,816 carts on
        // staging, uuids included. Rows, not the column: five live readers select their OWN cart's uuid.
        check("a member reads the carts of their account's bookings",
              "id in (select cart from Document where person in " + mine + ")", dql("Cart", ChatReadScope.MEMBER));
        check("a guest reads the one cart of their link", "uuid = CALLER_CART_UUID", dql("Cart", ChatReadScope.GUEST));
        check("a caller with no session reads no cart", ChatReadScope.NOTHING, dql("Cart", ChatReadScope.ANONYMOUS));
        check("a platform super administrator is not narrowed on Cart", dql("Cart", ChatReadScope.UNRESTRICTED) == null);
        // ENFORCED on staging -- the other half of CartReadScope's tripwire. Do not align it with prod's.
        check("Cart is ENFORCED on staging", ChatReadScope.isEnforced("Cart"));

        // ── The back office's rows: booking lines, attendance, media, carts, groups (step 6, 2026-12-09) ──────
        // Unscoped until then: a member of staff granted one event read every centre's 1.39M lines, 6.7M
        // attendance days, 416k play records, 248k carts and 26k booking groups. The boundary is the one
        // Document and Person already draw: the events granted, directly or through an organisation.
        // Paths to the booking's event, not nested subqueries: the subquery form built every granted line and
        // booking before joining (3-10 s for one large event's attendance against 0.1-0.8 s unscoped).
        check("a back office reads the lines of its granted events' bookings",
              "document." + ChatReadScope.GRANTED_EVENTS, dql("DocumentLine", ChatReadScope.BACKOFFICE));
        check("a back office reads the attendance of those lines",
              "documentLine.document." + ChatReadScope.GRANTED_EVENTS, dql("Attendance", ChatReadScope.BACKOFFICE));
        // The SESSION's event, not the booking's: 9% of media rows on staging were played under a session of
        // another event, and every back-office media statement filters on scheduledItem.event.
        check("a back office reads the play records of its granted events' sessions",
              "scheduledItem in (select id from ScheduledItem where " + ChatReadScope.GRANTED_EVENTS + ")",
              dql("MediaConsumption", ChatReadScope.BACKOFFICE));
        check("a back office reads the booking groups of its granted events",
              ChatReadScope.GRANTED_EVENTS, dql("MultipleBooking", ChatReadScope.BACKOFFICE));
        check("a back office reads the carts of its granted events' bookings",
              "id in (select cart from Document where " + ChatReadScope.GRANTED_EVENTS + ")",
              dql("Cart", ChatReadScope.BACKOFFICE));
        for (String entity : new String[] {"DocumentLine", "Attendance", "MediaConsumption", "MultipleBooking", "Cart"}) {
            String rule = dql(entity, ChatReadScope.BACKOFFICE);
            check("the " + entity + " back-office rule is keyed on grants, never on an account or a cart link",
                  rule.contains("CALLER_GRANTED_EVENTS") && rule.contains("CALLER_GRANTED_ORGANIZATIONS")
                  && !rule.contains("CALLER_ACCOUNT") && !rule.contains("CALLER_CART_UUID"));
            // THE OR TRAP, which kept MoneyTransfer out of this step: every `or` form of its rule measured 1-20 s
            // for one booking's payments against 35-270 ms unscoped. None of these rules may carry one.
            check("the " + entity + " back-office rule has no `or` outside the grant itself",
                  !rule.replace(ChatReadScope.GRANTED_EVENTS, "").contains(" or "));
        }
        // MultipleBooking had no rule before: a member's, a guest's and an anonymous read are unchanged.
        for (Object token : new Object[] {ChatReadScope.MEMBER, ChatReadScope.GUEST, ChatReadScope.ANONYMOUS, ChatReadScope.UNRESTRICTED})
            check("MultipleBooking is still unscoped under " + token, dql("MultipleBooking", token) == null);
        check("MoneyTransfer has no back-office rule yet (an `or` too slow to ship -- see BackofficeReadScope)",
              dql("MoneyTransfer", ChatReadScope.BACKOFFICE) == null);
        // The back-office half is switched APART from the class: the member's switch must not decide it.
        check("a member's DocumentLine enforcement is the class's own switch",
              ChatReadScope.isEnforced("DocumentLine", ChatReadScope.MEMBER) == ChatReadScope.isEnforced("DocumentLine"));
        // OBSERVED on prod since 2026-12-10 (the merge that brought it here kept it off) -- the other half of
        // BackofficeReadScope's tripwire. Enforcing it on prod is its own decision, on prod census evidence, and
        // flips this assertion in the same commit. Do not align it with staging's.
        for (String entity : new String[] {"DocumentLine", "Attendance", "MediaConsumption", "MultipleBooking", "Cart"})
            check("the back-office " + entity + " rule is OBSERVED on prod, not enforced",
                  !ChatReadScope.isEnforced(entity, ChatReadScope.BACKOFFICE));

        // ── Everything else is untouched ─────────────────────────────────────────────────────────────────
        check("an entity no scope owns still has no rule", dql("Organization", ChatReadScope.MEMBER) == null);
        check("and an unknown scope scopes nothing, rather than guessing",
              dql("Conversation", "some.other.scope") == null);
        check("including a null one, which is what a server-origin read compiles under",
              dql("Conversation", null) == null);

        // ── The reported line must match the census that counts it ──────────────────────────────────────
        // The regex below is query 7e of scripts/check-prod-logs-read-aspect.sh, copied. A message that
        // drifts from its filter is a census that reports a confident zero, which this project has shipped
        // before: the write side needed a new filter for a new wording and did not get one, and 6a of that
        // same script reported nothing for days because of an unescaped paren.
        String line = ChatReadScope.logLine("ChatMessage", ChatReadScope.MEMBER);
        check("the reported line matches the census regex",
              line.matches(".*(WOULD SCOPE|SCOPING|UNSCOPED) READ of [A-Za-z]+ under [a-z.]+"));
        String unscoped = ChatReadScope.unscopedLogLine("Conversation", ChatReadScope.UNRESTRICTED);
        check("the unscoped line takes the same shape, so 7e parses it with the other two",
              unscoped.matches(".*(WOULD SCOPE|SCOPING|UNSCOPED) READ of [A-Za-z]+ under [a-z.]+"));
        check("and is NOT mistaken for the enforcing mode, which would read as a root having been flipped",
              !unscoped.contains("SCOPING READ"));
        check("and it names the entity and the scope",
              line.contains("ChatMessage") && line.contains(ChatReadScope.MEMBER));
        // The statement never goes in the line: its literals are a conversation id, and through it a person.
        check("and carries nothing that could identify a conversation or a person",
              !line.contains("$") && !line.contains("select") && !line.contains("where"));

        // ── Observing: consulted, reported, and changing nothing ─────────────────────────────────────────
        check("but the scope IS consulted, or observing would report nothing", ChatReadScope.OBSERVING);
        // Per ROOT, not one switch for all five: they carry different rules over different data, and a
        // single flag would make the first flip the riskiest one available. Conversation goes first — it is
        // the only rule that is a local column test, so what it returns is the easiest to reason about, and
        // it is where the exposure is: any signed-in member could read any conversation by changing one id.
        // The 11 Nov rehearsal sent this back to none, because the back-office arm returned nothing for a
        // caller whose scope was UNRESTRICTED (empty arrays) or stale (null). BOTH are fixed — a third
        // token whose rules are null, and a retriable refusal instead of a null bind — so the first three
        // are enforced again for the staging rehearsal of precondition 3. This assertion is the tripwire
        // that says so out loud: it must be changed deliberately, never drift.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction"})
            check("the first flip's roots are enforced (" + entity + ")",
                  ChatReadScope.isEnforced(entity));
        // The two left out "because nobody had asked the question of them yet", until an ordinary member
        // read every row of both on staging (2026-12-10): who took part in which support chat, and when
        // 1,227 people were last seen in one.
        for (String entity : new String[] {"ConversationParticipant", "ChatPresence"})
            check("and the participant and presence roots are enforced too (" + entity + ")",
                  ChatReadScope.isEnforced(entity));
        check("an entity no scope owns is not enforced either",
              !ChatReadScope.isEnforced("Organization"));

        // ── PERSON, both arms — ENFORCED ON BOTH BRANCHES SINCE 2026-11-30 ─────────────────────────────
        // Flipped on prod the same day, deliberately and with the gate list discharged: the select-list
        // defect measured and closed, the four reads behind endpoints, and all four rehearsal identities
        // run (member with links, member without, anonymous, guest). The 11,245 persons this rule reaches
        // by NEITHER arm were accepted as a known cost rather than answered — they stay reachable by a
        // platform super administrator, whose UNRESTRICTED token gets no predicate at all, and
        // scripts/backfill-orphan-booking-person-links.sql halves them the following day.
        //
        // The tripwire this line used to carry is spent: both branches now say Set.of("Person"), so a
        // merge down no longer conflicts here. If either branch is ever narrowed again, re-diverge the
        // line FIRST — a flag that agrees on both branches protects nothing.
        check("Person is enforced", ChatReadScope.isEnforced("Person"));
        // TWO arms, and a third that was written on 2026-11-29 and withdrawn on 2026-11-30. The checks
        // below pin its ABSENCE, because it reads as an obvious fix and will be proposed again: the
        // /members page needs to know whether a link points at another account, and the shortest way to
        // give it that is to let a member read the people their own rows are linked to. That grants the
        // WHOLE person row -- passport, nationality, address, birthdate, none of which is on the read deny
        // list -- for four display fields, through the ordinary invitation flow. A link is a grant over
        // BOOKINGS in one direction; it says nothing about either party reading the other's record.
        // The question is answered by a server endpoint instead. See PersonReadScope, "THE ARM THAT IS
        // NOT HERE", and the security review of 2026-11-29.
        // A comma JOIN since 2026-12-06, not `frontendAccount=X or accountPerson in (...)`: same two arms,
        // same answer, but that `or` cannot use an index and cost 13.3 s on the attendances of a 3-booking
        // account (0.17 s now). See PersonReadScope.myAccountPersonIds. The old text must not come back.
        String myAccountPersonIds = "(select p.id from Person p, Person o where o.frontendAccount=CALLER_ACCOUNT"
            + " and (p.id=o.id or p.accountPerson=o.id))";
        String myAccountPeople = "id in " + myAccountPersonIds;
        check("a member reads the people on their own account, and only those",
              myAccountPeople, dql("Person", ChatReadScope.MEMBER));
        for (String entity : new String[] {"Person", "Document"})
            check("and no member rule is the unindexable `frontendAccount=… or accountPerson in` (" + entity + ")",
                  !String.valueOf(dql(entity, ChatReadScope.MEMBER)).contains("or accountPerson in"));
        // Asserted as a SHAPE rather than as the withdrawn text, so a rephrasing of the same idea fails
        // too: no member rule may reach a person by following a link OUT of the caller's own rows.
        for (String entity : new String[] {"Person", "Document"})
            check("no member rule follows a link out of the caller's own rows (" + entity + ")",
                  !String.valueOf(dql(entity, ChatReadScope.MEMBER)).contains("select accountPerson from"));
        check("and the Document member rule is still exactly the two-armed account rule",
              "person in " + myAccountPersonIds,
              dql("Document", ChatReadScope.MEMBER));

        // THE ARM THAT WOULD FAIL SILENTLY. Most production grants are organisation-wide, and such a grant
        // binds CALLER_GRANTED_EVENTS EMPTY (confirmed by the 2026-11-25 production run). Written as
        // "event in CALLER_GRANTED_EVENTS" alone, the booking arm matches nothing for exactly the callers
        // it exists for: organisation 1 has 20 people by centre against 25,359 by booking, so its operator
        // would see 20 of 25,367 and the screen would look broken rather than narrowed.
        check("and its booking arm expands organisations into events, or it matches nothing for an org grant",
              String.valueOf(dql("Person", ChatReadScope.BACKOFFICE))
                  .contains("select id from Event where id in CALLER_GRANTED_EVENTS"
                          + " or organization in CALLER_GRANTED_ORGANIZATIONS"));
        // A UNION of the two arms, never an `or` (2026-12-08): the `or` made a read of one person build the whole
        // booking arm — 210-1,050 ms against 7-9 ms for a by-id read under an organisation grant, on staging.
        check("and its two arms are a union of Person selects, not an `or`",
              String.valueOf(dql("Person", ChatReadScope.BACKOFFICE))
                  .startsWith("id in (select id from Person where organization in CALLER_GRANTED_ORGANIZATIONS"
                              + " union select id from Person where id in (select person from Document where "));
        check("and a super admin gets no predicate for Person either",
              dql("Person", ChatReadScope.UNRESTRICTED) == null);

        // ── DOCUMENT: a booking, scoped for the two callers that should not read all of them ────────────
        // Until 2026-11-29 this root was in no read scope at all: a member, a centre operator and a
        // platform super administrator each counted all 294,713, and document carries 56 denormalised
        // person_ columns. Closing Person to a member never closed the copy of it living here.
        // Enforced on prod from 2026-11-30, with Person. Worth recording how close this came to shipping
        // by accident rather than by decision: DocumentReadScope does not exist on the old prod branch, so
        // the merge down had no counterpart to conflict with and would have enforced this root silently
        // inside an unrelated release. Person's tripwire held only because its line existed on BOTH
        // branches. A new file has nothing to disagree with -- so a new enforced root needs its assertion
        // written on the receiving branch BEFORE the merge, not after.
        // REVERTED on prod the evening of 2026-11-30 (it broke /pay-cart, whose read is authorised by a cart
        // uuid rather than by the caller), RE-ENFORCED 2026-12-09 once /pay-cart reads through
        // LoadCartBookingsMethodEndpoint. DocumentReadScope.ENFORCED_ROOTS carries the incident and the
        // evidence. This message is the prod side of the tripwire and stays worded apart from staging's.
        check("Document is ENFORCED on prod again (re-enforced 2026-12-09 \u2014 see DocumentReadScope)",
              ChatReadScope.isEnforced("Document"));
        check("a member reads the bookings of the people on their own account",
              "person in (select p.id from Person p, Person o where o.frontendAccount=CALLER_ACCOUNT"
            + " and (p.id=o.id or p.accountPerson=o.id))",
              dql("Document", ChatReadScope.MEMBER));
        // Document.event is a foreign key on the row, so this needs no subquery over people and no
        // exists: 49 ms for organisation 1 against 997 ms for the Person rule over the same grant.
        check("a back office reads the bookings of its granted events",
              grantedEvents, dql("Document", ChatReadScope.BACKOFFICE));
        // The line says which mode each root is in, so ONE census tells observing from enforcing per root.
        // With the first root flipped the two wordings appear side by side, which is the point: a census
        // that could only say "this deploy is enforcing" would say nothing about which of the five.
        check("an enforced root reports SCOPING",
              ChatReadScope.logLine("Conversation", ChatReadScope.MEMBER).contains("SCOPING READ"));
        check("and one outside the flip still reports WOULD SCOPE, so ONE census tells them apart per root",
              ChatReadScope.logLine("History", ChatReadScope.MEMBER).contains("WOULD SCOPE READ"));

        // ── The anonymous arm (2026-11-30) ─────────────────────────────────────
        // A caller with no usable principal fell through to MEMBER, whose rules bind a null
        // CALLER_ACCOUNT. While nothing was enforced the accident looked like a decision; once Document
        // was enforced it emptied /pay-cart, which reads `from Document where cart.uuid=$1` with nobody
        // signed in. Measured anonymously on staging: `count(1) from MoneyTransfer where document.id
        // != null` answered 487,561 (the pruned fk, never scoped) and `where document.ref != null`
        // answered 0.

        // THE ONE THAT WOULD HAVE CAUGHT THE NEAR-MISS, and it is the assertion this block was first
        // written with INVERTED. Document answered null for the length of one security review, on the
        // argument that NoPrincipalReadPolicy's bounded-only arm was already this caller's control for
        // this root. It is not: that arm is keyed on the statement's ROOT, and a scope condition is
        // injected at the JOIN as well — so `select document.person_passport from MoneyTransfer` would
        // have run unscoped for a caller with no session. NO root this provider owns may answer null
        // here, and Document least of all, because it is the one every unscoped root navigates into.
        for (String entity : new String[] {"Document", "Person", "Conversation", "ChatMessage",
                                           "ChatMessageReaction", "ConversationParticipant",
                                           "ChatPresence"})
            check("an anonymous caller gets a RULE for " + entity + ", never a free pass",
                  dql(entity, ChatReadScope.ANONYMOUS) != null);

        // And the rule is NOTHING — explicitly, not a member rule left to bind a null caller term.
        // The answer is the same empty one a member rule gave by arithmetic; what is asserted here is
        // that it no longer depends on that arithmetic.
        for (String entity : new String[] {"Document", "Person", "Conversation", "ChatMessage",
                                           "ChatMessageReaction", "ConversationParticipant",
                                           "ChatPresence"})
            check("an anonymous caller reads no " + entity + ", said rather than implied",
                  ChatReadScope.NOTHING, dql(entity, ChatReadScope.ANONYMOUS));

        // THE REGRESSION THIS BLOCK EXISTS FOR, and it is the opposite of the guest arm's. There, a
        // missing branch would have WIDENED a guest to everything. Here, a branch written one line too
        // broadly narrows an anonymous visitor to nothing — and the public booking site is nothing but
        // anonymous visitors, so Event answering a rule would take the whole front office down.
        for (String entity : new String[] {"Event", "Organization", "Site", "MoneyTransfer"})
            check("a root this provider does not own stays unscoped for a visitor (" + entity + ")",
                  dql(entity, ChatReadScope.ANONYMOUS) == null);

        // NOTHING must be a LOCAL test that matches no row: no navigation (both injection points refuse
        // one), and no caller term — a rule that bound CALLER_ANYTHING would be the accident again,
        // wearing the new name.
        check("NOTHING takes no path and names no caller term",
              !ChatReadScope.NOTHING.matches(".*\\b[a-z][A-Za-z]*\\.[a-z].*")
              && !ChatReadScope.NOTHING.contains("CALLER_"));

        // The four tokens must stay four. Two that compared equal would serve one caller's compiled sql
        // to another, since compiled sql is cached per (statement, token).
        check("anonymous is its own token",
              !ChatReadScope.ANONYMOUS.equals(ChatReadScope.MEMBER)
              && !ChatReadScope.ANONYMOUS.equals(ChatReadScope.GUEST)
              && !ChatReadScope.ANONYMOUS.equals(ChatReadScope.BACKOFFICE)
              && !ChatReadScope.ANONYMOUS.equals(ChatReadScope.UNRESTRICTED));

        // ── The token names the CALLER, not the feature ──────────────────────────────────────────────────
        // It is issued for every client read, chat or not, and selects per-entity rules. A feature-named
        // token becomes a lie the moment anything outside chat is scoped for the same caller kind.
        check("the member token is not named after chat", "member", ChatReadScope.MEMBER);
        check("nor the back-office one", "backoffice", ChatReadScope.BACKOFFICE);

        // ── THE UNRESTRICTED SCOPE, which the 11 Nov rehearsal cost an inbox to find ─────────────────────
        // CallerReadScope.Scope carries an `unrestricted` flag whose javadoc says such a caller should get
        // no predicate at all, and grantedScopeOf never consults it — UNRESTRICTED's arrays are EMPTY, so
        // `event in CALLER_GRANTED_EVENTS` matched nothing and a super admin read NOTHING. A token rather
        // than a conditional rule because compiled sql is cached per (statement, token): a condition that
        // varied by caller within one token would serve one caller's compile to another.
        //
        // These cases guard the OUTCOME, not the branch that produces it, and the difference is worth
        // knowing. Deleting conditionDql's explicit `if (UNRESTRICTED…) return null` fails NOTHING here,
        // because the unknown-token fall-through below it returns null too. Probed, and reported rather
        // than quietly accepted. The explicit branch still earns its place: it keeps "unrestricted means no
        // rule" true however the known-token test is edited later, which is exactly the edit that would
        // otherwise hand a super admin the back-office rule again. What no check can pin is which line
        // returned the null.
        for (String entity : new String[] {"Conversation", "ChatMessage", "ChatMessageReaction",
                                           "ConversationParticipant", "ChatPresence"})
            check("an unrestricted caller gets no rule for " + entity,
                  dql(entity, ChatReadScope.UNRESTRICTED) == null);
        check("nor for Person or Document, which other scopes own",
              dql("Person", ChatReadScope.UNRESTRICTED) == null
              && dql("Document", ChatReadScope.UNRESTRICTED) == null);
        check("the unrestricted token is its own scope, not a flag on another",
              !ChatReadScope.UNRESTRICTED.equals(ChatReadScope.BACKOFFICE)
              && !ChatReadScope.UNRESTRICTED.equals(ChatReadScope.MEMBER));

        // ── the probe's cadence ──────────────────────────────────────────────────────────────────────
        // Pinned because the first version was wrong in a way no unit test would have caught and the first
        // four lines off staging did: "the first, then every 100th" logged `(seen 1)` for every kind and
        // then went silent, so the measured answer to "how often is a back office stale?" was a band from 1
        // to 99 per server run — wide enough to hold both "a cold-start race" and "a hundred silently empty
        // screens a day". The band these cases defend is the LOW end, where the decision actually sits.
        check("a staleness occurrence logs the first time", ChatReadScope.shouldLog(1, true));
        check("and the second — the band from 2 to 99 is where the decision sits",
              ChatReadScope.shouldLog(2, true));
        check("and the 99th, which the old cadence silently dropped", ChatReadScope.shouldLog(99, true));
        check("past the cap it falls back to powers of ten, so a flood stays bounded",
              !ChatReadScope.shouldLog(5_001, true) && ChatReadScope.shouldLog(10_000, true));
        check("the expected kind stays throttled: first yes, second no",
              ChatReadScope.shouldLog(1, false) && !ChatReadScope.shouldLog(2, false));
        check("and logs again at ten and a hundred, not in between",
              ChatReadScope.shouldLog(10, false) && !ChatReadScope.shouldLog(11, false)
              && ChatReadScope.shouldLog(100, false));

        // ── THE BLIND SPOT, pinned where it actually lived: the early return above the report ───────────
        // Asserting the rule text could never have caught this. conditionDql returns null for UNRESTRICTED
        // by design — a super admin gets no predicate — and readScopeCondition used to return on that null
        // BEFORE its report line. So a super admin reading a chat root logged nothing, census 7e showed
        // zero back-office observations for two censuses running, and that zero was read as "the back
        // office never reads chat" while 7h logged 100 of their reads in the same output. Three censuses
        // later production still had not exercised it, because it needs a super admin to open the support
        // inbox on a freshly restarted process. Pinned here instead, where it costs nothing to run.
        List<String> logged = new ArrayList<>();
        SingleServiceProvider.registerServiceProvider(ConsoleProvider.class, new ConsoleProvider() {
            @Override public void log(String message) { logged.add(message); }
            @Override public void error(String message, Throwable error) { }
        });
        ChatReadScope.INSTANCE.readScopeCondition("Conversation", ChatReadScope.UNRESTRICTED);
        check("a super admin reading a chat root is REPORTED, not silently skipped",
              logged.size() == 1 && logged.get(0).contains("UNSCOPED READ of Conversation under unrestricted"));
        logged.clear();
        // Organization rather than Document: Document became a scoped root on 2026-11-29, so it is no
        // longer an example of an entity nobody owns. The distinction this pins is still the same one —
        // a root with a rule is reported even when the caller gets no predicate, a root with no rule
        // anywhere is silent — and using a scoped root as the silent example would assert the opposite.
        ChatReadScope.INSTANCE.readScopeCondition("Organization", ChatReadScope.UNRESTRICTED);
        check("but an entity this provider never scopes stays silent - otherwise every read in the system"
              + " would log", logged.isEmpty());
        // THE WIDENED PROBE (25 Nov), written when Person's back-office arm was Phase 2 and a back office
        // read Person with no predicate. Before the widening only UNRESTRICTED was reported, so the only evidence of
        // that gap would have been an absence in 7e - and an absence is precisely what was misread on
        // 20 Nov, two paragraphs up. Pinned so the report cannot be narrowed back without failing here.
        //
        // RE-AIMED on the merge down of 2026-11-30, because its literal had gone stale and was failing.
        // It asserted "UNSCOPED READ", which was the truth while Person's back-office arm did not exist.
        // GRANTED_PEOPLE was written on 2026-11-29, so the rule EXISTS on both branches now and the line
        // reads "WOULD SCOPE READ" here and "SCOPING READ" on staging. Asserting the absence of UNSCOPED
        // keeps the thing this probe was for — a root with a rule is REPORTED even when this caller gets
        // no predicate — without making it a second enforcement tripwire: the two isEnforced assertions
        // above already carry that decision, and one tripwire per decision is enough.
        logged.clear();
        ChatReadScope.INSTANCE.readScopeCondition("Person", ChatReadScope.BACKOFFICE);
        check("a back office reading Person is REPORTED, not silently unscoped",
              logged.size() == 1
              && logged.get(0).contains("READ of Person under backoffice")
              && !logged.get(0).contains("UNSCOPED"));

        System.out.println(fail == 0 ? "\nALL " + pass + " PASS" : "\n" + fail + " FAILED");
        if (fail > 0)
            throw new AssertionError(fail + " chat read scope checks failed");
    }

    private static String dql(String entity, Object scope) {
        return ChatReadScope.conditionDql(entity, scope);
    }

    private static void check(String what, String expected, String actual) {
        if (expected.equals(actual)) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what + "\n         got      " + actual
                                        + "\n         expected " + expected); }
    }

    private static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else    { fail++; System.out.println("  FAIL " + what); }
    }
}
