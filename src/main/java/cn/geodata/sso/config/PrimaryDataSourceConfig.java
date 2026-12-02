package cn.geodata.sso.config;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

/**
 * The PRIMARY data source: our own tables (PostgreSQL in production, H2 in local/dev).
 *
 * <p>Deploy-gate defect D1 (2026-12-01, real PostgreSQL 16.16 + MySQL 8.0.36 evidence). With a
 * second {@link LegacyDataSourceConfig#LEGACY_DATA_SOURCE legacyDataSource} bean present, Boot's
 * {@code DataSourceAutoConfiguration.PooledDataSourceConfiguration} backs off
 * ({@code @ConditionalOnMissingBean(DataSource, XADataSource)}) and the primary pool is never
 * created. Worse, {@code JdbcTemplateAutoConfiguration} imports {@code JdbcTemplateConfiguration},
 * which is {@code @ConditionalOnMissingBean(JdbcOperations)}: because
 * {@code legacyJdbcTemplate} already satisfies that, Boot did not create a primary
 * {@code JdbcTemplate} either. Net effect measured on the real deployment: 7 type-injected
 * {@code JdbcTemplate}s all resolved to the read-only MySQL pool, {@code pg_stat_activity} showed
 * 0 connections to {@code sso}, and {@code sso_signing_key} could not be written
 * ({@code Connection is read-only}).
 *
 * <p>This class makes the primary pool and its template explicit and {@code @Primary}, which is
 * the structural fix rather than sprinkling {@code @Qualifier} over fourteen injection points:
 *
 * <ul>
 *   <li>{@code @Primary} gives {@code @ConditionalOnSingleCandidate(DataSource)} a candidate, so
 *       {@code DataSourceInitializationAutoConfiguration} (the {@code spring.sql.init} path that
 *       applies our own DDL) and {@code JdbcTemplateAutoConfiguration} both stay active;</li>
 *   <li>the explicit {@code jdbcTemplate} bean is named after the primary pool and marked
 *       {@code @Primary}, so type-based injection resolves to PostgreSQL rather than to the one
 *       legacy template;</li>
 *   <li>{@code legacyJdbcTemplate} stays non-primary and is still selected by name through
 *       {@link LegacyDataSourceConfig#LEGACY_JDBC_TEMPLATE} at its two call sites.</li>
 * </ul>
 *
 * <p>Bean name {@code primaryDataSource} (not {@code dataSource}) is deliberate:
 * {@code LegacyDataSourceConfig.legacyJdbcTemplate} takes a {@code DataSource primaryDataSource}
 * parameter, so the by-name match stays unambiguous and does not depend on {@code @Primary}
 * tie-breaking.
 */
@Configuration(proxyBeanMethods = false)
public class PrimaryDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(PrimaryDataSourceConfig.class);

    /** Bean name of the primary pool; also what {@code legacyJdbcTemplate} asks for by name. */
    public static final String PRIMARY_DATA_SOURCE = "primaryDataSource";

    /** Bean name of the primary template; every own-table reader injects this by type. */
    public static final String PRIMARY_JDBC_TEMPLATE = "jdbcTemplate";

    @Primary
    @Bean(name = PRIMARY_DATA_SOURCE)
    @ConfigurationProperties("spring.datasource.hikari")
    public HikariDataSource primaryDataSource(DataSourceProperties properties) {
        HikariDataSource ds = properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
        if (StringUtils.hasText(properties.getName())) {
            ds.setPoolName(properties.getName());
        }
        // D2 (same root cause chain): the driver must come from configuration, never from a
        // hard-coded default. Logging it makes the "prod actually loaded the PostgreSQL driver"
        // question answerable from the startup log alone.
        log.info("primary data source: url={} driver={} user={} poolName={}",
                properties.getUrl(), ds.getDriverClassName(), properties.getUsername(),
                ds.getPoolName());
        return ds;
    }

    /**
     * Primary {@link JdbcTemplate}. Without this bean Boot's {@code JdbcTemplateConfiguration}
     * backs off (see the class javadoc), leaving the legacy read-only template as the only
     * candidate for type-based injection.
     */
    @Primary
    @Bean(name = PRIMARY_JDBC_TEMPLATE)
    public JdbcTemplate jdbcTemplate(@Qualifier(PRIMARY_DATA_SOURCE) DataSource primaryDataSource) {
        JdbcTemplate template = new JdbcTemplate(primaryDataSource);
        template.setFetchSize(100);
        return template;
    }
}
