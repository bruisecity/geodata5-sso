package cn.geodata.sso.config;

import cn.geodata.sso.cas.web.CasCaptchaValidationFilter;
import cn.geodata.sso.cas.web.CasLoginOriginValidationFilter;
import cn.geodata.sso.user.LegacyDualPasswordAuthenticationProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * One place where all filter chains are ordered and their responsibilities declared.
 *
 * <p>Important Boot 4.x behaviour: {@code OAuth2AuthorizationServerAutoConfiguration} backs off as
 * soon as we declare our own {@code SecurityFilterChain}, so the authorization server is wired
 * explicitly here and in {@link AuthorizationServerConfig}.
 *
 * <p>Four chains, in order:
 *
 * <ol>
 *   <li><strong>Actuator</strong> - separate chain, {@code ROLE_ACTUATOR} required (P1-6). Metrics
 *       must not be readable anonymously: JVM/heap/thread tags are reconnaissance material.</li>
 *   <li><strong>Authorization server endpoints</strong> - SAS matcher, Bearer-authenticated exits.</li>
 *   <li><strong>CAS compatibility endpoints</strong> - {@code /login}, {@code /cas/**} and the bare
 *       root variants; form login lives here because the legacy login page posts to {@code /login}.</li>
 *   <li><strong>Application / API</strong> - JWT-protected {@code /api/**}, everything else public
 *       only where it must be (login page, captcha, discovery, jwks).</li>
 * </ol>
 */
@Configuration
public class SecurityConfig {

    /**
     * P0-2 fix (quality review 2026-11-29): this used to be a bare {@code new BCryptPasswordEncoder()}.
     *
     * <p>Spring Authorization Server's {@code OAuth2ClientAuthenticationConfigurer} pulls any
     * {@code PasswordEncoder} bean out of the context via {@code getOptionalBean} and installs it
     * <em>instead of</em> its own delegating encoder. A bare BCrypt encoder then receives the stored
     * client secret - which carried a {@code {noop}} prefix - and {@code matches()} can only answer
     * false, so every confidential client got {@code 401 invalid_client} with a correct secret.
     *
     * <p>The delegating encoder reads the {@code {id}} prefix and dispatches: {@code {noop}} plain
     * text, {@code {bcrypt}} BCrypt. Client secrets are now stored as {@code {bcrypt}}, user
     * credentials written by {@link BootstrapSeeder} are also {@code {bcrypt}}, and any value we did
     * not write ({@code {noop}}-style historical rows) still resolves.
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /**
     * Canonical form-login POST target: the prefixed mount when configured, bare root otherwise.
     */
    static String loginProcessingUrl(SsoProperties props) {
        return props.getCas().getMountPaths().stream()
                .filter(p -> p != null && !p.isBlank())
                .findFirst()
                .map(p -> p + "/login")
                .orElse("/login");
    }

    /** Every login POST path that must authenticate, one per configured mount prefix. */
    static java.util.List<String> loginAcceptedPaths(SsoProperties props) {
        return props.getCas().getMountPaths().stream()
                .map(p -> p == null ? "" : p)
                .distinct()
                .map(p -> p + "/login")
                .toList();
    }

    /**
     * Bare-root and prefixed CAS paths all funnel through one matcher so the login page and the
     * protocol endpoints keep identical semantics under both mount prefixes (T-14 hedge).
     */
    static RequestMatcher casPaths() {
        return new OrRequestMatcher(
                PathPatternRequestMatcher.pathPattern("/cas/**"),
                PathPatternRequestMatcher.pathPattern("/login"),
                PathPatternRequestMatcher.pathPattern("/logout"),
                PathPatternRequestMatcher.pathPattern("/captcha.jpg"),
                PathPatternRequestMatcher.pathPattern("/CentralAuthenticationService"),
                PathPatternRequestMatcher.pathPattern("/validate"),
                PathPatternRequestMatcher.pathPattern("/serviceValidate"),
                PathPatternRequestMatcher.pathPattern("/proxyValidate"));
    }

    /**
     * Chain 0: actuator. Separate chain with its own authority requirement (P1-6).
     *
     * <p>Before this fix {@code /actuator/metrics} answered 200 anonymously with the full tag list,
     * because it fell through to the catch-all chain's {@code anyRequest().permitAll()}.
     */
    @Bean
    @Order(0)
    public SecurityFilterChain actuatorChain(HttpSecurity http) throws Exception {
        http.securityMatcher(PathPatternRequestMatcher.pathPattern("/actuator/**"))
                .authorizeHttpRequests(auth -> auth
                        // Liveness/readiness must stay reachable for the container healthcheck;
                        // they expose no tags. Everything else needs the management role.
                        .requestMatchers(
                                PathPatternRequestMatcher.pathPattern("/actuator/health"),
                                PathPatternRequestMatcher.pathPattern("/actuator/health/**"),
                                PathPatternRequestMatcher.pathPattern("/actuator/info")).permitAll()
                        .anyRequest().hasRole("ACTUATOR"))
                .httpBasic(basic -> {
                })
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable);
        return http.build();
    }

    /**
     * Chain 1: the authorization server's own endpoints.
     *
     * <p>Declared as a plain chain (rather than via the convenience
     * {@code authorizationServerSecurityFilterChain} helper) so the ordering relative to the CAS chain
     * is explicit and cannot silently flip when a new dependency changes defaults.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain authorizationServerChain(
            HttpSecurity http,
            org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization
                    .OAuth2AuthorizationServerConfigurer authorizationServerConfigurer,
            SsoProperties props) throws Exception {
        http.securityMatcher(authorizationServerConfigurer.getEndpointsMatcher())
                // .oidc(withDefaults()) registers OidcProviderConfigurationEndpointFilter
                // (/.well-known/openid-configuration) and friends; without it the endpointsMatcher
                // still lists the path but no filter serves it - discovery 404s. Found by runtime
                // smoke probe.
                .with(authorizationServerConfigurer, c -> c
                        .oidc(org.springframework.security.config.Customizer.withDefaults())
                        // P2-2 (deploy gate 4): refuse client_secret_post at the endpoint, not only at
                        // registration time. Registration only governs NEW rows; a database seeded
                        // before this switch existed (the local demo, or any pre-existing prod row)
                        // still lists the method, so the converter has to go as well. Removing the
                        // converter makes the token endpoint treat a body-carried secret as "no client
                        // authentication attempted": the request then falls through to the grant
                        // handler and is refused with invalid_client, which is exactly RFC 6749 2.3.1
                        // behaviour for a server that supports Basic only.
                        .clientAuthentication(clientAuth -> {
                            if (!props.getSecurity().isClientSecretPostEnabled()) {
                                clientAuth.authenticationConverters(converters -> converters.removeIf(
                                        c2 -> c2 instanceof org.springframework.security.oauth2.server
                                                .authorization.web.authentication
                                                .ClientSecretPostAuthenticationConverter));
                            }
                        }))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        // The authorization endpoint is a BROWSER flow: an unauthenticated visitor
                        // must be sent to the login page. Returning Bearer 401 here (found by the
                        // P0-1 HTTP test) means no browser can ever start an authorization code
                        // flow - the endpoint "works" only for callers that already hold a session.
                        .defaultAuthenticationEntryPointFor(
                                new org.springframework.security.web.authentication
                                        .LoginUrlAuthenticationEntryPoint("/login"),
                                PathPatternRequestMatcher.pathPattern("/oauth2/authorize"))
                        // Token/introspect/revoke are machine endpoints: 401 + Bearer challenge.
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/oauth2/token"))
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/oauth2/introspect"))
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/oauth2/revoke"))
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/oauth2/**"))
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/.well-known/**"))
                        .defaultAuthenticationEntryPointFor(
                                new BearerTokenAuthenticationEntryPoint(),
                                PathPatternRequestMatcher.pathPattern("/userinfo"))
                        .accessDeniedHandler(new BearerTokenAccessDeniedHandler()))
                // OIDC requires a session for the authorization-code step (the consent/approval step).
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .csrf(csrf -> csrf.ignoringRequestMatchers(
                        PathPatternRequestMatcher.pathPattern("/oauth2/token"),
                        PathPatternRequestMatcher.pathPattern("/oauth2/revoke"),
                        PathPatternRequestMatcher.pathPattern("/oauth2/introspect")));
        return http.build();
    }

    /**
     * Chain 2: legacy CAS surface, including the form login the legacy login page posts to.
     *
     * <p><strong>P0-新2 (re-review 2026-11-30): the provider is constructed here, not injected.</strong>
     * See {@link LegacyDualPasswordAuthenticationProvider} for the full account. In short: with
     * {@code @Component} on the class <em>and</em> this method taking it as a parameter, the instance
     * ended up in the local {@code ProviderManager} (explicitly) <em>and</em> in the global parent
     * {@code AuthenticationManager}; a failed attempt executed the provider twice, wrote two audit
     * rows, and tripped the 5-attempt lock on the third try. Constructing with {@code new} keeps a
     * single registration path.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain casChain(HttpSecurity http,
                                        cn.geodata.sso.user.LegacyUserRepository legacyUsers,
                                        PasswordEncoder passwordEncoder,
                                        CasServiceTicketSuccessHandler casServiceTicketSuccessHandler,
                                        cn.geodata.sso.cas.captcha.CaptchaService captchaService,
                                        SsoProperties props) throws Exception {
        LegacyDualPasswordAuthenticationProvider provider =
                new LegacyDualPasswordAuthenticationProvider(legacyUsers, passwordEncoder, props);
        http.securityMatcher(casPaths())
                .csrf(AbstractHttpConfigurer::disable) // legacy JSP posted no CSRF token
                // P1-3 fix: CSRF stays disabled for protocol compatibility, but a cross-site POST
                // must not be able to drive a login. SameSite=Lax on the session/ticket cookies
                // (see CookieAttributes) plus this strict Origin/Referer gate close that hole.
                .addFilterBefore(
                        new CasLoginOriginValidationFilter(loginAcceptedPaths(props)),
                        org.springframework.security.web.authentication
                                .UsernamePasswordAuthenticationFilter.class)
                // P0-4 fix: the captcha was rendered but never verified. This filter runs before
                // authentication and rejects a login whose captcha is missing or wrong.
                .addFilterBefore(
                        new CasCaptchaValidationFilter(captchaService, props, loginAcceptedPaths(props)),
                        org.springframework.security.web.authentication
                                .UsernamePasswordAuthenticationFilter.class)
                // Both mount prefixes must authenticate (T-14). Spring Security's form-login filter
                // matches exactly one processing URL, so the inbound POST path is rewritten onto the
                // canonical one and the original prefix is recorded for the redirect handlers.
                .addFilterBefore(
                        new cn.geodata.sso.cas.web.CasLoginPrefixRewriteFilter(
                                loginProcessingUrl(props),
                                loginAcceptedPaths(props)),
                        org.springframework.security.web.authentication
                                .UsernamePasswordAuthenticationFilter.class)
                .authenticationProvider(provider)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.GET, "/login"),
                                PathPatternRequestMatcher.pathPattern(org.springframework.http.HttpMethod.GET, "/cas/login"),
                                PathPatternRequestMatcher.pathPattern("/captcha.jpg"),
                                PathPatternRequestMatcher.pathPattern("/cas/captcha.jpg"),
                                PathPatternRequestMatcher.pathPattern("/validate"),
                                PathPatternRequestMatcher.pathPattern("/cas/validate"),
                                PathPatternRequestMatcher.pathPattern("/serviceValidate"),
                                PathPatternRequestMatcher.pathPattern("/cas/serviceValidate"),
                                PathPatternRequestMatcher.pathPattern("/proxyValidate"),
                                PathPatternRequestMatcher.pathPattern("/cas/proxyValidate")).permitAll()
                        // logout must be reachable anonymously, otherwise "log out" loops into login
                        .requestMatchers(
                                PathPatternRequestMatcher.pathPattern("/logout"),
                                PathPatternRequestMatcher.pathPattern("/cas/logout")).permitAll()
                        .requestMatchers(
                                PathPatternRequestMatcher.pathPattern("/CentralAuthenticationService"),
                                PathPatternRequestMatcher.pathPattern("/cas/CentralAuthenticationService")).permitAll()
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage("/login")
                        // canonical POST target; the prefix filter makes both prefixes reach it
                        .loginProcessingUrl(loginProcessingUrl(props))
                        .usernameParameter("username")
                        .passwordParameter("password")
                        .successHandler(casServiceTicketSuccessHandler)
                        .failureHandler((request, response, exception) -> {
                            String service = request.getParameter("service");
                            // Honour the prefix the browser actually posted to (T-14).
                            String redirect = cn.geodata.sso.cas.web.CasLoginPrefixRewriteFilter
                                    .prefixOf(request) + "/login?error="
                                    + java.net.URLEncoder.encode("用户名或密码错误", java.nio.charset.StandardCharsets.UTF_8);
                            if (service != null && !service.isBlank()) {
                                redirect += "&service="
                                        + java.net.URLEncoder.encode(service, java.nio.charset.StandardCharsets.UTF_8);
                            }
                            response.sendRedirect(redirect);
                        })
                        .permitAll())
                .logout(logout -> logout
                        .logoutRequestMatcher(new OrRequestMatcher(
                                PathPatternRequestMatcher.pathPattern("/logout"),
                                PathPatternRequestMatcher.pathPattern("/cas/logout")))
                        .logoutSuccessUrl("/login?logout=true")
                        .invalidateHttpSession(true)
                        .deleteCookies(props.getCas().getTicketCookieName(), "JSESSIONID"))
                .exceptionHandling(ex -> ex
                        // For the protocol endpoints a login redirect would break legacy clients:
                        // they expect a protocol response, so CAS validation paths get a 401.
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                new OrRequestMatcher(
                                        PathPatternRequestMatcher.pathPattern("/serviceValidate"),
                                        PathPatternRequestMatcher.pathPattern("/cas/serviceValidate"),
                                        PathPatternRequestMatcher.pathPattern("/validate"),
                                        PathPatternRequestMatcher.pathPattern("/cas/validate"))));
        return http.build();
    }

    /**
     * Chain 3: everything else. {@code /api/**} requires a JWT and answers 401/403 distinctly
     * (a redirect to a login page would make the two indistinguishable for API callers).
     */
    @Bean
    @Order(3)
    public SecurityFilterChain applicationChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                PathPatternRequestMatcher.pathPattern("/api/**")).authenticated()
                        // P1-6: actuator is handled by chain 0; this catch-all must not open it again.
                        .requestMatchers(PathPatternRequestMatcher.pathPattern("/actuator/**")).denyAll()
                        .anyRequest().permitAll())
                .oauth2ResourceServer(rs -> rs
                        .jwt(jwt -> {
                        })
                        .authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint())
                        .accessDeniedHandler(new BearerTokenAccessDeniedHandler()))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint())
                        .accessDeniedHandler(new BearerTokenAccessDeniedHandler()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable);
        return http.build();
    }
}
