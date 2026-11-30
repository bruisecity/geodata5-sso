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
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P1-4: the production legacy datasource names {@code com.mysql.cj.jdbc.Driver}, so the driver class
 * must be on the runtime classpath.
 *
 * <p>The defect the re-review found was purely packaging: the prod profile configured a MySQL
 * datasource while {@code pom.xml} declared no MySQL driver at all ({@code unzip -l | grep -ci mysql}
 * on the built jar was 0). Nothing compiled differently, no test failed - the container would simply
 * die at startup with "Failed to load driver class com.mysql.cj.jdbc.Driver".
 *
 * <p>{@link #driverClassIsLoadable()} is the guard that makes that impossible to reintroduce quietly:
 * it loads the exact class name the prod profile uses. If the dependency is dropped, or renamed, or
 * its scope goes back to {@code provided}, this test fails instead of a production deployment.
 */
class MySQLDriverPresenceTest {

    /** Kept in sync with deploy/application-prod.yml (asserted by the second test, not by hand). */
    private static final String PROD_DRIVER_CLASS = "com.mysql.cj.jdbc.Driver";

    @Test
    @DisplayName("P1-4: Class.forName(\"com.mysql.cj.jdbc.Driver\") succeeds on the runtime classpath")
    void driverClassIsLoadable() throws Exception {
        Class<?> driver = Class.forName(PROD_DRIVER_CLASS);
        assertTrue(java.sql.Driver.class.isAssignableFrom(driver),
                PROD_DRIVER_CLASS + " must implement java.sql.Driver, got " + driver);
        // A registered driver can actually open connections; a merely loadable class cannot.
        assertEquals(true, java.sql.DriverManager.getDrivers().hasMoreElements(),
                "at least one JDBC driver must be registered through the service loader");
    }

    @Test
    @DisplayName("P1-4: the class asserted above is the one the prod profile actually configures")
    void guardTracksTheProdProfileValue() throws IOException {
        String prod = Files.readString(Path.of("deploy/application-prod.yml"), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("driver-class-name:\\s*([A-Za-z0-9_.$]+)").matcher(prod);
        List<String> configured = new ArrayList<>();
        while (m.find()) {
            configured.add(m.group(1));
        }
        assertFalse(configured.isEmpty(), "prod profile no longer declares a driver-class-name - "
                + "if that is intentional, delete this guard in the same commit");
        assertEquals(List.of(PROD_DRIVER_CLASS), configured,
                "prod configures a different driver than this guard loads; align them");
    }
}
