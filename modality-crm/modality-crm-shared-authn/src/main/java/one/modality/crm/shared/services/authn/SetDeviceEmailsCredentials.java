package one.modality.crm.shared.services.authn;

/**
 * A platform super administrator choosing whether a platform super administrator (themselves or a colleague) receives
 * the emails about other people's sign-in devices (V0205). It changes no right: the requests stay on the dashboard.
 *
 * @param enabled true to receive them; null is refused, never guessed
 *
 * @author Claude Code
 */
public record SetDeviceEmailsCredentials(Object accountId, Boolean enabled) {
}
