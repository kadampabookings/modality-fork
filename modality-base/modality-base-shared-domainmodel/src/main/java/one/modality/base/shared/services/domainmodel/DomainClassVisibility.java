package one.modality.base.shared.services.domainmodel;

import dev.webfx.platform.resource.Resource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Who may READ each domain class from a client, as declared in {@code domain-class-visibility.tsv}.
 *
 * <h3>Why this lives beside the model snapshot</h3>
 *
 * <p>{@code DomainModelSnapshot.json} in this same resource package says what DQL compiles against. This
 * says who may read it. They are the two halves of one question and they are now answered from one module,
 * which is what lets the SERVER refuse by tier and the read-scope CLI report against the same rows.
 *
 * <p><b>It used to live in the CLI, and that was fine while nothing enforced it.</b> The declaration was a
 * resource of {@code kbs3/kbs-cli-application}, bundled beside its reader so the terminal and the window
 * could not disagree about it. Enforcement added a third reader on the other side of a repository boundary:
 * {@code kbs3} depends on {@code modality-fork} and not the reverse, so a server policy could not have read
 * it there. The alternative was a copy of the public tier inside the policy, and this file's own header
 * records what that costs — it carried a {@code write} column once that was a COPY of an enforcing list,
 * drifted from it in silence, and was deleted for it. A hand-maintained file carries judgements; nothing
 * derives a second opinion from it.
 *
 * <h3>Read through {@link Resource}, not {@code getResourceAsStream}</h3>
 *
 * <p>{@code DomainModelSnapshotLoader} next door reads the snapshot the same way, and the reason matters
 * more here than there: that loader and its resource are in ONE module, where a class-relative lookup would
 * have worked. This one is read from another module — the authorization plugin and the CLI — and under JPMS
 * {@code ClassLoader.getResourceAsStream} does not see into a named module at all. The resource package is
 * {@code opens} in {@code module-info} and {@link Resource} resolves through the platform's provider, so
 * one call works from a fat jar, an IDE run, a classpath run and a modular one.
 *
 * <h3>Fail closed, and loudly</h3>
 *
 * <p>Every refusal below throws rather than returning an empty map. An empty declaration would make
 * {@link #tierOf} answer {@code null} for every class, and {@code null} is what the anonymous read policy
 * treats as "not declared public, therefore refused" — so an unreadable file would not open the door, it
 * would shut every one of them, including the forty-three that are meant to be open. Either way the
 * failure must be the boot, not the behaviour.
 *
 * @author Claude Code
 */
public final class DomainClassVisibility {

    /**
     * Absolute resource path, because the reader is in another package and often another module.
     *
     * <p>Not listed in this module's {@code <embed-resources>} beside the snapshot, deliberately: embedding
     * is what puts a resource into the GWT/J2CL client bundles, and no browser client reads this. It ships
     * in the JVM jar because {@code src/main/resources} always does.
     */
    private static final String RESOURCE = "one/modality/base/shared/domainmodel/domain-class-visibility.tsv";

    /** The tier that lets a caller with no session read a class at all. */
    public static final String PUBLIC = "public";

    /**
     * The tier a GUEST adds to {@link #PUBLIC}: readable by a caller who authenticated with a booking
     * link but has no account.
     *
     * <p>A guest is not "nobody" — {@code ModalityGuestPrincipal} is a real principal — so none of the
     * arms in {@code NoPrincipalReadPolicy} reaches one. {@code GuestTierReadPolicy} is the rule that
     * does, and this is the only tier it adds: a guest may read {@code public} and {@code g}, nothing
     * wider. There is deliberately no "fo for guests too" — the lattice says {@code public ⊂ g ⊂ fo},
     * and a guest sitting one step up from the open tier is the whole point of having the step.
     */
    public static final String GUEST = "g";

    /**
     * The tier a FRONT-OFFICE MEMBER adds to {@link #PUBLIC} and {@link #GUEST}: readable by a
     * client-origin caller holding a real, non-guest principal whose session is not effectively back
     * office.
     *
     * <p>The lattice is {@code public ⊂ g ⊂ fo}: a member reads everything a guest can, plus this tier.
     * {@code GuestTierReadPolicy} does NOT add it — a guest sitting one step below the member is the point
     * of having the step — and {@code NoPrincipalReadPolicy} adds neither. It is the widest tier any
     * front-office caller reaches; {@code bo} and above are the back office's, governed by grants rather
     * than by this declaration.
     */
    public static final String FRONT_OFFICE = "fo";

    /**
     * The tier a BACK OFFICE adds to {@link #FRONT_OFFICE}: readable by a client-origin caller whose session
     * is effectively back office (the verified token audience). {@code public ⊂ g ⊂ fo ⊂ bo}.
     */
    public static final String BACKOFFICE = "bo";

    /**
     * The tier only a PLATFORM super administrator adds to {@link #BACKOFFICE}. Above it sit {@code server}
     * (no client reads it) and {@code none} (nobody reads it), which no client tier reaches.
     */
    public static final String SUPER = "super";

    /**
     * The tier that means "governed by a rule this file does not restate".
     *
     * <p>A blanket rule must SKIP these rather than refuse them. {@code Cart} is read anonymously on
     * {@code cart.uuid} by resume-payment, {@code Document} by the same page, {@code MagicLink} by the
     * sign-in flow: all three are legitimately anonymous and all three are narrowed by their own arm. A
     * tier-based refusal that swallowed them would close a live payment path.
     */
    public static final String REVIEWED = "reviewed";

    private static Map<String, String> tiers;
    private static String text;

    private DomainClassVisibility() {}

    /**
     * The declaration's own text, for a reader that wants the columns this class drops.
     *
     * <p>The read-scope CLI parses {@code bounded} and {@code note} as well, and judges with a lattice this
     * class has no use for. It calls this rather than opening the resource itself, so there is exactly one
     * path to the bytes and no second answer to "which file is the declaration".
     */
    public static synchronized String text() {
        if (text == null) {
            text = Resource.getText(RESOURCE);
            if (text == null || text.isBlank())
                throw new IllegalStateException(
                    "The domain class visibility declaration is missing or empty: no resource '" + RESOURCE
                    + "'. It is packaged with modality-base-shared-domainmodel, so this is a broken build"
                    + " rather than a missing file.");
        }
        return text;
    }

    /**
     * Declared tier per class name, in file order. {@code null} for a class with no row.
     *
     * <p>A missing row is NOT an error here, because this class cannot tell a class that was forgotten from
     * one that does not exist. {@code check-visibility-declaration.py} fails the build when the declaration
     * and the model snapshot disagree, which is where that is caught; what a caller gets here is
     * {@code null}, and every caller has to say what it does about it.
     */
    public static synchronized Map<String, String> tiers() {
        if (tiers == null)
            tiers = parse(text());
        return tiers;
    }

    /** The declared tier for one class, or {@code null} when it has no row. */
    public static String tierOf(String className) {
        return className == null ? null : tiers().get(className);
    }

    /**
     * Whether a caller with NO SESSION may read this class at all.
     *
     * <p>True only for {@link #PUBLIC}. {@link #REVIEWED} is false here on purpose — it does not mean "yes"
     * and it does not mean "no", it means another rule decides, so a caller asking this question must ask
     * {@link #isGovernedElsewhere} too rather than read a {@code false} as a refusal.
     */
    public static boolean isPublic(String className) {
        return PUBLIC.equals(tierOf(className));
    }

    /** Whether this class has a read rule of its own, which a tier-based rule must not override. */
    public static boolean isGovernedElsewhere(String className) {
        return REVIEWED.equals(tierOf(className));
    }

    /**
     * Whether a GUEST — authenticated by a booking link, holding no account — may read this class.
     *
     * <p>{@link #PUBLIC} or {@link #GUEST}, and nothing else. {@link #REVIEWED} is false here for the
     * same reason it is false in {@link #isPublic}: it is not a yes and not a no, so a caller asking
     * this must ask {@link #isGovernedElsewhere} too. For a guest that skip is not a nicety — {@code
     * Document}, {@code Person} and {@code Cart} are all {@code reviewed}, and all three are what the
     * guest's own cart-keyed scope narrows. A tier refusal that swallowed them would close the booking
     * page the guest's link exists to open.
     */
    public static boolean isGuestReadable(String className) {
        String tier = tierOf(className);
        return PUBLIC.equals(tier) || GUEST.equals(tier);
    }

    /**
     * Whether a FRONT-OFFICE MEMBER — a signed-in, non-guest caller whose session is not effectively back
     * office — may read this class.
     *
     * <p>{@link #PUBLIC}, {@link #GUEST} or {@link #FRONT_OFFICE}, and nothing else. {@link #REVIEWED} is
     * false here for the same reason it is false in {@link #isGuestReadable} and {@link #isPublic}: it is
     * not a yes and not a no, so a caller asking this must ask {@link #isGovernedElsewhere} too. For a
     * member that skip hands {@code Document} and {@code Person} to their own {@code CALLER_PERSON}-keyed
     * scope, and {@code Cart} to the rule that governs it — a tier refusal that swallowed them would close
     * the member's own booking and account pages.
     */
    public static boolean isFrontOfficeReadable(String className) {
        String tier = tierOf(className);
        return PUBLIC.equals(tier) || GUEST.equals(tier) || FRONT_OFFICE.equals(tier);
    }

    /**
     * Whether a BACK OFFICE may read this class: {@link #PUBLIC}, {@link #GUEST}, {@link #FRONT_OFFICE} or
     * {@link #BACKOFFICE}. {@link #REVIEWED} is false here for the reason it is everywhere else — ask
     * {@link #isGovernedElsewhere} too. {@link #SUPER} is false: that is {@link #isSuperAdminReadable}'s.
     */
    public static boolean isBackofficeReadable(String className) {
        String tier = tierOf(className);
        return isFrontOfficeReadable(className) || BACKOFFICE.equals(tier);
    }

    /**
     * Whether a PLATFORM super administrator may read this class: everything {@link #isBackofficeReadable}
     * allows, plus {@link #SUPER}. Never {@code server} or {@code none}, which no client reads.
     */
    public static boolean isSuperAdminReadable(String className) {
        return isBackofficeReadable(className) || SUPER.equals(tierOf(className));
    }

    /** Whether this class is declared {@link #SUPER} — the one tier whose answer depends on WHICH back office. */
    public static boolean isSuperTier(String className) {
        return SUPER.equals(tierOf(className));
    }

    private static Map<String, String> parse(String tsv) {
        Map<String, String> map = new LinkedHashMap<>();
        int lineNumber = 0;
        for (String line : tsv.split("\n")) {
            lineNumber++;
            if (line.isBlank() || line.startsWith("#"))
                continue;
            String[] columns = line.split("\t", -1);
            if (columns[0].equals("class")) // the header row, named rather than counted
                continue;
            if (columns.length < 2)
                throw new IllegalStateException(RESOURCE + " line " + lineNumber
                    + ": a row needs at least a class and a read tier, tab separated: " + line);
            String className = columns[0].trim(), tier = columns[1].trim();
            if (className.isEmpty() || tier.isEmpty())
                throw new IllegalStateException(RESOURCE + " line " + lineNumber
                    + ": class and read tier must both be filled in: " + line);
            if (map.put(className, tier) != null)
                throw new IllegalStateException(RESOURCE + " line " + lineNumber
                    + ": '" + className + "' is declared twice.");
        }
        if (map.isEmpty())
            throw new IllegalStateException(RESOURCE + " parsed to no rows at all.");
        return Collections.unmodifiableMap(map);
    }
}
