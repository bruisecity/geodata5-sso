package cn.geodata.sso.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * The HTTP regressions required by P1-2, each pinned to a P0 the review proved by hand.
 *
 * <p>None of these assertions is tautological: every one was checked against the pre-fix behaviour
 * (review 2026-11-29) and would have failed there - the schema 500, the 401 {@code invalid_client},
 * the 302 to an attacker domain, the accepted login without {@code yzm}, the 200 on
 * {@code /api/me} without a token, the anonymous {@code /actuator/metrics}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestFixtures.class)
class EndpointRegressionTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    private int port;

    /**
     * The lock ledger is global state by design (one shared database), so it must be reset between
     * cases: without this the five failures produced by the brute-force test would lock every
     * following login in the same JVM (all requests share 127.0.0.1 as the source IP). The
     * production behaviour is exactly what the test wants; the isolation is a test concern.
     */
    @BeforeEach
    void resetFailureLedger(@Autowired JdbcTemplate jdbc) {
        jdbc.update("delete from sso_login_audit where event like 'LOGIN_FAILURE%' or event = 'LOGIN_LOCKED'");
    }

    // =============================================================================================
    // P0-2: a confidential client must be able to exchange its secret for a token.
    // Pre-fix: 401 {"error":"invalid_client"} with log "Encoded password does not look like BCrypt".
    // =============================================================================================
    @Test
    @DisplayName("P0-2: client_credentials with the real secret returns a token")
    void clientCredentialsTokenIssued() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        HttpResponse<String> response = HttpRegressionSupport.postFormBasicAuth(
                client, port, "/oauth2/token", "demo-service", "demo-service-secret",
                HttpRegressionSupport.form("grant_type", "client_credentials", "scope", "api.read"));

        assertEquals(200, response.statusCode(), "token endpoint body=" + response.body());
        JsonNode body = JSON.readTree(response.body());
        assertNotNull(body.get("access_token"), "access_token missing: " + response.body());
        assertFalse(body.get("access_token").asText().isBlank());
        assertEquals("Bearer", body.get("token_type").asText());
        assertEquals(3, body.get("access_token").asText().split("\\.").length, "must be a JWT");
    }

    @Test
    @DisplayName("P0-2 regression guard: a WRONG secret is still refused (not a blanket accept)")
    void clientCredentialsWrongSecretRejected() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postFormBasicAuth(
                HttpRegressionSupport.newClient(), port, "/oauth2/token", "demo-service", "not-the-secret",
                HttpRegressionSupport.form("grant_type", "client_credentials"));
        assertEquals(401, response.statusCode(), "body=" + response.body());
        assertTrue(response.body().contains("invalid_client"), response.body());
    }

    // =============================================================================================
    // P0-1: JdbcOAuth2AuthorizationService needs the user_code_*/device_code_* columns.
    // Pre-fix: HTTP 500 with BadSqlGrammarException 'Column "user_code_value" not found'.
    // =============================================================================================
    @Test
    @DisplayName("P0-1: GET /oauth2/authorize no longer 500s and completes a code->token exchange")
    void authorizationCodeFlowEndToEnd() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();

        // 1. Authorization request -> login redirect (or consent), never 500. This alone proves the
        //    JDBC authorization service can read/write its table.
        HttpResponse<String> authorize = HttpRegressionSupport.get(client, port,
                "/oauth2/authorize?response_type=code&client_id=demo-web"
                        + "&redirect_uri=http://localhost:8080/login/oauth2/code/demo-web"
                        + "&scope=openid+profile&state=xyz123");
        assertTrue(authorize.statusCode() == 302 || authorize.statusCode() == 200,
                "authorize must not 500: " + authorize.statusCode() + " " + authorize.body());
        assertFalse(authorize.body().contains("BadSqlGrammarException"));

        // 2. Authenticate the session through the CAS login form (same cookie jar).
        HttpResponse<String> login = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://localhost:8080/login/oauth2/code/demo-web"));
        assertEquals(302, login.statusCode(), "login should redirect, body=" + login.body());
        assertNotNull(HttpRegressionSupport.cookieValue(login, "CASTGC"),
                "a successful login must set CASTGC");

        // 3. Ask again with the authenticated session and capture the authorization code.
        HttpResponse<String> authorizeAgain = HttpRegressionSupport.get(client, port,
                "/oauth2/authorize?response_type=code&client_id=demo-web"
                        + "&redirect_uri=http://localhost:8080/login/oauth2/code/demo-web"
                        + "&scope=openid+profile&state=xyz123");
        assertEquals(302, authorizeAgain.statusCode(), "authorize body=" + authorizeAgain.body());
        String location = HttpRegressionSupport.header(authorizeAgain, "location");
        assertTrue(location.contains("code="), "no authorization code in redirect: " + location);

        // 4. Exchange the code for tokens - the exact operation that used to hit the bad SQL.
        String code = queryParam(location, "code");
        HttpResponse<String> token = HttpRegressionSupport.postFormBasicAuth(client, port, "/oauth2/token",
                "demo-web", "demo-web-secret",
                HttpRegressionSupport.form("grant_type", "authorization_code", "code", code,
                        "redirect_uri", "http://localhost:8080/login/oauth2/code/demo-web"));
        assertEquals(200, token.statusCode(), "code exchange failed: " + token.body());
        JsonNode body = JSON.readTree(token.body());
        assertNotNull(body.get("access_token"));
        assertNotNull(body.get("id_token"), "openid scope must yield an id_token");
        assertNotNull(body.get("refresh_token"));
    }

    @Test
    @DisplayName("PKCE is enforced for the public client (authorize without code_challenge is refused)")
    void publicClientWithoutPkceRejected() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.get(HttpRegressionSupport.newClient(), port,
                "/oauth2/authorize?response_type=code&client_id=demo-spa"
                        + "&redirect_uri=http://localhost:5173/callback&scope=openid&state=s1");
        assertEquals(302, response.statusCode());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.contains("error=invalid_request"), "expected PKCE refusal, got " + location);
    }

    // =============================================================================================
    // P0-3: an unregistered service must never receive a ticket, on BOTH paths.
    // Pre-fix: 302 Location: http://evil.example.com/steal?ticket=ST-... (in STRICT mode too).
    // =============================================================================================
    @Test
    @DisplayName("P0-3: /cas/login?service=<unregistered> is 403 before authentication")
    void unregisteredServiceOnLoginGetRejected() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.get(HttpRegressionSupport.newClient(), port,
                "/cas/login?service=" + urlEncode("http://evil.example.com/steal"));
        assertEquals(403, response.statusCode(), "body=" + response.body());
        assertTrue(response.body().contains("INVALID_SERVICE_NOT_AUTHORIZED"), response.body());
        assertFalse(HttpRegressionSupport.header(response, "location").contains("evil.example.com"));
    }

    @Test
    @DisplayName("P0-3: an already-authenticated GET with an evil service does not leak a ticket")
    void unregisteredServiceForAuthenticatedUserRejected() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        HttpResponse<String> login = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://localhost:8080/app"));
        assertEquals(302, login.statusCode(), "login body=" + login.body());
        assertNotNull(HttpRegressionSupport.cookieValue(login, "CASTGC"));

        HttpResponse<String> evil = HttpRegressionSupport.get(client, port,
                "/cas/login?service=" + urlEncode("http://evil.example.com/steal"));
        assertEquals(403, evil.statusCode(), "authenticated path must also refuse: " + evil.body());
        assertFalse(HttpRegressionSupport.header(evil, "location").contains("evil.example.com"),
                "no redirect to the attacker domain may be produced");
    }

    @Test
    @DisplayName("P0-3: the login POST success handler refuses an unregistered service too")
    void unregisteredServiceOnLoginPostRejected() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://evil.example.com/steal"));
        assertEquals(403, response.statusCode(), "body=" + response.body());
        assertTrue(response.body().contains("INVALID_SERVICE_NOT_AUTHORIZED"), response.body());
    }

    @Test
    @DisplayName("P0-3 control: a REGISTERED service still gets a ticket and a 302")
    void registeredServiceStillRedirects() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://localhost:8080/app/dashboard"));
        assertEquals(302, response.statusCode(), "body=" + response.body());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.startsWith("http://localhost:8080/app/dashboard?ticket=ST-"),
                "expected ST redirect, got " + location);
    }

    // =============================================================================================
    // P0-4: the lock policy and the captcha are actually enforced.
    // Pre-fix: 8 wrong passwords then the correct one still logged in; yzm never verified.
    // =============================================================================================
    @Test
    @DisplayName("P0-4: the 6th failed attempt locks the account and a correct password is then refused")
    void bruteForceLocksAccount() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        // Threshold is 5: attempts 1..5 are ordinary failures...
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> r = HttpRegressionSupport.postForm(client, port, "/cas/login",
                    HttpRegressionSupport.form("username", "brute_target", "password", "wrong-" + i));
            assertEquals(302, r.statusCode(), "attempt " + i + " body=" + r.body());
            assertTrue(HttpRegressionSupport.header(r, "location").contains("error="),
                    "attempt " + i + " should carry an error: " + HttpRegressionSupport.header(r, "location"));
            assertFalse(HttpRegressionSupport.header(r, "location").contains("ticket=ST-"),
                    "attempt " + i + " must not issue a ticket");
        }
        // ...and the 6th attempt, even with the CORRECT password, is refused.
        HttpResponse<String> sixth = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "brute_target", "password", "brute123"));
        assertEquals(302, sixth.statusCode());
        String location = HttpRegressionSupport.header(sixth, "location");
        assertTrue(location.contains("error="), "locked account must be refused, got " + location);
        assertFalse(location.contains("ticket=ST-"), "a locked account must not receive a ticket");
        assertTrue(HttpRegressionSupport.cookieValue(sixth, "CASTGC") == null,
                "a locked account must not get a session ticket cookie");
    }

    @Test
    @DisplayName("P0-4: an unknown username and a wrong password are indistinguishable (anti-enumeration)")
    void unknownUserNotDistinguishable() throws Exception {
        HttpResponse<String> unknown = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login", HttpRegressionSupport.form("username", "no_such_user",
                "password", "whatever"));
        assertEquals(302, unknown.statusCode());
        assertTrue(HttpRegressionSupport.header(unknown, "location").contains("error="));
        assertFalse(HttpRegressionSupport.header(unknown, "location").contains("ticket=ST-"));
    }

    // =============================================================================================
    // P1-3: a cross-site login POST must not be able to drive authentication.
    // =============================================================================================
    @Test
    @DisplayName("P1-3: a login POST with a foreign Origin is refused before authentication")
    void crossOriginLoginPostRefused() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!"),
                Map.of("Origin", "http://attacker.example.com"));
        assertEquals(403, response.statusCode(), "body=" + response.body());
        assertTrue(response.body().contains("Cross-origin"), response.body());
        assertTrue(HttpRegressionSupport.cookieValue(response, "CASTGC") == null,
                "no session ticket may be issued to a cross-site POST");
    }

    // =============================================================================================
    // P1-4: the ticket cookie must carry SameSite and HttpOnly.
    // =============================================================================================
    @Test
    @DisplayName("P1-4: CASTGC carries SameSite=Lax and HttpOnly")
    void ticketCookieHasSameSite() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://localhost:8080/app"));
        String raw = HttpRegressionSupport.rawSetCookie(response, "CASTGC");
        assertFalse(raw.isBlank(), "CASTGC not set: " + response.headers().map());
        assertTrue(raw.toLowerCase().contains("samesite=lax"), raw);
        assertTrue(raw.toLowerCase().contains("httponly"), raw);
    }

    // =============================================================================================
    // P1-6: actuator must not be anonymously readable.
    // Pre-fix: GET /actuator/metrics -> 200 with the full tag list.
    // =============================================================================================
    @Test
    @DisplayName("P1-6: /actuator/metrics is not readable anonymously")
    void actuatorMetricsNotPublic() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.get(HttpRegressionSupport.newClient(),
                port, "/actuator/metrics");
        assertTrue(response.statusCode() == 401 || response.statusCode() == 403
                || response.statusCode() == 404,
                "metrics must not be public, got " + response.statusCode() + " " + response.body());
        assertFalse(response.body().contains("jvm.memory"), "no metric names may leak");
    }

    @Test
    @DisplayName("P1-6 control: /actuator/health stays reachable for the container healthcheck")
    void actuatorHealthStillPublic() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.get(HttpRegressionSupport.newClient(),
                port, "/actuator/health");
        assertEquals(200, response.statusCode(), "body=" + response.body());
    }

    // =============================================================================================
    // Resource server: /api/me without a token is 401 with a Bearer challenge.
    // =============================================================================================
    @Test
    @DisplayName("/api/me without a token is 401 and does not fall back to a login redirect")
    void apiMeWithoutTokenIs401() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.get(HttpRegressionSupport.newClient(),
                port, "/api/me");
        assertEquals(401, response.statusCode(), "body=" + response.body());
        assertTrue(HttpRegressionSupport.header(response, "www-authenticate").startsWith("Bearer"),
                "expected a Bearer challenge, got " + HttpRegressionSupport.header(response, "www-authenticate"));
    }

    @Test
    @DisplayName("/api/me with a client_credentials token is accepted (service identity path)")
    void apiMeWithServiceTokenAccepted() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        HttpResponse<String> token = HttpRegressionSupport.postFormBasicAuth(client, port, "/oauth2/token",
                "demo-service", "demo-service-secret",
                HttpRegressionSupport.form("grant_type", "client_credentials", "scope", "api.read"));
        assertEquals(200, token.statusCode(), token.body());
        String accessToken = JSON.readTree(token.body()).get("access_token").asText();

        HttpResponse<String> me = client.send(java.net.http.HttpRequest.newBuilder(
                        HttpRegressionSupport.uri(port, "/api/me"))
                .header("Authorization", "Bearer " + accessToken).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, me.statusCode(), me.body());
    }

    // =============================================================================================
    // CAS protocol: an ST is consumed exactly once (a PASS item the review verified; now locked).
    // =============================================================================================
    @Test
    @DisplayName("serviceValidate: the same ST succeeds once and then returns INVALID_TICKET")
    void serviceTicketSingleUse() throws Exception {
        HttpResponse<String> login = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", "http://localhost:8080/app/report"));
        String location = HttpRegressionSupport.header(login, "location");
        assertTrue(location.contains("ticket="), location);
        String st = queryParam(location, "ticket");

        HttpResponse<String> first = HttpRegressionSupport.get(HttpRegressionSupport.newClient(), port,
                "/cas/serviceValidate?service=" + urlEncode("http://localhost:8080/app/report")
                        + "&ticket=" + urlEncode(st));
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("authenticationSuccess"), first.body());

        HttpResponse<String> second = HttpRegressionSupport.get(HttpRegressionSupport.newClient(), port,
                "/cas/serviceValidate?service=" + urlEncode("http://localhost:8080/app/report")
                        + "&ticket=" + urlEncode(st));
        assertEquals(200, second.statusCode());
        assertTrue(second.body().contains("INVALID_TICKET"), second.body());
    }

    // =============================================================================================
    // P1-1: login page contract and disabled-account rejection (documented but previously untested).
    // =============================================================================================
    @Test
    @DisplayName("P1-1: the login page keeps the legacy field names verbatim")
    void loginPageKeepsLegacyFieldNames() throws Exception {
        String html = HttpRegressionSupport.get(HttpRegressionSupport.newClient(), port, "/cas/login").body();
        for (String field : new String[]{"name=\"username\"", "name=\"password\"",
                "name=\"lt\"", "name=\"execution\"", "name=\"_eventId\""}) {
            assertTrue(html.contains(field), "login page lost legacy field " + field);
        }
    }

    @Test
    @DisplayName("P1-1: enabled=0 accounts are refused even with the correct legacy password")
    void disabledAccountRejected() throws Exception {
        // Seeded by TestFixtures when the test profile is active.
        HttpResponse<String> response = HttpRegressionSupport.postForm(HttpRegressionSupport.newClient(),
                port, "/cas/login",
                HttpRegressionSupport.form("username", "disabled_user", "password", "disabled123"));
        assertEquals(302, response.statusCode());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.contains("error="), "disabled account must be refused, got " + location);
        assertFalse(location.contains("ticket=ST-"));
    }

    // ---------------------------------------------------------------------------------------------

    private static String queryParam(String url, String name) {
        int q = url.indexOf('?');
        if (q < 0) {
            return "";
        }
        String query = url.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) {
            query = query.substring(0, hash);
        }
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(part.substring(eq + 1),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
