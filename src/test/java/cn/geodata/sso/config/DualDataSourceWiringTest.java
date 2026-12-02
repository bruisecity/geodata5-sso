package cn.geodata.sso.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

/**
 * D1 regression (deploy gate, 2026-12-01): with a SECOND data source configured, the primary pool
 * must still exist and own-table writes must land on it.
 *
 * <p>The measured production failure was not a subtle bug: once {@code sso.legacy.datasource.url}
 * was set, Boot's {@code DataSourceAutoConfiguration} backed off on
 * {@code @ConditionalOnMissingBean(DataSource)} and the primary pool was never created; then
 * {@code JdbcTemplateAutoConfiguration}'s {@code JdbcTemplateConfiguration} backed off on
 * {@code @ConditionalOnMissingBean(JdbcOperations)} because {@code legacyJdbcTemplate} already
 * existed. Every type-injected {@code JdbcTemplate} resolved to the read-only MySQL pool: the
 * PostgreSQL database saw 0 connections while MySQL showed 8 idle ones, and
 * {@code sso_signing_key} could not be written ("Connection is read-only").
 *
 * <p>This test reproduces that exact shape - two data sources, both configured - and asserts what
 * was absent in production:
 *
 * <ol>
 *   <li>two distinct pools exist, each with its own URL;</li>
 *   <li>the type-injected {@code JdbcTemplate} is the PRIMARY one, not the legacy one;</li>
 *   <li>{@code @Primary} is on the primary pool, so {@code @ConditionalOnSingleCandidate} has an
 *       answer and {@code spring.sql.init} keeps running against it;</li>
 *   <li>a write through the injected template lands in the primary database, and a read through
 *       the named legacy template lands in the legacy one - proven by table existence, not by bean
 *       type, because "the wrong pool" is exactly the failure mode.</li>
 * </ol>
 *
 * <p>The legacy URL points at a second in-memory H2 database with the legacy DDL applied, so the
 * test needs no MySQL server while still exercising two independent physical databases. That is
 * the point: the defect was pool routing, not the MySQL driver.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        // The legacy pool only exists when this is set (same condition as in production).
        "sso.legacy.datasource.url=jdbc:h2:mem:ssolegacy;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DB_CLOSE_DELAY=-1",
        // Same lesson as D2: a pool pointed at a URL must also state the driver that URL needs.
        // The legacy pool defaults to com.mysql.cj.jdbc.Driver (correct in production), so this
        // H2-backed test must override it explicitly.
        "sso.legacy.datasource.driver-class-name=org.h2.Driver",
        "sso.legacy.datasource.username=sa",
        "sso.legacy.datasource.password=",
        // The legacy DB is our own in-memory one, so seeding must not be blocked by the
        // external-read-only guard (see BootstrapSeeder.assertLegacySeedSafe).
        "sso.legacy.read-only-source-of-truth=false",
        "sso.bootstrap.seed=false",
})
class DualDataSourceWiringTest {

    @Autowired
    private ConfigurableApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    @Qualifier(LegacyDataSourceConfig.LEGACY_JDBC_TEMPLATE)
    private JdbcTemplate legacyJdbc;

    private DataSource primary() {
        return context.getBean(PrimaryDataSourceConfig.PRIMARY_DATA_SOURCE, DataSource.class);
    }

    @Test
    @DisplayName("D1: both pools are created and are two different DataSources")
    void bothPoolsExist() {
        Map<String, DataSource> pools = context.getBeansOfType(DataSource.class);
        assertTrue(pools.containsKey(PrimaryDataSourceConfig.PRIMARY_DATA_SOURCE),
                "the primary pool must exist even when a legacy datasource is configured; "
                        + "found: " + pools.keySet());
        assertTrue(pools.containsKey(LegacyDataSourceConfig.LEGACY_DATA_SOURCE),
                "the legacy read-only pool must exist when its URL is set; found: " + pools.keySet());

        DataSource primary = pools.get(PrimaryDataSourceConfig.PRIMARY_DATA_SOURCE);
        DataSource legacy = pools.get(LegacyDataSourceConfig.LEGACY_DATA_SOURCE);
        assertNotSame(primary, legacy, "primary and legacy must not be the same DataSource");

        assertTrue(primary instanceof HikariDataSource, "the primary pool must be a Hikari pool");
        assertEquals("jdbc:h2:mem:ssotest", ((HikariDataSource) primary).getJdbcUrl()
                        .replaceAll(";.*$", ""),
                "the primary pool must still point at the primary URL from application-test.yml");
        assertEquals("jdbc:h2:mem:ssolegacy", ((HikariDataSource) legacy).getJdbcUrl()
                        .replaceAll(";.*$", ""),
                "the legacy pool must point at the legacy URL");
        assertEquals("legacy-readonly", ((HikariDataSource) legacy).getPoolName(),
                "the legacy pool keeps its distinctive pool name so the startup log is readable");
    }

    @Test
    @DisplayName("D1: the type-injected JdbcTemplate is the PRIMARY one, not the legacy read-only pool")
    void typeInjectedTemplateIsPrimary() {
        assertNotSame(legacyJdbc, jdbc,
                "the legacy template must not be the bean type-injection hands out");
        assertEquals(primary(), jdbc.getDataSource(),
                "type-injected JdbcTemplate must be backed by the primary DataSource");
        assertEquals(context.getBean(LegacyDataSourceConfig.LEGACY_DATA_SOURCE, DataSource.class),
                legacyJdbc.getDataSource(),
                "the named legacy template must stay backed by the legacy DataSource");
    }

    @Test
    @DisplayName("D1: @Primary is on the primary pool (what @ConditionalOnSingleCandidate needs)")
    void primaryPoolIsActuallyMarkedPrimary() {
        assertTrue(context.getBeanFactory().getBeanDefinition(PrimaryDataSourceConfig.PRIMARY_DATA_SOURCE)
                        .isPrimary(),
                "the primary DataSource bean must be @Primary, otherwise Boot's single-candidate "
                        + "conditions have two candidates and back off again");
        assertFalse(context.getBeanFactory()
                        .getBeanDefinition(LegacyDataSourceConfig.LEGACY_DATA_SOURCE).isPrimary(),
                "the legacy pool must NOT be primary - that is what sent every write to MySQL");
        assertTrue(context.getBeanFactory().getBeanDefinition(PrimaryDataSourceConfig.PRIMARY_JDBC_TEMPLATE)
                        .isPrimary(),
                "the primary JdbcTemplate must be @Primary so type-injection cannot pick the legacy one");
    }

    @Test
    @DisplayName("D1: a write through the injected template lands in the PRIMARY database")
    void writesLandInThePrimaryDatabase() {
        // sso_signing_key exists only in the primary schema. If routing regressed to the legacy
        // pool this insert would fail with "table not found" / "Connection is read-only" - which is
        // the production symptom this test exists to prevent.
        Integer before = jdbc.queryForObject("select count(*) from sso_signing_key", Integer.class);
        assertNotNull(before, "the primary schema must be initialised (spring.sql.init ran)");

        jdbc.update("insert into sso_signing_key (kid, algorithm, private_key_pkcs8, public_key_x509)"
                + " values (?, ?, ?, ?)",
                "d1-routing-probe", "RS256", "probe-private", "probe-public");

        assertEquals(before + 1,
                jdbc.queryForObject("select count(*) from sso_signing_key", Integer.class),
                "the row must be visible through the primary template");

        // And it must NOT be visible from the legacy pool: two physically separate databases.
        Integer legacyTables = legacyJdbc.queryForObject(
                "select count(*) from information_schema.tables where table_name = 'sso_signing_key'",
                Integer.class);
        assertEquals(0, legacyTables,
                "sso_signing_key must not exist in the legacy database - if it does, the two pools "
                        + "are the same database again and the boundary is fake");
    }

    @Test
    @DisplayName("D1: the legacy pool is read-only at the pool level")
    void legacyPoolIsReadOnly() {
        assertTrue(((HikariDataSource) context.getBean(
                        LegacyDataSourceConfig.LEGACY_DATA_SOURCE, DataSource.class)).isReadOnly(),
                "the legacy pool must keep readOnly=true as its second line of defence");
        assertFalse(((HikariDataSource) primary()).isReadOnly(),
                "the primary pool must be writable");
    }

    @Test
    @DisplayName("check item 3 / L3: the code guard refuses legacy writes before the driver sees them")
    void legacyWriteGuardRefusesBeforeTheDriver() {
        LegacyDataSourceConfig.LegacyReadOnlyGuard guard =
                context.getBean(LegacyDataSourceConfig.LegacyReadOnlyGuard.class);
        assertTrue(guard.isExternalLegacyDb(),
                "with sso.legacy.datasource.url set, the guard must treat the legacy DB as external");

        IllegalStateException thrown = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> guard.assertWritable("seed t_customer"),
                "a legacy write must be refused in code, not left to the read-only connection");
        assertTrue(thrown.getMessage().contains("read-only"),
                "the refusal must say why: " + thrown.getMessage());
    }
}
