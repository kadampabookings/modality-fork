package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ClientReadDenyList;

/**
 * Tables no KBS3 client reads, closed so that none ever starts to by accident.
 *
 * <h3>A third reason to deny a table, beside the two {@link ClientReadSecrets} carries</h3>
 *
 * <p>That file is for secrets — "reading one is a way in, not merely a leak" — and it says plainly that it
 * is not the place for ordinary personal data, which needs a read-authorisation model rather than a list.
 * Neither test fits these. They are KBS2-only and deprecated classes: configuration, telemetry and dead
 * experiments that the KBS3 clients have no use for and never ask about. The reason to refuse them is
 * surface, not secrecy, and the honest way to say that is a separate list with its own name.
 *
 * <p><b>TWO of the sixteen have an edge onto a person, not one</b>, and the first draft of this paragraph
 * said one. {@code driver} is {@code person_id} plus three booleans over 45 rows, so reading it discloses
 * which people drive and which of them manage. {@code session_user} is the other:
 * {@code session_user_user_id_fkey REFERENCES person(id)}, and the project's own anonymiser already says
 * what that means — {@code 10-anon-helpers.sql} classifies it {@code truncated} with the reason
 * "session telemetry; user_id links login sessions to persons". Beside it {@code session_agent} holds
 * user-agent fingerprints. So what the five {@code session_*} tables carry, where anything still writes
 * them, is per-person login-session history: person, device string, when. That is a better reason to
 * close them than "deprecated", and the deny was nearly shipped under the weaker one.
 *
 * <p><b>Staging row counts are evidence for eleven of these tables and for none of the five.</b> The
 * anonymiser truncates every {@code session_*} table on each refresh, so their staging counts (four at
 * zero, {@code session_user} at one) say nothing whatever about production — the same trap as reading an
 * empty {@code mail} table as a quiet mailer. Of the eleven it leaves alone, three hold no rows
 * ({@code package_item}, {@code tag}, {@code tagged}) and eight do: {@code metrics} 82,746,
 * {@code lt_test_event} 10,209, {@code option_condition} 6,006, {@code driver} 45,
 * {@code accounting_account_type} 7, {@code cart_message_condition} 7, {@code cart_message} 4,
 * {@code lt_test_set} 2.
 *
 * <p>Still not urgent, and worth saying so rather than dressing it up: nothing here is a credential, and
 * this closes an attack surface rather than a disclosure anybody has seen happening. <b>What it does not
 * close is the other half of {@code session_user}</b> — no erasure routine reaches it.
 * {@code scripts/gdpr-erasure/manifest.tsv} has no row for any {@code session_*} table, and
 * {@code anonymise_person} does not touch them, so a person's login-session history survives their
 * anonymisation. Refusing a client to read it is not the same as erasing it, and that question is
 * David's: it is raised, not answered here.
 *
 * <h3>Why {@code denyTable} and not {@link NoPrincipalReadPolicy#CLOSED_ROOTS}</h3>
 *
 * <p>Because the two answer different questions, and the one that comes to mind answers the wrong one.
 * {@code CLOSED_ROOTS} refuses a caller with NO PRINCIPAL — anonymous, or signed out — and does nothing
 * whatsoever to a signed-in member. Every class here is declared {@code none} in
 * {@code domain-class-visibility.tsv}, which means no client at all, and the client query endpoint is
 * allow-by-default: a member with an account can read any of them in full today. A {@code CLOSED_ROOTS}
 * entry would close the smaller half of the door and leave the larger one open.
 *
 * <p>The asymmetry between the two is deliberate on both sides and is worth carrying rather than
 * rediscovering. {@code CLOSED_ROOTS} keys on the ROOT ENTITY precisely so that an anonymous pay-cart query
 * joining {@code person} still works; {@code ClientReadDenyList} keys on the TABLE precisely so that a
 * secret cannot be reached through a join from somewhere innocent. So a table deny refuses a query rooted
 * anywhere, which is what makes it the right instrument here and what makes the next section necessary.
 *
 * <h3>How these sixteen were chosen, and the eleven that are NOT here</h3>
 *
 * <p>The candidate set was the 27 classes declared {@code none} whose note says KBS2-only or deprecated.
 * Three filters were applied to it, and the first one is the only one the domain model could supply.
 *
 * <p><b>Six were dropped as FK-reachable.</b> Selecting a bare foreign key loads the target's default
 * fields, so a table deny on the target refuses a query rooted somewhere legitimate.
 * {@code scripts/read-scope-visibility-join.py} computes this from the domain model and
 * {@code docs/security/read-scope-visibility-join.md} prints it: {@code AccountingAccount}
 * (ItemFamily.account), {@code Activity} (Document.activity), {@code BookingFormLayout}
 * (Event.bookingFormLayout), {@code Image} (Buddha/Event/Teacher.image), {@code Package} (Rate.package),
 * {@code Sector} (ItemFamily.sector). {@code Document.activity} and {@code Event.image} are live paths;
 * denying those two would break pages. They need their foreign keys dealt with first, not a deny.
 *
 * <p><b>Four more were dropped because something still READS them</b>, which no amount of foreign-key
 * analysis can see. Each of the four is declared {@code none} — "nothing in KBS3 reads it" — and each of
 * those four declarations is simply false. They are listed here, and corrected in the declaration, because
 * the lesson generalises past this change: <b>the model says who POINTS at a class; only the clients say
 * who ASKS for one.</b>
 *
 * <ul>
 *   <li><b>{@code BookablePeriod}</b> — the React back office names it in a subquery.
 *       {@code backoffice/src/features/scheduled-item-generation/constants/generation-queries.ts} builds
 *       {@code !exists(select BookablePeriod where startScheduledItem=si or endScheduledItem=si)} into the
 *       query that finds removable venue days. No class holds a foreign key TO it, so the FK analysis
 *       calls it clean; it is read all the same.</li>
 *   <li><b>{@code DateInfo}</b> — named by ten ACTIVE rows of the {@code filter} table on staging, all on a
 *       {@code Document} root ("Not on Empowerment but on later sessions" and its siblings). Those
 *       {@code whereClause} values are DQL stored in the DATABASE, and
 *       {@code backoffice/src/features/registration/hooks/use-booking-filters.ts} selects them
 *       ({@code select name, whereClause, ord from Filter}) and runs them. <b>A grep of the source could
 *       not have found this.</b> Stored DQL is a reader like any other, and {@code filter} and
 *       {@code bracket_pattern} are where this system keeps it.</li>
 *   <li><b>{@code AuthorizationAssignment}</b> and <b>{@code AuthorizationManagement}</b> — the legacy
 *       back office's profile panel reads both.
 *       {@code ModalityClientProfilePanel} builds {@code {class: 'AuthorizationAssignment', columns: [{
 *       expression: 'role.name'}, {expression: 'management.manager.fullName'}]}} to show a user which
 *       roles they hold and who granted them; {@code management.manager.fullName} reaches
 *       {@code authorization_management} through the join. That plugin is a {@code <plugin-module>} of
 *       {@code kbs-backoffice-application} and a dependency of {@code kbs-backoffice-application-gwt},
 *       which the deploy workflows still build on request — so it is deployable client code, not a
 *       leftover in the source tree.</li>
 * </ul>
 *
 * <p>Checked for the rest, and found nothing: every class name word-matched across
 * {@code modality-fork}, {@code kbs3} and {@code kbs3-react} (the generated entity mirrors excluded, since
 * naming a class is not reading it), and then every column in the schema that holds DQL as data —
 * {@code filter}'s six clause columns, {@code bracket_pattern}'s pattern, replacement and condition,
 * {@code letter.document_condition}, {@code letter_type.document_condition} and
 * {@code option.visible_condition}. Zero rows on staging name any of the sixteen. The first pass had
 * checked two of those ten columns, which was enough to find {@code DateInfo} and not enough to be a
 * search; the review that extended it is why this sentence can say "ten". The {@code Tag} hits are
 * all Lucide icons and JSX tag variables; {@code Tagged} is three English comments.
 *
 * <p><b>And then one of those seventeen had to come off, because the rule bit twice.</b>
 * {@code authorization_scope} has no reader and holds no rows, and it was on this list until the profile
 * panel was found. Promoting {@code AuthorizationAssignment} from {@code none} to {@code bo} is what
 * changed it: the FK filter ignores an inbound foreign key held by a class that is ITSELF closed to
 * clients — correctly, since nothing can root a query there — so {@code AuthorizationAssignment.scope}
 * did not count while its holder was closed, and counts now that its holder is read. <b>Re-run the
 * reachability analysis after moving anything out of the closed set, not only before.</b> The deny bought
 * nothing here (zero rows) and the risk was the whole of the trade, so it came off rather than being
 * argued for.
 *
 * <h3>All five are POSTPONED, not abandoned — decided 2026-12-04</h3>
 *
 * <p>Every reader that saved those four is itself deprecated: the GWT profile panel, the scheduled-item
 * generation subquery, the stored {@code filter} rows. <b>The intent is still to deny all five</b>; what
 * stands in the way is KBS3 code that should not exist, and the order was chosen deliberately — remove
 * the readers first, then deny. Denying ahead of the cleanup would break a working screen to close a
 * table nobody is attacking, which is the trade this whole list refuses to make.
 *
 * <p>So this is a list that is expected to GROW back to twenty-one, and each of the five has a named
 * precondition rather than a date:
 *
 * <ul>
 *   <li>{@code bookable_period} — when scheduled-item generation stops naming it in its
 *       {@code !exists} chain;</li>
 *   <li>{@code date_info} — when the ten {@code filter} rows that name it are retired. A DATA change,
 *       not a code one, which is why it is the one most easily forgotten;</li>
 *   <li>{@code authorization_assignment} and {@code authorization_management} — when the profile panel
 *       goes, or stops showing role grants;</li>
 *   <li>{@code authorization_scope} — <b>automatically, with the pair above.</b> Its only obstacle is
 *       that {@code AuthorizationAssignment} is currently read; put that back to {@code none} and the
 *       reachability analysis makes this one clean again with nothing else to do.</li>
 * </ul>
 *
 * <p>The instrument that will say when: {@code docs/security/read-scope-visibility-join.md} moves a root
 * from <i>FK-reachable</i> to <i>clean</i> the moment its last live reader is gone, so the report
 * nominates each of these for itself rather than waiting to be remembered.
 *
 * <h3>What this does not bind</h3>
 *
 * <p><b>Not writes</b> — {@code ClientWriteDenyList} is a separate list, so a client that INSERTS into one
 * of these tables is unaffected. That matters for exactly one candidate that is not here:
 * {@code Error} is declared {@code none} because no client reads it, but the front office writes it.
 * It is left out anyway, because its note is neither KBS2 nor deprecated and this change is scoped to what
 * was asked for.
 *
 * <p><b>Not the server</b> — the list is consulted by the client query guard only, which is why
 * {@code magic_link} can be denied whole while every sign-in reads it.
 *
 * <p><b>Not KBS2</b> — KBS2 runs its own server and its own bus, and nothing here can refuse anything
 * there. Several of these tables exist precisely because KBS2 uses them, and it goes on using them. That is
 * also why removing them from the KBS3 domain model (the next step) is a separate and larger question:
 * {@code DomainModelSnapshot.json} is generated from KBS2's {@code system.script}.
 *
 * <h3>How this is proven</h3>
 *
 * <p>Every declaration here gets a live probe in {@code ClientReadDenyProbes}, asked over a real bus by a
 * real signed-in client, and {@code ClientReadDenyProbeCheck} reads THIS FILE'S SOURCE to fail when a
 * declaration has no probe or a probe no declaration. A table deny is refused inside the compiler, at the
 * {@code FROM}, before a single column is looked at — so the probe is {@code select count(1) as n from X}
 * and an ANSWER of zero is a violation rather than a weaker pass: zero is what a deny that has stopped
 * working looks like on a table that happens to be empty, and thirteen of these are empty.
 *
 * <p>The sweep is the other instrument: a root that goes from a count to
 * {@code refused:client_read_denied} is what {@code kbs sweep} reports as movement, and sixteen of them
 * moving at once on staging is what this change should look like.
 *
 * @author Claude Code
 */
