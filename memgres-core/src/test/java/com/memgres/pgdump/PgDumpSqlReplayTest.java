package com.memgres.pgdump;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executes the three SQL scripts under scripts/pgdump-sql directly as JUnit tests.
 *
 * <p>These 69 pgdump integration scenarios used to be skipped via {@code @EnabledIf}
 * because pg_dump 18 was unavailable, leaving the SQL scripts to be run by hand with
 * psql. This test replays the very same SQL against an embedded Memgres instance so
 * that {@code mvn test} automatically runs construction + fingerprint + behavior
 * assertions, removing the dependency on an external pg_dump/psql setup.</p>
 *
 * <p>The same SQL is still diffed source-database vs target-database by run_roundtrip.sh
 * with psql; tests and shell scripts share the one data source.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PgDumpSqlReplayTest {

    static Memgres memgres;
    static Connection conn;
    static Path sqlDir;
    static int setupStatements;

    @BeforeAll
    static void start() throws Exception {
        sqlDir = locateSqlDir();
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        conn.setAutoCommit(true);

        // Build the reference schema + data: every DDL/DML statement in
        // 01_setup_reference.sql is really executed against the engine
        setupStatements = 0;
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("01_setup_reference.sql")))) {
            for (String stmt : chunk.statements) {
                SqlReplay.execute(conn, stmt);
                setupStatements++;
            }
        }
    }

    @AfterAll
    static void stop() throws Exception {
        if (conn != null) conn.close();
        if (memgres != null) memgres.close();
    }

    /** Works both when the working directory is the Maven module root and the repository root. */
    static Path locateSqlDir() {
        List<Path> candidates = Arrays.asList(
                Paths.get("scripts", "pgdump-sql"),
                Paths.get("cache", "postgres-cache", "scripts", "pgdump-sql"),
                Paths.get(System.getProperty("user.dir"), "scripts", "pgdump-sql"));
        for (Path p : candidates) {
            if (Files.isRegularFile(p.resolve("01_setup_reference.sql"))) {
                return p;
            }
        }
        throw new IllegalStateException("Cannot locate the pgdump-sql directory, tried: " + candidates);
    }

    static String q1(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); var rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    @Order(1)
    @DisplayName("setup script builds the reference schema and data")
    void referenceSchemaSetupIsValid() throws Exception {
        assertTrue(setupStatements >= 60, "Too few setup statements executed: " + setupStatements);
        assertEquals("3", q1("SELECT count(*) FROM customers"));
        assertEquals("3", q1("SELECT count(*) FROM orders"));
        assertEquals("4", q1("SELECT count(*) FROM order_items"));
        assertEquals("3", q1("SELECT count(*) FROM products"));
        assertEquals("2", q1("SELECT count(*) FROM reporting.monthly_stats"));
        assertEquals("3", q1("SELECT count(*) FROM tenant_users"));
        assertEquals("2", q1("SELECT count(*) FROM contacts"));
    }

    @Test
    @Order(2)
    @DisplayName("All 39 fingerprint query groups are executable")
    void fingerprintQueriesAllExecutable() throws Exception {
        List<SqlReplay.Chunk> chunks = SqlReplay.parse(SqlReplay.read(sqlDir.resolve("02_fingerprint.sql")));
        int queryGroups = 0;
        for (SqlReplay.Chunk chunk : chunks) {
            for (String stmt : chunk.statements) {
                if (stmt.toUpperCase().startsWith("SET ")) {
                    SqlReplay.executeLenient(conn, stmt);
                } else {
                    SqlReplay.query(conn, stmt); // executing successfully is the pass condition; actual fingerprint values are diffed cross-database by run_roundtrip.sh
                    queryGroups++;
                }
            }
        }
        assertEquals(39, queryGroups, "The number of fingerprint query groups should be 39");
    }

    @Test
    @Order(3)
    @DisplayName("All 19 behavior checks pass without FAIL")
    void behaviorChecksHaveNoFailures() throws Exception {
        List<SqlReplay.Chunk> chunks = SqlReplay.parse(SqlReplay.read(sqlDir.resolve("03_behavior_check.sql")));
        List<String> results = null;
        for (SqlReplay.Chunk chunk : chunks) {
            for (String stmt : chunk.statements) {
                String upper = stmt.toUpperCase();
                if (upper.startsWith("SET ")) {
                    SqlReplay.executeLenient(conn, stmt);
                } else if (upper.startsWith("SELECT")) {
                    results = SqlReplay.query(conn, stmt); // capture the check_result result set
                } else {
                    SqlReplay.execute(conn, stmt);
                }
            }
        }
        assertTrue(results != null, "The behavior script produced no check_result result set");
        assertEquals(19, results.size(), "The number of behavior checks should be 19");
        for (String row : results) {
            String[] cols = row.split("\\|", -1);
            assertFalse("FAIL".equals(cols.length > 1 ? cols[1] : ""),
                    "Behavior assertion failed: " + row);
        }
    }
}
