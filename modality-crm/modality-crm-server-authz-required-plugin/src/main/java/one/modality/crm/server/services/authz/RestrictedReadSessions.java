package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.query.ClientReadDenyList;
import dev.webfx.stack.db.query.RestrictedReadRoleCheck;
import dev.webfx.stack.orm.datasourcemodel.service.DataSourceModelService;
import dev.webfx.stack.session.state.SessionAccessor;
import dev.webfx.stack.session.state.StateAccessor;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.crm.shared.services.authn.ModalityUserPrincipal;

import java.util.Set;

/**
 * What a <b>restricted-read</b> device session may reach: the session whose answers leave the organisation
 * (see {@code docs/security/no-personal-data-accounts.md} in the aggregate, <i>First step: configuration
 * only</i>). Three lists, all of them allow-lists, and everything not on one is refused:
 *
 * <ul>
 *   <li>{@link #COLUMNS}: the tables and columns its DQL may reach. No row about a person or a booking.</li>
 *   <li>the functions its DQL may reach, whoever wrote the call: {@link ClientReadFunctions#ALLOWED}.</li>
 *   <li>{@link #ADDRESSES}: the bus addresses it may call, enforced by {@link BusCallEntryPolicy}.</li>
 * </ul>
 *
 * <h3>How a column gets onto the list</h3>
 *
 * <p>By a reviewed change to this file and to {@code classification.tsv}, never at runtime. The column must
 * have a row of its own in the classification (a whole-table row does not count) saying {@code no} on the
 * personal, special-category and secret axes; {@code scripts/checks/restricted-read} fails otherwise. The
 * one exception is a column listed in {@link #ACCEPTED_CONTACT_DETAILS}, whose text is known to hold contact
 * details already sent to participants and was accepted as such, with the measurement beside it.
 *
 * <p>The list is written out here instead of being derived from the classification at boot because the
 * classification module is not part of the server. The check is what ties the two together.
 *
 * <h3>Keys are columns like any other</h3>
 *
 * <p>A primary key or a foreign key is listed or it is refused. A foreign key to a table that is not listed
 * can be read as a number and cannot be followed.
 *
 * @author Claude Code
 */
final class RestrictedReadSessions {

    private RestrictedReadSessions() {}

    /**
     * {@code table.column}, in the database's own spelling. <b>Letters only, to start</b> (David's third
     * reading, 2026-12-30).
     *
     * <p><b>The letter's name and subjects are listed</b> (2026-12-31). Counted on staging, which keeps
     * production's letter text as of the last refresh, over 23,962 letters: none holds an email address, a
     * phone number, a link, or a password or code followed by a value. 1,505 names and subjects contain the
     * word "password", as the name of what the letter is about.
     *
     * <p><b>The bodies are listed too</b> (Bruno, 2026-12-31): {@code content} and the five language bodies,
     * as {@link #ACCEPTED_CONTACT_DETAILS}. The same count found what David's had (6,519 letters with an
     * email address in {@code en}, 86 different addresses in all, phone numbers too), which he accepted as
     * contact details already sent to participants. It also looked for secrets, and found three things, each
     * decided:
     * <ul>
     * <li>33 letters (2017 to 2024, three centres) where a password word is followed by a literal value.
     * They were passwords of temporary livestream pages that no longer exist; letters have not carried
     * passwords since the front office streams. Nothing they open is left.</li>
     * <li>3 letters with a link carrying {@code key=}: image links to googleusercontent.com, pasted from a
     * document. Not a credential.</li>
     * <li>7 letters with a door or key code followed by digits: one 3-digit key code (2022) and one 4-digit
     * door code repeated in six letters of one centre's yearly event (2024, 2025, 2026). Accepted as already
     * sent to every participant of those events. It is the one value here that may still open something.</li>
     * </ul>
     * The patterns are loose both ways; a code written in an unusual way is not counted.
     *
     * <p>Not listed either: the push titles and bodies and {@code push_url}. They are empty on staging, so
     * nothing could be counted.
     *
     * <p>Never to be listed: {@code document_condition} (a DQL condition over bookings; one names a booking
     * reference) and {@code account_id} (the mail account, whose table holds credentials).
     */
    static final String[] COLUMNS = {
        // letter: its keys and its switches. Nothing here is text.
        "letter.id", "letter.type_id", "letter.event_id", "letter.organization_id", "letter.site_id",
        "letter.event_type_id",
        "letter.active", "letter.automation_enabled", "letter.on_hold", "letter.applicable_to_in_person",
        "letter.applicable_to_online", "letter.suppresses_sending", "letter.kbs3",
        "letter.trigger_regenerate_mails",
        // letter: what it is called and its subject lines. Text, counted clean (see above).
        "letter.name", "letter.subject", "letter.subject_en", "letter.subject_de", "letter.subject_fr",
        "letter.subject_es", "letter.subject_pt",
        // letter: its bodies. Accepted contact details, see below.
        "letter.content", "letter.en", "letter.de", "letter.fr", "letter.es", "letter.pt",
    };

