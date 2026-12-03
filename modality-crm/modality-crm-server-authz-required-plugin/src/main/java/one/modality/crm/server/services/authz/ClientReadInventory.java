package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.db.query.ClientQueryGuard;
import dev.webfx.stack.db.query.ClientReadInspectionRegistry;
import dev.webfx.stack.session.state.RestrictedPrincipalRegistry;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * What the clients actually read, recorded so the rule that constrains the rest can be written from evidence
 * rather than from a grep.
 *
 * <p>Step 0 of the read-authorization plan ({@code docs/security/read-authorization-plan.md}), and the twin of
 * {@link ClientWriteInventory}, which it follows closely on purpose: the same caps, the same power-of-ten
 * logging, the same refusal to record a single value. It refuses nothing and changes no behaviour.
 *
 * <h3>Why this comes before the rule, and why a grep was not enough</h3>
 *
 * <p>The plan's inventory was built by grepping the front end: 135 statements over 32 entity types. That is a
 * floor and it knows it. It cannot see a statement composed at runtime, it cannot see the legacy JavaFX clients
 * at all, and it counts call sites rather than traffic — so it says nothing about which shapes are actually sent,
 * which is the only thing an allowlist can be written against.
 *
 * <h3>The judgement this class makes, which the framework deliberately does not</h3>
 *
 * <p>{@link ClientReadInspectionRegistry} reports facts, and reports only what a statement GUARANTEES: the
 * entity, the tables reached, the field paths tied to a value, the functions used as guards. Only this side knows
 * that {@code accountCanAccessPersonOrders} is what an ownership predicate looks like here, so only this side can
 * say whether a read is the plan's <b>shape A</b> — scoped by a predicate whose argument the CLIENT supplies — or
 * something with no scope at all.
 *
 * <p>That distinction is the whole reason for the inventory. A statement already carrying the predicate needs a
 * one-token change in step 2 ({@code $2} becomes {@code callerAccount()}); a statement with no predicate needs an
 * endpoint. Counting which is which is what says how big step 2 really is.
 *
 * <h3>What the construct list is for</h3>
 *
 * <p>{@code uses=[…]} names the expression kinds a statement contains. It answers the question a restricted
 * client dialect has to be designed against — which of the grammar's ~59 term classes clients actually send —
 * and it answers it by OBSERVATION. Reading the front-end source cannot: it misses everything composed at
 * runtime, and it cannot see the Java clients at all, which build statements programmatically rather than as
 * text. A construct nobody anticipated is recorded here rather than refused, which is the one place in this
 * work where an unknown is data instead of a refusal.
 *
 * <h3>What is deliberately not logged</h3>
 *
 * <p>Names, never values. No parameter value, no literal, no target id, no principal identity. A read's literals
 * are where an email address or a surname would be, and the framework masks them before this class is told
 * anything at all. An inventory does not need one of them to say which entities and columns a client reads —
 * and an inventory that held them would be a new store of personal data outside the reach of the erasure path,
 * which is the mistake the plan's own GDPR section exists to prevent.
 *
 * @author Claude Code
 */
final class ClientReadInventory implements ClientReadInspectionRegistry.ReadInspector {

    /**
     * The domain's ownership predicates, as they appear in DQL.
     *
     * <p>Registered as inline functions in {@code DomainModelSnapshotLoader}, and already used by the orders,
     * media and document paths. <b>Their argument is the account id, and the client supplies it</b> — which is
     * the finding the plan turns on: the predicate is right and only its argument is untrustworthy. So a read
     * counted here as scoped is scoped to whichever account the caller named, and step 2 is what makes it mean
     * something. Recorded so the count exists before the change, not as an assurance about today.
     */
    private static final Set<String> OWNERSHIP_FUNCTIONS =
        Set.of("accountcanaccesspersonorders", "accountcanaccesspersonmedias");

    /**
     * How many distinct shapes are worth remembering before concluding that something is generating them rather
     * than someone. The apps have a few hundred read sites between them, so a healthy inventory settles well
     * under this; reaching it is itself the finding.
     */
    private static final int MAX_SHAPES = 1_000;

