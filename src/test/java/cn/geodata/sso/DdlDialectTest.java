package cn.geodata.sso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P1-3: exactly one dialect of DDL may be deployed, and the two spellings of the same tables must
 * describe the same columns.
 *
 * <p>Background: {@code deploy/docker-compose.yml} used to mount {@code sql/sas/*.sql} into a
 * PostgreSQL {@code docker-entrypoint-initdb.d}. Those files are the stock Spring Authorization
 * Server DDL in MySQL types - the file's own header says "if using PostgreSQL, change blob to
 * text/timestamp to timestamptz". PostgreSQL aborts on the first {@code blob} column ("Unknown data
 * type: BLOB"), so a brand-new production database never came up.
 *
 * <p>There is no PostgreSQL or Docker in this build environment, so this cannot be proved by
 * starting the container. It is proved statically instead, on the exact bytes that compose mounts:
 * <ol>
 *   <li>{@link #mountedFilesArePostgresqlClean()} - every initdb script referenced by compose uses
 *       only PostgreSQL types (no {@code blob}, no bare {@code timestamp} without a time zone).</li>
 *   <li>{@link #columnParityBetweenDeployedAndUpstream()} - the deployed {@code schema.sql} and the
 *       upstream {@code sql/sas/*} spells declare identical column sets per table, so the reference
 *       copy cannot silently drift away from what is actually created.</li>
 * </ol>
 */
class DdlDialectTest {

    private static final Path ROOT = Path.of("");
    private static final Path COMPOSE = ROOT.resolve("deploy/docker-compose.yml");
    private static final Path DEPLOYED = ROOT.resolve("src/main/resources/db/schema.sql");
    private static final Path UPSTREAM_DIR = ROOT.resolve("sql/sas");

    @Test
    @DisplayName("P1-3: every initdb script compose mounts is free of MySQL-only types")
    void mountedFilesArePostgresqlClean() throws IOException {
        String compose = Files.readString(COMPOSE, StandardCharsets.UTF_8);
        // Matches both a single-file mount and a DIRECTORY mount (`../sql/sas:/docker-entrypoint-
        // initdb.d/01-sas:ro`). The directory form is the one that shipped the defect: it silently
        // loads every *.sql inside, so the guard has to expand directories too - an earlier version
        // of this test only matched `*.sql:` and stayed green while the bug was reintroduced.
        Matcher m = Pattern.compile("(?m)^\\s*-\\s*([^\\s:]+):/docker-entrypoint-initdb\\.d/")
                .matcher(compose);
        List<String> mounts = new ArrayList<>();
        while (m.find()) {
            mounts.add(m.group(1));
        }
        assertFalse(mounts.isEmpty(), "compose no longer mounts any initdb script - if that is "
                + "intentional, delete this guard in the same commit");

        List<Path> scripts = new ArrayList<>();
        for (String relative : mounts) {
            Path source = ROOT.resolve("deploy").resolve(relative).normalize();
            assertTrue(Files.exists(source), "compose mounts a path that does not exist: " + source);
            if (Files.isDirectory(source)) {
                try (Stream<Path> files = Files.list(source)) {
                    files.filter(p -> p.toString().endsWith(".sql")).forEach(scripts::add);
                }
            } else {
                scripts.add(source);
            }
        }
        assertFalse(scripts.isEmpty(), "compose mounts initdb paths but none of them contains .sql");

        for (Path file : scripts) {
            String body = stripComments(Files.readString(file, StandardCharsets.UTF_8));
            assertFalse(body.matches("(?is).*\\bblob\\b.*"),
                    file + " declares a blob column; PostgreSQL aborts initdb on it");
            // `timestamp with time zone` is fine; a bare `timestamp` is MySQL's default mapping.
            String withoutTz = body.replaceAll("(?i)timestamp with time zone", "TIMESTAMPTZ");
            assertFalse(withoutTz.matches("(?is).*\\btimestamp\\b.*"),
                    file + " declares a bare timestamp; use timestamp with time zone");
        }
    }

    @Test
    @DisplayName("P1-3: the mounted DDL and the upstream reference declare the same columns")
    void columnParityBetweenDeployedAndUpstream() throws IOException {
        Map<String, List<String>> deployed = columnsPerTable(DEPLOYED);
        assertFalse(deployed.isEmpty(), "no CREATE TABLE parsed out of " + DEPLOYED);

        Map<String, List<String>> upstream = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(UPSTREAM_DIR)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
                upstream.putAll(columnsPerTable(file));
            }
        }
        assertFalse(upstream.isEmpty(), "no CREATE TABLE parsed out of " + UPSTREAM_DIR);

        // Every upstream table must exist in the deployed schema with the identical column list.
        for (Map.Entry<String, List<String>> entry : upstream.entrySet()) {
            assertTrue(deployed.containsKey(entry.getKey()),
                    "table " + entry.getKey() + " exists upstream but is not deployed");
            assertEquals(entry.getValue(), deployed.get(entry.getKey()),
                    "column set drift for table " + entry.getKey()
                            + ": deployed=" + deployed.get(entry.getKey()) + " upstream=" + entry.getValue());
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** Comments are stripped first: both headers quote the very type names we are scanning for. */
    private static String stripComments(String sql) {
        String withoutBlock = sql.replaceAll("(?s)/\\*.*?\\*/", " ");
        StringBuilder sb = new StringBuilder();
        for (String line : withoutBlock.split("\\R")) {
            int dash = line.indexOf("--");
            sb.append(dash >= 0 ? line.substring(0, dash) : line).append('\n');
        }
        return sb.toString();
    }

    /** Column names in declaration order, per CREATE TABLE. Constraint lines are skipped. */
    static Map<String, List<String>> columnsPerTable(Path file) throws IOException {
        String body = stripComments(Files.readString(file, StandardCharsets.UTF_8));
        Map<String, List<String>> result = new LinkedHashMap<>();
        Matcher table = Pattern.compile("(?is)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?"
                + "([\\w\".]+)\\s*\\(([^;]*?)\\)\\s*(?:;|ENGINE)").matcher(body);
        while (table.find()) {
            String tableName = table.group(1).replace("\"", "").trim();
            List<String> columns = new ArrayList<>();
            for (String rawLine : table.group(2).split("\\R")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith(")")) {
                    continue;
                }
                if (line.matches("(?is)(PRIMARY|UNIQUE|CONSTRAINT|FOREIGN|KEY)\\b.*")) {
                    continue;
                }
                String col = line.split("[\\s(]", 2)[0].replace("\"", "").replace(",", "");
                if (!col.isEmpty()) {
                    columns.add(col);
                }
            }
            result.put(tableName, columns);
        }
        return result;
    }
}
