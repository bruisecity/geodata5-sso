package cn.geodata.sso.cas.service;

import cn.geodata.sso.config.SsoProperties;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Registers the environment's CAS services from configuration (P1-5, re-review 2026-11-30).
 *
 * <p>The re-review found that STRICT mode - which P0-3 correctly made the default - only admits
 * services present in {@code cas_service_registry}, and the only row ever seeded was
 * {@code ^http://localhost:8080/.+$}. Production is STRICT, so every real business system's
 * {@code service} parameter was refused with 403: the allow-list had turned into "deny everyone",
 * and there was no supported way to register the real services short of hand-written SQL.
 *
 * <p>This runner inserts {@code sso.cas.seed-service-patterns} idempotently on every boot, so a
 * deployment can declare its services through configuration/env like any other setting. Design
 * choices worth stating:
 *
 * <ul>
 *   <li><b>Additive only.</b> A pattern that disappears from config is NOT deleted from the table.
 *       Deleting on config change would let a careless edit silently cut off a live integration;
 *       retirement stays an explicit SQL act.</li>
 *   <li><b>Runs regardless of {@code sso.bootstrap.seed}.</b> That flag exists to stop demo
 *       users/secrets reaching production. Service registration is production configuration, not
 *       demo data - gating it behind the demo switch is exactly how the baseline shipped with an
 *       empty registry.</li>
 *   <li><b>Invalid patterns fail loudly at startup.</b> A regex that does not compile is a typo
 *       that would otherwise deny every service at runtime; refusing to boot is the cheaper
 *       failure (this is a config error, and the message names the offending pattern).</li>
 * </ul>
 */
@Component
public class CasServiceRegistrySeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CasServiceRegistrySeeder.class);

    private final SsoProperties props;

    private final JdbcTemplate jdbc;

    public CasServiceRegistrySeeder(SsoProperties props, JdbcTemplate jdbc) {
        this.props = props;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> patterns = props.getCas().getSeedServicePatterns();
        if (patterns == null || patterns.isEmpty()) {
            if (props.getCas().getServiceRegistryMode() == SsoProperties.ServiceRegistryMode.STRICT) {
                log.info("STRICT service-registry mode with no sso.cas.seed-service-patterns configured: "
                        + "only services already in cas_service_registry can obtain tickets. "
                        + "Set SSO_CAS_SERVICE_PATTERNS for this environment (see docs/deployment.md).");
            }
            return;
        }
        for (String raw : patterns) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String pattern = raw.trim();
            // Compile it now: a broken regex should stop the deployment, not silently 403 every app.
            java.util.regex.Pattern.compile(pattern);
            seedOne(pattern);
        }
        log.info("service registry seeding done: {} configured pattern(s)", patterns.size());
    }

    private void seedOne(String pattern) {
        Integer existing = jdbc.queryForObject(
                "select count(*) from cas_service_registry where service_pattern = ?",
                Integer.class, pattern);
        if (existing != null && existing > 0) {
            log.info("service pattern already registered: {}", pattern);
            return;
        }
        jdbc.update("insert into cas_service_registry (service_pattern, name, enabled, allow_proxy) "
                + "values (?, ?, true, false)", pattern, "configured via sso.cas.seed-service-patterns");
        log.info("registered service pattern from configuration: {}", pattern);
    }
}