    /**
     * How many table names a shape names before the rest are counted instead.
     *
     * <p>A read reaches more tables than a write touches — a booking with its person, event, site and items is
     * ordinary — and the whole list on one log line stops being readable long before it stops being true.
     */
    private static final int MAX_TABLES_NAMED = 12;

    /** How many bound fields or guard functions a shape names before the rest are counted instead. */
    private static final int MAX_FIELDS_NAMED = 12;

    /**
     * How many expression kinds a shape names.
     *
     * <p>Higher than the others because this list is the point of the exercise: it is what a restricted client
     * dialect would be defined from, and a truncated one would hide exactly the construct nobody expected.
     *
     * <p><b>Above the whole grammar, on purpose, so it can never truncate.</b> It was 24, on the reasoning that
     * a statement uses a handful — and production then produced one using exactly 24, which is the value at
     * which the next construct would have been replaced by {@code ,+1}: a report that something was dropped
     * without saying what, in the one field where WHAT is the entire question.
     *
     * <p>The other caps bound something a caller can compose without limit: dot paths walk foreign-key cycles,
     * conditions can be added at will. This one does not. The construct list is drawn from a fixed set of term
     * classes — under 60 of them — so a cap below that bounds something the grammar already bounds, and buys
     * nothing for the cost of blinding the census.
     */
    private static final int MAX_CONSTRUCTS_NAMED = 64;

    /** How long one name may be — a dot path can be walked round a foreign-key cycle indefinitely. */
    private static final int MAX_ENTRY_LENGTH = 60;

    /**
     * And the whole key, so that no single log line or map entry can be made unbounded by composing one.
     *
     * <p>Raised from 400 when the construct list joined: the parts are each capped, but four capped lists plus a
     * verdict no longer fit in 400, and a shape truncated mid-list silently merges with its neighbours. Raised
     * again from 800 when the construct cap went to the size of the grammar — the list it has to leave room for
     * grew with it.
     *
     * <p>The construct list is now exempt: it is appended AFTER this limit is applied to everything else, so a
     * long shape loses tables and bound fields rather than the one field the observation exists to collect.
     * That is the opposite of the earlier choice to put {@code uses=} last, which was right when truncation was
     * about log readability and wrong once the list became the point.
     */
    private static final int MAX_SHAPE_LENGTH = 1400;

    /**
     * One entry per distinct shape.
     *
     * <p><b>Capped, because the key is the client's to choose.</b> A shape includes the bound-field list, and a
     * caller free to add conditions can mint distinct shapes at will — which against an uncapped map is unbounded
     * heap and against the log is a line per variation. Both are reachable by anyone who can open a socket, which
     * is precisely the population this inventory exists to describe.
     */
    private final Map<String, AtomicLong> countsByShape = new ConcurrentHashMap<>();

    /** Occurrences of shapes arriving after {@link #MAX_SHAPES} was reached — counted, never named. */
    private final AtomicLong overflowCount = new AtomicLong();

    /**
     * Where a line goes. Injectable for the same reason as the write inventory's: the property worth pinning
     * about this class is how MANY lines it writes, not what they say.
     */
    private final Consumer<String> logger;

    ClientReadInventory() {
        this(Console::log);
    }

    ClientReadInventory(Consumer<String> logger) {
        this.logger = logger;
    }

    /**
     * Only client traffic is inventoried.
     *
     * <p>Server-internal reads are not a finding and are the bulk of the volume — every job, every trigger
     * follow-up, every sign-in reading its own magic link. Including them would make this an inventory of the
     * server, and would put an extra compilation on paths that have nothing to do with this.
     *
     * <p>Read here rather than passed in because this is the one moment it can be: the framework asks before the
     * first async hop, while the caller's state is still on the thread.
     */
    @Override
    public boolean isInspecting() {
        return ThreadLocalStateHolder.isClientOrigin();
    }

