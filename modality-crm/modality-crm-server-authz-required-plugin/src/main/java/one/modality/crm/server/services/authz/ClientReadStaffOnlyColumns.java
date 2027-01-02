package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.query.ClientReadDenyList;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

/**
 * The columns only staff may read from a client: every {@code comment}, and the one refused to staff as well.
 *
 * <h3>The decision (2026-12-07)</h3>
 *
 * <p>No comment is ever read back by the front office — not a staff note, and not one a booker wrote either:
 * a booker's "special request" goes in once and is read by staff. So every comment column is staff-only,
 * enforced in the query guard by {@link ClientReadDenyList#denyColumnOutsideStaff}: a member, a guest and a
 * caller with no session are refused any statement that reaches one, however it is phrased (a dot path, a
 * fields group, a field defined as an expression, a foreign key's default fields), exactly as for a secret.
 * The back office reads them as before.
 *
 * <p>Why a column rule and not a row rule: the security review of the booking-line scope found that a room
 * owner reads a room-mate's whole line, comment included. The row is rightly theirs to see (it tells them who
 * shares the room); the comment on it is not. A row rule cannot say that. Free text is assumed to carry
 * special-category data whatever its label (review checklist, Section 18), so this is the rule that matches
 * the data.
 *
 * <h3>What is NOT here, and why</h3>
 *
 * <ul>
 *   <li>A comment column of a table denied whole ({@code lt_test_set}, by {@link ClientReadUnusedTables}):
 *       already unreadable by every client, and declaring it here throws at boot.</li>
 *   <li>{@code scheduled_item.comment} and every {@code *_comment_label_id} — not anybody's note but
 *       catalogue text staff write for the public: the session subtitle on the video, livestream and booking
 *       pages ({@code use-video-sessions.ts}, {@code use-stream-event.ts}, {@code CeremonyOptionCard},
 *       {@code usePublicTalkPricing}). Denying them would blank those pages.</li>
 * </ul>
 *
 * <h3>A centre's room notes: refused to staff too</h3>
 *
 * <p>{@code resource_configuration.comment} is a centre's note on one of its rooms, and it can name people. Staff of
 * other organisations, and a festival's team, read the same set-ups, so "staff" is too wide and no row rule can say
 * "the set-up, without its note". The pages take the notes from
 * {@code modality/service/resource/loadRoomSetupNotes}, which decides whose notes the caller may read, and no client
 * query reads the column. Writing it is not affected: the write guard does not ask this list.
 * See {@code docs/design/room-notes-server-rule.md}.
 *
 * <h3>Measured before declaring</h3>
 *
 * <p>No React front-office or shared statement selects any of these columns (searched 2026-12-07, both the
 * {@code from X} strings and the {@code entity:} form). The three ways the domain model reaches one WITHOUT a
 * statement naming it were checked too: {@code DocumentLine}'s {@code <booking>} fields group,
 * {@code Option}'s {@code <frontend_loadEvent>} group ({@code documentLineComment}) and
 * {@code ResourceConfiguration}'s default foreign fields ({@code name | comment}) — none is used by a React
 * front-office statement. The legacy JavaFX/GWT clients do use them; that is the known cost recorded on
 * {@link HistoryReadScope}, not a new one.
 *
 * <p><b>A bare {@code document} foreign key is refused too</b>, and that is the consequence most likely to
 * surprise: Document's default fields are its {@code <ident>} group, which carries {@code noteIcon}, defined
 * as {@code isSet(specialNeeds) ? … : isSet(comment) ? …} — so selecting {@code document} on its own reaches
 * the comment, and would tell a member whether one exists. {@code document.id} and named fields are fine.
 *
 * <p><b>Who counts as staff</b> is the VERIFIED back-office audience signed into the session token and
 * nothing else ({@link TokenBoundReadPolicy#isVerifiedBackoffice}). Not
 * {@link ThreadLocalStateHolder#isEffectivelyBackoffice()}: when no token verified, that falls back to the
 * client's own {@code backoffice} claim, so a caller with no session sending {@code backoffice: true} would be
 * staff (security review, 2026-12-07). A signed-in caller always has a verified audience once tokens are
 * required, so the back office loses nothing.
 *
 * @author Claude Code
 */
final class ClientReadStaffOnlyColumns {

    /** table, column — as the compiler names them. */
    static final String[][] STAFF_ONLY = {
        {"document", "comment"},
        {"document_line", "comment"},
        {"money_transfer", "comment"},
        {"budget_transfer", "comment"},
        {"history", "comment"},
        {"list_item", "comment"},
        {"room_cleaning", "comment"},
        {"rate", "comment"},
        {"option", "document_line_comment"},
        // NOT lt_test_set.comment: ClientReadUnusedTables denies that whole table, and declaring a column of a
        // denied table here THROWS (it would be opening a deny to staff). It did, on staging, 2026-12-07: the
        // throw aborted ProtectedEntityWritesJob.onInit at this call, so the read policies, the read scopes and
        // the write policies registered after it never were. DeclarationOrderCheck now runs every declaration
        // in the job's own order.
    };

    /**
     * Enforced on staging, WATCHED on production until its census is clean. <b>The trailing marker is a
     * TRIPWIRE</b>, the design {@link HistoryReadScope} documents: this file reaches {@code prod} with
     * {@code false} and a {@code prod:} marker, so the line differs between the branches and a merge that
     * carries a flip conflicts instead of denying these columns inside an unrelated release.
     *
     * <p>Watched means: a non-staff client reading one of these columns is logged (the flat-watch line of
     * {@code ClientReadInventory}, one per column with its running count) and SERVED. Flip it on production
     * after a window in which no such line appeared — the evidence that matters most is the one the search
     * above cannot give: a bare {@code document} foreign key, whose {@code <ident>} default fields carry
     * {@code noteIcon}, an expression over the comment.
     */
    static final boolean ENFORCING = true; // prod: enforcing since 2026-12-09 — see the TRIPWIRE note above
    static final boolean ROOM_NOTES_REFUSED_TO_STAFF = false; // prod: staff still read it, for one release — set it to `true` in the NEXT release: on prod, `false` until ONE RELEASE AFTER the pages that use the endpoint (a tab still open on the old page reads the column). Kept on the line below ENFORCING, which differs on prod, so that the merge bringing it there conflicts.

    static void declare() {
        // The VERIFIED audience only, never isEffectivelyBackoffice(): that falls back to the client's own
        // `backoffice` claim when no token verified, so a caller with no session could name itself staff.
        ClientReadDenyList.registerStaffCallerTest(TokenBoundReadPolicy::isVerifiedBackoffice);
        for (String[] column : STAFF_ONLY)
            declareStaffOnly(column[0], column[1]);
        if (ROOM_NOTES_REFUSED_TO_STAFF)
            ClientReadDenyList.denyColumn("resource_configuration", "comment");
        else
            declareStaffOnly("resource_configuration", "comment");
    }

    private static void declareStaffOnly(String table, String column) {
        if (ENFORCING)
            ClientReadDenyList.denyColumnOutsideStaff(table, column);
        else
            ClientReadDenyList.observeColumnOutsideStaff(table, column);
    }

    private ClientReadStaffOnlyColumns() {}
}
