package cn.geodata.sso.cas.web;

import cn.geodata.sso.cas.captcha.CaptchaService;
import cn.geodata.sso.config.SsoProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Actually verifies the captcha (P0-4 fix, quality review 2026-11-29).
 *
 * <p>The review proved {@code CaptchaService.verify()} had <em>zero</em> callers in the whole project:
 * the login page rendered a {@code yzm} input, {@code sso.cas.login-page.captcha-required: true} was
 * set in the production profile, and a login without {@code yzm} still succeeded and issued a ticket.
 * A captcha that is drawn but never checked is worse than none - it looks like a control and blocks
 * nothing.
 *
 * <p>Runs before the authentication filter, only on login POSTs, and only when the page is really
 * showing the captcha ({@code captcha-required} and not bypassed for the local profile). On failure
 * the browser is sent back to the prefix it used (T-14) with the same error channel the credential
 * failure uses, and the challenge is consumed so it cannot be replayed.
 */
public class CasCaptchaValidationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CasCaptchaValidationFilter.class);

    private final CaptchaService captcha;

    private final SsoProperties props;

    private final List<String> loginPaths;

    public CasCaptchaValidationFilter(CaptchaService captcha, SsoProperties props, List<String> loginPaths) {
        this.captcha = captcha;
        this.props = props;
        this.loginPaths = List.copyOf(loginPaths);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!captchaEnforced()
                || !"POST".equalsIgnoreCase(request.getMethod())
                || !loginPaths.contains(pathWithinApplication(request))) {
            chain.doFilter(request, response);
            return;
        }

        HttpSession session = request.getSession(false);
        String supplied = request.getParameter("yzm");
        if (captcha.verify(session, supplied)) {
            chain.doFilter(request, response);
            return;
        }

        log.debug("captcha verification failed for login POST (supplied={})", supplied == null ? "<none>" : "present");
        String service = request.getParameter("service");
        String redirect = CasLoginPrefixRewriteFilter.prefixOf(request) + "/login?error="
                + URLEncoder.encode("验证码错误或已失效", StandardCharsets.UTF_8);
        if (service != null && !service.isBlank()) {
            redirect += "&service=" + URLEncoder.encode(service, StandardCharsets.UTF_8);
        }
        response.sendRedirect(redirect);
    }

    /** Same predicate the login page uses to decide whether to render the {@code yzm} field. */
    private boolean captchaEnforced() {
        return props.getCas().getLoginPage().isCaptchaRequired()
                && !props.getCas().getLoginPage().isCaptchaBypassForLocalProfile();
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}
