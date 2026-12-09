package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The back office's row scope for what hangs off a booking — {@code DocumentLine}, {@code Attendance},
 * {@code MediaConsumption} — and for the two classes a back office reaches only through a booking,
 * {@code Cart} and {@code MultipleBooking}: a member of staff reads the rows of the events they are granted,
 * directly or through a granted organisation, the boundary {@link ChatReadScope#GRANTED_EVENTS} already
 * draws for {@code Document} and {@code Person}. A platform super administrator is UNRESTRICTED and gets no
 * predicate, as everywhere else.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} gives: {@link ChatReadScope} is the one
 * registered provider and delegates here, for the {@code BACKOFFICE} token only. The member and guest rules
 * of the same classes stay in {@link BookingLineReadScope} and {@link CartReadScope}.
 *
 * <h3>Why a switch of its own (step 6 of the read-scope plan, 2026-12-09)</h3>
 * <p>The other scopes switch a CLASS on, for every caller at once. {@code DocumentLine}, {@code Attendance},
 * {@code MediaConsumption} and {@code Cart} are already enforced on production for members and guests, with
 * a back-office arm that answered null. Writing the back-office rule into those classes would have turned it
 * on in production at the next staging-to-prod merge, with nothing to conflict: the class is already
 * switched on. So the back-office half is switched here, per class, and {@link ChatReadScope#isEnforced(String,
 * Object)} consults this set for the {@code BACKOFFICE} token instead of the class's own.
 *
 * <h3>The rules, measured on staging before they were written (2026-12-09)</h3>
 * <p>Generic plans ({@code force_generic_plan}), interleaved with the unscoped statement, for three grants:
 * one event (480), the organisation a real operator holds (151, 785 events) and organisation 1 (77 events).
 * <ul>
 *   <li><b>Every row has the link the rule follows</b>: 0 of 1,389,501 lines without a booking, 0 of
 *       6,717,112 attendances without a line, 0 of 416,388 media rows without a session, 0 of 26,313 groups
 *       without an event.</li>
 *   <li><b>DocumentLine</b> by one event's bookings: 31,476 rows both ways, 352-700 ms unscoped against
 *       346-595 ms scoped. By one booking: 18-40 ms against 24-26 ms.</li>
 *   <li><b>Attendance</b> by one event: 428,370 rows both ways, 2.0-6.1 s against 3.5-4.5 s — the same, at
 *       staging's noise.</li>
 *   <li><b>MediaConsumption</b> as the media pages read it ({@code scheduledItem.event=$1}, event 1857):
 *       72,652 rows granted, 0 for organisation 151 (which does not own 1857), 130-510 ms against 260-620
 *       ms. About +130 ms on a page that already filters by event.</li>
 *   <li><b>Cart</b> and <b>MultipleBooking</b> at the join a booking read makes ({@code cart.uuid},
 *       {@code multipleBooking}): no measurable difference.</li>
 * </ul>
 *
 * <h3>DocumentLine and Attendance follow the path, not a set (re-measured 2026-12-09, evening)</h3>
 * <p>They were first written as nested subqueries ({@code documentLine in (select id from DocumentLine where
 * document in (select id from Document where ...))}), and the figures above called Attendance "the same, at
 * staging's noise". It was not. Deployed, a narrow-grant operator's whole-event Attendance count (event 480,
 * 428,370 rows) took 3.0-10.4 s against 0.13-0.8 s unscoped, and timed out at 30 s through the bus: Postgres
 * built the whole granted set of lines (~230k) and bookings (~117k) before joining, and every other subquery
 * form measured the same (3.1-5.8 s). Written as a path to the booking's event, the only grant test left is on
 * ~780 events and Postgres follows the indexes from each row: 184 ms warm against 132 ms unscoped, and 27 ms
 * against 16 ms for a Gantt-style read by scheduled item that does not join the booking; same counts every
 * way, 0 for an organisation outside the grant. A path rule needed the compiler to write a navigating
 * condition on a JOINED table as one parenthesised group ({@code SqlBuild.compileScopeCondition}, webfx-stack,
 * the same day) - it used to be refused. Scheduled items were rejected as the key: KBS2 events have none, they
 * may be deleted later in an event's life, and meals and accommodation are shared across events.
 *
 * <h3>MediaConsumption follows the SESSION's event, not the booking's</h3>
 * <p>37,048 of 416,388 media rows (9%) were played under a session of another event than the booking's —
 * recordings sold apart from the in-person event. Every back-office media statement filters on
 * {@code scheduledItem.event} ({@code consumption-conditions.ts}), so the session is what the pages mean, and
 * a rule on the booking would have hidden those rows from staff granted only the session's event. Their
 * booker's details are still read through {@code Document}, whose own rule applies at that join.
 *
 * <h3>What this does not cover</h3>
 * <p><b>MoneyTransfer.</b> 56,895 payments (10%) have no booking — spread parents and transfers between
 * money accounts — so its rule needs an {@code or} across the booking and the accounts, and every form of it
 * measured 1-20 s for one booking's payments against 35-270 ms today: the {@code or} stops Postgres driving
 * the subqueries from the outer row, so each read materialises every granted booking. It needs a different
 * shape (an event/organisation column on the payment), decided separately.
 * <p>Reads that reach a row by NAVIGATION rather than by rooting at it, for the reason recorded on
 * {@link PersonReadScope}.
 *
 * <h3>A grant edit clears the scope cache</h3>
 * <p>Each member of staff's first read after it binds a null scope, which matches nothing on an enforced
 * root and is refused as retriable. More roots enforced means more refused first reads after a grant edit;
 * the back office's TanStack queries retry once, its one-shot {@code executeQuery} reads do not. The same
 * as {@code Document} and {@code Person} since they were enforced.
 * @author Claude Code
 */