    /**
     * The term classes a client statement is expected to be built from — CDQL, the restricted dialect the
     * read-authorization plan's step 2b defines, stated as the set actually observed rather than as a design.
     *
     * <p>Taken from production traffic over two full working days, 2026-09-28 and 2026-09-29, after a deploy
     * reset the shape map so every distinct shape re-logged once. Three of these appear only when the BACK
     * OFFICE is in use — {@code Minus}, {@code Multiply} and {@code Like} — which is why a weekend sample was
     * not enough to write this from, and why a quiet week should not be read as a narrower dialect.
     *
     * <p><b>Two working days were not enough either.</b> {@code NotLike} arrived on 2026-10-06, once, in
     * 2328 logged shapes — {@code operationCode not like 'Route%'} in the back office's operations screen
     * (use-operations.ts), which an administrator opens rarely. The instrument named the term and the entity
     * and allowed the query, which is the whole reason it reports rather than refuses.
     *
     * <p>It was added on that evidence and nothing else was added alongside it. The grammar holds terms this
     * has never seen — {@code Cast}, {@code Divide}, {@code Any}, {@code All}, {@code CteColumnRef} — and
     * admitting them pre-emptively would make the list allow more than the traffic needs, which is the one
     * thing it must not do. The client source was searched for each: the {@code ::} occurrences are CSS and
     * TypeScript, {@code any(} and {@code all(} are JavaScript. When one of them is genuinely sent, this will
     * say so, by name, on the first occurrence.
     *
     * <p><b>This does not refuse anything.</b> A term outside it is logged and allowed, because the cost of
     * the two mistakes is not symmetric: a construct nobody anticipated is a line in a log, while refusing a
     * legitimate screen is an outage — and this list is an observation of five days' traffic, not a proof
     * about a grammar. It earns the right to refuse by going a long time without surprising anyone.
     */
    private static final Set<String> CDQL_CONSTRUCTS = new HashSet<>(Arrays.asList(
        "Alias", "And", "As", "Call", "Constant", "DomainField", "Dot", "Equals", "Exists", "ExpressionArray",
        "GreaterThan", "GreaterThanOrEquals", "IdExpression", "In", "LessThan", "LessThanOrEquals", "Like",
        "Minus", "Multiply", "Not", "NotEquals", "NotLike", "Or", "Ordered", "ParameterReference", "Plus",
        "Select", "SelectExpression", "TernaryExpression", "Union"));

    /** Occurrences of a term class outside {@link #CDQL_CONSTRUCTS}. Occurrences, not shapes. */
    private final AtomicLong unexpectedConstructs = new AtomicLong();

    @Override
    public void onRead(ClientReadInspectionRegistry.ReadShape shape) {
        reportConstructsOutsideCdql(shape);
        record(shapeOf(shape, callerClass()));
    }

    /**
     * Names any term class the dialect did not anticipate.
     *
     * <p>NOT through {@link #record}, for the reason {@link #onObservedCapabilityColumnRead} spells out: that
     * logs at occurrence 1, 10, 100, and a construct arriving a few times a day would be visible twice and
     * then silent for a week. Here the silence would be read as "the dialect is settled", which is the exact
     * sentence that would turn refusal on. Every occurrence, with the running total in the line.
     *
     * <p>The shaper records a class it does not recognise rather than refusing it — see its own note on why
     * unknown is data here — so this is the reporting end of that decision, not a second opinion.
     */
    private void reportConstructsOutsideCdql(ClientReadInspectionRegistry.ReadShape shape) {
        List<String> unexpected = null;
        for (String construct : shape.constructs())
            if (!CDQL_CONSTRUCTS.contains(construct)) {
                if (unexpected == null)
                    unexpected = new ArrayList<>(2);
                unexpected.add(construct);
            }
        if (unexpected == null)
            return;
        long n = unexpectedConstructs.incrementAndGet();
        if (n > MAX_CAPABILITY_LINES && !ClientWriteInventory.isPowerOfTen(n))
            return;
        logger.accept("🛡 CDQL-UNEXPECTED (#" + n + "): " + String.join(",", unexpected)
                    + " in " + (shape.entityName() == null ? "?" : shape.entityName()) + " " + shape.statementKind()
                    + " by " + callerClass()
                    + " — outside the dialect this inventory was written against. Allowed, not refused.");
    }

