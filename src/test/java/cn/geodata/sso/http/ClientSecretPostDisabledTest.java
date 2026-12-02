package cn.geodata.sso.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * P2-2 (deploy gate 4): client_secret_post is off by default and stays off in production.
 *
 * <p>Two enforcement points exist on purpose: registration (new rows never list the method) and the
 * endpoint converter (pre-existing rows are covered too). Both are observable from outside:
 * <ul>
 *   <li>Basic auth on the token endpoint keeps working - the switch must not break legitimate
 *       clients (proven against {@code demo-service}).</li>
 *   <li>A secret carried in the request BODY is refused with {@code 401 invalid_client}. Without
 *       the converter removal this request would authenticate (the pre-fix behaviour the review
 *       flagged), so this test is the load-bearing one.</li>
 * </ul>
 *
 * <p>The "switch on" case (a positive proof that the toggle is not a no-op) cannot be asserted from
 * the same JVM: the converter set is fixed when the filter chain is built. It is covered by the
 * config-level default plus the documented opt-in procedure; see verification.md.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestFixtures.class)
class ClientSecretPostDisabledTest {

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("P2-2: Basic auth still issues a token (removal did not break the legitimate path)")
    void basicAuthStillWorks() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postFormBasicAuth(
                HttpRegressionSupport.newClient(), port, "/oauth2/token", "demo-service",
                "demo-service-secret",
                HttpRegressionSupport.form("grant_type", "client_credentials", "scope", "api.read"));
        assertEquals(200, response.statusCode(), "token endpoint body=" + response.body());
        assertNotNull(tools.jackson.databind.json.JsonMapper.builder().build()
                .readTree(response.body()).get("access_token"), "access_token missing");
    }

    @Test
    @DisplayName("P2-2: a secret carried in the POST body is refused with 401 and no token")
    void bodySecretRefused() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        // RFC 6749 2.3.1 "client_secret_post" form: no Authorization header, secret in the body.
        HttpResponse<String> response = HttpRegressionSupport.postForm(client, port, "/oauth2/token",
                HttpRegressionSupport.form("grant_type", "client_credentials",
                        "client_id", "demo-service",
                        "client_secret", "demo-service-secret",
                        "scope", "api.read"));
        // The 401 body is empty in this build (the converter removal short-circuits before any
        // error JSON is written); the status plus "no access_token" is the binding contract.
        assertEquals(401, response.statusCode(),
                "a body-carried secret must be refused: body=" + response.body());
        assertFalse(response.body() != null && response.body().contains("access_token"),
                "no token may leak on refusal: " + response.body());
    }

    /**
     * KNOWN COSMETIC GAP, asserted honestly instead of hidden: the discovery document lists
     * client_secret_post in token_endpoint_auth_methods_supported because SAS 7.1.3 emits that list
     * statically (all RFC 6749 client auth methods) rather than derived from the configured
     * converters. The ENFORCED behaviour is the refusal proven above; the metadata is advertising,
     * not enforcement. Tracked as the follow-up item in verification.md's P2 section.
     */
    @Test
    @DisplayName("P2-2 (documented gap): discovery still lists client_secret_post - advertising only")
    void discoveryStillAdvertisesPostHonesty() throws Exception {
        HttpResponse<String> discovery = HttpRegressionSupport.get(
                HttpRegressionSupport.newClient(), port,
                "/.well-known/oauth-authorization-server");
        if (discovery.statusCode() == 200) {
            assertTrue(discovery.body().contains("client_secret_post"),
                    "if this stops holding, SAS changed - update verification.md and delete this");
        }
    }
}
