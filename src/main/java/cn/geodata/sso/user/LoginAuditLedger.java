package cn.geodata.sso.user;

import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Thin seam over the audit table's four queries (P2-3, deploy gate 4).
 *
 * <p>Why a separate class: the fail-open defect lived in {@code LegacyUserRepository}'s
 * {@code catch (RuntimeException) { return 0; }}. Those catches have to be turned into an explicit
 * failure signal, and the behaviour under that signal has to be provable by fault injection - which
 * is impossible while the SQL and the try/catch are welded into one class. Here the only job is the
 * SQL; {@code LegacyUserRepository} decides what a failure means.
 *
 * <p>Every method either answers the real value or throws {@link LedgerUnavailableException}; none
 * of them invents a "safe" default.
 */
@Component
public class LoginAuditLedger {

    private final JdbcTemplate jdbc;

    public LoginAuditLedger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String username, String event, String clientIp) {
        try {
            jdbc.update(
                    "insert into sso_login_audit (username, event, client_ip, occurred_at) values (?, ?, ?, now())",
                    username, event, clientIp);
        } catch (RuntimeException ex) {
            throw new LedgerUnavailableException("insert " + event, ex);
        }
    }

    public int countFailuresForUsername(String username, Instant since) {
        try {
            Integer n = jdbc.queryForObject(
                    "select count(*) from sso_login_audit "
                            + "where username = ? and event like 'LOGIN_FAILURE%' and occurred_at > ?",
                    Integer.class, username, java.sql.Timestamp.from(since));
            return n == null ? 0 : n;
        } catch (RuntimeException ex) {
            throw new LedgerUnavailableException("countRecentFailures", ex);
        }
    }

    public int countFailuresForIp(String clientIp, Instant since) {
        try {
            Integer n = jdbc.queryForObject(
                    "select count(*) from sso_login_audit "
                            + "where client_ip = ? and event like 'LOGIN_FAILURE%' and occurred_at > ?",
                    Integer.class, clientIp, java.sql.Timestamp.from(since));
            return n == null ? 0 : n;
        } catch (RuntimeException ex) {
            throw new LedgerUnavailableException("countRecentFailuresFromIp", ex);
        }
    }

    public boolean lockRecorded(String username, Instant since) {
        try {
            Integer n = jdbc.queryForObject(
                    "select count(*) from sso_login_audit where username = ? and event = 'LOGIN_LOCKED' "
                            + "and occurred_at > ?",
                    Integer.class, username, java.sql.Timestamp.from(since));
            return n != null && n > 0;
        } catch (RuntimeException ex) {
            throw new LedgerUnavailableException("isLockedOut", ex);
        }
    }
}