    /**
     * A client statement the framework could not describe.
     *
     * <p>Counted as its own shape, with the statement's own text masked of every literal. The text is worth
     * keeping where the description failed — it is the only thing that says WHICH statements this inventory is
     * blind to — and the number of them is what says whether it covers all of the client's traffic or most of
     * it. A shape that never appears is the answer we are hoping for.
     */
    @Override
    public void onUndescribableStatement(String maskedStatement) {
        record("UNDESCRIBABLE by " + callerClass() + ": " + maskedStatement);
    }

    /**
     * A client READ a watched capability column — the thing the enforced rule would have refused.
     *
     * <p>Recorded as its own shape so it stands out in the report rather than blending into the traffic, and
     * prefixed so one Insights filter finds every occurrence. This is the number that decides when the enforced
     * rule can come back: while it is above zero there are still clients sending the old statement, and turning
     * the rule on would refuse them — which is how invitation.token came to tell real invitees their invitation
     * was invalid for fifteen hours.
     *
     * <p>Zero is not instantly conclusive either. The rate to beat is the one the refusals showed while the rule
     * was on, about twelve a day, so a few quiet hours mean little and a quiet week means a great deal.
     */
    @Override
    public void onObservedCapabilityColumnRead(String maskedStatement, String[] columns, boolean unanalysable) {
        // NOT through record(). That logs a shape at occurrence 1, 10, 100, 1000 — right for an inventory,
        // catastrophic here. At the rate the refusals actually showed, about twelve a day from one stale
        // statement, it would log twice on the first day and then go quiet until roughly the eighth, while
        // clients went on reading the token. Six silent days read as "zero for a week", which is the exact
        // sentence that would restore the enforced rule and repeat the outage. A throttle that manufactures
        // the all-clear it is being consulted for is worse than no instrument at all.
        //
        // So: every occurrence, with the running total IN the line, so one log entry answers "how many so
        // far" without anyone having to count them. Capped only against a client minting them deliberately,
        // and the cap keeps the powers of ten so the count stays legible past it.
        //
        // PER COLUMN, for the reason spelled out on onObservedColumnRead below: one tally shared between two
        // watched columns lets the busier one spend the cap and silence the quieter one's first read, and a
        // joined list stops `CAPABILITY-READ <column>` matching a column that is not first. Only cart.uuid is
        // watched this way today, so neither bites yet — which is exactly when a latent trap gets left in.
        if (columns == null)
            return;
        String caller = callerClass();
        String prefix = unanalysable ? "CAPABILITY-UNREADABLE " : "CAPABILITY-READ ";
        for (String column : columns) {
            long n = capabilityReads.computeIfAbsent(column, c -> new AtomicLong()).incrementAndGet();
            if (n > MAX_CAPABILITY_LINES && !ClientWriteInventory.isPowerOfTen(n))
                continue;
            logger.accept("🛡 " + prefix + column + " (#" + n + ") by " + caller + ": " + maskedStatement);
        }
    }

