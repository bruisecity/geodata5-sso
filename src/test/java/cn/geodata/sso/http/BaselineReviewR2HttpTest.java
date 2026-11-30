package cn.geodata.sso.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Boundary tests demanded by the re-review of 2026-11-30 (task 7713440057486494731).
 *
 * <p>Every case here corresponds to a defect that was <em>live</em> while the previous suite was
 * 33/33 green. That is the whole point of the file: the old suite proved the features existed, not
 * that the boundaries were correct. Each assertion below is written so it fails on the pre-fix
 * implementation:
 * <ul>
 *   <li>{@link #sameOriginPostWithOriginHeaderIssuesTicket()} - pre-fix: {@code Set.of(expected, 80,
 *       80)} threw a swallowed {@code IllegalArgumentException}, so every browser login POST (all of
 *       which send {@code Origin}) got 403.</li>
 *   <li>{@link #lockThresholdIsFiveNotLower()} / {@link #fifthFailureLocksAndSixthIsRefused()} -
 *       pre-fix: the provider ran twice per attempt, so 3 attempts produced 5 counted rows and the
 *       account locked two attempts early; audit rows were 2:1 against the failure count.</li>
 *   <li>{@link #unknownUserAttemptsAreAudited()} - pre-fix: {@code orElseThrow} fired before any
 *       audit write, so username enumeration produced zero rows and the per-IP counter never moved
 *       (the re-review measured {@code ghost_rows = 0}).</li>
 *   <li>{@link #sessionCookieHasSameSite()} - pre-fix: only {@code CASTGC} carried SameSite.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestFixtures.class)
class BaselineReviewR2HttpTest {

    private static final String REGISTERED_SERVICE = "http://localhost:8080/app/dashboard";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    /**
     * The lock ledger is one shared database and all requests share 127.0.0.1 as source IP, so a
     * previous case's failures would trip the per-IP counter for the next one. Production behaviour
     * is what we want; resetting between cases is test isolation only.
     */
    @BeforeEach
    void resetFailureLedger() {
        jdbc.update("delete from sso_login_audit where event like 'LOGIN_FAILURE%' or event = 'LOGIN_LOCKED'");
    }

    // =============================================================================================
    // P0-新1: a same-origin browser login POST must be able to authenticate.
    // Pre-fix: 403 "Cross-origin login submission refused" for Origin http://localhost:<port>,
    // because Set.of(expected, 80, 80) is a guaranteed duplicate-element IllegalArgumentException
    // that isSameOrigin swallowed -> "not same origin" -> every browser login blocked.
    // =============================================================================================
    @Test
    @DisplayName("P0-新1: POST /cas/login with a same-origin Origin header issues an ST")
    void sameOriginPostWithOriginHeaderIssuesTicket() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(
                HttpRegressionSupport.newClient(), port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", REGISTERED_SERVICE),
                Map.of("Origin", "http://localhost:" + port));

        assertEquals(302, response.statusCode(),
                "a same-origin browser POST must not be refused: " + response.statusCode() + " " + response.body());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.startsWith(REGISTERED_SERVICE + "?ticket=ST-"),
                "expected an ST redirect, got " + location);
        assertFalse(location.contains("error="), location);
        assertNotNull(HttpRegressionSupport.cookieValue(response, "CASTGC"),
                "a successful same-origin login must set CASTGC");
    }

    @Test
    @DisplayName("P0-新1: a same-origin Referer (no Origin) is accepted as well")
    void sameOriginPostWithRefererIssuesTicket() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(
                HttpRegressionSupport.newClient(), port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", REGISTERED_SERVICE),
                Map.of("Referer", "http://localhost:" + port + "/cas/login"));

        assertEquals(302, response.statusCode(), "body=" + response.body());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.contains("ticket=ST-"), "expected an ST redirect, got " + location);
    }

    @Test
    @DisplayName("P0-新1 control: a different host is still refused (the gate was not simply removed)")
    void foreignHostStillRefused() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(
                HttpRegressionSupport.newClient(), port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", REGISTERED_SERVICE),
                Map.of("Origin", "http://localhost:" + (port + 1)));

        assertEquals(403, response.statusCode(), "body=" + response.body());
        assertTrue(response.body().contains("Cross-origin"), response.body());
        assertTrue(HttpRegressionSupport.cookieValue(response, "CASTGC") == null);
    }

    // =============================================================================================
    // P0-新2: the lock threshold must be exactly the configured 5, with one audit row per failure.
    // Pre-fix: provider registered twice -> 2 rows per attempt -> lock tripped on the 3rd attempt.
    // =============================================================================================
    @Test
    @DisplayName("P0-新2: 4 failures do NOT lock, and the ledger holds exactly 4 rows (1:1 not 2:1)")
    void lockThresholdIsFiveNotLower() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        for (int i = 1; i <= 4; i++) {
            HttpResponse<String> r = HttpRegressionSupport.postForm(client, port, "/cas/login",
                    HttpRegressionSupport.form("username", "lock_probe", "password", "wrong-" + i));
            assertEquals(302, r.statusCode(), "attempt " + i);
            assertTrue(HttpRegressionSupport.header(r, "location").contains("error="),
                    "attempt " + i + " should fail: " + HttpRegressionSupport.header(r, "location"));
        }

        // One row per failed attempt. Pre-fix this was 8 (two provider executions each).
        assertEquals(4, failureRows("lock_probe"),
                "audit rows must be 1:1 with failed attempts, not 2:1");

        // The 5th attempt with the CORRECT password must still succeed: the threshold is 5, and a
        // doubled counter would already have locked this account after the 3rd failure.
        HttpResponse<String> ok = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "lock_probe", "password", "probe123",
                        "service", REGISTERED_SERVICE));
        assertEquals(302, ok.statusCode());
        String location = HttpRegressionSupport.header(ok, "location");
        assertTrue(location.contains("ticket=ST-"),
                "4 failures must not lock a threshold-5 account, got " + location);
        assertEquals(4, failureRows("lock_probe"), "the successful attempt must not add a failure row");
    }

    @Test
    @DisplayName("P0-新2: the 5th failure locks the account and the 6th correct password is refused")
    void fifthFailureLocksAndSixthIsRefused() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> r = HttpRegressionSupport.postForm(client, port, "/cas/login",
                    HttpRegressionSupport.form("username", "lock_probe2", "password", "wrong-" + i));
            assertEquals(302, r.statusCode(), "attempt " + i);
            String location = HttpRegressionSupport.header(r, "location");
            assertTrue(location.contains("error="), "attempt " + i + " body=" + r.body());
            assertFalse(location.contains("ticket=ST-"), "attempt " + i + " must not issue a ticket");
        }
        assertEquals(5, failureRows("lock_probe2"), "five attempts must produce exactly five rows");

        HttpResponse<String> sixth = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "lock_probe2", "password", "probe123",
                        "service", REGISTERED_SERVICE));
        assertEquals(302, sixth.statusCode());
        String location = HttpRegressionSupport.header(sixth, "location");
        assertFalse(location.contains("ticket=ST-"),
                "the 6th attempt with the CORRECT password must be refused, got " + location);
        assertTrue(HttpRegressionSupport.cookieValue(sixth, "CASTGC") == null,
                "a locked account must not receive a session ticket cookie");
        assertEquals(1, lockRows("lock_probe2"),
                "exactly one LOGIN_LOCKED row: the lock is recorded once, not once per provider run");
    }

    // =============================================================================================
    // P1-6: username enumeration must leave a trace, otherwise the per-IP counter is blind.
    // Pre-fix: ghost_rows = 0 after unknown-user attempts (orElseThrow fired before recordFailure).
    // =============================================================================================
    @Test
    @DisplayName("P1-6: attempts on a non-existent username are audited (ghost rows are gone)")
    void unknownUserAttemptsAreAudited() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        for (String ghost : List.of("ghost_a", "ghost_b")) {
            HttpResponse<String> r = HttpRegressionSupport.postForm(client, port, "/cas/login",
                    HttpRegressionSupport.form("username", ghost, "password", "whatever"));
            assertEquals(302, r.statusCode());
            assertTrue(HttpRegressionSupport.header(r, "location").contains("error="));
        }
        assertEquals(2, jdbc.queryForObject(
                        "select count(*) from sso_login_audit where username like 'ghost_%' "
                                + "and event like 'LOGIN_FAILURE%'",
                        Integer.class),
                "each unknown-user attempt must write exactly one audit row");
        assertTrue(jdbc.queryForObject(
                        "select count(*) from sso_login_audit where username like 'ghost_%'", Integer.class) == 2,
                "and nothing else (no extra row per attempt)");
    }

    // =============================================================================================
    // P2-1: the servlet session cookie must carry SameSite=Lax like CASTGC, so a cross-site POST
    // cannot ride an existing session.
    // =============================================================================================
    @Test
    @DisplayName("P2-1: JSESSIONID carries SameSite=Lax")
    void sessionCookieHasSameSite() throws Exception {
        // Any endpoint that starts a session will do; the captcha image is the cheapest one and it is
        // the first thing the login page touches.
        HttpResponse<String> response = HttpRegressionSupport.get(
                HttpRegressionSupport.newClient(), port, "/captcha.jpg");
        assertEquals(200, response.statusCode());
        String raw = HttpRegressionSupport.rawSetCookie(response, "JSESSIONID");
        assertFalse(raw.isBlank(), "no JSESSIONID was set: " + response.headers().map());
        assertTrue(raw.toLowerCase().contains("samesite=lax"), raw);
        assertTrue(raw.toLowerCase().contains("httponly"), raw);
    }

    // ---------------------------------------------------------------------------------------------

    private int failureRows(String username) {
        return jdbc.queryForObject(
                "select count(*) from sso_login_audit where username = ? and event like 'LOGIN_FAILURE%'",
                Integer.class, username);
    }

    private int lockRows(String username) {
        return jdbc.queryForObject(
                "select count(*) from sso_login_audit where username = ? and event = 'LOGIN_LOCKED'",
                Integer.class, username);
    }
}
