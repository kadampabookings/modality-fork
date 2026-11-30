package one.modality.crm.server.authn.gateway.shared;

import dev.webfx.platform.async.Future;

/**
 * Where mail for an account goes (V0187's {@code account_mailbox()}, from the Java side).
 *
 * <p>For an ordinary account the username IS the mailbox, and nothing changes. For a back-office login account
 * ({@link BackofficeLogins#isLogin}) the username is a login that receives no mail, and the mailbox is the owner
 * person's email — which several logins may share (a centre's office address), so it cannot live in the unique
 * username column.
 *
 * <p>Callers that mail an account by its username go through {@link #forUsername} at the point of sending, so every
 * mail keyed by a login reaches a real inbox, and a login account whose owner has no email gets nothing rather
 * than a mail to an address that does not exist.
 *
 * @author Claude Code
 */
public final class AccountMailbox {

    private static final String MAILBOX_BY_USERNAME_SQL =
        "select public.account_mailbox(fa.id) from frontend_account fa" +
        " where fa.corporation_id = 1 and lower(fa.username) = lower($1) order by fa.id limit 1";

    private AccountMailbox() {}

    /**
     * The address to write to for the account signing in as {@code username}: the username itself unless it is a
     * back-office login, else the login account's owner email, or {@code null} when there is none (nothing must be
     * sent then). Never fails: a read error resolves to {@code null}, so a mail is skipped rather than misdirected.
     */
    public static Future<String> forUsername(String username) {
        if (!BackofficeLogins.isLogin(username))
            return Future.succeededFuture(username);
        return RawSql.query(MAILBOX_BY_USERNAME_SQL, BackofficeLogins.canonical(username))
            .map(result -> result.getRowCount() == 1 ? blankToNull((String) result.getValue(0, 0)) : null)
            .recover(e -> Future.succeededFuture(null));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
