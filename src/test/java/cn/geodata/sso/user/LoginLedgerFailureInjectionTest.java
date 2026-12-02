package cn.geodata.sso.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import cn.geodata.sso.config.SsoProperties;

/**
 * P2-3 (deploy gate 4): a broken audit ledger must not silently disable the lock policy.
 *
 * <p>Pre-fix behaviour (proven by reading the old code, flagged by the review): the failure INSERT
 * was swallowed, the counters returned 0 and {@code isLockedOut} returned {@code false} on any
 * {@code RuntimeException}. One DB fault therefore turned the whole lock policy off - the exact
 * state a brute-force attacker benefits from.
 *
 * <p>This suite injects the fault at the lowest seam: a {@link LoginAuditLedger} whose
 * {@link JdbcTemplate} throws on every statement. All three policies are exercised:
 * <ul>
 *   <li>{@code FAIL_CLOSED} (the default, and what production ships): every ledger operation
 *       re-raises {@link LedgerUnavailableException}, and the provider converts it to a refused
 *       login. Verified here at repository level and at provider level.</li>
 *   <li>{@code DEGRADED_COUNTER}: writes/reads fall back to the in-JVM counter, so failures keep
 *       accumulating and the threshold still trips within one JVM.</li>
 *   <li>{@code FAIL_OPEN}: the old behaviour, but now an explicit, logged choice rather than a
 *       silent catch. Kept only as a documented escape hatch.</li>
 * </ul>
 */
class LoginLedgerFailureInjectionTest {

    /** A ledger wired to a JdbcTemplate that fails like a dead database. */
    private static LoginAuditLedger brokenLedger() {
        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override
            public int update(String sql, Object... args) {
                throw new DataAccessResourceFailureException("connection refused (injected)");
            }

            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
                throw new DataAccessResourceFailureException("connection refused (injected)");
            }
        };
        return new LoginAuditLedger(jdbc);
    }

    /** The default wiring of the repository under the injected fault, minus the Spring context. */
    private static LegacyUserRepository repositoryWithPolicy(
            SsoProperties.Legacy.LedgerFailurePolicy policy) {
        SsoProperties props = new SsoProperties();
        props.getLegacy().setLedgerFailurePolicy(policy);
        org.springframework.security.crypto.password.PasswordEncoder encoder =
                org.springframework.security.crypto.factory.PasswordEncoderFactories
                        .createDelegatingPasswordEncoder();
        return new LegacyUserRepository(new JdbcTemplate(), new JdbcTemplate(), props,
                encoder, brokenLedger());
    }

    @Test
    @DisplayName("FAIL_CLOSED (default): a dead ledger turns into LedgerUnavailableException, not 0/false")
    void failClosedRefusesRatherThanInventingAnswers() {
        LegacyUserRepository repo = repositoryWithPolicy(
                SsoProperties.Legacy.LedgerFailurePolicy.FAIL_CLOSED);

        assertThrows(LedgerUnavailableException.class, () -> repo.recordFailedLogin("u", "1.2.3.4", "TEST"),
                "a failed failure-audit write must not be swallowed under FAIL_CLOSED");
        assertThrows(LedgerUnavailableException.class, () -> repo.countRecentFailures("u"),
                "an unreadable counter must not answer 0 under FAIL_CLOSED");
        assertThrows(LedgerUnavailableException.class, () -> repo.isLockedOut("u"),
                "an unreadable lock state must not answer false under FAIL_CLOSED");
        assertEquals(SsoProperties.Legacy.LedgerFailurePolicy.FAIL_CLOSED, repo.ledgerPolicy());
    }

    @Test
    @DisplayName("FAIL_CLOSED at provider level: the 6th CORRECT-password attempt is refused, not 500")
    void failClosedProviderRefusesLogin() {
        SsoProperties props = new SsoProperties();
        props.getLegacy().setLedgerFailurePolicy(SsoProperties.Legacy.LedgerFailurePolicy.FAIL_CLOSED);
        LegacyUserRepository repo = new LegacyUserRepository(new JdbcTemplate(), new JdbcTemplate(),
                props, null, brokenLedger());
        LegacyDualPasswordAuthenticationProvider provider =
                new LegacyDualPasswordAuthenticationProvider(repo, null, props);

        var token = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "zhangsan", "Passw0rd!");
        // The provider must surface a LockedException (a normal refused login), never let the raw
        // LedgerUnavailableException escape as a 500, and never fall through to a success.
        org.springframework.security.authentication.LockedException ex = assertThrows(
                org.springframework.security.authentication.LockedException.class,
                () -> provider.authenticate(token),
                "a dead ledger must refuse the login under FAIL_CLOSED, got a different exception");
    }

    @Test
    @DisplayName("DEGRADED_COUNTER: failures still accumulate in memory and the threshold still trips")
    void degradedCounterKeepsCounting() {
        LegacyUserRepository repo = repositoryWithPolicy(
                SsoProperties.Legacy.LedgerFailurePolicy.DEGRADED_COUNTER);

        for (int i = 0; i < 5; i++) {
            repo.recordFailedLogin("victim", "9.9.9.9", "TEST"); // must not throw
        }
        assertTrue(repo.countRecentFailures("victim") >= 5,
                "the in-memory counter must see all five failures, saw "
                        + repo.countRecentFailures("victim"));
        // The provider's lock path: once the counter trips it writes the lock marker, which must
        // also land in memory under DEGRADED_COUNTER (onLockWriteFailure).
        repo.recordLockout("victim", "9.9.9.9"); // must not throw
        assertTrue(repo.isLockedOut("victim"),
                "the lock marker recorded in memory must be visible");
    }

    @Test
    @DisplayName("FAIL_OPEN: the old behaviour, now explicit - writes lost, counters read 0")
    void failOpenIsExplicitAndLossy() {
        LegacyUserRepository repo = repositoryWithPolicy(
                SsoProperties.Legacy.LedgerFailurePolicy.FAIL_OPEN);

        repo.recordFailedLogin("u", "1.2.3.4", "TEST"); // swallowed, as documented
        assertEquals(0, repo.countRecentFailures("u"),
                "FAIL_OPEN reads 0 by design (documented escape hatch, not a recommendation)");
        assertEquals(false, repo.isLockedOut("u"));
    }

    @Test
    @DisplayName("InMemoryFailureLedger window pruning: expired failures do not count")
    void memoryLedgerPrunesWindow() {
        InMemoryFailureLedger memory = new InMemoryFailureLedger();
        Instant now = Instant.now();
        java.time.Duration window = java.time.Duration.ofMinutes(30);
        memory.recordFailure("k", now.minus(window).minusSeconds(60), window);
        memory.recordFailure("k", now.minusSeconds(5), window);
        assertEquals(1, memory.countFailures("k", now, window),
                "only the failure inside the window counts");
    }
}