final class BackofficeReadScope {

    /** The classes this scope holds the back-office rule of. */
    private static final Set<String> OWNED_ROOTS =
        Set.of("DocumentLine", "Attendance", "MediaConsumption", "MultipleBooking", "Cart");

    /**
     * Enforced on staging. <b>The trailing marker is a TRIPWIRE</b>, the design {@link HistoryReadScope}
     * documents: this line reaches {@code prod} first with an empty set and a {@code prod:} marker, so it
     * exists on both branches and differs, and a merge that carries a change to it conflicts instead of
     * enforcing these roots silently inside an unrelated release. Resolve it by keeping the receiving
     * branch's line, unless enforcing on production is the decision being taken.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("DocumentLine", "Attendance", "MediaConsumption", "MultipleBooking", "Cart"); // staging: enforcing — see the TRIPWIRE note above

    /** Whether the back-office rule of this class is this scope's to give. */
    static boolean owns(String entityName) {
        return OWNED_ROOTS.contains(entityName);
    }

    /** Whether the back-office rule of this class is applied rather than merely reported. */
    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /**
     * The back-office rule for one class, or null when this scope does not own it.
     *
     * <p>Package-private and taking strings for the same reason the others are: the check asserts the rules
     * themselves, with no domain model to parse them against.
     */
    static String conditionDql(String entityName) {
        switch (entityName) {
            // Paths, not nested subqueries: see "DocumentLine and Attendance follow the path" above.
            case "DocumentLine":
                return "document." + ChatReadScope.GRANTED_EVENTS;
            case "Attendance":
                return "documentLine.document." + ChatReadScope.GRANTED_EVENTS;
            case "MediaConsumption":
                return "scheduledItem in (select id from ScheduledItem where " + ChatReadScope.GRANTED_EVENTS + ")";
            case "MultipleBooking":
                return ChatReadScope.GRANTED_EVENTS;
            case "Cart":
                return "id in (select cart from Document where " + ChatReadScope.GRANTED_EVENTS + ")";
            default:
                return null;
        }
    }

    private BackofficeReadScope() {}
}