    /**
     * Columns of {@link #COLUMNS} whose classification says personal data {@code yes}, listed all the same
     * because what they hold is contact details the organisation already sends out. Each with who accepted
     * it and what was counted.
     */
    static final String[] ACCEPTED_CONTACT_DETAILS = {
        // The letter bodies. Accepted by David (third reading, 2026-12-30: contact details already sent to
        // participants) and listed by Bruno (2026-12-31) after the count for secrets above. Letters with an
        // email address, on staging: en 6,519, fr 4,750, es 1,848, de 1,812, pt 1,796, content 248.
        "letter.content", "letter.en", "letter.de", "letter.fr", "letter.es", "letter.pt",
    };

    /**
     * The bus addresses a restricted-read session may call. Everything else is refused at the entry, declared
     * or not, whatever {@link BusCallEntryPolicy#ENFORCING} says for other callers.
     *
     * <p>Two reads and the two calls a session needs to end and to be checked. <b>Not
     * {@code executeQueryPush}</b>: the command-line tool needs one-shot and batch reads, and a path fewer is
     * a path fewer to prove. Not {@code getUserDetails}: it answers the approver's own email address.
     */
    static final Set<String> ADDRESSES = Set.of(
        "service/query/executeQuery",
        "service/query/executeQueryBatch",
        "service/authn/logout",
        "service/authn/verifyAuthenticated"
    );

    /** Whether the caller on this thread is a restricted-read session. */
    static boolean isRestrictedReadCaller() {
        return callerPrincipal() != null;
    }

    private static ModalityUserPrincipal callerPrincipal() {
        Object state = ThreadLocalStateHolder.getThreadLocalState();
        return StateAccessor.getUserId(state) instanceof ModalityUserPrincipal principal && principal.isRestrictedRead()
            ? principal : null;
    }

    static boolean mayCall(String targetAddress) {
        return targetAddress != null && ADDRESSES.contains(targetAddress);
    }

    /**
     * Declares the three lists. After {@link ClientReadFunctions#declare()}, whose list this reuses: every
     * function on it reads nothing but its arguments, which is the property this caller needs of all of them.
     */
    static void declare() {
        for (String column : COLUMNS) {
            int dot = column.indexOf('.');
            String table = column.substring(0, dot);
            ClientReadDenyList.allowRestrictedTable(table);
            ClientReadDenyList.allowRestrictedColumn(table, column.substring(dot + 1));
        }
        ClientReadDenyList.allowRestrictedFunctions(ClientReadFunctions.ALLOWED);
        ClientReadDenyList.registerRestrictedCallerTest(RestrictedReadSessions::isRestrictedReadCaller);
        // person=..,account=..,deviceLogin=true,restrictedRead=true: the approver and nothing else.
        ClientReadDenyList.registerRestrictedCallerLabel(() -> String.valueOf((Object) callerPrincipal()));
        // The entry policy is installed before this runs and judges a restricted-read caller against
        // ADDRESSES unconditionally, so the prerequisite is that it IS the registered checker.
        ClientReadDenyList.registerRestrictedReadPrerequisite(ClientReadDenyList.PREREQUISITE_ENDPOINT_LIST,
            BusCallEntryPolicy::isInstalled);
        // The bridge: live channels never pass the entry policy, so the connection itself is confined to
        // bus calls. Judged on the userId the connection's last message proved.
        SessionAccessor.registerBridgeRestrictedUserTest(userId ->
            userId instanceof ModalityUserPrincipal principal && principal.isRestrictedRead());
        ClientReadDenyList.registerRestrictedReadPrerequisite(ClientReadDenyList.PREREQUISITE_BRIDGE,
            SessionAccessor::hasBridgeRestrictedUserTest);
        // The other prerequisite, the database role, is verified against the list just declared - now, when
        // the connection is already configured, or by the data source initializer when it is not yet.
        // Never allowed to end the boot job that called this: a check that cannot even start is a role that
        // is not verified, and the declarations after this one still have to be made.
        try {
            RestrictedReadRoleCheck.verifyWhenBothKnown(DataSourceModelService.getDefaultDataSourceId());
        } catch (RuntimeException e) {
            ClientReadDenyList.registerRestrictedReadPrerequisite(ClientReadDenyList.PREREQUISITE_DATABASE_ROLE,
                () -> false);
        }
        // (That the identity token is required is asked by the device gateway at approval: this module
        // does not read the token policy.)
    }
}
