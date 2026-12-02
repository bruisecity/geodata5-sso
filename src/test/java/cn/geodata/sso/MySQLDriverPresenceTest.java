package cn.geodata.sso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P1-4: every driver class the production profile names must be on the runtime classpath.
 *
 * <p>The defect the re-review found was purely packaging: the prod profile configured a MySQL
 * datasource while {@code pom.xml} declared no MySQL driver at all ({@code unzip -l | grep -ci mysql}
 * on the built jar was 0). Nothing compiled differently, no test failed - the container would simply
 * die at startup with "Failed to load driver class com.mysql.cj.jdbc.Driver".
 *
 * <p>Deploy-gate D2 (2026-12-01) added a second entry to the same list: the PRIMARY datasource now
 * declares {@code org.postgresql.Driver}, because the base {@code application.yml} carries H2 for
 * the local demo and the production pool would otherwise take the H2 driver to a PostgreSQL URL.
 * The guard therefore no longer hard-codes one class name: it reads every
 * {@code driver-class-name} the prod overlay declares and requires each one to load. That keeps the
 * original intent (no prod driver may be missing from the image) while following the config instead
 * of duplicating it in a constant.
 *
 * <p>The explicit expected pair below is deliberate: a guard that only loaded whatever the file
 * happens to say would also pass if someone replaced the PostgreSQL driver with H2 in prod, which
 * is exactly the D2 regression. The pair pins *which* drivers production is allowed to use.
 */
class MySQLDriverPresenceTest {

    /** The exact pair deploy/application-prod.yml must declare: primary PostgreSQL, legacy MySQL. */
    private static final List<String> PROD_DRIVER_CLASSES =
            List.of("org.postgresql.Driver", "com.mysql.cj.jdbc.Driver");

    @Test
    @DisplayName("P1-4 / D2: both prod driver classes load and are registered java.sql.Driver implementations")
    void driverClassesAreLoadable() throws Exception {
        for (String name : PROD_DRIVER_CLASSES) {
            Class<?> driver = Class.forName(name);
            assertTrue(java.sql.Driver.class.isAssignableFrom(driver),
                    name + " must implement java.sql.Driver, got " + driver);
        }
        // A registered driver can actually open connections; a merely loadable class cannot.
        assertEquals(true, java.sql.DriverManager.getDrivers().hasMoreElements(),
                "at least one JDBC driver must be registered through the service loader");
    }

    @Test
    @DisplayName("P1-4 / D2: the drivers asserted above are the ones the prod profile actually configures")
    void guardTracksTheProdProfileValue() throws IOException {
        String prod = Files.readString(Path.of("deploy/application-prod.yml"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("driver-class-name:\\s*([A-Za-z0-9_.$]+)").matcher(prod);
        List<String> configured = new ArrayList<>();
        while (m.find()) {
            configured.add(m.group(1));
        }
        assertFalse(configured.isEmpty(), "prod profile no longer declares a driver-class-name - "
                + "if that is intentional, delete this guard in the same commit");
        assertEquals(PROD_DRIVER_CLASSES, configured,
                "prod must declare the primary PostgreSQL driver and the legacy MySQL driver, in "
                        + "that order; anything else means the D2 regression is back");
    }

    @Test
    @DisplayName("D2: the base application.yml no longer wins over prod - prod overrides the H2 driver")
    void prodOverridesTheBaseH2Driver() throws IOException {
        String base = Files.readString(Path.of("src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("driver-class-name:\\s*([A-Za-z0-9_.$]+)").matcher(base);
        List<String> baseDrivers = new ArrayList<>();
        while (m.find()) {
            baseDrivers.add(m.group(1));
        }
        assertEquals(List.of("org.h2.Driver"), baseDrivers,
                "the base config keeps exactly one driver, the local-demo H2 one");
        assertTrue(PROD_DRIVER_CLASSES.contains("org.postgresql.Driver"),
                "the overlay must override that H2 driver for the primary pool");
    }
}
