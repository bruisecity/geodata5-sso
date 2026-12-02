package cn.geodata.sso.user;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-process fallback for the failure ledger, used only when the database ledger is unusable and
 * {@code sso.legacy.ledger-failure-policy: DEGRADED_COUNTER} is selected (P2-3, deploy gate 4).
 *
 * <p>It applies the same three knobs as the SQL ledger - threshold, window, lock duration - so
 * switching the policy does not change the lock semantics, only where the counting happens. Two
 * keys per attempt mirror the SQL implementation: {@code u:<username>} and {@code ip:<ip>}, because
 * a per-account-only counter can be sidestepped by enumerating usernames and a per-IP-only counter
 * can be sidestepped by distributing the attack.
 *
 * <p><strong>Scope honesty:</strong> this is JVM-local state. It is exact for one instance (the
 * current deployment shape) and per-instance behind a load balancer, i.e. N instances effectively
 * let an attacker have N x threshold attempts. That is still bounded, unlike the zero the SQL path
 * used to return, and it is the reason {@code FAIL_CLOSED} - not this - is the default: a counter
 * that cannot be shared is a safety net, not the design.
 */
public class InMemoryFailureLedger {

    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final Map<String, Instant> locks = new ConcurrentHashMap<>();

    static String accountKey(String username) {
        return "u:" + (username == null ? "" : username);
    }

    static String ipKey(String clientIp) {
        return "ip:" + (clientIp == null ? "" : clientIp);
    }

    /** Records one failed attempt, pruning entries that fell out of the window. */
    public void recordFailure(String key, Instant now, Duration window) {
        Deque<Instant> queue = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(now);
            prune(queue, now, window);
        }
    }

    /** Counts failures still inside the window; entries older than the window are dropped. */
    public int countFailures(String key, Instant now, Duration window) {
        Deque<Instant> queue = failures.get(key);
        if (queue == null) {
            return 0;
        }
        synchronized (queue) {
            prune(queue, now, window);
            return queue.size();
        }
    }

    /** Records the moment the lock was applied. */
    public void recordLock(String key, Instant now) {
        locks.put(key, now);
    }

    /** True while the key is inside its lock duration, measured from the lock event. */
    public boolean isLocked(String key, Instant now, Duration lockDuration) {
        Instant at = locks.get(key);
        if (at == null) {
            return false;
        }
        if (now.isAfter(at.plus(lockDuration))) {
            locks.remove(key, at);
            return false;
        }
        return true;
    }

    /** Drops all state; test-only so each case starts from an empty ledger. */
    public void clear() {
        failures.clear();
        locks.clear();
    }

    private static void prune(Deque<Instant> queue, Instant now, Duration window) {
        Instant oldest = now.minus(window);
        while (!queue.isEmpty() && !queue.peekFirst().isAfter(oldest)) {
            queue.removeFirst();
        }
    }
}