    /**
     * A client read a column that is about to be denied FLAT — an API key, not a capability token.
     *
     * <p>Same instrument, same reason, different question. The capability line asks "is anyone still READING a
     * token they may legitimately test"; this one asks "is anyone reading this at all", because for a secret
     * with no client use there is no legitimate shape and every appearance counts.
     *
     * <p>It exists because {@code organization.bunny_api_key} was denied on 2026-10-30 with no evidence
     * whatsoever — the list could deny a column flat or say nothing about it, so the only way to learn whether
     * a client still read it was to deny it and wait to be told. Every occurrence is logged, with the running
     * total in the line, for the reason written on the capability watch above: a throttle that manufactures the
     * all-clear it is consulted for is worse than no instrument.
     *
     * <h3>One line and one tally PER COLUMN, which is not a formatting preference</h3>
     *
     * <p>This logged one line per STATEMENT, listing the watched columns it touched, against ONE global
     * counter — correct while exactly one column was watched, and quietly wrong the moment a second is. Two
     * things break at two columns:
     *
     * <ul>
     *   <li><b>A shared cap lets a noisy column silence a quiet one.</b> Past {@link #MAX_CAPABILITY_LINES}
     *       the watch falls back to powers of ten. With one tally, a column a live screen reads all day
     *       spends that budget, and the FIRST read of a column nobody expected to be read is then dropped —
     *       the single observation the whole instrument exists to catch. Worse, it would be dropped from
     *       {@code mail.content}'s tally too, which is watched here while a flat deny waits on a quiet week:
     *       a cap spent by other columns would manufacture exactly the quiet week that restores a rule.</li>
     *   <li><b>A joined list breaks the documented filters.</b> {@code OBSERVED-READ mail.content} is written
     *       in {@link ClientReadSecrets} and in the prod-log census as the way to find these, and it only
     *       matches while that column is first in the list. One line per column makes the name always follow
     *       the prefix, so a filter means what it says whatever else the statement touched.</li>
     * </ul>
     *
     * <p>So: a statement touching three watched columns logs three lines, each with that column's own running
     * total. Each column is a separate decision about a separate secret, and merging their counts answers none
     * of them.
     */
    @Override
    public void onObservedColumnRead(String statement, String[] columns) {
        if (columns == null)
            return;
        // MASKED HERE, and the parameter is deliberately not called maskedStatement like its three siblings.
        // This is the one notification path the registry hands over RAW: notifyObservedCapabilityColumnRead
        // and notifyUndescribableStatement both call ClientQueryGuard.maskLiterals before dispatching, and
        // notifyObservedColumnRead does not. Nothing marks the difference, and the inspector's parameter was
        // named maskedStatement, which asserted the property instead of providing it.
        //
        // The literals in a client statement are where a surname, an email or a share code would be, and
        // this method's output goes to CloudWatch, which is outside the reach of the erasure tooling. It
        // mattered little while mail.content was the only flat-watched column; from 2026-12-03 there are
        // eight, volunteering_application.share_code among them.
        //
        // The registry was fixed later the same day (webfx-stack-fork), so this now masks an already-masked
        // statement. It stays: masking twice is harmless — a '?' has no literal left to find — and an
        // inspector that writes a client's statement to a durable log should not depend on being handed a
        // safe one. See docs/security/client-read-watch-registry-gaps.md.
        String masked = statement == null ? "(none)" : ClientQueryGuard.maskLiterals(statement);
        String caller = callerClass(); // one stack walk for the statement, not one per column
        for (String column : columns) {
            long n = observedReads.computeIfAbsent(column, c -> new AtomicLong()).incrementAndGet();
            if (n > MAX_CAPABILITY_LINES && !ClientWriteInventory.isPowerOfTen(n))
                continue;
            logger.accept("🛡 OBSERVED-READ " + column + " (#" + n + ") by " + caller + ": " + masked);
        }
    }

    /**
     * Occurrences per flat-watched column, counted apart from the capability watch and apart from each other.
     *
     * <p>Unbounded in principle, bounded in fact: only a column named in {@link ClientReadSecrets#declare()}
     * can ever be a key, so the map holds at most what that method declares. Nothing a client sends can add
     * one.
     */
    private final Map<String, AtomicLong> observedReads = new ConcurrentHashMap<>();

    /** Occurrences per watched capability column — not shapes: the watch counts how OFTEN, not how many ways. */
    private final Map<String, AtomicLong> capabilityReads = new ConcurrentHashMap<>();

    /**
     * Past this many lines the watch falls back to powers of ten. High enough that a real stale-client rate
     * (tens a day) is logged in full for months, low enough that a client minting reads cannot flood the log.
     */
    private static final long MAX_CAPABILITY_LINES = 5_000;

    /** Occurrences seen so far — for a check, and for anyone asking the count without reading the log. */
    long capabilityReadCount() {
        return capabilityReads.values().stream().mapToLong(AtomicLong::get).sum();
    }

