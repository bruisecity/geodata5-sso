package cn.geodata.sso.config;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Second, read-only data source for the legacy MySQL user table (P0-6 fix, review 2026-11-29).
 *
 * <p>The review found that "legacy is read-only" existed only as an unused boolean: a single
 * {@code JdbcTemplate} served both {@code t_customer} and our own tables, so nothing structurally
 * prevented a write against the production legacy database, and {@code deploy/application-prod.yml}
 * pointed both at one PostgreSQL URL while {@code .env.example} offered a MySQL URL under a
 * different name.
 *
 * <p>Two ways this bean resolves:
 *
 * <ol>
 *   <li>{@code sso.legacy.datasource.url} set (production): a dedicated pool with
 *       {@code readOnly=true}, its own credentials, and its own {@link JdbcTemplate}. Legacy tables
 *       are then reachable <em>only</em> through that pool, and {@link LegacyReadOnlyGuard} refuses
 *       writes in code before the driver ever sees them.</li>
 *   <li>not set (local/dev H2): falls back to the primary data source, because there the legacy
 *       table is a throwaway local table created by {@code db/schema-local-legacy.sql}. The guard
 *       reports "local", so nothing silently pretends to be a read-only production boundary.</li>
 * </ol>
 */
@Configuration
public class LegacyDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(LegacyDataSourceConfig.class);

    /** Bean name used by every legacy-table reader. */
    public static final String LEGACY_JDBC_TEMPLATE = "legacyJdbcTemplate";

    public static final String LEGACY_DATA_SOURCE = "legacyDataSource";

    /**
     * The legacy pool. Deliberately not {@code @Primary}: our own tables keep using the Boot
     * auto-configured primary data source unchanged.
     */
    @Bean(name = LEGACY_DATA_SOURCE)
    @ConditionalOnExpression("'${sso.legacy.datasource.url:}'.trim().length() > 0")
    public DataSource legacyDataSource(SsoProperties props) {
        SsoProperties.Legacy.LegacyDatasource cfg = props.getLegacy().getDatasource();
        HikariDataSource ds = DataSourceBuilder.create()
                .type(HikariDataSource.class)
                .url(cfg.getUrl())
                .username(cfg.getUsername())
                .password(cfg.getPassword())
                .driverClassName(cfg.getDriverClassName())
                .build();
        // Pool-level read-only is the second line of defence: even a stray UPDATE through this
        // DataSource is refused by the connection setup.
        ds.setReadOnly(true);
        ds.setMaximumPoolSize(cfg.getHikari().getMaximumPoolSize());
        ds.setPoolName("legacy-readonly");
        log.info("legacy read-only data source configured: {} (readOnly=true, pool=legacy-readonly)",
                cfg.getUrl());
        return ds;
    }

    @Bean(name = LEGACY_JDBC_TEMPLATE)
    public JdbcTemplate legacyJdbcTemplate(
            @Qualifier(LEGACY_DATA_SOURCE) ObjectProvider<DataSource> legacyDataSource,
            DataSource primaryDataSource) {
        DataSource ds = legacyDataSource.getIfAvailable();
        if (ds == null) {
            log.warn("sso.legacy.datasource.url is not set: legacy tables are read from the PRIMARY "
                    + "data source. Only correct for local/dev H2; in production configure the "
                    + "read-only MySQL account, otherwise the legacy/own-table boundary is not enforced.");
            ds = primaryDataSource;
        }
        JdbcTemplate template = new JdbcTemplate(ds);
        template.setFetchSize(100);
        return template;
    }

    /**
     * Single source of truth for "may I write to the legacy table?".
     *
     * <p>Code-level guarantee (review P0-6 asked for exactly this): when a separate external legacy
     * database is configured, any legacy write throws, independent of {@code sso.bootstrap.seed} or
     * {@code sso.legacy.read-only-source-of-truth} being mis-set. Configuration switches alone are
     * what the review called "a convention, not a guarantee".
     */
    @Bean
    public LegacyReadOnlyGuard legacyReadOnlyGuard(
            @Qualifier(LEGACY_DATA_SOURCE) ObjectProvider<DataSource> legacyDataSource) {
        return new LegacyReadOnlyGuard(legacyDataSource.getIfAvailable() != null);
    }

    /** Guard consulted before any statement that would touch a legacy table. */
    public static final class LegacyReadOnlyGuard {

        private final boolean externalLegacyDb;

        LegacyReadOnlyGuard(boolean externalLegacyDb) {
            this.externalLegacyDb = externalLegacyDb;
        }

        /** True when {@code sso.legacy.datasource.url} points at a real (external) legacy database. */
        public boolean isExternalLegacyDb() {
            return externalLegacyDb;
        }

        /**
         * @throws IllegalStateException when the legacy table must not be written
         */
        public void assertWritable(String operation) {
            if (externalLegacyDb) {
                throw new IllegalStateException(
                        "Refusing to write to the legacy table (" + operation + "): "
                                + "sso.legacy.datasource.url points at an external read-only legacy "
                                + "database. Legacy user data is never written by this service "
                                + "(architecture 5.7.4); all writes go to sso_* extension tables.");
            }
        }
    }
}
