package cn.geodata.sso.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/**
 * P0-4: the captcha must actually be enforced when the deployment asks for it.
 *
 * <p>Runs in its own context because enforcement is configuration-driven: the shared test profile
 * disables the captcha so every other login test does not have to solve one. Here it is switched on
 * exactly as production does it ({@code captcha-required: true} with the local bypass off), and the
 * pre-fix behaviour was that both cases below logged in successfully and issued a ticket - the
 * challenge was drawn, stored and never verified.
 *
 * <p>Deliberately not a MockMvc test: the challenge lives in the servlet session, and the whole
 * question is whether a real browser session with/without the right {@code yzm} gets a ticket.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "sso.cas.login-page.captcha-required=true",
                "sso.cas.login-page.captcha-bypass-for-local-profile=false"
        })
@ActiveProfiles("test")
class CaptchaEnforcementTest {

    private static final String REGISTERED_SERVICE = "http://localhost:8080/app/dashboard";

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("captcha enforced: a login POST without yzm is refused and issues no ticket")
    void missingCaptchaRefused() throws Exception {
        HttpResponse<String> response = HttpRegressionSupport.postForm(
                HttpRegressionSupport.newClient(), port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", REGISTERED_SERVICE));

        assertEquals(302, response.statusCode(), "body=" + response.body());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.contains("error="), "must be refused, got " + location);
        assertFalse(location.contains("ticket=ST-"), "no ticket may be issued without a captcha");
        assertTrue(HttpRegressionSupport.cookieValue(response, "CASTGC") == null,
                "no session ticket cookie without a captcha");
    }

    @Test
    @DisplayName("captcha enforced: a wrong yzm is refused even though the password is correct")
    void wrongCaptchaRefused() throws Exception {
        HttpClient client = HttpRegressionSupport.newClient();
        // Establish the session and the challenge exactly as the login page does.
        HttpResponse<String> image = HttpRegressionSupport.get(client, port, "/captcha.jpg");
        assertEquals(200, image.statusCode(), "captcha image must render");

        HttpResponse<String> response = HttpRegressionSupport.postForm(client, port, "/cas/login",
                HttpRegressionSupport.form("username", "zhangsan", "password", "Passw0rd!",
                        "service", REGISTERED_SERVICE, "yzm", "ZZZZZZ"));

        assertEquals(302, response.statusCode(), "body=" + response.body());
        String location = HttpRegressionSupport.header(response, "location");
        assertTrue(location.contains("error="), "wrong captcha must be refused, got " + location);
        assertFalse(location.contains("ticket=ST-"),
                "a wrong captcha must not issue a ticket even with a valid password");
        assertTrue(HttpRegressionSupport.cookieValue(response, "CASTGC") == null);
    }
}