final class ClientReadUnusedTables {

    private ClientReadUnusedTables() {}

    static void declare() {
        // ── KBS2-only configuration ──────────────────────────────────────────────────────────────────
        // Tables KBS2's own screens read and KBS3 has no equivalent for. They stay populated because KBS2
        // keeps writing them; nothing on this side has ever asked for one.
        ClientReadDenyList.denyTable("accounting_account_type");
        ClientReadDenyList.denyTable("cart_message");
        ClientReadDenyList.denyTable("cart_message_condition");
        ClientReadDenyList.denyTable("option_condition");
        ClientReadDenyList.denyTable("package_item");
        // driver — one of the two tables here with an edge onto a person: person_id plus three booleans,
        // 45 rows on staging. Reading it says which people drive and which of them manage. The other is
        // session_user, below.
        ClientReadDenyList.denyTable("driver");
        // ── Deprecated KBS3 authorisation: none of the three is here ─────────────────────────────────
        // authorization_assignment and authorization_management are read by the legacy profile panel.
        // authorization_scope is not, and was on this list until the panel was found — then came off,
        // because promoting AuthorizationAssignment to `bo` is what made AuthorizationAssignment.scope
        // a LIVE inbound foreign key. It holds no rows, so the deny bought nothing and the risk was the
        // whole of the trade. See "the rule that bit twice" in the class javadoc.
        // ── Deprecated KBS3 session bookkeeping, and NOT merely bookkeeping ──────────────────────────
        // Five tables from a session model no KBS3 code reads or writes. "Dead" is not "about nobody":
        // session_user.user_id is a foreign key to person(id) and session_agent holds user-agent
        // strings, so between them they are per-person login-session history. Their staging counts are
        // ZERO EVIDENCE either way -- the anonymiser truncates all five on every refresh.
        ClientReadDenyList.denyTable("session_agent");
        ClientReadDenyList.denyTable("session_application");
        ClientReadDenyList.denyTable("session_connection");
        ClientReadDenyList.denyTable("session_process");
        ClientReadDenyList.denyTable("session_user");
        // ── Deprecated KBS3 tagging, never finished ─────────────────────────────────────────────────
        ClientReadDenyList.denyTable("tag");
        ClientReadDenyList.denyTable("tagged");
        // ── KBSX: a KBS3 experiment, not KBS2 ───────────────────────────────────────────────────────
        // lt_test_event is the largest table here after metrics (10,209 rows) and is load-test residue.
        ClientReadDenyList.denyTable("lt_test_event");
        ClientReadDenyList.denyTable("lt_test_set");
        // ── Deprecated telemetry ────────────────────────────────────────────────────────────────────
        // 82,746 rows, the biggest table on this list. No client source names the class, and the one
        // screen that would want it — the back office's /monitor page — reads the server's own monitoring
        // addresses rather than this table.
        ClientReadDenyList.denyTable("metrics");
        Console.log("🛡 Client queries may not read the 16 tables no KBS3 client uses"
                    + " (KBS2-only, deprecated and KBSX); 5 candidates were left readable — 4 because"
                    + " something still reads them, 1 because something points at it — see"
                    + " ClientReadUnusedTables");
    }
}
