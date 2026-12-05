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
 * <h3>ALL twenty-one are now unnameable as well as denied — and the list still stands</h3>
 *
 * <p>On 2026-12-05 the domain model stopped carrying the classes for nineteen of these twenty-one;
 * {@code driver} followed the same day, and {@code accounting_account_type} last of all. The generator that writes {@code DomainModelSnapshot.json} now
 * drops every class KBS2 marks deprecated that no live class can still reach by a foreign key, and the
 * snapshot is what the server compiles DQL against — so a client cannot name those tables at all, which
 * is strictly stronger than being refused when it does.
 *
 * <p>{@code driver} came last and by a different route. Nothing about it was reachable or needed; KBS2
 * had simply never marked the class deprecated, so the walk never considered it. Setting that one flag in
 * KBS2's own metadata was the entire change — inside KBS2 the flag does nothing but strike the row
 * through in its Development tree.
 *
 * <p>{@code accounting_account_type} was the last, and the only one no flag of its own could reach. It
 * sat two hops out: {@code ItemFamily.account} points at {@code AccountingAccount}, which points at this,
 * and the walk is transitive. Cutting {@code ItemFamily.account} was the only thing that removed it, and
 * it removed {@code AccountingAccount} too. That cut was not safe until the same day: a dropped class used
 * to leave the field pointing at it behind, with a null foreign class, and the SQL compiler then emitted
 * the field's own name as the column — {@code t1.account} for a table whose column is {@code account_id},
 * compiling here and refused by Postgres. The generator now drops those field rows with the class.
 *
 * <p><b>Nothing was removed from this file, and that is deliberate.</b> Absence is not enforcement. KBS2's
 * {@code system.script} still holds every one of those {@code CLASS} rows — it has to, KBS2 uses some of
 * them — so a future regeneration, or somebody clearing a {@code deprecated} flag, puts a class back. On
 * that day this list is the thing between a client and the table while somebody notices. What notices is
 * {@code ModelReachabilityCheck}, which holds the retirement list in {@code ClientReadDenyProbes} against
 * the loaded model on every CI run and fails if a retired name becomes nameable again, or stops being
 * denied here.
 *
 * <p>The consequence for measurement is that all twenty-one deny probes were retired, not left green:
 * {@code REFUSED_FOR_EVERY_CALLER} only holds on {@code CLIENT_READ_DENIED}, and a statement that no
 * longer compiles is refused by the parser instead — which reads as "nothing was proven", not as a pass.
 *
 * <p><b>THREE of the twenty-one have an edge onto a person, and this count has now been wrong twice.</b>
 * The first draft of this paragraph said one; the second said two; the five tables added on 2026-12-05
 * brought a third, and it is the sharpest of them. {@code driver} is {@code person_id} plus three booleans
 * over 45 rows, so reading it discloses which people drive and which of them manage — and it was the last
 * of the three a client could still name, which is why it was the one worth a trip through KBS2. {@code session_user}
 * is the second: {@code session_user_user_id_fkey REFERENCES person(id)}, and the project's own anonymiser
 * already says what that means — {@code 10-anon-helpers.sql} classifies it {@code truncated} with the
 * reason "session telemetry; user_id links login sessions to persons". Beside it {@code session_agent}
 * holds user-agent fingerprints. So what the five {@code session_*} tables carry, where anything still
 * writes them, is per-person login-session history: person, device string, when. That is a better reason
 * to close them than "deprecated", and the deny was nearly shipped under the weaker one.
 *
 * <p><b>{@code authorization_management} is the third, and nothing in its name says so.</b> It is TWO
 * {@code NOT NULL} foreign keys to {@code person} — {@code manager_id} and {@code user_id} — over nine
 * rows: which named person administers which named person's authorisations. Beside it
 * {@code authorization_assignment}'s nineteen rows say which role each of those managed people holds, and
 * join back through {@code management_id} to who granted it. The anonymiser classifies both
 * {@code not-pii}, "ids only", which is true of the columns and misleading about the join — one hop
 * away is a person's name. <b>Denying this pair is what closes the question raised on 2026-12-04</b> and
 * left open since: while they were declared {@code bo} so the legacy profile panel could read them, any
 * back-office client at all could read every role grant in the system and who made it.
 *
 * <p><b>Staging row counts are evidence for sixteen of these tables and for none of the five
 * {@code session_*} ones.</b> The anonymiser truncates every {@code session_*} table on each refresh, so
 * their staging counts (four at zero, {@code session_user} at one) say nothing whatever about production —
 * the same trap as reading an empty {@code mail} table as a quiet mailer. Of the sixteen it leaves alone
 * (all classified {@code not-pii} whole-table, hence untouched), five hold no rows
 * ({@code package_item}, {@code tag}, {@code tagged}, {@code bookable_period},
 * {@code authorization_scope}) and eleven do: {@code metrics} 82,746, {@code lt_test_event} 10,209,
 * {@code option_condition} 6,006, {@code date_info} 918, {@code driver} 45,
 * {@code authorization_assignment} 19, {@code authorization_management} 9,
 * {@code accounting_account_type} 7, {@code cart_message_condition} 7, {@code cart_message} 4,
 * {@code lt_test_set} 2. Counted 2026-12-05, against the 2026-12-02 refresh.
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
 * <h3>How these twenty-one were chosen, and the six that are NOT here</h3>
 *
 * <p>The candidate set was the 27 classes declared {@code none} whose note says KBS2-only or deprecated.
 * Three filters were applied to it, and the first one is the only one the domain model could supply.
 * Twenty-one of the 27 are here; the six that are not are the FK-reachable ones immediately below. The
 * other filter — four classes a client still READ — held five of these back for a day and is kept, in the
 * past tense, two paragraphs down, because what it found is the part worth carrying.
 *
 * <p><b>Six were dropped as FK-reachable, and FIVE OF THE SIX HAVE SINCE GONE ENTIRELY.</b> Selecting a
 * bare foreign key loads the target's default fields, so a table deny on the target refuses a query rooted
 * somewhere legitimate. {@code scripts/read-scope-visibility-join.py} computes this from the domain model
 * and {@code docs/security/read-scope-visibility-join.md} prints it. The six were
 * {@code AccountingAccount} (ItemFamily.account), {@code Activity} (Document.activity),
 * {@code BookingFormLayout} (Event.bookingFormLayout), {@code Image} (Buddha/Event/Teacher.image),
 * {@code Package} (Rate.package), {@code Sector} (ItemFamily.sector).
 *
 * <p>This paragraph ended "they need their foreign keys dealt with first, not a deny", and on 2026-12-05
 * that is what happened to five of them: the five foreign keys were marked deprecated in KBS2, the walk
 * stopped reaching the classes, and the classes left the model — taking {@code AccountingAccountType} with
 * {@code AccountingAccount}. Removal beats a deny, so none of the five is or needs to be on this list.
 *
 * <p><b>{@code Image} went too, and it is the one worth reading twice</b>, because every judgement made
 * about it in a day was wrong before the last one. Its row said {@code none — KBS2 only - not used by
 * KBS3}; the signed-in front office did ask for it ({@code event.(...,image.url,...)} in map-order.ts),
 * so the row was corrected to {@code fo} and the class kept — three live fields pointed at it, so no FK
 * cut would have moved it, and a deny would have broken the orders page.
 *
 * <p>Then the fetch turned out to go nowhere. {@code map-order.ts} mapped the value to a field no
 * component read; the order card builds its cover from the CDN, keyed on the event id. The Java the port
 * copied from did the same — {@code OrderCard}'s select named {@code image.url} and the file never
 * mentioned it again — and the two Java readers that DID draw it live in the GWT front office, which has
 * left the build. So the honest answer was neither {@code none} nor {@code fo}: nothing should have been
 * loading it. The fetches are deleted, the three foreign keys deprecated, and the class is out of the
 * model, so its row is gone with it. <b>"Who reads it" is two questions — who asks the server for it, and
 * who does anything with the answer.</b> The declaration can only ever record the first.
 *
 * <p><b>Four more were held back, for a day, because something still READ them</b> — which no amount of
 * foreign-key analysis can see. Each of the four was declared {@code none} — "nothing in KBS3 reads it" —
 * and each of those four declarations was simply false. <b>All four readers have since been removed, and
 * the four tables are on the list below as of 2026-12-05</b>; what follows is kept in the past tense
 * because the lesson generalises past this change: <b>the model says who POINTS at a class; only the
 * clients say who ASKS for one.</b> Each entry ends with how its reader went.
 *
 * <ul>
 *   <li><b>{@code BookablePeriod}</b> — the React back office named it in a subquery.
 *       {@code backoffice/src/features/scheduled-item-generation/constants/generation-queries.ts} builds
 *       {@code !exists(select BookablePeriod where startScheduledItem=si or endScheduledItem=si)} went into
 *       the query that finds removable venue days. No class holds a foreign key TO it, so the FK analysis
 *       called it clean; it was read all the same. <b>The clause was deleted on 2026-12-05</b> — a deny
 *       refuses a statement that merely MENTIONS the table, subquery included, so leaving it would have
 *       refused the whole removal query rather than that one {@code !exists}.</li>
 *   <li><b>{@code DateInfo}</b> — named by ten ACTIVE rows of the {@code filter} table, all on a
 *       {@code Document} root ("Not on Empowerment but on later sessions" and its siblings). Those
 *       {@code whereClause} values are DQL stored in the DATABASE, and
 *       {@code backoffice/src/features/registration/hooks/use-booking-filters.ts} selects them
 *       ({@code select name, whereClause, ord from Filter}) and runs them. <b>A grep of the source could
 *       not have found this.</b> Stored DQL is a reader like any other, and {@code filter} and
 *       {@code bracket_pattern} are where this system keeps it. <b>David deleted those rows from both
 *       databases on 2026-12-05</b>; re-checked on staging the same day, over all ten DQL-as-data columns,
 *       for all five class names: zero rows, active or not. <b>A back-office user can write a new one at
 *       any time</b>, and it would be refused — which is the standing cost of denying a class the
 *       {@code filter} table can still name.</li>
 *   <li><b>{@code AuthorizationAssignment}</b> and <b>{@code AuthorizationManagement}</b> — the legacy
 *       back office's profile panel read both.
 *       {@code ModalityClientProfilePanel} built {@code {class: 'AuthorizationAssignment', columns: [{
 *       expression: 'role.name'}, {expression: 'management.manager.fullName'}]}} to show a user which
 *       roles they hold and who granted them; {@code management.manager.fullName} reached
 *       {@code authorization_management} through the join. That plugin is a {@code <plugin-module>} of
 *       {@code kbs-backoffice-application} and a dependency of {@code kbs-backoffice-application-gwt},
 *       which the deploy workflows still build on request — so it was deployable client code, not a
 *       leftover in the source tree. <b>David removed both from the panel on 2026-12-05.</b></li>
 * </ul>
 *
 * <p>Checked for the rest, and found nothing: every class name word-matched across
 * {@code modality-fork}, {@code kbs3} and {@code kbs3-react} (the generated entity mirrors excluded, since
 * naming a class is not reading it), and then every column in the schema that holds DQL as data —
 * {@code filter}'s six clause columns, {@code bracket_pattern}'s pattern, replacement and condition,
 * {@code letter.document_condition}, {@code letter_type.document_condition} and
 * {@code option.visible_condition}. Zero rows on staging name any of the twenty-one. The first pass had
 * checked two of those ten columns, which was enough to find {@code DateInfo} and not enough to be a
 * search; the review that extended it is why this sentence can say "ten". The {@code Tag} hits are
 * all Lucide icons and JSX tag variables; {@code Tagged} is three English comments.
 *
 * <p><b>One named exception survives the 2026-12-05 sweep, and it is deliberate.</b>
 * {@code modality-booking-frontoffice-bookingpage} still names {@code BookablePeriod} as a Java TYPE in
 * five classes — properties and setters, no statement anywhere that selects it, and nothing outside that
 * module calls them. It is the legacy JavaFX front-office booking page, reached only from the
 * {@code kbs-frontoffice-bookingform-*} plugins; the GWT front office was removed from the {@code kbs3}
 * build, and no back-office executable pulls any of those plugins in (checked, not assumed). David ruled
 * it out of scope on 2026-12-05. The cost, named rather than left to be found: a developer running
 * {@code kbs-frontoffice-application-openjfx} against a deployed server would be refused if anything ever
 * made that dead plumbing ask.
 *
 * <p><b>And then one of those seventeen had to come off, because the rule bit twice — and it came back the
 * next day for the same reason.</b> {@code authorization_scope} has no reader and holds no rows, and it was
 * on this list until the profile panel was found. Promoting {@code AuthorizationAssignment} from
 * {@code none} to {@code bo} is what changed it: the FK filter ignores an inbound foreign key held by a
 * class that is ITSELF closed to clients — correctly, since nothing can root a query there — so
 * {@code AuthorizationAssignment.scope} did not count while its holder was closed, and counted the moment
 * its holder became readable. <b>Re-run the reachability analysis after moving anything out of the closed
 * set, not only before.</b> The deny bought nothing there (zero rows) and the risk was the whole of the
 * trade, so it came off rather than being argued for. Putting {@code AuthorizationAssignment} back to
 * {@code none} on 2026-12-05 made it clean again with nothing else to do, exactly as predicted — which is
 * the one part of that prediction that counts as evidence, because it was written down before it happened.
 *
 * <h3>All five arrived, 2026-12-05 — the postponement held for one day</h3>
 *
 * <p>Every reader that saved those four was itself deprecated: the GWT profile panel, the scheduled-item
 * generation subquery, the stored {@code filter} rows. The order was chosen deliberately — remove the
 * readers first, then deny — because denying ahead of the cleanup would break a working screen to close a
 * table nobody is attacking, which is the trade this whole list refuses to make. The readers went on
 * 2026-12-05, so the list grew from sixteen to twenty-one the same day, and each of the five met the named
 * precondition it had been given rather than a date:
 *
 * <ul>
 *   <li>{@code bookable_period} — scheduled-item generation stopped naming it in its {@code !exists}
 *       chain (kbs3-react {@code e3f730a7c});</li>
 *   <li>{@code date_info} — the ten {@code filter} rows that named it were deleted from both databases.
 *       A DATA change, not a code one, which is why it was the one most easily forgotten;</li>
 *   <li>{@code authorization_assignment} and {@code authorization_management} — the profile panel stopped
 *       showing role grants;</li>
 *   <li>{@code authorization_scope} — <b>automatically, with the pair above</b>, as its entry said it
 *       would.</li>
 * </ul>
 *
 * <p><b>What this still does not close:</b> the three authorisation tables and {@code date_info} remain in
 * the domain model and in the database. A deny refuses CLIENTS; it removes nothing. Dropping them is a
 * later step, and a larger question, for the reason the "Not KBS2" paragraph below gives.
 *
 * <p>The instrument that said when: {@code docs/security/read-scope-visibility-join.md} moves a root
 * from <i>FK-reachable</i> to <i>clean</i> the moment its last live reader is gone, so the report
 * nominated each of these for itself rather than waiting to be remembered. It is still the instrument for
 * the six below that remain outside.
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
 * working looks like on a table that happens to be empty, and NINE of the twenty-one read zero on staging:
 * five that genuinely hold no rows, four {@code session_*} the anonymiser truncates to none. (An earlier
 * draft of this sentence said thirteen, which was never a count of anything — recounted 2026-12-05.)
 *
 * <p>The sweep is the other instrument: a root that goes from a count to
 * {@code refused:client_read_denied} is what {@code kbs sweep} reports as movement. Sixteen moved at once
 * on staging on 2026-12-04; the five below should be the same shape of movement, and the two that answer a
 * non-zero count today — {@code date_info} 918 and {@code authorization_assignment} 19 — are the two whose
 * refusal the sweep can tell apart from an empty table without the probe's help.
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
        // date_info — 918 rows, the largest of the five added on 2026-12-05 and the only one whose reader
        // was DATA rather than code: ten active `filter` rows stored DQL naming it, which the registration
        // bookings screen selects and runs. Those rows were deleted from both databases first.
        ClientReadDenyList.denyTable("date_info");
        ClientReadDenyList.denyTable("option_condition");
        ClientReadDenyList.denyTable("package_item");
        // driver — one of the THREE tables here with an edge onto a person: person_id plus three
        // booleans, 45 rows on staging. Reading it says which people drive and which of them manage. The
        // others are authorization_management and session_user, both below.
        ClientReadDenyList.denyTable("driver");
        // ── Deprecated KBS3 authorisation: all three, since 2026-12-05 ───────────────────────────────
        // Held back for one day while the legacy profile panel still read the first two. The panel stopped
        // on 2026-12-05 and all three went on together, which is how authorization_scope was always going
        // to arrive: its only obstacle was that AuthorizationAssignment.scope became a LIVE inbound
        // foreign key the moment its holder was declared readable. See "the rule bit twice" in the javadoc.
        //
        // THE PAIR IS NOT ids-only, whatever the anonymiser's reason column says. authorization_management
        // is manager_id and user_id, both NOT NULL foreign keys to person: nine rows naming which person
        // administers which person's authorisations, and authorization_assignment's nineteen say which
        // role each holds. While these were readable, any back-office client could read every role grant
        // in the system and who made it. That is the open question of 2026-12-04, closed here.
        ClientReadDenyList.denyTable("authorization_assignment");
        ClientReadDenyList.denyTable("authorization_management");
        ClientReadDenyList.denyTable("authorization_scope");
        // ── Deprecated KBS3 booking configuration ────────────────────────────────────────────────────
        // bookable_period holds no rows in production (0 on the 2026-12-02 staging copy, which does NOT
        // truncate it). Nothing holds a foreign key to it, so only the client sources ever said it was
        // read — and one did, in an !exists subquery, which a deny would have refused along with the
        // whole statement around it. That clause went first.
        ClientReadDenyList.denyTable("bookable_period");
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
        Console.log("🛡 Client queries may not read the 21 tables no KBS3 client uses"
                    + " (KBS2-only, deprecated and KBSX). ALL 21 are also beyond NAMING since 2026-12-05"
                    + " — the domain model dropped every one of their classes — so this list is what"
                    + " stands there if one ever comes back, and no client can name one meanwhile."
                    + " See ClientReadUnusedTables");
    }
}
