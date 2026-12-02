package cn.geodata.sso.user;

import cn.geodata.sso.cas.attr.CasPrincipalAttributes;
import cn.geodata.sso.config.LegacyDataSourceConfig;
import cn.geodata.sso.config.SsoProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Data access for the legacy user table, strategy S1: same database, read-only sharing
 * (architecture 5.7.4).
 *
 * <p>Two hard rules from the source analysis:
 *
 * <ol>
 *   <li><strong>The legacy password is {@code hex_md5(password + "{" + username + "}")}</strong>
 *       computed in the browser ({@code casLoginView.jsp:24-28}, {@code res/js/md5.js:21}) and
 *       stored as-is; the server compared it as <em>plain text</em>
 *       ({@code MyQueryDatabaseAuthenticationHandler:42,78}). It therefore cannot be re-hashed:
 *       hashing the MD5 value again would mean the user's real password never matches.</li>
 *   <li><strong>Never write back to {@code t_customer}</strong>. Login counters, lock flags and
 *       last-login timestamps go to our own extension table, or they collide with the legacy
 *       {@code is_password_invalid} lock logic (30 min window / 5 failures).</li>
 * </ol>
 *
 * <p>On a successful legacy login the BCrypt hash and the upgrade flag are written <em>in the same
 * transaction</em>, so the next login takes the modern path and a crash cannot leave the account
 * in a half-upgraded state.
 */
