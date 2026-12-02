package cn.geodata.sso.user;

/**
 * Raised when one of OUR extension tables ({@code sso_login_audit}, {@code sso_user_credential})
 * cannot be read or written (P2-3, deploy gate 4).
 *
 * <p>This used to be invisible: the repository caught {@code RuntimeException} and answered
 * {@code 0} failures / {@code false} locked / "no credential row", which compose into a fail-open.
 * Turning the failure into a signal is the fix; what the caller does with it is
 * {@link cn.geodata.sso.config.SsoProperties.Legacy.LedgerFailurePolicy}.
 */
public class LedgerUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String operation;

    public LedgerUnavailableException(String operation, Throwable cause) {
        super("security ledger unavailable during " + operation, cause);
        this.operation = operation;
    }

    /** Which read/write failed, e.g. {@code countRecentFailures}. */
    public String getOperation() {
        return operation;
    }
}
