package com.memgres.client;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import com.memgres.core.Memgres;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Range predicates: the same twelve queries answered by this engine and by a real PostgreSQL,
 * compared row by row.
 *
 * <p>The set is chosen so that an index path and a scan path both appear -- BETWEEN, open and
 * closed comparisons, IN, a range on an indexed column beside a filter on an unindexed one, a
 * non-unique index with repeated values and NULLs, a text column deliberately left to the scan,
 * a uuid range, a range answering nothing, and an inverted range whose lower bound sits above
 * its upper. A range optimisation that changes any of these answers is a wrong optimisation, so
 * the comparison is against PostgreSQL rather than against a remembered expectation.</p>
 *
 * <p>Skipped when nothing listens on {@code 127.0.0.1:5432}: the point is the comparison, and
 * a self-comparison would pass by construction.</p>
 */
class RangeQueryParityTest {

    private static final String PG_HOST = "127.0.0.1";
    private static final int PG_PORT = 5432;
    private static final String PG_USER = "postgres";
    private static final String PG_PASSWORD = "123456";
    private static final String PG_DATABASE = "postgres";

    private static final int ROWS = 20_000;

    /** Each query projects text only, so both engines hand back the same characters. */
    private static final String[] QUERIES = {
            "SELECT id::text FROM rv_t WHERE id BETWEEN 10000 AND 10099 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id > 19900 AND id < 19950 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id >= 5000 AND id <= 5010 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id IN (1, 777, 15000, 19999) ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id >= 3000 AND id < 3100 AND v = 7 ORDER BY id;",
            "SELECT count(*)::text FROM rv_t WHERE ts BETWEEN '2025-01-05' AND '2025-01-07';",
            "SELECT id::text FROM rv_t WHERE id BETWEEN 999999 AND 1000000;",
            "SELECT id::text FROM rv_t WHERE id BETWEEN 500 AND 100;",
            "SELECT id::text FROM rv_t WHERE id > 19000 ORDER BY id DESC LIMIT 5;",
            "SELECT id::text FROM rv_t WHERE v2 BETWEEN 40 AND 42 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE name BETWEEN 'n-01000' AND 'n-01050' ORDER BY id;",
            "SELECT count(*)::text FROM rv_t WHERE u >= '00000000-0000-0000-0000-000000000000'"
                    + " AND u < '00000000-0000-0000-0000-000000000100';"
    };

    private static boolean referencePgReachable() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(PG_HOST, PG_PORT), 1000);
            return true;
        } catch (Exception unreachable) {
            return false;
        }
    }

    @Test
    void everyRangeQueryAnswersLikePostgres() throws Exception {
        Assumptions.assumeTrue(referencePgReachable(),
                "no PostgreSQL on " + PG_HOST + ":" + PG_PORT + ", nothing to compare against");

        try (Memgres engine = Memgres.builder().port(0).build().start();
             Connection memgres = DriverManager.getConnection(
                     engine.getJdbcUrl() + "?preferQueryMode=simple", engine.getUser(), "");
             Connection postgres = DriverManager.getConnection(
                     "jdbc:postgresql://" + PG_HOST + ":" + PG_PORT + "/" + PG_DATABASE,
                     PG_USER, PG_PASSWORD)) {

            load(postgres);
            load(memgres);

            List<String> mismatches = new ArrayList<>();
            for (String sql : QUERIES) {
                List<List<String>> expected = read(postgres, sql);
                List<List<String>> actual = read(memgres, sql);
                if (!same(expected, actual)) {
                    mismatches.add(summarize(sql) + "\n    postgres: " + head(expected)
                            + "\n    memgres : " + head(actual));
                }
            }
            assertEquals(List.of(), mismatches,
                    mismatches.size() + " of " + QUERIES.length
                            + " range queries disagree with PostgreSQL:\n" + String.join("\n", mismatches));
        }
    }

    /** Builds the fixture: an indexed primary key, an indexed nullable column, and a scan column. */
    private static void load(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS rv_t CASCADE");
            s.execute("""
                    CREATE TABLE rv_t (
                      id   bigint PRIMARY KEY,
                      v    bigint NOT NULL,
                      v2   bigint,
                      name varchar(32),
                      ts   timestamp,
                      u    uuid
                    )""");
            s.execute("CREATE INDEX rv_t_v2_idx ON rv_t (v2)");
        }
        LocalDateTime base = LocalDateTime.of(2025, 1, 1, 0, 0, 0);
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO rv_t (id, v, v2, name, ts, u) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (int i = 1; i <= ROWS; i++) {
                ps.setLong(1, i);
                ps.setLong(2, i % 100);
                if (i % 50 == 0) {
                    ps.setNull(3, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(3, i % 100);
                }
                ps.setString(4, String.format("n-%05d", i));
                ps.setObject(5, base.plusHours(i % 365));
                ps.setObject(6, new UUID(0, i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        c.commit();
        c.setAutoCommit(true);

        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM rv_t")) {
            rs.next();
            assertEquals(ROWS, rs.getInt(1), "fixture must hold " + ROWS + " rows");
        }
    }

    /** Materialises a result set as strings: every query above projects text, so nothing is reformatted. */
    private static List<List<String>> read(Connection c, String sql) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>(columns);
                for (int i = 1; i <= columns; i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static boolean same(List<List<String>> a, List<List<String>> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equals(b.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static String head(List<List<String>> rows) {
        return rows.size() <= 3 ? rows.toString() : rows.subList(0, 3) + " … (" + rows.size() + " rows)";
    }

    private static String summarize(String sql) {
        String s = sql.replaceAll("\\s+", " ").trim();
        return s.length() > 110 ? s.substring(0, 110) + "..." : s;
    }
}