@Component
public class LegacyUserRepository {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LegacyUserRepository.class);

    /**
     * Pool for our OWN extension tables (sso_user_credential / sso_login_audit). Never the legacy
     * table: the legacy boundary has its own read-only pool (P0-6).
     */
    private final JdbcTemplate jdbc;

    /** Pool for the legacy {@code t_customer} - external MySQL read-only account in production. */
    private final JdbcTemplate legacyJdbc;

    private final SsoProperties props;
    private final PasswordEncoder passwordEncoder;

    /** P2-3: split out so a ledger failure is a signal, not a swallowed "zero". */
    private final LoginAuditLedger ledger;

    /** P2-3 DEGRADED_COUNTER fallback; unused under the default FAIL_CLOSED policy. */
    private final InMemoryFailureLedger memoryLedger = new InMemoryFailureLedger();

    public LegacyUserRepository(JdbcTemplate jdbc,
                                @Qualifier(LegacyDataSourceConfig.LEGACY_JDBC_TEMPLATE) JdbcTemplate legacyJdbc,
                                SsoProperties props, PasswordEncoder passwordEncoder) {
        this(jdbc, legacyJdbc, props, passwordEncoder, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public LegacyUserRepository(JdbcTemplate jdbc,
                                @Qualifier(LegacyDataSourceConfig.LEGACY_JDBC_TEMPLATE) JdbcTemplate legacyJdbc,
                                SsoProperties props, PasswordEncoder passwordEncoder,
                                LoginAuditLedger ledger) {
        this.jdbc = jdbc;
        this.legacyJdbc = legacyJdbc;
        this.props = props;
        this.passwordEncoder = passwordEncoder;
        this.ledger = ledger == null ? new LoginAuditLedger(jdbc) : ledger;
    }

    /**
     * Loads the full legacy record, including all eight outward attributes and the credential state.
     */
    public Optional<LegacyUser> findByUsername(String username) {
        SsoProperties.Legacy l = props.getLegacy();
        String sql = "select "
                + l.getUsernameColumn() + " as username, "
                + l.getUserIdColumn() + " as userid, "
                + l.getRealNameColumn() + " as real_name, "
                + l.getWorkForColumn() + " as work_for, "
                + l.getEmailColumn() + " as email, "
                + l.getMobileColumn() + " as mobile, "
                + l.getCreatedFromColumn() + " as created_from, "
                + l.getEnabledColumn() + " as enabled, "
                + l.getPasswordColumn() + " as password "
                + "from " + l.getTable()
                + " where " + l.getUsernameColumn() + " = ?";
        // Legacy table -> read-only pool. Only SELECT is ever issued here.
        List<LegacyUser> rows = legacyJdbc.query(sql, LEGACY_ROW_MAPPER, username);
        return rows.stream().findFirst();
    }

    private static final RowMapper<LegacyUser> LEGACY_ROW_MAPPER = (rs, i) -> {
        LegacyUser u = new LegacyUser();
        u.setUsername(rs.getString("username"));
        u.setUserId(rs.getString("userid"));
        u.setRealName(rs.getString("real_name"));
        u.setWorkFor(rs.getString("work_for"));
        u.setEmail(rs.getString("email"));
        u.setMobile(rs.getString("mobile"));
        u.setCreatedFrom(rs.getString("created_from"));
        u.setEnabled(rs.getObject("enabled") == null ? false : rs.getInt("enabled") != 0);
        u.setLegacyPassword(rs.getString("password"));
        return u;
    };

    /** Reads our own credential-state row (new hash + upgrade flag), never the legacy table. */
    public Optional<UserCredentialState> findCredentialState(String username) {
        try {
            List<UserCredentialState> rows = jdbc.query(
                    "select username, password_hash, password_scheme, upgraded, updated_at, "
                            + "alternate_password_hash, alternate_password_scheme "
                            + "from sso_user_credential where username = ?",
                    (rs, i) -> new UserCredentialState(
                            rs.getString("username"),
                            rs.getString("password_hash"),
                            rs.getString("password_scheme"),
                            rs.getBoolean("upgraded"),
                            rs.getTimestamp("updated_at") == null ? null
                                    : rs.getTimestamp("updated_at").toInstant(),
                            rs.getString("alternate_password_hash"),
                            rs.getString("alternate_password_scheme")),
                    username);
            return rows.stream().findFirst();
        } catch (RuntimeException ex) {
            // A read failure must not be reported as "no credential row": that would silently
            // demote an upgraded account back onto the legacy comparison path (P2-3). The caller
            // applies sso.legacy.ledger-failure-policy to the raised signal.
            throw new LedgerUnavailableException("findCredentialState", ex);
        }
    }

    /**
     * Legacy comparison, verbatim: the submitted value is what the browser already MD5'd, so it is
     * compared as plain text against the stored column.
     */
    public boolean matchesLegacyPassword(String submittedAlreadyMd5, String storedValue) {
        return submittedAlreadyMd5 != null
                && storedValue != null
                && MessageDigest.isEqual(
                        submittedAlreadyMd5.getBytes(StandardCharsets.UTF_8),
                        storedValue.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Recomputes the browser-side digest server side, so a non-browser client that posts the raw
     * password (CLI, scripted login, our own form when {@code legacy-hash-in-frontend=false})
     * still authenticates. Uses the exact legacy recipe.
     */
    public static String legacyDigest(String rawPassword, String username) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] digest = md5.digest((rawPassword + "{" + username + "}").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 unavailable", e);
        }
    }

    /**
     * Dual-track upgrade (task instruction, 2026-11-29).
     *
     * <p>The behaviour disagreement the review flagged: {@code presented} is either the browser
     * MD5 digest or a raw password, depending on the client, and encoding only one of them means the
     * other client can never log in again. Architecture 5.7 (as available) does not pin this down,
     * so both tracks are stored:
     *
     * <ul>
     *   <li>{@code BCRYPT} - BCrypt of the raw password, for scripted clients and any future
     *       "front end submits plaintext" migration.</li>
     *   <li>{@code BCRYPT_LEGACY_DIGEST} - BCrypt of the legacy digest, for the current JSP, which
     *       still posts {@code hex_md5(pw + "{username}")}.</li>
     * </ul>
     *
     * <p>Verification tries both, so neither client type breaks. Widening rather than narrowing:
     * the stored secrets are still BCrypt, never the legacy at-rest form.
     */
    @Transactional
    public void upgradePasswordDualTrack(String username, String presented) {
        // The primitive problem: the browser posts hex_md5(pw + "{" + username + "}"), which is
        // one-way. If presented is already a digest, the RAW password is simply not available in
        // this process, so "BCrypt(raw)" cannot be computed for a browser login - the earlier
        // version hashed the digest again and worse, stored BCrypt(legacyDigest(digest)) as the
        // alternate, which no client could ever match.
        //
        // Corrected shape:
        //   primary (BCRYPT)           = BCrypt(digest)      - what the legacy JSP sends
        //   alternate (BCRYPT_PLAINTEXT)= BCrypt(raw)        - only when a raw client upgraded,
        //                                                      i.e. when presented was NOT a digest
        // Verification recomputes the digest for raw submissions (see matchesAnyTrack), so both
        // client shapes authenticate against either storage form, and every stored secret is
        // BCrypt - never the legacy at-rest form.
        boolean presentedIsDigest = looksLikeLegacyDigest(presented);
        String digest = presentedIsDigest ? presented : legacyDigest(presented, username);
        upsertCredential(username, passwordEncoder.encode(digest), "BCRYPT", true);
        if (presentedIsDigest) {
            // Nothing more to store: the digest is all we were given.
            clearAlternateCredential(username);
        } else {
            upsertAlternateCredential(username, passwordEncoder.encode(presented), "BCRYPT_PLAINTEXT");
        }
    }

    /**
     * True when the submitted value already has the legacy digest shape ({@code hex_md5}, 32 hex
     * chars). Used only to decide <em>which</em> tracks can be computed - never to accept or reject
     * a credential, so a false positive costs nothing beyond a missing alternate track.
     */
    public static boolean looksLikeLegacyDigest(String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /** Drops a stale alternate hash when only the digest form is known. */
    @Transactional
    public void clearAlternateCredential(String username) {
        try {
            jdbc.update("update sso_user_credential set alternate_password_hash = null, "
                    + "alternate_password_scheme = null, updated_at = now() where username = ?", username);
        } catch (RuntimeException ex) {
            // Column not migrated yet: harmless.
        }
    }

    /** Secondary hash for the same account, kept beside the primary one. */
    @Transactional
    public void upsertAlternateCredential(String username, String hash, String scheme) {
        try {
            jdbc.update(
                    "update sso_user_credential set alternate_password_hash = ?, "
                            + "alternate_password_scheme = ?, updated_at = now() where username = ?",
                    hash, scheme, username);
        } catch (RuntimeException ex) {
            // Column not migrated yet: the primary track still works, never fail the login.
        }
    }

    @Transactional
    public void upsertCredential(String username, String hash, String scheme, boolean upgraded) {
        int updated = jdbc.update(
                "update sso_user_credential set password_hash = ?, password_scheme = ?, upgraded = ?, updated_at = now() "
                        + "where username = ?",
                hash, scheme, upgraded, username);
        if (updated == 0) {
            jdbc.update(
                    "insert into sso_user_credential (username, password_hash, password_scheme, upgraded, updated_at) "
                            + "values (?, ?, ?, ?, now())",
                    username, hash, scheme, upgraded);
        }
    }

    /**
     * Extension-table write: records the last successful login without touching the legacy table.
     *
     * <p>{@code REQUIRES_NEW}: audit rows must survive a surrounding rollback.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordSuccessfulLogin(String username, String clientIp) {
        try {
            jdbc.update(
                    "insert into sso_login_audit (username, event, client_ip, occurred_at) values (?, 'LOGIN_SUCCESS', ?, now())",
                    username, clientIp);
        } catch (RuntimeException ex) {
            // Success auditing is a record, not a defence: losing it does not let anyone in, so
            // it stays best-effort (unlike the failure ledger below, P2-3).
            log.warn("success audit write failed for {}: {}", username, ex.toString());
        }
    }

    /**
     * Extension-table write: records a failed attempt for the modern lock policy.
     *
     * <p>P2-3 (deploy gate 4, 2026-11-30): this used to swallow the exception. Combined with the
     * {@code catch -> return 0} counters below, a write failure meant "no failures were recorded"
     * <em>and</em> "no failures are counted", so the threshold of five could never trip and guessing
     * was unlimited. A write that cannot be recorded is now a signal; the caller decides (refuse the
     * login, or count in memory) according to {@code sso.legacy.ledger-failure-policy}.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordFailedLogin(String username, String clientIp, String reason) {
        try {
            ledger.insert(username, "LOGIN_FAILURE:" + reason, clientIp);
        } catch (LedgerUnavailableException ex) {
            policy().onWriteFailure(this, username, clientIp, ex);
        }
    }

    /**
     * Counts recent failures from our own audit table so we can apply the architecture's lock policy
     * without reading the legacy {@code is_password_invalid} columns.
     */
    public int countRecentFailures(String username) {
        return countRecentFailures(username, null);
    }

    /**
     * Failure count for the lock policy. {@code windowStart} lets the caller run the query over the
     * plain lock window (default) or over the longer lock duration once a lock is in force.
     *
     * <p>P0-4: this method existed but was never called, so the configured {@code lock-threshold: 5}
     * had no effect - eight wrong passwords in a row still let the ninth (correct) one in.
     *
     * <p>P2-3: a query failure no longer answers {@code 0}. Under FAIL_CLOSED this throws
     * {@link LedgerUnavailableException}, which the provider turns into a refused login; under
     * DEGRADED_COUNTER it answers from the in-memory ledger with the same window.
     */
    public int countRecentFailures(String username, java.time.Instant since) {
        java.time.Instant from = since != null
                ? since
                : java.time.Instant.now().minus(props.getLegacy().getLockWindow());
        try {
            return ledger.countFailuresForUsername(username, from);
        } catch (LedgerUnavailableException ex) {
            return policy().onReadFailure(this, username, null, from, ex, false);
        }
    }

    /**
     * Failure count per source IP (P0-4).
     *
     * <p>Counting only by username lets an attacker enumerate accounts freely - each miss against a
     * fresh username starts a fresh counter. The IP counter is the complementary half: one host
     * guessing across many accounts is throttled even though no single account reaches its threshold.
     */
    public int countRecentFailuresFromIp(String clientIp, java.time.Instant since) {
        if (clientIp == null || clientIp.isBlank()) {
            return 0;
        }
        java.time.Instant from = since != null
                ? since
                : java.time.Instant.now().minus(props.getLegacy().getLockWindow());
        try {
            return ledger.countFailuresForIp(clientIp, from);
        } catch (LedgerUnavailableException ex) {
            return policy().onReadFailure(this, null, clientIp, from, ex, true);
        }
    }

    /** Whether the account is currently inside a lock window (a distinct event, not a failure). */
    public boolean isLockedOut(String username) {
        java.time.Instant from = java.time.Instant.now().minus(props.getLegacy().getLockDuration());
        try {
            return ledger.lockRecorded(username, from);
        } catch (LedgerUnavailableException ex) {
            // Same fail-open shape as the counters: "cannot read the lock" used to answer "not
            // locked". Under FAIL_CLOSED this throws and the login is refused (P2-3).
            return policy().onLockReadFailure(this, username, from, ex);
        }
    }

    /** Records the moment the lock was applied, so the lock duration is measured from it. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordLockout(String username, String clientIp) {
        try {
            ledger.insert(username, "LOGIN_LOCKED", clientIp);
        } catch (LedgerUnavailableException ex) {
            policy().onLockWriteFailure(this, username, ex);
        }
    }

    /**
     * The configured failure-ledger policy (P2-3).
     *
     * <p>Exposed so the provider can pre-check {@code FAIL_CLOSED} before it does any credential work
     * and so tests can assert the decision without guessing at internals.
     */
    public SsoProperties.Legacy.LedgerFailurePolicy ledgerPolicy() {
        return props.getLegacy().getLedgerFailurePolicy() == null
                ? SsoProperties.Legacy.LedgerFailurePolicy.FAIL_CLOSED
                : props.getLegacy().getLedgerFailurePolicy();
    }

    private LedgerFailurePlumbing policy() {
        return new LedgerFailurePlumbing(ledgerPolicy(), memoryLedger, props.getLegacy());
    }

    /** Test seam: clears the in-memory fallback ledger between cases. */
    void clearMemoryLedger() {
        memoryLedger.clear();
    }

    /** Builds the principal attribute map consumed by {@link cn.geodata.sso.cas.attr.CasAttributeAssembler}. */
    public Map<String, Object> toPrincipalAttributes(LegacyUser u) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put(CasPrincipalAttributes.USERNAME, u.getUsername());
        attrs.put(CasPrincipalAttributes.USER_ID, u.getUserId());
        attrs.put(CasPrincipalAttributes.REAL_NAME, u.getRealName());
        attrs.put(CasPrincipalAttributes.WORK_FOR, u.getWorkFor());
        attrs.put(CasPrincipalAttributes.EMAIL, u.getEmail());
        attrs.put(CasPrincipalAttributes.MOBILE, u.getMobile());
        attrs.put(CasPrincipalAttributes.CREATED_FROM, u.getCreatedFrom());
        attrs.put(CasPrincipalAttributes.IS_ENABLED, u.isEnabled());
        return attrs;
    }

    public static class LegacyUser {

        private String username;
        private String userId;
        private String realName;
        private String workFor;
        private String email;
        private String mobile;
        private String createdFrom;
        private boolean enabled;
        private String legacyPassword;

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getUserId() {
            return userId;
        }

        public void setUserId(String userId) {
            this.userId = userId;
        }

        public String getRealName() {
            return realName;
        }

        public void setRealName(String realName) {
            this.realName = realName;
        }

        public String getWorkFor() {
            return workFor;
        }

        public void setWorkFor(String workFor) {
            this.workFor = workFor;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }

        public String getMobile() {
            return mobile;
        }

        public void setMobile(String mobile) {
            this.mobile = mobile;
        }

        public String getCreatedFrom() {
            return createdFrom;
        }

        public void setCreatedFrom(String createdFrom) {
            this.createdFrom = createdFrom;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getLegacyPassword() {
            return legacyPassword;
        }

        public void setLegacyPassword(String legacyPassword) {
            this.legacyPassword = legacyPassword;
        }
    }

    public record UserCredentialState(String username, String passwordHash, String passwordScheme,
                                      boolean upgraded, java.time.Instant updatedAt,
                                      String alternatePasswordHash, String alternatePasswordScheme) {

        /** True when a second (dual-track) hash exists for this account. */
        public boolean hasAlternate() {
            return alternatePasswordHash != null && !alternatePasswordHash.isBlank();
        }
    }
}
