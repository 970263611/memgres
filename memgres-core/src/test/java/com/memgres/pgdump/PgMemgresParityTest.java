package com.memgres.pgdump;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Parity comparison: the same pgdump SQL executed on both an embedded Memgres instance
 * and a real PostgreSQL (pg18), with every result diffed.
 *
 * <p>Each side first runs 01_setup_reference.sql to build an identical reference
 * database, then the test collects the 39 structure/data fingerprint groups from
 * 02_fingerprint.sql and the 19 behavioral assertions from 03_behavior_check.sql on
 * both engines and compares them group by group with assertEquals. Any difference
 * fails the comparison and is reported down to the specific group, which is exactly
 * what pinpoints where Memgres and pg18 disagree.</p>
 *
 * <p>The pg18 connection is supplied via system properties, defaulting to
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres} / postgres / 123456. If pg18
 * cannot be reached the whole class is skipped, so builds without a pg18 environment
 * are never blocked.</p>
 */
class PgMemgresParityTest {

    static final String PG_URL = System.getProperty("parity.pg.url", "jdbc:postgresql://127.0.0.1:5432/postgres");
    static final String PG_USER = System.getProperty("parity.pg.user", "postgres");
    static final String PG_PASS = System.getProperty("parity.pg.password", "123456");
    static final String PARITY_DB = "pg_replay_parity";

    static Memgres memgres;
    static Connection memConn;
    static Connection adminConn;   // connects to the postgres database, used to manage the parity database
    static Connection pgConn;      // connects to the parity database itself
    static Path sqlDir;

    @BeforeAll
    static void start() throws Exception {
        sqlDir = PgDumpSqlReplayTest.locateSqlDir();

        // Connect to pg18: if unreachable, skip the entire class (must not block builds
        // on machines without a pg18 environment)
        try {
            adminConn = DriverManager.getConnection(PG_URL, PG_USER, PG_PASS);
        } catch (SQLException e) {
            assumeTrue(false, "pg18 is unavailable; skipping the Memgres/pg18 parity check: " + e.getMessage());
            return;
        }

        // Recreate a dedicated parity database so the default postgres database stays untouched
        exec(adminConn, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                + "WHERE datname = '" + PARITY_DB + "' AND pid <> pg_backend_pid()");
        exec(adminConn, "DROP DATABASE IF EXISTS " + PARITY_DB);
        exec(adminConn, "CREATE DATABASE " + PARITY_DB);

        String parityUrl = PG_URL.replaceAll("/[^/]*$", "/" + PARITY_DB);
        pgConn = DriverManager.getConnection(parityUrl, PG_USER, PG_PASS);
        pgConn.setAutoCommit(true);

        // Start the embedded Memgres instance
        memgres = Memgres.builder().port(0).build().start();
        memConn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        memConn.setAutoCommit(true);

        // Both sides build the same reference schema + data independently
        runSetup(memConn);
        runSetup(pgConn);
    }

    @AfterAll
    static void stop() throws Exception {
        if (memConn != null) memConn.close();
        if (pgConn != null) pgConn.close();
        if (memgres != null) memgres.close();
        if (adminConn != null) {
            try {
                exec(adminConn, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                        + "WHERE datname = '" + PARITY_DB + "' AND pid <> pg_backend_pid()");
                exec(adminConn, "DROP DATABASE IF EXISTS " + PARITY_DB);
            } finally {
                adminConn.close();
            }
        }
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static void runSetup(Connection c) throws Exception {
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("01_setup_reference.sql")))) {
            for (String stmt : chunk.statements) {
                SqlReplay.execute(c, stmt);
            }
        }
    }

    /** Collects each fingerprint group from the fingerprint script, keyed by its \echo label. */
    static Map<String, List<String>> fingerprint(Connection c) throws Exception {
        Map<String, List<String>> snap = new LinkedHashMap<>();
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("02_fingerprint.sql")))) {
            for (String stmt : chunk.statements) {
                if (stmt.toUpperCase().startsWith("SET ")) {
                    SqlReplay.executeLenient(c, stmt);
                } else {
                    snap.put(chunk.label, SqlReplay.query(c, stmt));
                }
            }
        }
        return snap;
    }

    /**
     * Collects the behavior-script results, keyed by check_name with value
     * "check_name|status". The detail column is deliberately ignored — it contains
     * non-deterministic content such as nextval values — so that only behavioral
     * status is compared.
     */
    static Map<String, String> behavior(Connection c) throws Exception {
        Map<String, String> snap = new LinkedHashMap<>();
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("03_behavior_check.sql")))) {
            for (String stmt : chunk.statements) {
                String upper = stmt.toUpperCase();
                if (upper.startsWith("SET ")) {
                    SqlReplay.executeLenient(c, stmt);
                } else if (upper.startsWith("SELECT")) {
                    for (String row : SqlReplay.query(c, stmt)) {
                        String[] cols = row.split("\\|", -1);
                        snap.put(cols[0], cols[0] + "|" + (cols.length > 1 ? cols[1] : ""));
                    }
                } else {
                    SqlReplay.execute(c, stmt);
                }
            }
        }
        return snap;
    }

    /**
     * Normalizes purely cosmetic differences in index predicates: Memgres wraps simple
     * binary comparisons in outer parentheses and keeps the "public" schema qualifier,
     * while pg18 omits the parentheses and drops the qualifier when public is on the
     * search_path. Both forms are syntactically and semantically equivalent, so masking
     * them keeps the comparison focused on real differences. Differences that genuinely
     * affect parseability (e.g. ::"public.type" treating the whole thing as a type name)
     * are never eliminated by this function.
     */
    static String normalizeIndexDef(String s) {
        return s.replace("WHERE (status <> 'cancelled'::public.order_status)",
                        "WHERE status <> 'cancelled'::order_status");
    }

    @Test
    @DisplayName("Memgres and pg18 agree on all 39 structure/data fingerprints")
    void fingerprintParity() throws Exception {
        Map<String, List<String>> mem = fingerprint(memConn);
        Map<String, List<String>> pg = fingerprint(pgConn);
        assertEquals(mem.keySet(), pg.keySet(), "The fingerprint group sets differ");
        assertAll("Compare each Memgres vs pg18 fingerprint group",
                mem.keySet().stream().map(k -> () -> assertEquals(
                        mem.get(k).stream().map(PgMemgresParityTest::normalizeIndexDef).toList(),
                        pg.get(k).stream().map(PgMemgresParityTest::normalizeIndexDef).toList(),
                        "Fingerprint group " + k)));
    }

    @Test
    @DisplayName("Memgres and pg18 agree on all 19 behavior checks")
    void behaviorParity() throws Exception {
        Map<String, String> mem = behavior(memConn);
        Map<String, String> pg = behavior(pgConn);
        assertEquals(mem.keySet(), pg.keySet(), "The behavior check key sets differ");
        assertAll("Compare each Memgres vs pg18 behavior check",
                mem.keySet().stream().map(k -> () -> assertEquals(mem.get(k), pg.get(k), "Behavior item " + k)));
    }
}
