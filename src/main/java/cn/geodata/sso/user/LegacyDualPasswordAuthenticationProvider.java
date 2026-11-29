package cn.geodata.sso.user;

import cn.geodata.sso.config.SsoProperties;
import java.util.List;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;

/**
 * Authentication provider implementing the "dual verification + upgrade on login" path required by
 * architecture 5.7.3, plus the lock policy and captcha gate from the quality review (P0-4).
 *
 * <p>Transaction boundary (found by the P0-4 HTTP test, not by reading the code): this method must
 * NOT be {@code @Transactional}. A failed login ends in a thrown exception, which rolls the
 * transaction back - including the audit row that is supposed to count the failure. With the
 * annotation in place the failure counter never incremented, so the configured threshold of 5 could
 * never be reached and the sixth attempt still succeeded. Failure bookkeeping now runs in its own
 * {@code REQUIRES_NEW} transaction inside the repository, so a rollback of the credential work
 * cannot erase it.
 *
 * <p>Order of checks:
 * <ol>
 *   <li><strong>Lock</strong> - too many recent failures for this account (or this source IP) and the
 *       attempt is refused before any credential work happens, so a locked account cannot be used as
 *       a password oracle. The lock event is written to {@code sso_login_audit}.</li>
 *   <li>Missing account / disabled account -> reject (legacy SQL filtered on {@code enabled=1}).</li>
 *   <li>If our own credential row has an upgraded BCrypt hash -> verify with BCrypt. Both the
 *       raw-password hash and the legacy-digest hash are tried (dual track, see
 *       {@link LegacyUserRepository#upgradePasswordDualTrack}).</li>
 *   <li>Otherwise fall back to the legacy value: the submitted password is what the browser already
 *       MD5'd, so it is compared as plain text. To also support non-browser clients, the raw
 *       password is additionally digested with the legacy recipe and compared.</li>
 *   <li>On legacy success (and when enabled), write the BCrypt hashes + upgrade flag.</li>
 * </ol>
 *
 * <p>Note: the legacy {@code role_id}/{@code role_name} attributes were commented out in source, so
 * role-based authorities are internal only and are never emitted to CAS clients (T-17).
 */
@Component
public class LegacyDualPasswordAuthenticationProvider implements AuthenticationProvider {

    private static final Logger log = LoggerFactory.getLogger(LegacyDualPasswordAuthenticationProvider.class);

    /**
     * Whether to take the client IP from {@code X-Forwarded-For}. Off by default: the header is
     * client-supplied, and trusting it would let an attacker evade the per-IP lock counter by
     * changing one header value per attempt. Set {@code sso.legacy.trust-forwarded-client-ip: true}
     * only when a trusted reverse proxy terminates the connection.
     */
    static final boolean TRUST_FORWARDED_FOR =
            Boolean.getBoolean("sso.legacy.trust-forwarded-client-ip");

    /** Internal authority; deliberately not exported as a CAS attribute. */
    public static final String ROLE_USER = "ROLE_USER";

    private final LegacyUserRepository users;
    private final org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    private final SsoProperties props;

    public LegacyDualPasswordAuthenticationProvider(
            LegacyUserRepository users,
            org.springframework.security.crypto.password.PasswordEncoder passwordEncoder,
            SsoProperties props) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.props = props;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        String username = String.valueOf(authentication.getPrincipal());
        String presented = String.valueOf(authentication.getCredentials());
        if (username.isBlank() || presented.isEmpty()) {
            throw new BadCredentialsException("Empty username or password");
        }

        String clientIp = currentClientIp();
        SsoProperties.Legacy l = props.getLegacy();

        // ---------------------------------------------------------------------------------------
        // P0-4: lock policy. Without this the configured threshold of 5 had no effect whatsoever.
        // Two counters, because either alone is exploitable: per-account alone lets an attacker
        // enumerate usernames (each fresh name restarts at 0), per-IP alone lets a distributed
        // attacker keep hammering one account.
        // ---------------------------------------------------------------------------------------
        if (usernameLocked(username, clientIp)) {
            log.warn("login refused for locked account/ip: username={} ip={}", username, clientIp);
            throw new LockedException("Too many failed attempts; the account is temporarily locked");
        }

        LegacyUserRepository.LegacyUser user = users.findByUsername(username)
                .orElseThrow(() -> new BadCredentialsException("Bad credentials"));

        if (!user.isEnabled()) {
            throw new BadCredentialsException("Account disabled");
        }
        // Legacy auth SQL filtered on created_from='CAS'; keep the same gate but let config widen it
        // for local seeds. Prod keeps 'CAS' so behaviour matches the legacy statement exactly.
        String filter = l.getCreatedFromFilter();
        if (filter != null && !filter.isBlank() && !"*".equals(filter)
                && !filter.equalsIgnoreCase(user.getCreatedFrom())) {
            throw new BadCredentialsException("Bad credentials");
        }

