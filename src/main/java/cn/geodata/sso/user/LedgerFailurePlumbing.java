package cn.geodata.sso.user;

import cn.geodata.sso.config.SsoProperties;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns "the security ledger failed" into the configured decision (P2-3, deploy gate 4).
 *
 * <p>Three policies, three shapes of answer:
 * <ul>
 *   <li>{@code FAIL_CLOSED} - rethrow {@link LedgerUnavailableException}. The provider catches it and
 *       refuses the login, so a broken audit table cannot buy unlimited password attempts.</li>
 *   <li>{@code DEGRADED_COUNTER} - count in {@link InMemoryFailureLedger} with the same threshold,
 *       window and lock duration. Availability is kept; the counter is per-JVM.</li>
 *   <li>{@code FAIL_OPEN} - log and answer the neutral value. This is the historical behaviour, kept
 *       only as an explicit, documented exception.</li>
 * </ul>
 */
final class LedgerFailurePlumbing {

    private static final Logger log = LoggerFactory.getLogger(LedgerFailurePlumbing.class);

    private final SsoProperties.Legacy.LedgerFailurePolicy policy;
    private final InMemoryFailureLedger memory;
    private final SsoProperties.Legacy config;

    LedgerFailurePlumbing(SsoProperties.Legacy.LedgerFailurePolicy policy,
                          InMemoryFailureLedger memory,
                          SsoProperties.Legacy config) {
        this.policy = policy;
        this.memory = memory;
        this.config = config;
    }

    /** A failed audit write: refuse, degrade to memory, or ignore. */
    void onWriteFailure(LegacyUserRepository repository, String username, String clientIp,
                        LedgerUnavailableException ex) {
        switch (policy) {
            case FAIL_CLOSED -> throw ex;
            case DEGRADED_COUNTER -> {
                Instant now = Instant.now();
                if (username != null && !username.isBlank()) {
                    memory.recordFailure(InMemoryFailureLedger.accountKey(username), now, window());
                }
                if (clientIp != null && !clientIp.isBlank()) {
                    memory.recordFailure(InMemoryFailureLedger.ipKey(clientIp), now, window());
                }
                log.warn("audit ledger write failed, counted in memory instead: {}", ex.getOperation());
            }
            default -> log.warn("audit ledger write failed and is ignored (fail-open): {}",
                    ex.getOperation());
        }
    }

    /** A failed lock write: refuse, record the lock in memory, or ignore. */
    void onLockWriteFailure(LegacyUserRepository repository, String username,
                            LedgerUnavailableException ex) {
        switch (policy) {
            case FAIL_CLOSED -> throw ex;
            case DEGRADED_COUNTER -> {
                if (username != null && !username.isBlank()) {
                    memory.recordLock(InMemoryFailureLedger.accountKey(username), Instant.now());
                }
                log.warn("lock ledger write failed, lock recorded in memory: {}", ex.getOperation());
            }
            default -> log.warn("lock ledger write failed and is ignored (fail-open): {}",
                    ex.getOperation());
        }
    }

    /** A failed failure-count read: refuse, answer from memory, or answer zero. */
    int onReadFailure(LegacyUserRepository repository, String username, String clientIp,
                      Instant since, LedgerUnavailableException ex, boolean byIp) {
        switch (policy) {
            case FAIL_CLOSED -> throw ex;
            case DEGRADED_COUNTER -> {
                Instant now = Instant.now();
                Duration window = Duration.between(since, now).isNegative() ? Duration.ZERO
                        : Duration.between(since, now);
                String key = byIp
                        ? InMemoryFailureLedger.ipKey(clientIp)
                        : InMemoryFailureLedger.accountKey(username);
                log.warn("audit ledger read failed, answered from memory: {}", ex.getOperation());
                return memory.countFailures(key, now, window);
            }
            default -> {
                log.warn("audit ledger read failed, answered 0 (fail-open): {}", ex.getOperation());
                return 0;
            }
        }
    }

    /** A failed lock read: refuse, answer from memory, or answer "not locked". */
    boolean onLockReadFailure(LegacyUserRepository repository, String username, Instant since,
                              LedgerUnavailableException ex) {
        switch (policy) {
            case FAIL_CLOSED -> throw ex;
            case DEGRADED_COUNTER -> {
                log.warn("lock ledger read failed, answered from memory: {}", ex.getOperation());
                return memory.isLocked(InMemoryFailureLedger.accountKey(username), Instant.now(),
                        config.getLockDuration());
            }
            default -> {
                log.warn("lock ledger read failed, answered 'not locked' (fail-open): {}",
                        ex.getOperation());
                return false;
            }
        }
    }

    private Duration window() {
        return config.getLockWindow() == null ? Duration.ofMinutes(30) : config.getLockWindow();
    }
}
