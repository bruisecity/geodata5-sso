package cn.geodata.sso.http;

import cn.geodata.sso.config.LegacyDataSourceConfig;
import cn.geodata.sso.config.SsoProperties;
import cn.geodata.sso.user.LegacyUserRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Extra legacy rows the HTTP tests need but the shipped seed does not carry.
 *
 * <p>Inserted through the same read-only-aware {@code legacyJdbcTemplate} the production code uses,
 * so a future change that redirects seed writes elsewhere breaks these tests loudly instead of
 * quietly passing.
 *
 * <ul>
 *   <li>{@code brute_target} - a healthy account used to prove the 5-failure lock actually triggers
 *       (the shipped {@code legacy_user} is used by other tests, and a lock is sticky for 30 min).</li>
 *   <li>{@code disabled_user} - {@code enabled=0}; the login must be refused even with the correct
 *       legacy digest. This is the T-16 behaviour docs/verification.md claimed to cover.</li>
 * </ul>
 */
@TestConfiguration
public class TestFixtures {

    @Bean
    ApplicationRunner extraLegacyUsers(
            SsoProperties props,
            @Qualifier(LegacyDataSourceConfig.LEGACY_JDBC_TEMPLATE) JdbcTemplate legacyJdbc,
            JdbcTemplate jdbc,
            PasswordEncoder encoder,
            LegacyUserRepository users) {
        return args -> {
            insertIfAbsent(legacyJdbc, props, "brute_target", "brute123", 1, "锁策略测试账号");
            insertIfAbsent(legacyJdbc, props, "disabled_user", "disabled123", 0, "禁用账号测试");
            // A separate account for the exact-threshold test: it must never share a lock state with
            // brute_target (a lock is sticky for lock-duration, so reuse would make the second test
            // depend on the first one's leftovers).
            insertIfAbsent(legacyJdbc, props, "lock_probe", "probe123", 1, "锁定阈值精确测试");
            insertIfAbsent(legacyJdbc, props, "lock_probe2", "probe123", 1, "锁定触发测试");
            // brute_target starts on the modern path so the lock test is about the lock, not about
            // which password branch runs.
            if (users.findCredentialState("brute_target").isEmpty()) {
                users.upsertCredential("brute_target", encoder.encode("brute123"), "BCRYPT", true);
            }
            if (users.findCredentialState("lock_probe").isEmpty()) {
                users.upsertCredential("lock_probe", encoder.encode("probe123"), "BCRYPT", true);
            }
            if (users.findCredentialState("lock_probe2").isEmpty()) {
                users.upsertCredential("lock_probe2", encoder.encode("probe123"), "BCRYPT", true);
            }
            // disabled_user deliberately has no BCrypt row: the refusal must come from enabled=0.
        };
    }

    private static void insertIfAbsent(JdbcTemplate legacyJdbc, SsoProperties props, String username,
                                       String rawPassword, int enabled, String realName) {
        String table = props.getLegacy().getTable();
        Integer existing = legacyJdbc.queryForObject(
                "select count(*) from " + table + " where " + props.getLegacy().getUsernameColumn() + " = ?",
                Integer.class, username);
        if (existing != null && existing > 0) {
            return;
        }
        legacyJdbc.update("insert into " + table + " "
                        + "(username, userid, real_name, work_for, email, mobile, created_from, enabled, password) "
                        + "values (?,?,?,?,?,?,?,?,?)",
                username, "9" + Math.abs(username.hashCode()), realName, "地理信息中心",
                username + "@geodata.cn", "13800000099", "LOCAL", enabled,
                LegacyUserRepository.legacyDigest(rawPassword, username));
    }
}
