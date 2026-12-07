package one.modality.crm.server.services.authz;

import java.util.Set;

/**
 * The data scope for what hangs off a booking: {@code DocumentLine}, {@code Attendance} and
 * {@code MediaConsumption}, for a member and a guest.
 *
 * <p>Not a provider of its own, for the reason {@link PersonReadScope} gives: {@code ClientReadScope} holds
 * exactly ONE provider and {@code registerProvider} REPLACES it. {@link ChatReadScope} stays the registered
 * provider and delegates here.
 *
 * <h3>Why this exists</h3>
 *
 * <p>The read tiers (2026-12-06) decide WHICH CLASSES a caller may read; they do not decide which ROWS.
 * {@code DocumentLine} and {@code Attendance} are {@code g} and {@code MediaConsumption} is {@code fo}, and
 * none had a row rule, so a member counted the whole of each on staging: 1,389,489 booking lines, 6,717,081
 * attendance days, 416,388 play/download records — every booking's options, room, dates and recordings, for
 * everyone. {@code Document} was scoped; what hangs off it was not.
 *
 * <h3>The rules, measured before they were written</h3>
 *
 * <p><b>A member</b> reads the lines of the bookings of the people on their account —
 * {@link PersonReadScope#myAccountPersonIds}, reused rather than restated — <b>and the lines whose room
 * they own</b>: a room-mate's line points at the owner's line through {@code share_mate_ownerDocumentLine},
 * and the front office reads those to show who shares the room ({@code load-pending-bookings.ts},
 * {@code use-room-share-status.ts}). 7,301 such links on staging. Attendance and media are the member's
 * own only: no front-office statement reads a room-mate's attendance days or play state.
 *
 * <p><b>A guest</b> reads the same for the ONE cart their link stands for, keyed on the cart uuid for the
 * reason {@link DocumentReadScope} gives (an address would be typed by the booker and verified by nobody).
 * {@code MediaConsumption} answers NOTHING for a guest: the guest tier already refuses the class.
 *
 * <p><b>A back office</b> is not narrowed here yet: that is the back-office row-scope phase, a separate
 * change. A platform super administrator is UNRESTRICTED and gets no predicate, as everywhere else.
 *
 * <h3>Why the room-mate half is a join and not an {@code or}</h3>
 *
 * <p>{@code document in (…) or share_mate_ownerDocumentLine in (…)} is an OR across two columns, which
 * Postgres answers from neither index: the same trap {@link PersonReadScope#myAccountPersonIds} records,
 * and on this table it TIMED OUT at 60 s for the heaviest staging account. Joined to the caller's own line
 * {@code m}, {@code l.id=m.id or l.share_mate_ownerDocumentLine=m.id} becomes two index probes per own
 * line. Measured on staging 2026-12-07 for account 24916 (546 bookings, the heaviest), warm: lines
 * 90-190 ms (3,118 rows), attendance 55 ms (25,368), media 100 ms. A comma join is refused when a CLIENT
 * sends it; it compiles here because the refusal is skipped for server-authored scope rules, and the
 * rule's own aliases cannot be captured by a client's since webfx-stack f842e17a.
 *
 * <h3>What this does not cover, found by the trace</h3>
 *
 * <p><b>The claim card</b> ({@code claimable-members.ts}, "bookings someone else made for you") reads the
 * lines of member rows in OTHER accounts, by person ids the server's {@code claimableMembers()} returned.
 * No member rule can allow that without allowing any member to read any booking, so it needs a server
 * endpoint of its own. It is already blank wherever {@code Document} is enforced — the statement joins
 * {@code dl.document.person}, and the Document rule drops the row at that join — so enforcing these roots
 * does not change it on staging. On production, where Document is held, it still works, and stays working
 * for as long as these roots are held there too.
 *
 * <p>Reads that reach a line by NAVIGATION rather than by rooting at it, for the reason recorded on
 * {@link PersonReadScope}: a select-list navigation outer-joins and NULLs its columns rather than dropping
 * the row, and {@code fk.id} is pruned to the foreign-key column and never scoped.
 *
 * @author Claude Code
 */
final class BookingLineReadScope {

    /**
     * Enforced on staging. <b>The trailing marker is a TRIPWIRE</b>, the design
     * {@link HistoryReadScope} documents: this file reaches {@code prod} first with an empty set and a
     * {@code prod:} marker, so the line exists on both branches and differs, and a merge that carries a
     * change to it conflicts instead of enforcing these roots silently inside an unrelated release. Resolve
     * it by keeping the receiving branch's line, unless enforcing on production is the decision being taken.
     */
    private static final Set<String> ENFORCED_ROOTS = Set.of("DocumentLine", "Attendance", "MediaConsumption"); // staging: enforcing — see the TRIPWIRE note above

    static boolean isEnforced(String entityName) {
        return ENFORCED_ROOTS.contains(entityName);
    }

    /** True while this scope enforces anything — so the token keeps being issued if the others stop. */
    static boolean enforcesAnything() {
        return !ENFORCED_ROOTS.isEmpty();
    }

    /** The bookings of the people on the caller's account, as a subquery over Document. */
    private static final String MY_ACCOUNT_DOCUMENTS =
        "(select id from Document where person in " + PersonReadScope.myAccountPersonIds() + ")";

    /** The bookings of the one cart the guest's link stands for. */
    private static final String MY_CART_DOCUMENTS =
        "(select id from Document where cart in (select id from Cart where uuid = CALLER_CART_UUID))";

    /** The caller's own lines, and the lines of the room-mates whose room the caller owns. */
    static String linesAndRoomMates(String documents) {
        return "(select l.id from DocumentLine l, DocumentLine m where m.document in " + documents
            + " and (l.id=m.id or l.share_mate_ownerDocumentLine=m.id))";
    }

    /** The caller's own lines only. */
    static String ownLines(String documents) {
        return "(select id from DocumentLine where document in " + documents + ")";
    }

    /**
     * The rule for one entity under one scope, or null when this scope does not narrow it.
     *
     * <p>Package-private and taking strings for the same reason the others are: the check asserts the rules
     * themselves, with no domain model to parse them against.
     */
    static String conditionDql(String entityName, Object scopeToken) {
        boolean member = ChatReadScope.MEMBER.equals(scopeToken);
        boolean guest = ChatReadScope.GUEST.equals(scopeToken);
        if (!member && !guest)
            // BACKOFFICE: the back-office row-scope phase, not this change. UNRESTRICTED: no predicate.
            // ANONYMOUS never reaches here with its own token: ChatReadScope answers NOTHING for every root
            // whose MEMBER rule is non-null, which these are.
            return null;
        String documents = member ? MY_ACCOUNT_DOCUMENTS : MY_CART_DOCUMENTS;
        switch (entityName) {
            case "DocumentLine":
                return "id in " + linesAndRoomMates(documents);
            case "Attendance":
                return "documentLine in " + ownLines(documents);
            case "MediaConsumption":
                return member ? "attendance in (select id from Attendance where documentLine in " + ownLines(documents) + ")"
                              : ChatReadScope.NOTHING;
            default:
                return null;
        }
    }

    private BookingLineReadScope() {}
}
