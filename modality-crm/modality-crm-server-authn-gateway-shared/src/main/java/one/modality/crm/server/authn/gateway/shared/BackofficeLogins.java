package one.modality.crm.server.authn.gateway.shared;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Per-person back-office logins such as {@code tsalden@manjushri} (managers' decision, November 2026;
 * docs/security/backoffice-logins.md).
 *
 * <p>A login lives in {@code frontend_account.username}, like an email address does, and is told apart from one by
 * its SHAPE alone: something, an {@code @}, then a suffix with no dot. No address anybody can receive mail at looks
 * like that, and none of the 49,664 staging usernames did when this was introduced (2026-11-30). So there is no flag
 * column that could disagree with the username, and nothing a client could write to turn an account into a login.
 *
 * <p>Two rules, deliberately different:
 * <ul>
 *   <li>{@link #isLogin} — the broad one, used to RECOGNISE: anything of the shape. Must stay identical to
 *       {@code is_backoffice_login()} in V0187, which the database's triggers and unique index use.</li>
 *   <li>{@link #isValidNewLogin} — the strict one, used only when a login is CREATED: lower case, letters, digits,
 *       {@code . _ -}, at most {@value #MAX_LENGTH} characters ({@code magic_link.email} is varchar(64), and the
 *       login is what a recovery link is keyed by).</li>
 * </ul>
 *
 * <p>The mailbox of a login account is its owner person's email, not the username: see {@link AccountMailbox}.
 *
 * @author Claude Code
 */
public final class BackofficeLogins {

    public static final int MAX_LENGTH = 64;

    private static final Pattern SHAPE = Pattern.compile("^[^@]+@[^@.]+$");
    private static final Pattern STRICT = Pattern.compile("^[a-z0-9][a-z0-9._-]*@[a-z0-9][a-z0-9-]*$");

    private BackofficeLogins() {}

    /** Is this username a back-office login rather than an email address? {@code null} is not. */
    public static boolean isLogin(String username) {
        return username != null && SHAPE.matcher(username).matches();
    }

    /** The spelling a login is stored and compared under: trimmed and lower-cased. {@code null} stays {@code null}. */
    public static String canonical(String login) {
        return login == null ? null : login.trim().toLowerCase(Locale.ROOT);
    }

    /** May this (already {@link #canonical canonical}) value be given to a new login account? */
    public static boolean isValidNewLogin(String login) {
        return login != null && login.length() <= MAX_LENGTH && STRICT.matcher(login).matches();
    }
}
