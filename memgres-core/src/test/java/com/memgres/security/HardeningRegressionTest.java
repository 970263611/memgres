package com.memgres.security;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the 2026-12-03 hardening pass.
 *
 * <p>Each test pins a behavior that was changed because it diverged from PostgreSQL 18 or
 * left a security gap: seeded randomness, the inclusive two-argument random() range, the
 * float8 accumulation order of avg(), finite inverse hyperbolics at huge arguments, and the
 * passwordless identity contract. Running these together catches both a silent
 * regression of the fix and an accidental reintroduction of the old behavior.</p>
 */
class HardeningRegressionTest {

    private static Memgres start() {
        return Memgres.builder().port(0).build().start();
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next(), "Expected a row from: " + sql);
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("setseed makes random() reproducible within a session")
    void seededRandomIsReproducible() throws Exception {
        try (Memgres m = start();
             Connection c = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "")) {
            String first = scalar(c, "SELECT setseed(0.5)");
            assertEquals("", first, "setseed returns void (rendered as an empty string)");
            String a = scalar(c, "SELECT random()");
            // Replanting the same seed must restart the same sequence.
            scalar(c, "SELECT setseed(0.5)");
            String b = scalar(c, "SELECT random()");
            assertEquals(a, b, "The same seed must produce the same first draw");
        }
    }

    @Test
    @DisplayName("random(min, max) includes both bounds")
    void twoArgumentRandomIncludesBothEnds() throws Exception {
        try (Memgres m = start();
             Connection c = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "")) {
            // PG's integer two-argument random() is inclusive at both ends. Over enough
            // draws, both endpoints must appear; a half-open implementation misses max.
            Integer min = null;
            Integer max = null;
            try (Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT v FROM (SELECT random(1, 5) AS v FROM generate_series(1, 4000)) t")) {
                while (rs.next()) {
                    int v = rs.getInt(1);
                    min = min == null ? v : Math.min(min, v);
                    max = max == null ? v : Math.max(max, v);
                }
            }
            assertEquals(1, min, "The lower bound must be reachable");
            assertEquals(5, max, "The upper bound must be reachable");
        }
    }

    @Test
    @DisplayName("avg(float8) accumulates in double precision like PostgreSQL")
    void avgFloat8UsesDoubleAccumulation() throws Exception {
        try (Memgres m = start();
             Connection c = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "")) {
            String avg = scalar(c,
                    "SELECT avg(a)::text FROM (SELECT 0.1::float8 AS a FROM generate_series(1, 1000)) t");
            // An exact BigDecimal sum answers 0.1; PG answers with the accumulated
            // double-rounding error. Pin the exact PG value.
            assertEquals("0.09999999999999859", avg,
                    "avg(float8) must reproduce PostgreSQL's double accumulation");
        }
    }

    @Test
    @DisplayName("asinh/acosh stay finite for very large arguments")
    void inverseHyperbolicLargeArguments() throws Exception {
        try (Memgres m = start();
             Connection c = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "")) {
            assertEquals("461.2101657793691", scalar(c, "SELECT asinh(1e200)::text"));
            assertEquals("461.2101657793691", scalar(c, "SELECT acosh(1e200)::text"));
        }
    }

    @Test
    @DisplayName("A connection needs no password and runs as the user it named")
    void noPasswordIsRequired() throws Exception {
        // Pins the passwordless contract: reintroducing a password challenge, or a check that
        // refuses a name it does not recognise, breaks this test before it breaks a client.
        try (Memgres m = start()) {
            String url = m.getJdbcUrl();
            try (Connection c = DriverManager.getConnection(url, "anyone", null)) {
                assertEquals("anyone", scalar(c, "SELECT current_user"),
                        "The named user is the role the session runs as");
            }
            try (Connection c = DriverManager.getConnection(url, "anyone", "not-the-password")) {
                assertEquals("anyone", scalar(c, "SELECT current_user"),
                        "A password, if the driver sends one, is not checked");
            }
        }
    }
}
