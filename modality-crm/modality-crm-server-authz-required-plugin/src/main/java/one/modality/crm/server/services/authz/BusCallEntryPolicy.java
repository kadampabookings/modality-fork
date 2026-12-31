package one.modality.crm.server.services.authz;

import dev.webfx.platform.console.Console;
import dev.webfx.stack.com.bus.BusEntryGuard;
import dev.webfx.stack.session.state.LogoutUserId;
import dev.webfx.stack.session.state.ThreadLocalStateHolder;
import one.modality.base.shared.services.domainmodel.BusEndpointCatalogue;
import one.modality.base.shared.services.domainmodel.DomainClassVisibility;
import one.modality.crm.shared.services.authn.ModalityGuestPrincipal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Who may CALL each of the server's bus addresses, decided once at the entry point from the catalogue's own
 * audience column.
 *
 * <h3>What it is for</h3>
 *
 * <p>Every address the server serves decided for itself who may call it. Most do decide;
 * the ones that forget have nothing underneath them, and nothing in the system could say which was which —
 * {@code bus-endpoint-catalogue.tsv} records what each address is MEANT for, and until now nothing read that
 * column. This reads it, at {@code BusCallService.listenBusEntryCalls}, which every client-originated call
 * passes through before it reaches anything.
 *
 * <h3>What it is NOT for, stated here because the distinction is the whole point</h3>
 *
 * <p>This is a floor, not an authorization. It sees a CALLER and an ADDRESS; it never sees the row the call
 * is about. So it can say "only the back office calls this" and it can never say "only this booking's
 * owner" — the per-target ownership questions are each endpoint's own, and an endpoint that answers them
 * (the payment guards, the read scopes, the write policies) is doing work this cannot do and does not
 * replace. An address declared {@code fo} truthfully, acting on a sequential id, is exactly as enumerable
 * after this as before. Nobody reviewing this should conclude otherwise.
 *
 * <h3>Observing first</h3>
 *
 * <p>{@link #ENFORCING} is false: a call that would be refused is logged and then allowed through, exactly as
 * every other arm of this plan began. The gate for flipping it is a production census — a week with no
 * {@code WOULD REFUSE} line that turns out to be a legitimate caller — because the callers are not ours and
 * no fixture of ours predicts them. See {@code docs/security/bus-call-tier-seam.md} §6 for the stages.
 *
 * @author Claude Code
 */
public final class BusCallEntryPolicy implements BusEntryGuard.Checker {

    /**
     * Observing. Flipping this to true refuses, with no other change, and is the reviewed commit the staged
     * path describes — never an environment variable, so that turning it on is something somebody read.
     *
     * <p>The stages are not all-or-nothing: {@link #ENFORCED_AUDIENCES} says WHICH declarations refuse once
     * this is true, so {@code bo} can be enforced while {@code fo} is still watched.
     */
    static final boolean ENFORCING = false;

    /**
     * The declarations this refuses on, once {@link #ENFORCING}. Empty is not a state this is ever left in
     * with ENFORCING true — the stages add {@code bo} first (the largest group, and the one where a wrongly
     * admitted caller is worst), then {@code fo} and {@code g}.
     *
     * <p>{@code public} is deliberately absent and always will be: there is no caller below it, so a
     * {@code public} row can refuse nobody and a rule that pretended otherwise would only be noise.
     */
    static final Set<String> ENFORCED_AUDIENCES = Set.of();

    /** Caller ranks. They NEST, as the tiers do in the catalogue and in DomainClassVisibility. */
    private static final int ANONYMOUS = 0, GUEST = 1, MEMBER = 2, BACKOFFICE = 3;

    /**
     * The rank a declaration demands. {@code server} is above every client rank on purpose: those rows are
     * addresses the server calls on itself or on a client, and a client reaching one is a finding rather than
     * a tier mismatch.
     */
    private static final int SUPER_ADMIN = BACKOFFICE + 1;
    private static final int SERVER_ONLY = SUPER_ADMIN + 1;

    /** The audience column's own word for an address only the server calls. Not a DomainClassVisibility tier. */
    static final String SERVER = "server";

    /**
     * One line per (address, caller rank), not per call: a client that retries writes thousands of calls and
     * one fact, and the fact is what the census counts. {@code ClientQueryGuard} dedupes per query shape for
     * the same reason.
     */
    // Bounded by the catalogue's size times the caller kinds, never by what a caller sends: an address with no
    // row never reaches here. The count beside each key is what makes an incident legible; see report().
    private static final Map<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();
    private static final int REPORT_EVERY = 100;

    /**
     * The target address comes from the CALLER, so an undeclared one is attacker-chosen and the set above
     * would grow with whatever it is sent. Undeclared addresses are therefore remembered up to a cap and
     * counted beyond it: a caller can cost this policy 50 strings and one counter, never a heap.
     */
    private static final int UNDECLARED_SAMPLE_CAP = 50;
    private static final Set<String> UNDECLARED_SEEN = ConcurrentHashMap.newKeySet();
    private static final AtomicLong UNDECLARED_CALLS = new AtomicLong();

    public static final BusCallEntryPolicy INSTANCE = new BusCallEntryPolicy();

    private BusCallEntryPolicy() {
    }

    /**
     * Installs this as the server's entry checker. Called from the boot job that already runs on every
     * Modality server, for the reason the registrations beside it give: one registration line is a smaller
     * thing to own than a regenerated module-info.
     */
    private static volatile boolean installed;

    /** Whether this policy is the bus entry checker. A restricted-read session is not minted until it is. */
    static boolean isInstalled() {
        return installed && BusEntryGuard.isWired();
    }

    public static void install() {
        BusEntryGuard.registerChecker(INSTANCE);
        installed = true;
        Console.log("[BusCallEntryPolicy] Bus entry guard registered, "
            + (ENFORCING ? "ENFORCING on " + ENFORCED_AUDIENCES : "observing only")
            + ", over " + BusEndpointCatalogue.entries().size() + " declared addresses.");
    }

    @Override
    public String refusalReason(String targetAddress) {
        // A restricted-read session FIRST, and outside everything below: it is held to its own short list
        // whatever ENFORCING says for other callers, whether or not the address is declared, and before
        // judged() can read the call as server-internal. An endpoint queries as the server and returns what
        // it finds, so for this caller an address that is not listed is an address that is refused.
        if (RestrictedReadSessions.isRestrictedReadCaller()) {
            if (RestrictedReadSessions.mayCall(targetAddress))
                return null;
            Console.log("[BusCallEntryPolicy] 🛡 REFUSED a restricted-read session's call to '" + targetAddress
                + "': not on its list");
            return BusEntryGuard.REFUSED;
        }
        if (!judged())
            return null;
        int callerRank = callerRank();
        Decision decision = decide(targetAddress, callerRank);
        switch (decision.outcome) {
            case NO_ADDRESS:
                // BusCallArgument's codec defaults a missing targetAddress to null, so any malformed payload
                // arrives here with one. It used to fall through to the undeclared sampler, whose
                // ConcurrentHashMap-backed set forbids nulls and throws; the dispatch catches a throwing checker
                // and REFUSES — so this observing policy refused calls, the one thing the stage promises it
                // cannot do. It has its own outcome so that nothing below can be surprised by it.
                report("(none)", callerRank, decision.refusedNow ? "REFUSED" : "WOULD REFUSE", "the call names no address");
                break;
            case UNDECLARED:
                undeclared(targetAddress);
                break;
            case UNKNOWN_AUDIENCE:
                // A word this ladder does not know. The catalogue's CI check keeps the vocabulary closed, so this
                // is reachable only by a row that got past it — and an unparseable declaration is not a licence.
                report(targetAddress, callerRank, decision.refusedNow ? "REFUSED" : "UNKNOWN AUDIENCE",
                       "declared '" + decision.audience + "', which this ladder does not know");
                break;
            case RANK_TOO_LOW:
                report(targetAddress, callerRank, decision.refusedNow ? "REFUSED" : "WOULD REFUSE", "declared " + decision.audience);
                break;
            case ADMITTED:
                break;
        }
        return decision.refusedNow ? BusEntryGuard.REFUSED : null;
    }

    /** What the door FINDS about a call. What it then DOES is {@link Decision#refusedNow}, and they are two facts. */
    enum Outcome { ADMITTED, RANK_TOO_LOW, UNDECLARED, UNKNOWN_AUDIENCE, NO_ADDRESS }

    static final class Decision {
        final Outcome outcome;
        final String audience;   // the declared word, null where there is no row
        final boolean refusedNow; // false for everything while observing

        private Decision(Outcome outcome, String audience, boolean refusedNow) {
            this.outcome = outcome;
            this.audience = audience;
            this.refusedNow = refusedNow;
        }
    }

    /**
     * THE rule, and the only copy of it: what the door finds about an address for a caller of a given rank, and
     * whether it refuses on that today. Pure — no log line, no counter, no thread state.
     *
     * <p>Three things read it and nothing else decides: {@link #refusalReason} (what a caller meets),
     * {@link #wouldRefuse} (what the check matrix exercises) and {@link #describeForCaller} (what the probe
     * endpoint reports). The probe is why this was extracted. wouldRefuse alone answers "admitted" for a row
     * whose audience is a word nobody defined, which the door refuses once enforcing; a probe built on it would
     * have told a caller the door was open where it was not.
     *
     * <p>Does NOT ask {@link #judged}: whether a call is judged at all is a fact about the message, not about
     * the address, and each reader asks it for itself.
     */
    static Decision decide(String targetAddress, int callerRank) {
        if (targetAddress == null)
            return new Decision(Outcome.NO_ADDRESS, null, ENFORCING);
        BusEndpointCatalogue.Entry entry = BusEndpointCatalogue.entryOf(targetAddress);
        if (entry == null) // admitted: refusing it is stage 4 — see undeclared()
            return new Decision(Outcome.UNDECLARED, null, false);
        String audience = entry.audience();
        int requiredRank = requiredRank(audience);
        if (requiredRank < 0) // once ENFORCING it refuses whatever ENFORCED_AUDIENCES says: a set of audiences
            return new Decision(Outcome.UNKNOWN_AUDIENCE, audience, ENFORCING); // cannot name an undefined word
        if (callerRank >= requiredRank)
            return new Decision(Outcome.ADMITTED, audience, false);
        return new Decision(Outcome.RANK_TOO_LOW, audience, ENFORCING && enforced(audience));
    }

    /**
     * Whether a declaration refuses once {@link #ENFORCING}: the named audiences, AND everything STRICTER than
     * the strictest of them.
     *
     * <p>Not simply {@code ENFORCED_AUDIENCES.contains(audience)}, which is what this was and which inverted the
     * one property the floor exists to have. The ladder nests — {@code public < g < fo < bo < super < server} —
     * so when the staged plan reaches {@code Set.of("bo", "fo", "g")}, a membership test would enforce a row
     * declared {@code bo} while admitting one declared {@code super} or {@code server}, which ask for strictly
     * more. A census week cannot surface that: a WOULD REFUSE line on a {@code super} row reads exactly like one
     * on an {@code fo} row. Derived from the rank instead, so stricter is never weaker by construction.
     */
    private static boolean enforced(String audience) {
        return enforcedUnder(audience, ENFORCED_AUDIENCES);
    }

    /** The rule above, against any set of audiences, so a check can exercise the stages this one has not reached. */
    static boolean enforcedUnder(String audience, Set<String> enforcedAudiences) {
        int rank = requiredRank(audience);
        if (rank < 0)
            return true; // a word nobody defined is not a licence; see refusalReason
        // >= and not <=: a HIGHER required rank is a STRICTER audience, so enforcing bo (3) must also enforce
        // super (4) and server (5), and must leave fo (2), g (1) and public (0) alone. Written the other way
        // round first, which enforced every tier laxer than the one named and none of the stricter ones — the
        // exact inversion this method exists to prevent, caught by the check that pins it.
        for (String enforcedAudience : enforcedAudiences)
            if (rank >= requiredRank(enforcedAudience))
                return true;
        return false;
    }

    /**
     * The DECISION, whatever the stage does with it: true when this caller ranks below what the address's row
     * demands.
     *
     * <p>Separated from {@link #refusalReason} deliberately. While the stage is observing, every call to
     * refusalReason returns null, so a check written against it would assert nothing and would go on asserting
     * nothing on the day somebody got the ladder wrong. This is the half a check can exercise today — the whole
     * matrix of caller kinds against declarations — leaving refusalReason's own assertion to be the narrow one
     * it should be: that an observed decision is not acted on.
     *
     * <p>Admits what it cannot judge: an address with no row, and a row whose audience is a word this does not
     * know. Both are reported by refusalReason and neither is a caller's fault — the first is stage 4's to
     * refuse once CI has covered every tree for a release cycle, and the second is a catalogue the ratchet
     * should never have let through.
     */
    static boolean wouldRefuse(String targetAddress) {
        return judged() && decide(targetAddress, callerRank()).outcome == Outcome.RANK_TOO_LOW;
    }

    /**
     * Whether this call is one the floor judges at all — which is to say, whether it came from outside.
     *
     * <p>Server-internal work routed over the bus must not be refused by a rule about clients, and the server's
     * entry listener carries both: a client's call and the server's own. {@code clientOrigin} is the bridge's
     * positive assertion that a message came from outside, and it is the right question — but only while it can
     * be relied on to have been asked.
     *
     * <p><b>It cannot always.</b> {@code StateAccessor.decodeState} returns the state header's RAW STRING when it
     * does not parse as a JSON object, and {@code setStateAttribute} does nothing at all to a String — so the
     * bridge's stamp silently fails to land and the message arrives looking server-internal. MEASURED against the
     * built server, not reasoned about: a state header of {@code x}, {@code []}, {@code 123} or {@code "x"} each
     * decodes to a String, each reports {@code isClientOrigin() == false}, and each survives re-encoding. An
     * object state and an absent state both stamp correctly.
     *
     * <p>So a state of that shape is judged rather than waved through, and {@link #callerRank} puts it at the
     * bottom by itself, since every attribute read on a String state returns null. Nothing legitimate is caught:
     * a client builds its state with {@code createEmptyState}, and a state the server cannot read an attribute
     * from is telling the server nothing to begin with.
     *
     * <p>This is a floor's own defence, not the fix. The hole is in the bridge, it is older than this class, and
     * every other reader of {@code clientOrigin} shares it — see {@code docs/security/bus-call-tier-seam.md} §13.
     */
    private static boolean judged() {
        if (ThreadLocalStateHolder.isClientOrigin())
            return true;
        return ThreadLocalStateHolder.getThreadLocalState() instanceof CharSequence;
    }

    /**
     * The caller's rank, in the order {@code ChatReadScope.tokenForCaller()} asks it — and the order matters
     * more than any single test in it:
     *
     * <ul>
     *   <li>a GUEST is asked about first, because a guest is not back-office either and would otherwise fall
     *       through to the member branch and be ranked above what they are;</li>
     *   <li>then NOBODY, which is two populations and not one: never signed in, and the
     *       {@code LOGOUT_USER_ID} sentinel a signed-out client keeps sending, which is the larger of the
     *       two. A test for null alone ranks the second as a member;</li>
     *   <li>then a member, and only what is left is the back office — by {@code isEffectivelyBackoffice()},
     *       never {@code isBackoffice()}, which takes the client's own claim unconditionally.</li>
     * </ul>
     *
     * <p><b>What that last one actually is</b>, because an earlier version of this comment claimed more than the
     * code delivers: {@code isEffectivelyBackoffice()} is the VERIFIED audience when a token's signature held,
     * and FALLS BACK to the client's own claim when nothing was verified. {@code applyIdentityToken} clears the
     * verified attribute on every inbound message and re-sets it only from a token that checked out, so the
     * fallback is reachable whenever {@code IdentityTokenPolicy.isTokenRequired()} is off — which is its default.
     * Every back-office rule in this package rests on the same call, so this is the framework's behaviour rather
     * than this class's choice; it is written down here because the day someone reviews the ENFORCING flip, they
     * will review it against this paragraph.
     *
     * <p>A second copy of a ladder is a ladder that drifts. {@code BusEntryGuardCheck.theLadderAgainstChatReadScope}
     * drives the same thread states through both and fails when they disagree.
     */
    private static int callerRank() {
        Object userId = ThreadLocalStateHolder.getUserId();
        if (userId instanceof ModalityGuestPrincipal)
            return GUEST;
        if (LogoutUserId.isLogoutUserIdOrNull(userId))
            return ANONYMOUS;
        if (!ThreadLocalStateHolder.isEffectivelyBackoffice())
            return MEMBER;
        return BACKOFFICE;
    }

    /** The rank a declared audience demands, or -1 for a word this does not know. */
    static int requiredRank(String audience) {
        if (DomainClassVisibility.PUBLIC.equals(audience))        return ANONYMOUS;
        if (DomainClassVisibility.GUEST.equals(audience))         return GUEST;
        if (DomainClassVisibility.FRONT_OFFICE.equals(audience))  return MEMBER;
        if (DomainClassVisibility.BACKOFFICE.equals(audience))    return BACKOFFICE;
        if (SERVER.equals(audience))                              return SERVER_ONLY;
        // SUPER exists in the tier vocabulary and no catalogue row uses it today. Mapped anyway, above the back
        // office, because the alternative was the trap below: the STRICTEST word in the vocabulary falling
        // through to -1 and therefore to the most permissive outcome. No caller ranks this high, so a row
        // declared super refuses every client — which is the honest reading of it until something ranks there.
        if (DomainClassVisibility.SUPER.equals(audience))          return SUPER_ADMIN;
        return -1; // including '?', which the catalogue's ratchet now holds at zero
    }

    /**
     * An address the catalogue does not declare. Admitted here, and the reason is worth stating: refusing it
     * is stage 4 of the staged path, and its gate is that CI has covered every source tree for a release
     * cycle and this has read zero throughout. Refusing before then would take out an endpoint somebody added
     * without reading the catalogue, which is a code-review failure and not an attack.
     */
    private static void undeclared(String targetAddress) {
        long calls = UNDECLARED_CALLS.incrementAndGet();
        if (UNDECLARED_SEEN.size() < UNDECLARED_SAMPLE_CAP && UNDECLARED_SEEN.add(targetAddress))
            Console.log("[BusCallEntryPolicy] 🛡 UNDECLARED address called: '" + targetAddress
                + "' — it is served with no row in the catalogue, or it is not served at all and this caller"
                + " is probing. Total undeclared calls so far: " + calls);
    }

    /**
     * One line per (address, caller kind) — and a COUNT with it, re-reported as it climbs.
     *
     * <p>Dedup alone was a mistake worth naming: once enforcing, "this has happened at least once since the last
     * deploy" is a poor answer to "is the back office broken for everyone or for one tab?", and a set that has
     * already seen the pair cannot be asked again without a restart. So the first call reports, and each
     * tenfold after it reports again with the running total.
     */
    private static void report(String targetAddress, int callerRank, String verdict, String declaration) {
        String key = targetAddress + '\u0000' + callerRank;
        long seen = COUNTS.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        if (seen != 1 && seen % REPORT_EVERY != 0)
            return;
        Console.log("[BusCallEntryPolicy] 🛡 " + verdict + " a call to '" + targetAddress
            + "' (caller: " + rankName(callerRank) + ", " + declaration + ")"
            + (seen == 1 ? "" : " — " + seen + " so far"));
    }

    /**
     * What this door would decide for THE CALLING CALLER on every declared address — the answer behind the
     * probe endpoint ({@code service/buscall/probeEntryGuard}, registered by {@code BusCallServerJob}), which
     * lets a client learn its reach without going through 65 writing endpoints to find out.
     *
     * <ul>
     *   <li><b>The caller is read from the thread, first, and there is no parameter for it.</b> "What may I
     *       reach" is a caller learning what it could learn by calling; "what may X reach" is an oracle about
     *       other people. Nothing asynchronous may ever be put in front of the {@link #callerRank} read: an
     *       answer computed after a thread hop is an answer about whoever that thread last served.</li>
     *   <li><b>Every row comes from {@link #decide}</b>, so the probe and the door cannot disagree.</li>
     *   <li><b>{@code refusedNow} beside {@code outcome}</b>, because while observing a rank that is too low is
     *       still let through, and a probe that said "refused" would be wrong about a call that succeeds.</li>
     *   <li><b>No WOULD REFUSE line is written.</b> Those lines are the census the ENFORCING flip is decided
     *       on; a single anonymous probe would add a synthetic row for most of the catalogue. The probe has its
     *       own counted line instead, so the quiet way of mapping the surface is not an invisible one.</li>
     *   <li><b>Below the back office any {@code server} row is withheld</b> and counted ({@link #shownTo}): such
     *       an address is in no client bundle, and a caller who cannot reach it has no use for its name. So the
     *       list is caller-dependent, and {@code withheld} is there so a short list is never read as a small
     *       surface.</li>
     * </ul>
     *
     * <p>It describes the ENTRY LISTENER and nothing else: not the per-target checks inside each endpoint (this
     * is a floor, as the class comment says), and not a frame addressed straight at a local endpoint, which this
     * door never sees — {@code docs/security/bus-call-tier-seam.md} §13.
     */
    @Override
    public Map<String, Object> describeForCaller() {
        boolean throughTheDoor = ThreadLocalStateHolder.isClientOrigin(); // FIRST, with the line below — see above
        int callerRank = throughTheDoor ? callerRank() : ANONYMOUS;
        // NOT judged() and never "no client origin means the server": a frame addressed straight at this
        // endpoint skips the entry listener and arrives with no client origin (InboundCensusCheck measures it),
        // so that reading would hand the fullest answer to exactly the caller nothing has identified. The server
        // has no reason to ask itself this question; whoever arrives unstamped gets the least there is.
        boolean staff = callerRank >= BACKOFFICE;
        reportProbe(callerRank, throughTheDoor);

        List<Map<String, Object>> addresses = new ArrayList<>();
        int withheld = 0;
        for (BusEndpointCatalogue.Entry entry : BusEndpointCatalogue.entries().values()) {
            if (!shownTo(entry.audience(), callerRank)) {
                withheld++;
                continue;
            }
            Decision decision = decide(entry.address(), callerRank);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("address", entry.address());
            row.put("audience", entry.audience());
            row.put("outcome", outcomeName(decision.outcome));
            row.put("refusedNow", decision.refusedNow);
            addresses.add(row);
        }
        Map<String, Object> description = new LinkedHashMap<>();
        description.put("caller", throughTheDoor ? rankName(callerRank) : UNIDENTIFIED);
        description.put("enforcing", ENFORCING);
        description.put("addresses", addresses);
        description.put("withheld", withheld);
        // Read and removed by the endpoint: whether it may add the list of what this process registered, which
        // names implementation classes and is the back office's to see.
        description.put(BusEntryGuard.MAY_SEE_REGISTERED_KEY, staff);
        return description;
    }

    /**
     * Whether a row of this audience is listed for a caller of this rank: everything, except {@code server} rows
     * below the back office. No catalogue row is declared {@code server} at the time of writing, so on today's
     * catalogue this withholds nothing — it is here for the day one is (sendNotification is expected to move).
     */
    static boolean shownTo(String audience, int callerRank) {
        return callerRank >= BACKOFFICE || !SERVER.equals(audience);
    }

    /** The caller label for a probe that did not come through the entry listener; answered as anonymous. */
    static final String UNIDENTIFIED = "unidentified (not through the entry listener; answered as anonymous)";

    /** Worded as what the DOOR found. Never "allowed" or "authorized": a client renders these words. */
    static String outcomeName(Outcome outcome) {
        switch (outcome) {
            case ADMITTED:         return "not refused at entry";
            case RANK_TOO_LOW:     return "caller below declared audience";
            case UNKNOWN_AUDIENCE: return "declared audience unknown";
            case UNDECLARED:       return "undeclared";
            default:               return "no address";
        }
    }

    private static void reportProbe(int callerRank, boolean throughTheDoor) {
        long seen = COUNTS.computeIfAbsent("probe\u0000" + callerRank + throughTheDoor, k -> new AtomicLong()).incrementAndGet();
        if (seen == 1 || seen % REPORT_EVERY == 0)
            Console.log("[BusCallEntryPolicy] 🔎 ENTRY PROBE answered (caller: "
                + (throughTheDoor ? rankName(callerRank) : "UNIDENTIFIED, a frame that skipped the entry listener") + ")"
                + (seen == 1 ? "" : " — " + seen + " so far"));
    }

    /** The caller's KIND, never the caller: no principal, no person, no run id goes into a log line. */
    private static String rankName(int rank) {
        switch (rank) {
            case ANONYMOUS:  return "anonymous";
            case GUEST:      return "guest";
            case MEMBER:     return "member";
            case BACKOFFICE: return "backoffice";
            default:         return "rank " + rank;
        }
    }
}