    /**
     * The key an allowlist entry would be written against.
     *
     * <p>Everything in it is sorted, so the same read composed in a different order is one shape and not two.
     *
     * <p><b>Bounded in length, not only in number.</b> The caps below matter for the same reason the shape count
     * is capped: every part of this key is the client's to compose. Foreign keys form cycles, so a dot path can
     * be made arbitrarily deep, and conditions can be added at will — so a key built by naively joining them is
     * unbounded, as a map entry and as a log line, for anyone who can open a socket. Truncation can in principle
     * fold two pathological shapes into one key, which is the right trade: the shapes it folds are the ones
     * nobody was going to read individually anyway.
     */
    static String shapeOf(ClientReadInspectionRegistry.ReadShape shape, String callerClass) {
        // The verdict and the caller come FIRST, ahead of the three lists, because the key is truncated at
        // MAX_SHAPE_LENGTH and the lists are what make it long. Put last, they were the first thing a long
        // shape lost - and a shape with no `scope=` matches none of the report's filters, so it vanishes from
        // every section rather than appearing in the wrong one.
        String key = (shape.entityName() == null ? "?" : shape.entityName())
               + " " + shape.statementKind()
               + " " + scopeOf(shape)
               + " by " + callerClass
               + (shape.hasWhere() ? "" : " no-where")
               + " " + boundOf(shape)
               + " fn=" + capped(shape.guardFunctions(), MAX_FIELDS_NAMED)
               + " tables=" + capped(shape.touchedTables(), MAX_TABLES_NAMED);
        // LAST in the key, and EXEMPT from the length limit: the limit is applied to everything above, then
        // this is appended whole. A long shape therefore loses tables or bound fields — lists whose point is
        // readability — rather than the construct list, which is the one thing the observation exists to
        // collect and the one field where a silent omission cannot be noticed.
        String uses = " uses=" + capped(shape.constructs(), MAX_CONSTRUCTS_NAMED);
        return (key.length() <= MAX_SHAPE_LENGTH ? key : key.substring(0, MAX_SHAPE_LENGTH) + "…") + uses;
    }

    /**
     * What the statement ties its rows to.
     *
     * <p>Three renderings, because two of them are easy to confuse and the confusion is expensive:
     *
     * <ul>
     *   <li>{@code bound=[a,b]} — tied down, and by the same fields whichever branch a row came through.</li>
     *   <li>{@code bound=any-of[a,b]} — tied down, but by different fields in different branches. This is the
     *       orders union: {@code person.frontendAccount} in one branch and
     *       {@code person.accountPerson.frontendAccount} in the other, scoped to one account all the same. It
     *       read as {@code bound=[]} until 2026-09-23 and so was filed as returning the whole table — the first
     *       thing production traffic said, and a rule written from it would have refused the orders page.</li>
     *   <li>{@code bound=[]} — nothing ties the rows down at all.</li>
     * </ul>
     */
    private static String boundOf(ClientReadInspectionRegistry.ReadShape shape) {
        if (shape.boundFields().length > 0)
            return "bound=" + capped(shape.boundFields(), MAX_FIELDS_NAMED);
        if (shape.bounded() && shape.alternativeFields().length > 0)
            return "bound=any-of" + capped(shape.alternativeFields(), MAX_FIELDS_NAMED);
        return "bound=[]";
    }

    /**
     * A bracketed list, capped in how many entries it names and in how long each may be.
     *
     * <p>Both caps are needed: the count bounds a caller adding conditions, and the per-entry length bounds one
     * walking a foreign-key cycle to build a single enormous path.
     */
    private static String capped(String[] values, int maxEntries) {
        StringBuilder sb = new StringBuilder("[");
        int named = Math.min(values.length, maxEntries);
        for (int i = 0; i < named; i++) {
            if (i > 0)
                sb.append(',');
            String value = values[i];
            sb.append(value.length() <= MAX_ENTRY_LENGTH ? value : value.substring(0, MAX_ENTRY_LENGTH) + "…");
        }
        if (values.length > named)
            sb.append(",+").append(values.length - named);
        return sb.append(']').toString();
    }

