package cn.geodata.sso.cas.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Cross-site form-login gate (P1-3 fix, quality review 2026-11-29).
 *
 * <p>The review reproduced a cross-site credential submission: a POST to {@code /cas/login} carrying
 * {@code Origin: http://attacker.example.com} and no CSRF token returned 302 and set {@code CASTGC}.
 * CSRF has to stay disabled on this chain because the legacy JSP posts no token and the old clients
 * cannot be changed - so the protection has to come from what the browser will send anyway.
 *
 * <p>Two layers, both in place now:
 * <ul>
 *   <li>{@code SameSite=Lax} on {@code JSESSIONID}/{@code CASTGC} (see {@link CookieAttributes}):
 *       a cross-site POST no longer carries the session, so it cannot act as an already-logged-in
 *       user.</li>
 *   <li>this filter: when a login POST carries an {@code Origin} or {@code Referer}, it must match
 *       one of the addresses this server is reachable at. A missing Origin/Referer is accepted
 *       because scripted clients and old browsers omit it - but a <em>present and wrong</em> one is
 *       a deliberate cross-site request and is refused.</li>
 * </ul>
 *
 * <p>Rejected requests get 403 with no session cookie, so an attacker can at least not confirm
 * credentials through this path.
 */
public class CasLoginOriginValidationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CasLoginOriginValidationFilter.class);

    private final List<String> loginPaths;

    public CasLoginOriginValidationFilter(List<String> loginPaths) {
        this.loginPaths = List.copyOf(loginPaths);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())
                || !loginPaths.contains(pathWithinApplication(request))) {
            chain.doFilter(request, response);
            return;
        }

        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            origin = originOf(request.getHeader("Referer"));
        }
        // No header at all: non-browser client, allowed (it cannot be driven by a third-party page).
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin)) {
            chain.doFilter(request, response);
            return;
        }

        if (!isSameOrigin(origin, request)) {
            log.warn("cross-origin login POST refused: Origin/Referer={} host={} path={}",
                    origin, request.getServerName(), pathWithinApplication(request));
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("Cross-origin login submission refused");
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * Compares scheme+host+port of the presented origin against the request's own address.
     *
     * <p>The port comparison honours {@code X-Forwarded-Proto} via {@code request.isSecure()} so a
     * proxy-terminated TLS deployment matches {@code https://} origins; the server name comes from
     * {@code request.getServerName()} which is also proxy-aware when
     * {@code server.forward-headers-strategy} is configured.
     */
    private boolean isSameOrigin(String origin, HttpServletRequest request) {
        try {
            URI uri = URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            int port = uri.getPort();
            int requestPort = request.getServerPort();
            String requestScheme = request.isSecure() ? "https" : "http";
            int effectivePort;
            if (port == -1) {
                effectivePort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            } else {
                effectivePort = port;
            }
            int expected = requestPort > 0 ? requestPort
                    : ("https".equalsIgnoreCase(requestScheme) ? 443 : 80);
            // Behind a proxy the container port can differ from the public one; allow the
            // standard port of the reported scheme as well.
            //
            // P0-新1 (re-review 2026-11-30): this used to be `Set.of(expected, stdScheme, stdOrigin)`.
            // `Set.of` throws IllegalArgumentException on a duplicate element, and the duplicate is
            // guaranteed: direct HTTP makes requestScheme and scheme both "http" (80 twice), and
            // proxy-terminated TLS makes them both "https" (443 twice). The exception was swallowed
            // by the catch below, which read as "not same origin" -- so EVERY browser login POST
            // (all of which carry Origin) was answered 403. Deduplicate explicitly instead of
            // relying on a set factory that rejects duplicates.
            Set<Integer> acceptablePorts = new java.util.HashSet<>();
            acceptablePorts.add(expected);
            acceptablePorts.add("https".equalsIgnoreCase(requestScheme) ? 443 : 80);
            acceptablePorts.add("https".equalsIgnoreCase(scheme) ? 443 : 80);
            return host.equalsIgnoreCase(request.getServerName())
                    && acceptablePorts.contains(effectivePort);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String originOf(String referer) {
        if (referer == null || referer.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(referer);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder(uri.getScheme()).append("://").append(uri.getHost());
            if (uri.getPort() > 0) {
                sb.append(':').append(uri.getPort());
            }
            return sb.toString();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String pathWithinApplication(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}
