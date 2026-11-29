package cn.geodata.sso.cas.web;

import cn.geodata.sso.config.SsoProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Cookie hardening shared by the CAS endpoints (P1-4 fix, quality review 2026-11-29).
 *
 * <p>The review measured {@code CASTGC=...; Max-Age=28800; Path=/; HttpOnly} on the login redirect:
 * no {@code SameSite}, and {@code Secure} only when {@code request.isSecure()} happened to be true
 * (which it never is behind TLS-terminating proxies that do not forward the scheme). Combined with
 * CSRF being disabled for the legacy login form, that let a cross-site POST both authenticate and
 * receive a ticket-granting cookie.
 *
 * <p>Servlet 6 exposes {@link Cookie#setAttribute(String, String)}, which is the only standard way to
 * emit {@code SameSite}; there is no typed setter. {@code Lax} (not {@code Strict}) is deliberate:
 * legacy clients land on {@code /login?service=...} via a cross-site redirect from their own
 * application, and {@code Strict} would drop the session on that navigation.
 */
public final class CookieAttributes {

    private CookieAttributes() {
    }

    /** Reads a cookie by name, or null. */
    public static String read(HttpServletRequest request, String name) {
        if (request.getCookies() == null) {
            return null;
        }
        for (Cookie c : request.getCookies()) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    /**
     * Applies {@code SameSite=Lax} and a {@code Secure} flag to a cookie about to be written.
     *
     * <p>{@code Secure} is forced when:
     * <ul>
     *   <li>{@code sso.cas.cookie-secure=true} (production overlay sets it), or</li>
     *   <li>the request itself arrived over TLS (local HTTPS).</li>
     * </ul>
     * Behind a reverse proxy this needs {@code server.forward-headers-strategy: framework} so
     * {@code request.isSecure()} reflects {@code X-Forwarded-Proto}; the production overlay sets it.
     */
    public static void applySecurity(Cookie cookie, HttpServletRequest request, SsoProperties props) {
        cookie.setAttribute("SameSite", "Lax");
        cookie.setSecure(props.getCas().isCookieSecure() || request.isSecure());
    }
}