    /**
     * Whether this read could be constrained to its caller at all — the question step 3 will ask of every shape
     * in this inventory, and the one that sorts the plan's five shapes into work.
     *
     * <p>Three answers, and the distinctions are the ones a rule turns on:
     *
     * <ul>
     *   <li>{@code scope=ownership-fn} — the predicate is already there, as a guard the statement GUARANTEES.
     *       Step 2 binds its argument, and that is the whole of the change.</li>
     *   <li>{@code scope=UNSCOPED} — the statement guarantees nothing about which rows it returns: no WHERE, or
     *       one that ties no column to a value and uses no guard, or an OR or union with one such alternative.
     *       This read returns the table. It is the read twin of the write inventory's {@code target=UNBOUNDED},
     *       and it is the line to look for first.
     *       <p>One shape lands here that is not in fact unconstrained: {@code x in (select …)}. A subquery can
     *       select anything, so nothing here can verify what it bounds. Kept conservative on purpose, and worth
     *       knowing when reading a report.</li>
     *   <li>{@code scope=fn?} — restricted only by a function this side does not recognise. Not a verdict: a
     *       request for one. Either it is an ownership predicate missing from {@code OWNERSHIP_FUNCTIONS}, or
     *       it is a search condition that scans the table, and the shape's {@code fn=} list says which to go
     *       and look at.</li>
     *   <li>{@code scope=fields} — something is tied down, and what it is appears in the shape's own
     *       {@code bound=} list. <b>Bound is not scoped.</b> {@code where id=$1} binds and reaches anybody's row;
     *       {@code where cart.uuid=$1} binds and is a capability; {@code where person=$1} binds to an id the
     *       client chose. Telling those three apart is reading, not counting, which is why this says only that
     *       there is something to read.</li>
     * </ul>
     *
     * <p>Every input here is a GUARANTEE rather than a mention, which is the framework's doing and is what makes
     * this classification worth anything: a predicate behind an OR, or present in only one branch of a union,
     * never reaches {@code guardFunctions} in the first place. Judging {@code scope=ownership-fn} from a name
     * appearing anywhere in the WHERE would have filed {@code accountCanAccess…($1, person) or cart.uuid=$2} —
     * which returns every document — as already scoped.
     */
    private static String scopeOf(ClientReadInspectionRegistry.ReadShape shape) {
        for (String function : shape.guardFunctions())
            if (OWNERSHIP_FUNCTIONS.contains(function.toLowerCase()))
                return "scope=ownership-fn";
        // `bounded`, not an empty field list. Two branches can each tie their rows down and share no field, and
        // reading the empty intersection as "unconstrained" is what called the orders page unscoped.
        if (shape.bounded())
            return "scope=fields";
        // A guard this side does not recognise. Neither bucket above is honest about it: calling it scoped
        // would file `searchMatchesPerson(p)` - a table scan when the search term is empty - as constrained,
        // and calling it UNSCOPED would bury a real ownership predicate nobody has added to the list yet.
        // Named so a person looks, which is the only thing that can settle it.
        return shape.guardFunctions().length == 0 ? "scope=UNSCOPED" : "scope=fn?";
    }

    /**
     * Which KIND of caller this is, by principal class rather than by identity — anonymous, guest, registered,
     * which is what the plan's baseline is written in terms of. A class name is not personal data, where the
     * principal itself names a person.
     */
    private static String callerClass() {
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId == null)
            return "anonymous";
        String name = userId.getClass().getSimpleName();
        return RestrictedPrincipalRegistry.isUserRestricted(userId) ? name + "(restricted)" : name;
    }

    /**
     * Records one occurrence, and logs only when the count says something new.
     *
     * <p>As on the write side, {@code get} then {@code computeIfAbsent} is deliberately not atomic as a whole:
     * two threads racing on a brand-new shape can both log it once. The alternative is a lock on the read path
     * to prevent a duplicate log line.
     */
    private void record(String shape) {
        AtomicLong counter = countsByShape.get(shape);
        if (counter == null) {
            if (countsByShape.size() >= MAX_SHAPES) {
                long overflow = overflowCount.incrementAndGet();
                if (ClientWriteInventory.isPowerOfTen(overflow))
                    logger.accept("🛡 client read shapes past the " + MAX_SHAPES + " cap (×" + overflow
                                + ") — not recorded. Something is GENERATING shapes; read the shapes already"
                                + " listed rather than waiting for more.");
                return;
            }
            counter = countsByShape.computeIfAbsent(shape, key -> new AtomicLong());
        }
        long count = counter.incrementAndGet();
        if (ClientWriteInventory.isPowerOfTen(count))
            logger.accept("🛡 client read shape " + (count == 1 ? "(new)" : "(×" + count + ")") + ": " + shape);
    }

    /** Distinct shapes seen so far — the inventory's size, for a summary line or a check. */
    int distinctShapeCount() {
        return countsByShape.size();
    }
}