        var state = users.findCredentialState(username);
        if (state.isPresent() && state.get().upgraded() && state.get().passwordHash() != null) {
            if (!matchesAnyTrack(presented, username, state.get())) {
                recordFailure(username, clientIp, "BCRYPT_MISMATCH");
                throw new BadCredentialsException("Bad credentials");
            }
        } else {
            boolean matched = users.matchesLegacyPassword(presented, user.getLegacyPassword());
            if (!matched) {
                // Non-browser clients post the raw password: try the exact legacy digest recipe.
                String digested = LegacyUserRepository.legacyDigest(presented, username);
                matched = users.matchesLegacyPassword(digested, user.getLegacyPassword());
            }
            if (!matched) {
                recordFailure(username, clientIp, "LEGACY_MISMATCH");
                throw new BadCredentialsException("Bad credentials");
            }
            if (l.isUpgradePasswordOnLogin()) {
                // Same transaction as the check above: either both land or neither does.
                // Dual track: BCrypt(digest) is always computable; BCrypt(raw) is added when the
                // client actually supplied the raw password. Neither client shape is locked out.
                users.upgradePasswordDualTrack(username, presented);
            }
        }

        var principal = new CasUserPrincipal(
                user.getUsername(),
                user.getUserId(),
                users.toPrincipalAttributes(user),
                List.of(new SimpleGrantedAuthority(ROLE_USER)));
        users.recordSuccessfulLogin(username, clientIp);
        return UsernamePasswordAuthenticationToken.authenticated(principal, presented, principal.getAuthorities());
    }

    /**
     * Locked when either the account or the source IP exceeded the threshold inside the effective
     * window. Once a lock was recorded it lasts {@code lock-duration}, measured from the lock event.
     */
    private boolean usernameLocked(String username, String clientIp) {
        SsoProperties.Legacy l = props.getLegacy();
        boolean accountLocked = users.isLockedOut(username)
                || users.countRecentFailures(username) >= l.getLockThreshold();
        boolean ipLocked = clientIp != null && !clientIp.isBlank()
                && users.countRecentFailuresFromIp(clientIp, null) >= l.getLockThreshold();
        if (accountLocked) {
            if (!users.isLockedOut(username)) {
                users.recordLockout(username, clientIp);
            }
            return true;
        }
        if (ipLocked) {
            // Do not persist an account lock for the IP case; the IP counter is self-limiting.
            return true;
        }
        return false;
    }

    /**
     * Verifies a presented value against every stored BCrypt track.
     *
     * <p>{@code presented} arrives in one of two shapes depending on the client: the legacy MD5
     * digest (an unchanged JSP client, our own page after hashing) or the raw password (scripts,
     * our own page as shipped). Stored tracks are {@code BCrypt(digest)} always, plus
     * {@code BCrypt(raw)} when a raw client performed the upgrade, so both shapes keep working -
     * the behaviour divergence the review flagged.
     */
    private boolean matchesAnyTrack(String presented, String username, LegacyUserRepository.UserCredentialState state) {
        if (passwordEncoder.matches(presented, state.passwordHash())) {
            return true;
        }
        if (state.hasAlternate() && passwordEncoder.matches(presented, state.alternatePasswordHash())) {
            return true;
        }
        // A raw-password client hitting an account upgraded from the digest form.
        String digested = LegacyUserRepository.legacyDigest(presented, username);
        if (!digested.equals(presented) && passwordEncoder.matches(digested, state.passwordHash())) {
            return true;
        }
        return state.hasAlternate() && !digested.equals(presented)
                && passwordEncoder.matches(digested, state.alternatePasswordHash());
    }

    private void recordFailure(String username, String clientIp, String reason) {
        users.recordFailedLogin(username, clientIp, reason);
        // A failure that reaches the threshold also writes the lock marker, so the lock duration
        // is measured from the lock, not from the first bad password.
        if (users.countRecentFailures(username) >= props.getLegacy().getLockThreshold()) {
            users.recordLockout(username, clientIp);
            log.warn("account locked after repeated failures: username={} ip={}", username, clientIp);
        }
    }

    /** Source IP of the current request, used for the complementary per-IP failure counter. */
    private static String currentClientIp() {
        String forwarded = null;
        try {
            org.springframework.web.context.request.RequestAttributes attrs =
                    RequestContextHolder.getRequestAttributes();
            if (attrs instanceof ServletRequestAttributes sra) {
                HttpServletRequest request = sra.getRequest();
                String raw = request.getHeader("X-Forwarded-For");
                if (raw != null && !raw.isBlank()) {
                    int comma = raw.indexOf(',');
                    forwarded = (comma > 0 ? raw.substring(0, comma) : raw).trim();
                }
                String remote = request.getRemoteAddr();
                // XFF is client-controlled: honouring it unconditionally would let an attacker
                // reset the per-IP counter by rotating a header value. Only a deployment that
                // really sits behind a trusted proxy turns this on.
                if (TRUST_FORWARDED_FOR && forwarded != null && !forwarded.isBlank()) {
                    return forwarded;
                }
                return remote == null ? "" : remote;
            }
        } catch (RuntimeException ex) {
            // Outside a request (unit test calling authenticate directly): no IP to count.
        }
        return TRUST_FORWARDED_FOR && forwarded != null ? forwarded : "";
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
    }
}
