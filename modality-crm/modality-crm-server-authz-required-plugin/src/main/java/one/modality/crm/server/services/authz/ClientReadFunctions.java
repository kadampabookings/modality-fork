package one.modality.crm.server.services.authz;

import dev.webfx.stack.db.query.ClientReadDenyList;

/**
 * The functions a client's own statement may call. Every other function is refused to a client.
 *
 * <p><b>Why a list of what is allowed.</b> A function is a name the database runs. The row scope, the read tier
 * and the column rules judge classes and columns, and a function that reads a table from inside Postgres names
 * neither, so none of them sees it. {@code interpret_brackets} is that function: given a booking id it returns
 * the booking's names, email and cart link. Until 2026-12-30 a caller with no session could send
 * {@code select interpret_brackets('[email]', 123, 'en') from Event} and be answered, for any booking
 * (docs/security/no-personal-data-accounts-review.md, finding 2). Refusing that one name would leave the next
 * function somebody registers open until somebody thought of it; a list of what is allowed leaves it closed.
 *
 * <p><b>What belongs here:</b> a function that reads nothing but its arguments. Before adding one, read its
 * body in the database: {@code select}, {@code execute} or {@code security definer} in it means no.
 * {@code scripts/checks/client-read-guard} fails when a function is registered that is neither here nor in
 * {@link #REFUSED}, so registering one forces the decision.
 *
 * <p><b>What this does not judge:</b> a call the domain model wrote. {@code Document.plainOptions} and
 * {@code Document.attendedEvents} are fields defined over {@code interpret_brackets}, applied to the row's own
 * id on a row the scope has already limited; they keep working. Inline functions ({@code isSet},
 * {@code searchMatchesDocument}, {@code listItemCount}...) are not listed either: they expand to DQL, and what
 * they expand to is judged like any other.
 *
 * <p>Enforced from the start, with no watch: no client statement calls {@code interpret_brackets} (searched in
 * kbs3-react and the Java clients, 2026-12-30), and the pinned DQL corpus compiles unchanged under the rule.
 *
 * @author Claude Code
 */
final class ClientReadFunctions {

    private ClientReadFunctions() {}

    /** Names as registered with the DQL parser (case-sensitive). Each reads only its arguments. */
    static final String[] ALLOWED = {
        // SQL built-ins, registered by the framework (Function's static block)
        "array", "abs", "CURRENT_DATE", "current_date", "now", "date_trunc", "date_part", "to_char", "lower",
        "char_length", "nullif", "greatest", "least", "coalesce", "jsonb_build_array",
        // aggregates
        "count", "min", "max", "sum", "string_agg",
        // ours (DomainModelSnapshotLoader): abc_names normalises a text, compute_dates formats an array of
        // dates. Neither reads a table.
        "abcNames", "compute_dates",
    };

    /** Registered, and deliberately not callable by a client. Each with the reason. */
    static final String[] REFUSED = {
        // Runs each bracket_pattern.replacement as SQL against document for the id it is given.
        "interpret_brackets",
        // Registered, but the database has no alpha_search function and no statement calls it (2026-12-30):
        // nothing to decide it safe from, so it is not allowed.
        "alphaSearch",
    };

    static void declare() {
        ClientReadDenyList.allowClientFunctions(ALLOWED);
    }
}
