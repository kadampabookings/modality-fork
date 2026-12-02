package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for {@code History} — the per-booking audit trail, and rather more than that.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} and {@link DocumentReadScope} both
 * give: {@code ClientReadScope} holds exactly ONE provider and {@code registerProvider} REPLACES it.
 * {@link ChatReadScope} stays the registered provider and delegates here.
 *
 * <h3>What is actually in this table</h3>
 *
 * <p>Four columns carry content, and the dangerous one is not the one the name suggests.
 *
 * <ul>
 *   <li>{@code changes} — <b>the event-sourced booking stream</b>. This is not a human-readable summary of
 *       an edit; it is the serialised {@code DocumentEvent} list that
 *       {@code ServerDocumentServiceProvider} REPLAYS to rebuild a booking
 *       ({@code select changes from History where document… order by id}). Every value a booking ever
 *       held passes through it, so it is a per-edit snapshot of old and new personal details.</li>
 *   <li>{@code comment}, {@code request} — free text, 1024 characters each. By the review checklist's own
 *       rule, free text is assumed to carry special-category data whatever the label says.</li>
 *   <li>{@code username} — which staff login acted.</li>
 * </ul>
 *
 * <p>The anonymisation manifest already says this, and says it as a whole-table verdict:
 * {@code ('history','*','truncated','username + free text + changes JSON serialising old/new personal
 * details; FK into mail')}. A table truncated outright in every anonymised copy is not a table whose
 * client reads should be unscoped.
 *
 * <p>{@code history.document_id} is <b>NOT NULL</b>, checked against the schema rather than assumed. That
 * is what makes a document-keyed predicate COMPLETE here: there is no row about a mail, a transfer or a
 * person that a rule keyed on the booking would silently let through, which is the usual way this shape of
 * rule leaks.
 *
 * <h3>The rule, per caller</h3>
 *
 * <p><b>A back office</b> reads the history of bookings in events it is granted — {@link #MY_GRANTED_HISTORY},
 * which is {@link ChatReadScope#GRANTED_EVENTS} reached through the booking, since {@code History.document}
 * is a foreign key on the row itself.
 *
 * <p><b>A member, a guest and a caller with no session read NOTHING</b>, and that is the whole rule rather
 * than a narrower predicate, because <b>no front-office client statement reads this root at all</b>.
 * Searched across {@code kbs3-react}: exactly one client statement selects from {@code History}, and it is
 * in the BACK office —
 * {@code backoffice/src/features/registration/components/booking-detail-columns.tsx}. The front office gets
 * a booking's history by a different road entirely, described below, which this rule does not touch.
 *
 * <p>So {@code NOTHING} costs nothing that exists today and is the strongest rule available. If a
 * front-office page is ever given a legitimate need for it, the narrower form is one line —
 * {@code "document in (select id from Document where " + DocumentReadScope.MY_ACCOUNT_BOOKINGS + ")"} — and
 * should be written then, on the evidence of the page that needs it, rather than now on the guess that one
 * might.
 *
 * <p>A platform super administrator is UNRESTRICTED and gets no predicate, as everywhere else.
 *
 * <h3>Why this cannot break booking replay — the thing to check before believing any of the above</h3>
 *
 * <p>Replaying {@code changes} is how EVERY booking is rebuilt, so a rule that narrowed it would not
 * degrade a screen, it would break the front office outright. It does not, and the reason is one line at
 * the top of {@link ChatReadScope#tokenForCaller()}:
 *
 * <pre>    if (!(OBSERVING || enforcesAnything()) || !ThreadLocalStateHolder.isClientOrigin())
 *        return null;</pre>
 *
 * <p>A server-originated read gets no token, so no predicate is injected into it. The replay query runs on
 * the server, not from a client statement, and is therefore outside this scope entirely.
 *
 * <p>And it is NOT unauthorised merely because this rule does not reach it: it has a control of its own,
 * older and tighter than anything here. {@code DocumentAccess} ANDs
 * {@code accountCanAccessPersonOrders($n, document.person)} into the replay query for any caller that is
 * neither a verified back office nor the server acting on nobody's behalf. That is the same ownership
 * predicate the {@code /resume-payment} arm was moved to after being written on history and found wrong.
 * Two mechanisms, two read paths, neither standing in for the other.
 *
 * <h3>Why this ships UNENFORCED, and what would have to be true to flip it</h3>
 *
 * <p><b>This root cannot be measured on staging, and a zero there means nothing.</b> The anonymiser
 * truncates {@code history} on every refresh, so staging's copy is EMPTY: a count answers 0 whether the
 * scope is working, broken or absent. That is the canary rule from the Person flip turning up in a new
 * place — {@code persons-without-session} answering 0 was evidence about the run, not the server — and it
 * means the usual rehearsal cannot be run here at all. Only production can say whether any member-token
 * read of {@code History} exists, and that is the census's question, not a query's.
 *
 * <p>So this is written, logged and left off. With {@link #ENFORCED_ROOTS} empty, {@link ChatReadScope}
 * computes the condition, logs it as {@code WOULD SCOPE} and injects nothing. The flip is a separate,
 * reviewed change on census evidence: zero member-token reads of this root over a full window.
 *
 * <p><b>And when that day comes, the tripwire has to be built BEFORE the merge, not with it.</b>
 * {@link DocumentReadScope} records this lesson at its own cost: a line can only force a merge conflict if
 * the RECEIVING branch has a line to disagree with, and because that file did not exist on {@code prod} at
 * all, the merge had nothing to conflict on and would have enforced the root silently inside an unrelated
 * release. This file is in the same position today. Put it on {@code prod} with an empty
 * {@code ENFORCED_ROOTS} FIRST, then diverge the line, then flip.
 *
 * <h3>Known, and not introduced here</h3>
 *
 * <p>The legacy JavaFX/GWT back office reads this root by client DQL —
 * {@code BookingDetailsPanel}'s {@code {class: 'History', columns: 'date,userDisplay,comment,request',
 * where: 'document=${selectedDocument}'}} — and obtains no identity token, so it reads as FRONT office and
 * this rule would blank that tab. That is a pre-existing blocker against EVERY enforced root rather than
 * something this one introduces: {@code Person} and {@code Document} already enforce in production, so
 * that client is already narrowed on the roots its booking list and person search are built from. It must
 * be retired or excepted before enforcement, and this root does not change the size of that job.
 *
 * <p>Reads that reach a history row by NAVIGATION rather than by rooting at it are not narrowed, for the
 * reason recorded on {@link PersonReadScope} and unchanged here: a select-list navigation compiles to a
 * LEFT OUTER join and NULLs its columns rather than dropping the row, and {@code fk.id} is pruned to the
 * foreign-key column with no join at all and is never scoped.
 *
 * @author Claude Code
 */
final class HistoryReadScope {

    /**
     * <b>Empty on purpose: this root is OBSERVED, not enforced.</b> See "Why this ships UNENFORCED" above —
     * staging truncates {@code history}, so the rehearsal that cleared {@code Person} and {@code Document}
     * cannot be run for this one, and the evidence has to come from the production census instead.
     *
     * <p>Flipping this is a change of its own, and it needs the file present on the receiving branch first,
     * or the merge that carries the flip will not conflict and nobody will be asked to decide. That
     * precondition is met: this file reached {@code prod} on 2026-12-01 with an empty set.
     *
     * <p><b>The trailing comment on the line below is a TRIPWIRE, and it is the only reason the line
     * carries one.</b> Both branches hold {@code Set.of()} — the behaviour is identical and deliberately
     * so — but the text differs ({@code prod:} here, {@code staging:} there), so a merge CONFLICTS
     * here as soon as either branch EDITS this line — which a flip must. Without it a flip made on
     * staging arrives in production inside whatever release happens to carry it.
     *
     * <p><b>It does NOT conflict on every merge, and believing it does is its own trap.</b> Once a
     * resolution is recorded, a later merge in which staging left the line alone takes the receiving
     * branch's version silently: only one side changed it since the merge base, so git has nothing to
     * ask about. Measured on 2026-12-02 rather than reasoned about — {@link DocumentReadScope}'s line,
     * resolved on {@code prod} on 2026-11-30, merged clean and unasked in exactly that way, while this
     * pair conflicted at both points. The guarantee is against a CHANGE to the line, which is the
     * guarantee that was wanted; the stronger claim, made in DocumentReadScope, is not true.
     *
     * <p><b>Resolving it: keep THIS branch's {@code prod:} marker and {@code Set.of()}</b>, unless
     * enforcing this root is the decision being taken right now, on census evidence. Do NOT tidy the two
     * markers into agreement: matching lines stop conflicting, which is exactly how
     * {@link DocumentReadScope}'s line lost its protection once, and that file records what it cost. If
     * they ever do converge, re-diverge them FIRST, before any other change here.
     *
     * <p>{@code ChatReadScopeCheck} asserts {@code !isEnforced("History")} with a branch-specific message,
     * so it conflicts too and has to be resolved in the same merge. The pair is the gate: the constant
     * stops the merge, the check stops a flip made without touching it. Neither half is sufficient alone.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of(); // prod: observing — see the TRIPWIRE note above

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /**
     * The history of bookings in the events this caller is granted.
     *
     * <p>A subquery rather than {@code document.event in …}: a scope condition that NAVIGATES is refused
     * when its entity was reached by a join, which is the trap {@link PersonReadScope} records and the
     * reason {@link DocumentReadScope#MY_ACCOUNT_BOOKINGS} is shaped the same way.
     */
    static final String MY_GRANTED_HISTORY =
        "document in (select id from Document where " + ChatReadScope.GRANTED_EVENTS + ")";

    static String conditionDql(String entityName, Object scopeToken) {
        if (!"History".equals(entityName))
            return null;
        if (ChatReadScope.BACKOFFICE.equals(scopeToken))
            return MY_GRANTED_HISTORY;
        if (ChatReadScope.MEMBER.equals(scopeToken)
            || ChatReadScope.GUEST.equals(scopeToken)
            || ChatReadScope.ANONYMOUS.equals(scopeToken))
            // No front-office client statement reads this root; the front office rebuilds a booking
            // through the server document service, which this scope does not reach and which carries its
            // own ownership check. ANONYMOUS is listed for directness only -- ChatReadScope.conditionDql
            // already turns a non-null MEMBER rule into NOTHING before the switch reaches here.
            return ChatReadScope.NOTHING;
        // UNRESTRICTED reads everything by design, and gets no predicate at all.
        return null;
    }

    private HistoryReadScope() {}
}
