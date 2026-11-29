package cn.geodata.sso.config;

import cn.geodata.sso.cas.protocol.CasFailureCode;
import cn.geodata.sso.cas.protocol.CasResponseRenderer;
import cn.geodata.sso.cas.service.CasServiceRegistry;
import cn.geodata.sso.cas.ticket.CasTicket;
import cn.geodata.sso.cas.ticket.CasTicketRegistry;
import cn.geodata.sso.cas.web.CookieAttributes;
import cn.geodata.sso.user.CasUserPrincipal;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

/**
 * On a successful login, behave like the legacy webflow: if a {@code service} was supplied, mint an
 * ST, set the {@code CASTGC} cookie and 302 back to {@code service?ticket=ST-...}. Without a
 * {@code service}, simply return to the login endpoint in its authenticated form.
 *
 * <p>This handler exists because the legacy redirect targets are dynamic (the service URL comes
 * from the request), which the declarative {@code defaultSuccessUrl} cannot express.
 *
 * <p>P0-3 fix (quality review 2026-11-29): the handler used to sign a ticket for <em>any</em> service
 * string. The successful-login POST was therefore the second (and worse) bypass of the registry -
 * a cross-site form post or a crafted login URL could hand a valid ST for an arbitrary external
 * domain to the attacker, in STRICT mode too. The registry check now precedes ticket issuance, and
 * the response is the CAS {@code INVALID_SERVICE_NOT_AUTHORIZED} profile failure - not a redirect,
 * which is what makes the difference between "reject" and "leak".
 */
@Component
public class CasServiceTicketSuccessHandler implements AuthenticationSuccessHandler {

    private final CasTicketRegistry tickets;
    private final SsoProperties props;
    private final CasServiceRegistry services;
    private final CasResponseRenderer renderer;

    public CasServiceTicketSuccessHandler(CasTicketRegistry tickets, SsoProperties props,
                                         CasServiceRegistry services, CasResponseRenderer renderer) {
        this.tickets = tickets;
        this.props = props;
        this.services = services;
        this.renderer = renderer;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException, ServletException {
        // Send the browser back to the prefix it actually used (T-14): a client that posted to
        // /cas/login must not be bounced to /login, because it may be mounted with only one prefix.
        String loginUrl = cn.geodata.sso.cas.web.CasLoginPrefixRewriteFilter.prefixOf(request) + "/login";
        String service = request.getParameter("service");
        if (!(authentication.getPrincipal() instanceof CasUserPrincipal principal)) {
            response.sendRedirect(loginUrl);
            return;
        }

        if (service == null || service.isBlank()) {
            response.sendRedirect(loginUrl);
            return;
        }

        // P0-3: never issue a ticket for a service the registry did not authorize.
        if (!isAuthorizedRedirect(service)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(CasResponseRenderer.FAILURE_CONTENT_TYPE);
            response.getWriter().write(renderer.serviceValidationFailure(
                    CasFailureCode.INVALID_SERVICE_NOT_AUTHORIZED,
                    "Service [" + service + "] is not authorized"));
            return;
        }

        // Reuse the live TGT when the cookie is present, otherwise mint one and set the cookie.
        String existing = CookieAttributes.read(request, props.getCas().getTicketCookieName());
        CasTicket tgt = existing == null ? null : tickets.touchTicketGrantingTicket(existing).orElse(null);
        if (tgt == null) {
            tgt = tickets.createTicketGrantingTicket(principal.getUsername(), principal.getAttributes());
            setCookie(response, request, tgt.getId());
        }

        CasTicket st = tickets.createServiceTicket(service, tgt, true);
        response.sendRedirect(appendTicket(service, st.getId()));
    }

    /** Absolute http(s) URL <em>and</em> allowed by the registry. Fails closed. */
    private boolean isAuthorizedRedirect(String service) {
        String lower = service.toLowerCase();
        boolean absolute = lower.startsWith("http://") || lower.startsWith("https://");
        return absolute && !service.contains(" ") && services.isAllowed(service);
    }

    private void setCookie(HttpServletResponse response, HttpServletRequest request, String tgtId) {
        jakarta.servlet.http.Cookie cookie = new jakarta.servlet.http.Cookie(
                props.getCas().getTicketCookieName(), tgtId);
        cookie.setPath(props.getCas().getTicketCookiePath() == null || props.getCas().getTicketCookiePath().isBlank()
                ? "/" : props.getCas().getTicketCookiePath());
        cookie.setHttpOnly(true);
        // P1-4 fix: SameSite=Lax plus a production-forced Secure flag. Without SameSite, a cross-site
        // POST could carry the session cookie along with the forged login (see SecurityConfig P1-3).
        CookieAttributes.applySecurity(cookie, request, props);
        cookie.setMaxAge((int) props.getCas().getTicketGrantingTicketMaxLifetime().toSeconds());
        response.addCookie(cookie);
    }

    /** Same rule as {@link cn.geodata.sso.cas.web.CasEndpointController#appendQuery}: keep parameters. */
    static String appendTicket(String service, String st) {
        int hash = service.indexOf('#');
        String base = hash >= 0 ? service.substring(0, hash) : service;
        String fragment = hash >= 0 ? service.substring(hash) : "";
        String sep = base.contains("?") ? (base.endsWith("?") || base.endsWith("&") ? "" : "&") : "?";
        return base + sep + "ticket=" + st + fragment;
    }
}
