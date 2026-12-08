package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for {@code Person} — the rules, and which of them are enforced.
 *
 * <p>Not a provider of its own: {@code ClientReadScope} holds exactly ONE provider and
 * {@code registerProvider} REPLACES it, so a second registration would silently unregister
 * {@link ChatReadScope} and turn the live chat control off. {@link ChatReadScope} stays the registered
 * provider and delegates here for the entities it does not own.
 *
 * <h3>The rule, settled 2026-10-19</h3>
 *
 * <p>A person has no single event and no reliable organisation, so the rule is a relationship rather than a
 * column test, and it differs by who is asking:
 *
 * <ul>
 *   <li><b>A member</b> reads the people on their own account — themselves and whoever books with them.</li>
 *   <li><b>A back office</b> reads people who booked an event in scope, or who belong to a centre in scope.
 *       <b>Written 2026-11-29</b>, and not in the shape this line used to describe — see
 *       {@link #GRANTED_PEOPLE}, which expands organisations into events because an organisation-wide
 *       grant binds {@code CALLER_GRANTED_EVENTS} empty.</li>
 * </ul>
 *
 * <p>Both arms of the member rule avoid a PATH, which a scope condition is refused for at both injection
 * points: {@code accountPerson.frontendAccount} becomes a subquery, the same transformation
 * {@code ChatReadScope.GRANTED_EVENTS} makes for {@code event.organization}. The catalogue states the same
 * relationship as {@code accountCanAccessPersonOrders}, whose body is
 * {@code p?.frontendAccount=a or p?.accountPerson?.frontendAccount=a}.
 *
 * <h3>Both arms are written; only staging enforces them</h3>
 *
 * <p>The member arm was proved on 11 November, the back-office arm written on 29 November for a demo of
 * what the server narrows per caller. Of the two things the previous version of this note said had to
 * happen first, one is answered and one is not:
 *
 * <ul>
 *   <li><b>Timed, and it is not the feared shape.</b> 997 ms for organisation 1 on an unfiltered
 *       {@code select count(1) from Person}: Postgres hashes the subplan over the granted events'
 *       documents rather than probing once per candidate row. Not a per-row disaster, but a second on the
 *       worst question the back office can ask, against 49 ms for the Document equivalent. Detail on
 *       {@link #GRANTED_PEOPLE}.</li>
 *   <li><b>The 11,245 are STILL NOT ANSWERED FOR.</b> Re-measured on staging 2026-11-29: 11,245 persons
 *       match neither arm — no centre recorded and no booking at all — against 11,235 on 2026-10-19, so
 *       the population is stable rather than shrinking. A further 9,214 have no centre but do have a
 *       booking, and those the booking arm rescues. Under this rule no back-office user sees any of the
 *       11,245. The plan argues that is right (no booking and no centre is no relationship) but it is an
 *       operational cost — a caller who signed up online will not be found by a search, and staff will
 *       make a duplicate — and it is why {@link #ENFORCED_ROOTS} must stay empty on {@code prod}. Writing
 *       the arm did not decide this; it only made the consequence visible.</li>
 * </ul>
 *
 * <h3>And the member arm has preconditions of its own</h3>
 *
 * <p>Found by review, 2026-11-25, and listed here because the two above are about the OTHER arm — a prod
 * gate discharged by a back-office argument alone would ship these.
 *
 * <p><b>It reaches {@code Person} at BOTH injection points</b>, so every statement that NAVIGATES to a
 * person is in scope, not only those rooted at {@code Person}. The two behave differently, and the
 * difference is the dangerous part: a select-list navigation compiles to a LEFT OUTER join
 * ({@code DotSqlCompiler}: {@code dot.isOuterJoin() || o.clause == SqlClause.SELECT}), so a person outside
 * the scope does not drop the row — it returns NULL columns. Meanwhile {@code fk.id} is pruned to the
 * foreign-key column with no join at all, so it is never scoped. A caller can therefore see a non-null
 * {@code accountPerson.id} beside a null {@code accountPerson.frontendAccount}, which the front office's
 * members page reads to decide whether a link is an AUTHORISATION. Blank is better than wrong; this
 * produces wrong, on the screen that tells a member who can see their bookings.
 *
 * <p><b>Three front-office reads return nothing at all under this rule</b>, by construction rather than by
 * accident: {@code CLAIMABLE_MEMBERS_QUERY} and {@code CLAIM_OWNERS_QUERY}
 * ({@code frontoffice/src/features/members/utils/claimable-members.ts}) and the account-owner enrichment in
 * {@code use-managers-data.ts}. All three deliberately look for people on OTHER accounts, which is exactly
 * what the rule excludes. The claim feature stops working.
 *
 * <p>That is not the rule being too tight. {@code CLAIMABLE_MEMBERS_QUERY} takes an arbitrary email and
 * returns a name, an email and an account username, through the generic query endpoint, to any signed-in
 * member — an enumeration oracle, which this rule CLOSES. The work is to move those three reads behind
 * server endpoints (the claim flow already has {@code ApproveInvitationEndpoint} and
 * {@code MemberClaimRules} next door), not to widen the rule back.
 *
 * <p><b>Rehearse with four identities, not one.</b> Naming them here for the same reason the chat roots'
 * gate names its own: 11 November passed with one identity and then emptied every inbox. A member with
 * linked people, a member with none, a guest or cart caller, and an anonymous one — a caller with no
 * account resolves {@code CALLER_ACCOUNT} to null, both arms go false, and they read ZERO persons.
 *
 * <p><b>{@link #ENFORCED_ROOTS} must not reach the prod branch</b> until both are settled. It is on
 * {@code staging} so the front-office arm can be exercised against production-shaped data; the chat
 * rehearsal runbook is the procedure, and the same gate applies again here.
 *
 * <p>Design and the measurements behind it: {@code docs/security/read-authorization-plan.md}, "Person: the
 * rule that needed a new term".
 *
 * @author Claude Code
 */
final class PersonReadScope {

    /**
     * <b>EMPTY ON THIS BRANCH, DELIBERATELY.</b> This is {@code prod}, and the member arm is reported
     * here but not applied: {@code conditionDql} still returns the rule, so the census prints
     * {@code WOULD SCOPE READ of Person under member} and production traffic can be read before anything
     * is narrowed. {@code staging} carries {@code Set.of("Person")} and has since 2026-11-25.
     *
     * <p><b>FLIPPED ON PROD 2026-11-30, as a decision and not as a merge artefact.</b> The line used to
     * differ between the branches precisely so that an ordinary staging → prod merge could not enforce
     * {@code Person} silently; it conflicted every time and somebody had to resolve it on purpose. That
     * worked, on the day it mattered: the merge down of 2026-11-30 conflicted here, and the flip below
     * was decided separately from the release it travelled in.
     *
     * <p><b>The tripwire is therefore spent.</b> Both branches now read {@code Set.of("Person")}, so a
     * merge no longer conflicts on this line and it protects nothing. If either branch is ever narrowed
     * again, re-diverge the line FIRST.
     *
     * <p><b>What the gate asked for, and what was done.</b> The select-list finding of 2026-11-25 — a
     * navigation in a SELECT list outer-joins, so an out-of-scope person NULLs its columns while
     * {@code fk.id} is pruned and never scoped — was measured live on 2026-11-30 and closed: the members
     * page stopped reading the linked person and asks {@code authorizedMemberLinks} instead. All four
     * rehearsal identities were run (member with links, member without, anonymous, guest; the guest arm
     * answers 1 for its own cart, which is the cart-keyed shape rather than the bounded-only one).
     *
     * <p><b>The 11,245 were ACCEPTED, not answered</b> — David, 2026-11-30. They remain reachable by a
     * platform super administrator, whose {@code UNRESTRICTED} token gets no predicate at all, so they are
     * invisible to ordinary back-office search rather than lost; the cost is that staff who do not know to
     * ask may create a duplicate. {@code scripts/backfill-orphan-booking-person-links.sql} roughly halves
     * the population the following day. {@code docs/security/person-read-rehearsal-runbook.md} tracks it.
     *
     * <p>The production census this deploy produces was NOT read for a day first, which the runbook's
     * sequence asks for. Recorded as a known deviation rather than passed over: watch
     * {@code READ_CENSUS_HOURS=2} after the deploy, and section 7e of
     * {@code scripts/check-prod-logs-read-aspect.sh} for a caller kind nobody predicted.
     *
     * <p>Enforcement is per ENTITY, not per token, so this flips the member arm on and leaves the back
     * office unchanged only because {@link #conditionDql} returns null for it. If a back-office rule is
     * added here, adding it ENFORCES it in the same edit; that is the trap this note exists for.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("Person");

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if chat ever stops. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /**
     * The people on the bookings of the cart a guest was admitted for.
     *
     * <p><b>Needed, and not only for completeness.</b> Enforcement is per entity: {@code Person} is in
     * {@link #ENFORCED_ROOTS}, so a token with no rule here gets NO predicate, which is the UNRESTRICTED
     * answer — every person on the server. A guest arm that covered {@code Document} alone would have
     * closed bookings and opened the people in them.
     *
     * <p>Expected to answer ZERO for most guests, and that is correct rather than a bug: a guest booking
     * can be person-less — the magic-link gateway exists in part to attach "the person-less guest bookings
     * made under this address" when a guest later signs in — so there is often no person row to read. It is
     * written as the people on the cart rather than as an impossible predicate so that a guest whose
     * booking DOES carry a person can still read that one.
     *
     * <p>Nested subqueries rather than {@code cart.uuid}: a path in a scope condition is refused at both
     * injection points, so the hop to {@code Cart} goes inside a subquery like every other hop here.
     */
    static final String MY_CART_PEOPLE =
        "id in (select person from Document where cart in (select id from Cart where uuid = CALLER_CART_UUID))";

    /**
     * The people on the caller's own account: themselves, and whoever books with them.
     *
     * <p>The second arm is a subquery because {@code accountPerson.frontendAccount} is a path, and a path in
     * a scope condition is refused at both injection points.
     *
     * <p><b>Package-private because {@code DocumentReadScope} reuses it verbatim</b>, as
     * {@code person in (select id from Person where <this>)}: a member's bookings are the bookings OF these
     * people. The two must not drift into two different answers to "who is on my account". A third arm was
     * added here on 2026-11-29 and withdrawn on 2026-11-30; the note below records why, and why it must not
     * come back as part of THIS constant in particular.
     *
     * <p>(Until 2026-11-29 this javadoc sat one declaration too high and documented {@link #MY_CART_PEOPLE}
     * instead. Noted because a comment attached to the wrong constant is worse than none: it reads as
     * approval of whatever it happens to sit above.)
     */
    static final String MY_ACCOUNT_PEOPLE = "id in " + myAccountPersonIds();

    /**
     * The ids of the people on the caller's account, as one subquery: {@code o} is each of the account's own
     * rows (an index lookup on {@code frontend_account_id}), and {@code p} is that row itself or a row linked
     * to it ({@code accountPerson}). The same two arms {@link #MY_ACCOUNT_PEOPLE} always had, and the same
     * answer — counted equal on staging 2026-12-06 for a 3-booking and a 546-booking account.
     *
     * <h3>Why a join, and not the obvious {@code frontendAccount=X or accountPerson in (…)}</h3>
     *
     * <p>That was the rule until 2026-12-06, and Postgres cannot use an index for an {@code or} across two
     * columns: it scanned all 60k persons and then, misjudging how few it would find, hash-joined whole
     * tables behind it. Measured on staging for an ordinary 3-booking account: the account's bookings in
     * 340 ms (warm), and the attendances chained through them in <b>13.3 s</b>. In this form the {@code or}
     * sits on a join whose {@code o} side is already known, so each arm is an index probe ({@code person_pkey},
     * {@code person_account_person_idx}): 3 bookings' attendances in 0.17 s, 546 bookings' in 0.39 s.
     *
     * <p>A {@code union} of the two arms is as fast — measured again on 2026-12-08, now that DQL accepts a
     * union inside {@code in (…)}: 546 bookings and their attendances equal in both forms, ~15 ms warm — so
     * there was no reason to change a rule already proven on production. The comma join needs no grammar change: the
     * compiler's comma-join refusal is guarded by {@code isCompilingScopeCondition()}, because a
     * server-authored rule is not a client read — clients still cannot send this shape.
     */
    static String myAccountPersonIds() {
        return "(select p.id from Person p, Person o where o.frontendAccount=CALLER_ACCOUNT"
            + " and (p.id=o.id or p.accountPerson=o.id))";
    }

    /**
     * <h3>THE ARM THAT IS NOT HERE, and why — written 2026-11-29, withdrawn 2026-11-30</h3>
     *
     * <p>{@code id in (select accountPerson from Person where frontendAccount=CALLER_ACCOUNT ...)} — the
     * people the caller's own member rows are LINKED TO. It existed because {@code /members} selected
     * {@code accountPerson.(id,firstName,lastName,email,frontendAccount)}, whose target sits on another
     * account and so matches neither arm above. A select-list navigation compiles to a LEFT OUTER join
     * ({@code DotSqlCompiler}: {@code dot.isOuterJoin() || o.clause == SqlClause.SELECT}), so the row
     * survives with NULL columns while {@code accountPerson.id} survives the fk prune — and the page's
     * classifier, reading {@code accountPersonId != null && accountPersonAccountId != null}, then
     * reclassified every real authorisation as a plain direct member. <b>It hid a real authorisation rather
     * than showing a false one</b>, on the screen whose job is to say who can read your bookings.
     *
     * <p><b>Why the arm was the wrong fix.</b> It granted the WHOLE person row where the page needed four
     * display fields, and no {@code person} column is on {@code ClientReadSecrets}' read deny list:
     * {@code passport}, {@code nationality}, {@code birthdate}, {@code street}, {@code phone},
     * {@code gender_changed_date}. Measured on staging, 276 of the 1,381 people it newly exposed had a
     * populated passport and nationality, and 1,326 a home address. The route to it was the ordinary
     * invitation flow — invite an address, they approve "you may book for me", and their record is readable.
     * They consented to booking, not to disclosure.
     *
     * <p><b>And it inverted the relationship.</b> A link means "that account may read the bookings made for
     * THIS row": a grant over BOOKINGS, in one direction, saying nothing about either party reading the
     * other's person record. The two arms above already express that correctly — the invitee reads the
     * member row that represents them, never the inviter; the inviter reads their own account's rows, never
     * the invitee's record. The withdrawn arm was the only thing that crossed that line.
     *
     * <p><b>What replaces it:</b> the classifier's question — "does this link point at another account?" —
     * answered server-side with ids of rows the caller can already read, the shape
     * {@code MembersWithOwnAccountEndpoint} describes as "nothing about the other account crosses the wire".
     * Its input is {@code account_person_id}, which {@code ClientWriteSecrets} denies to clients and only
     * four server rules write, so it is safe in the way {@code ClaimableMembersEndpoint} and
     * {@code ManagerAccountOwnersEndpoint} are safe: derived input the caller cannot choose.
     *
     * <p>Do not re-add the arm without re-reading the security review of 2026-11-29.
     */
    /**
     * The people a back office may read: whoever belongs to a centre it is granted, and whoever has booked
     * an event it is granted.
     *
     * <p><b>The booking arm is not optional, and the shape of it is not either.</b> Measured on staging
     * 2026-11-29, for the five organisations that actually carry a grant: organisation 1 has <b>20</b>
     * people by centre and <b>25,359</b> by booking. An organisation-only rule would therefore show that
     * centre's operator twenty people out of 25,367 — a screen that looks broken rather than narrowed.
     *
     * <p>And the booking arm has to expand organisations INTO events, which is why it reuses
     * {@link ChatReadScope#GRANTED_EVENTS} rather than testing {@code event in CALLER_GRANTED_EVENTS}
     * alone. Most production grants are organisation-wide, and such a grant binds
     * {@code CALLER_GRANTED_EVENTS} EMPTY — confirmed by the 2026-11-25 production run, where the
     * organisation arm carried the whole test. Written the short way, this arm would match nothing at all
     * for exactly the callers it exists for.
     *
     * <p>Expressed as {@code id in (select person from Document where …)} rather than as a correlated
     * {@code exists(… and person=this)}: it is the plan Postgres chooses anyway — a hashed SubPlan over the
     * granted events' documents, not a probe per candidate row — and saying so in the rule makes the cost
     * predictable instead of dependent on the planner's mood.
     *
     * <p><b>Cost, measured rather than feared.</b> 997 ms for organisation 1 on an unfiltered
     * {@code select count(1) from Person} (59,858 candidates, 162,360 documents across 77 events), against
     * 49 ms for the equivalent Document rule, which needs no subquery because {@code Document.event} is a
     * direct foreign key. The javadoc above feared one index probe per candidate row; that is not what
     * happens, but a second is still a second, and this is the worst case the back office can ask for.
     *
     * <h3>A union, not an {@code or} (2026-12-08)</h3>
     *
     * <p>The rule was {@code organization in … or id in (select person from Document where …)}. An {@code or}
     * across the two arms makes Postgres build the WHOLE booking arm — every person who booked a granted
     * event, 162,360 documents for organisation 1 — and test each candidate against it, so even a read of ONE
     * person paid for all of them. Measured on staging under a forced generic plan (what the server's
     * prepared statements get), a by-id read for an organisation grant: <b>210–1,050 ms</b> with the
     * {@code or}, <b>7–9 ms</b> as a union; for an event grant 80–180 ms against 0.1–9 ms. The union lets the
     * caller's own filter reach each arm, so each is an index probe. An unfiltered count is level (~250 ms
     * both), and the counts are identical: 24,518 for organisation 1, 285 for event 480.
     *
     * <p>Both branches select from Person because a DQL union requires one domain class across its branches;
     * the booking arm is therefore {@code select id from Person where id in (select person from Document …)}
     * rather than {@code select person from Document}. That costs nothing measurable, and the compiled SQL is
     * pinned by scripts/checks/account-read-scope.
     */
    private static final String GRANTED_PEOPLE =
        "id in (select id from Person where organization in CALLER_GRANTED_ORGANIZATIONS"
        + " union select id from Person where id in (select person from Document where " + ChatReadScope.GRANTED_EVENTS + "))";

    /**
     * The rule for one entity under one scope, or null when this scope does not narrow it.
     *
     * <p>Package-private and taking strings for the same reason {@code ChatReadScope.conditionDql} is: the
     * check asserts the rules themselves, with no domain model to parse them against.
     */
    static String conditionDql(String entityName, Object scopeToken) {
        if (!"Person".equals(entityName))
            return null;
        if (ChatReadScope.MEMBER.equals(scopeToken))
            return MY_ACCOUNT_PEOPLE;
        if (ChatReadScope.GUEST.equals(scopeToken))
            return MY_CART_PEOPLE;
        if (ChatReadScope.BACKOFFICE.equals(scopeToken))
            return GRANTED_PEOPLE;
        if (ChatReadScope.ANONYMOUS.equals(scopeToken))
            // A caller with no principal reads no person. This is NOT a new narrowing: it is what the
            // member rules already did for them by binding a null CALLER_ACCOUNT, now said rather than
            // implied — so this root's behaviour is unchanged by the 2026-11-30 anonymous fix, which
            // restores Document and deliberately nothing else.
            //
            // It is also not covered by NoPrincipalReadPolicy, which closes Person as a ROOT. The reads
            // this governs are the NAVIGATIONS a root test cannot see — `select person.firstName from
            // Document where cart.uuid=$1` — and keeping them closed is what stops the email oracle that
            // CLOSED_ROOTS exists for being reopened one hop away, now that Document answers bounded
            // reads again.
            //
            // Reached by a direct call only: ChatReadScope's anonymous branch answers NOTHING for every
            // root it owns, Person included, so the two agree by construction. This line is here so that
            // a direct call cannot disagree with it.
            return ChatReadScope.NOTHING;
        // UNRESTRICTED reads everything by design, and gets no predicate at all.
        return null;
    }

    private PersonReadScope() {}
}
