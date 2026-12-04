package com.memgres;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The index-driven answer to a range predicate -- BETWEEN, the four comparison operators, and an
 * IN list -- must be the answer a full read of the relation would have given, exactly as the
 * equality probe promises for {@code =}.
 *
 * <p>Three halves. The first proves the span is read: a primary key, a unique index and an
 * ordinary one, numeric / timestamp / uuid keys, bounds from either side of the operator, an IN
 * list beside bounds on other columns, a relation big enough for the difference to show. The
 * second is correctness at the edges the skip list enforces: an inverted BETWEEN answers nothing,
 * a NULL key satisfies no range, a duplicated IN literal answers its row once, a value beyond the
 * probe cap falls back to the scan and still answers. The third is the half that matters most:
 * the mirror of the index must track every write the moment it lands -- an inserted row appears,
 * a deleted row vanishes, an updated row moves between spans -- and every rule about who may see
 * which rows holds, with another session's uncommitted work invisible to a range read exactly as
 * it is to a sequential one.
 */
class RangeIndexScanTest {

    private static Memgres memgres;
    private static Connection conn;

    @BeforeAll
    static void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = connect();
        exec(conn, "GRANT CREATE ON SCHEMA public TO PUBLIC");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (conn != null) conn.close();
        if (memgres != null) memgres.close();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + memgres.getPort() + "/test", "test", "test");
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(sql); }
    }

    private void exec(String sql) throws SQLException { exec(conn, sql); }

    private static List<String> rows(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<String>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) sb.append('|');
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private List<String> rows(String sql) throws SQLException { return rows(conn, sql); }

    private String one(String sql) throws SQLException {
        List<String> r = rows(sql);
        return r.isEmpty() ? null : r.get(0);
    }

    /** A 200-row table keyed by id 1..200, v = id % 10, some NULL v2 values every 25th row. */
    private void makeRangeTable(String name) throws SQLException {
        exec("DROP TABLE IF EXISTS " + name + " CASCADE");
        exec("CREATE TABLE " + name + " (id BIGINT PRIMARY KEY, v BIGINT, v2 BIGINT, tag TEXT)");
        exec("CREATE INDEX " + name + "_v_idx ON " + name + " (v)");
        StringBuilder sb = new StringBuilder("INSERT INTO " + name + " VALUES ");
        for (int i = 1; i <= 200; i++) {
            if (i > 1) sb.append(',');
            sb.append("(").append(i).append(",").append(i % 10).append(",")
              .append(i % 25 == 0 ? "NULL" : String.valueOf(i % 100)).append(",'t").append(i).append("')");
        }
        exec(sb.toString());
    }

    // ======================== the span is read ========================

    @Test
    void betweenOnPrimaryKeyAnswersTheSpan() throws Exception {
        // Correctness first: the span answers exactly the rows a scan would.
        makeRangeTable("ris_pk");
        assertEquals(50, rows("SELECT id FROM ris_pk WHERE id BETWEEN 51 AND 100").size());
        assertEquals(1, rows("SELECT id FROM ris_pk WHERE id BETWEEN 77 AND 77").size());

        // Performance, measured the only way that is stable on a shared machine: as a
        // relative comparison on a table big enough for the index to matter. An absolute
        // microsecond bound says nothing (the same query drifts 5x with ambient load), and a
        // 200-row table is too small -- one JDBC round trip dwarfs the scan either way, so the
        // two times overlap within noise. At 5000 rows the span reads 100 rows through the
        // primary key while the scan hashes all 5000, a gap far wider than the timer noise.
        exec("DROP TABLE IF EXISTS ris_perf CASCADE");
        exec("CREATE TABLE ris_perf (id BIGINT PRIMARY KEY, v2 BIGINT)");
        exec("INSERT INTO ris_perf SELECT g, g % 100 FROM generate_series(1, 5000) g");
        // Warm both paths so first-call plan/index build is not charged to either side.
        for (int i = 0; i < 5; i++) {
            exec("SELECT id FROM ris_perf WHERE id BETWEEN 51 AND 150");
            exec("SELECT id FROM ris_perf WHERE v2 = 7");
        }
        long indexed = timeMicros("SELECT id FROM ris_perf WHERE id BETWEEN 51 AND 150", 30);
        // v2 has no index, so the scan visits every row.
        long scanned = timeMicros("SELECT id FROM ris_perf WHERE v2 = 7", 30);
        // The indexed span must be meaningfully cheaper -- not merely "not slower". A 2x
        // margin is well below the ~20x the index actually wins here, so it still passes when
        // the machine is busy but fails if the index stops being used.
        assertTrue(indexed * 2 <= scanned,
                "indexed range (" + indexed + " micros) should be far cheaper than a full scan ("
                        + scanned + " micros)");
    }

    /** Run a query repeatedly and return the average wall-clock cost in microseconds. */
    private long timeMicros(String sql, int iterations) throws SQLException {
        long t0 = System.nanoTime();
        for (int i = 0; i < iterations; i++) exec(sql);
        return (System.nanoTime() - t0) / iterations / 1000;
    }

    @Test
    void comparisonOperatorsBoundEitherSide() throws Exception {
        makeRangeTable("ris_cmp");
        assertEquals(30, rows("SELECT id FROM ris_cmp WHERE id > 170 AND id <= 200").size());
        assertEquals(30, rows("SELECT id FROM ris_cmp WHERE 170 < id AND id <= 200").size());
        assertEquals(50, rows("SELECT id FROM ris_cmp WHERE id >= 151").size());
        assertEquals(20, rows("SELECT id FROM ris_cmp WHERE 180 >= id AND id >= 161").size());
        // An operator over a column with the literal on the right and the same one flipped
        // answer identically.
        assertEquals(rows("SELECT id FROM ris_cmp WHERE id > 150 AND id < 160"),
                rows("SELECT id FROM ris_cmp WHERE 150 < id AND 160 > id"));
    }

    @Test
    void boundsOnNonUniqueIndexAndBesideOtherPredicates() throws Exception {
        makeRangeTable("ris_idx");
        // v = id % 10, so the span [5,5) is v = 5: twenty rows.
        assertEquals(20, rows("SELECT id FROM ris_idx WHERE v BETWEEN 5 AND 5").size());
        // A bound on the indexed column beside an equality on an unindexed one: the probe
        // narrows by the bound, the WHERE decides the rest.
        assertEquals(10, rows("SELECT id FROM ris_idx WHERE v BETWEEN 5 AND 5 AND id > 100").size());
    }

    @Test
    void inListAnswersFromTheHashMap() throws Exception {
        makeRangeTable("ris_in");
        assertEquals("3,7,11", one("SELECT string_agg(id::text, ',' ORDER BY id) FROM ris_in WHERE id IN (11, 3, 7)"));
        // IN on the non-unique index too.
        assertEquals(20, rows("SELECT id FROM ris_in WHERE v IN (5)").size());
    }

    @Test
    void typedColumnsRangeCorrectly() throws Exception {
        exec("DROP TABLE IF EXISTS ris_types CASCADE");
        exec("CREATE TABLE ris_types (id BIGINT PRIMARY KEY, ts TIMESTAMP, u UUID, n NUMERIC(10,2))");
        for (int i = 1; i <= 100; i++) {
            exec("INSERT INTO ris_types VALUES (" + i + ", '2025-01-01 00:00:00'::timestamp + interval '"
                    + i + " hours', '" + new java.util.UUID(0, i) + "', " + (i * 1.5) + ")");
        }
        // ts = 2025-01-01T00 + i hours; the span [01-02T01, 01-03T00] is i in 25..48.
        assertEquals(24, rows("SELECT id FROM ris_types WHERE ts BETWEEN '2025-01-02 01:00:00' AND '2025-01-03 00:00:00'").size());
        // The bound is hexadecimal: lsb < 0x10 covers UUIDs 1..15.
        assertEquals(15, rows("SELECT id FROM ris_types WHERE u >= '00000000-0000-0000-0000-000000000000' AND u < '00000000-0000-0000-0000-000000000010'").size());
        assertEquals(34, rows("SELECT id FROM ris_types WHERE n BETWEEN 45.0 AND 95.0").size());
    }

    // ======================== the edges the span enforces ========================

    @Test
    void invertedBetweenAnswersNothingAndDoesNotError() throws Exception {
        makeRangeTable("ris_inv");
        assertEquals(0, rows("SELECT id FROM ris_inv WHERE id BETWEEN 500 AND 100").size());
        // Bounds that meet with one side exclusive also name an empty span.
        assertEquals(0, rows("SELECT id FROM ris_inv WHERE id > 77 AND id < 77").size());
        assertEquals(1, rows("SELECT id FROM ris_inv WHERE id >= 77 AND id <= 77").size());
    }

    @Test
    void nullKeysSatisfyNoRange() throws Exception {
        makeRangeTable("ris_null");
        // Rows 25, 50, 75, ... carry NULL in v2, indexed by the non-unique index.
        assertEquals(0, rows("SELECT id FROM ris_null WHERE v2 IS NOT NULL AND id IN (25, 50, 75, 100)").size());
        String all = one("SELECT count(*) FROM ris_null WHERE v2 BETWEEN 0 AND 1000000");
        // 200 rows minus the eight NULLs (25..200 step 25).
        assertEquals("192", all);
        // An upper bound with no lower bound must also exclude the NULL keys the index holds.
        // v2 = id % 100, NULL at every 25th id. v2 <= 50 covers ids 1..50 and 101..150
        // (100 rows); the NULLs among them are ids 25, 50, 125, 150.
        assertEquals(96, rows("SELECT id FROM ris_null WHERE v2 <= 50").size());
    }

    @Test
    void duplicateInLiteralsAnswerTheirRowOnce() throws Exception {
        makeRangeTable("ris_dup");
        assertEquals("1", one("SELECT count(*) FROM ris_dup WHERE id IN (7, 7, 7)"));
        assertEquals("1", one("SELECT count(*) FROM ris_dup WHERE id IN (7, 7, 7, 7)"));
        // The same identity through two spellings collapses to one probe as well.
        assertEquals("1", one("SELECT count(*) FROM ris_dup WHERE id IN (7, 7.0)"));
    }

    @Test
    void oversizedInListFallsBackToTheScanAndStillAnswers() throws Exception {
        makeRangeTable("ris_cap");
        // 2000 literals on a 200-row table: far past the probe cap, so the scan answers,
        // and the answer is every id the list names.
        StringBuilder in = new StringBuilder("SELECT count(*) FROM ris_cap WHERE id IN (");
        for (int i = 1; i <= 2000; i++) {
            if (i > 1) in.append(',');
            in.append(i);
        }
        in.append(")");
        assertEquals("200", one(in.toString()));
        // A mixed list whose every second value is missing from the table answers only
        // the ones present.
        StringBuilder half = new StringBuilder("SELECT count(*) FROM ris_cap WHERE id IN (");
        for (int i = 1; i <= 2000; i++) {
            if (i > 1) half.append(',');
            half.append(i * 100); // 100..200000, only 100..200 land in the table
        }
        half.append(")");
        assertEquals("2", one(half.toString())); // only 100 and 200 land in the table
    }

    @Test
    void textColumnRangeStillAnswersThroughTheScan() throws Exception {
        makeRangeTable("ris_txt");
        // Text is deliberately not range-probed (Java's character order is not PostgreSQL's
        // collation order); the scan answers, and the answer is what a full read gives.
        // tag is "t" + the plain number: t10, t11, t12 exist, and so do t100..t119 --
        // every string from t10 through t12 sorts between the bounds. 23 rows.
        assertEquals(23, rows("SELECT id FROM ris_txt WHERE tag BETWEEN 't10' AND 't12'").size());
        assertEquals("t11", one("SELECT tag FROM ris_txt WHERE tag BETWEEN 't10' AND 't12' AND id = 11"));
    }

    // ======================== the mirror tracks every write ========================

    @Test
    void insertedDeletedAndMovedRowsTrackTheSpan() throws Exception {
        makeRangeTable("ris_live");
        // Insert into the span: it answers.
        exec("INSERT INTO ris_live VALUES (500, 5, 5, 'added')");
        assertEquals("500", one("SELECT id FROM ris_live WHERE id BETWEEN 500 AND 500"));
        // Move the row out of the span with an UPDATE: it leaves the answer.
        exec("UPDATE ris_live SET id = 900 WHERE id = 500");
        assertEquals(0, rows("SELECT id FROM ris_live WHERE id BETWEEN 500 AND 500").size());
        assertEquals("900", one("SELECT id FROM ris_live WHERE id BETWEEN 900 AND 900"));
        // Delete it: gone from the span it was moved into, too.
        exec("DELETE FROM ris_live WHERE id = 900");
        assertEquals(0, rows("SELECT id FROM ris_live WHERE id BETWEEN 900 AND 900").size());
        // And a multi-row key under one value keeps answering after one of its rows moves.
        exec("INSERT INTO ris_live VALUES (601, 6, 6, 'a')");
        exec("INSERT INTO ris_live VALUES (1601, 6, 6, 'b')");
        assertEquals(2, rows("SELECT id FROM ris_live WHERE v = 6 AND id IN (601, 1601)").size());
        exec("DELETE FROM ris_live WHERE id = 601");
        assertEquals(1, rows("SELECT id FROM ris_live WHERE v = 6 AND id IN (601, 1601)").size());
    }

    @Test
    void rangeReadSurvivesTableReset() throws Exception {
        makeRangeTable("ris_reset");
        assertEquals(50, rows("SELECT id FROM ris_reset WHERE id BETWEEN 51 AND 100").size());
        exec("TRUNCATE ris_reset");
        assertEquals(0, rows("SELECT id FROM ris_reset WHERE id BETWEEN 1 AND 200").size());
        exec("INSERT INTO ris_reset VALUES (1, 1, 1, 'x')");
        assertEquals(1, rows("SELECT id FROM ris_reset WHERE id BETWEEN 1 AND 200").size());
    }

    // ======================== who may see which rows ========================

    @Test
    void anotherSessionsUncommittedWorkIsInvisibleToARangeRead() throws Exception {
        makeRangeTable("ris_mvcc");
        try (Connection other = connect()) {
            other.setAutoCommit(false);
            exec(other, "INSERT INTO ris_mvcc VALUES (1000, 0, 0, 'ghost')");
            // The range read runs on this session while the other holds its insert open.
            assertEquals(0, rows("SELECT id FROM ris_mvcc WHERE id BETWEEN 1000 AND 1000").size());
            other.commit();
        }
        // Committed, the row is there for the same read.
        assertEquals("1000", one("SELECT id FROM ris_mvcc WHERE id BETWEEN 1000 AND 1000"));
    }

    @Test
    void ownUncommittedInsertIsVisibleInsideItsOwnTransaction() throws Exception {
        makeRangeTable("ris_own");
        conn.setAutoCommit(false);
        try {
            exec("INSERT INTO ris_own VALUES (2000, 0, 0, 'mine')");
            // A session always sees its own uncommitted writes; the range read answers
            // with them exactly as a scan would.
            assertEquals("2000", one("SELECT id FROM ris_own WHERE id BETWEEN 2000 AND 2000"));
            conn.rollback();
        } finally {
            conn.setAutoCommit(true);
        }
        assertEquals(0, rows("SELECT id FROM ris_own WHERE id BETWEEN 2000 AND 2000").size());
    }

    @Test
    void repeatableReadRangeReadSeesTheSnapshotNotThePresent() throws Exception {
        makeRangeTable("ris_rr");
        conn.setAutoCommit(false);
        try {
            exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            exec("SELECT id FROM ris_rr WHERE id BETWEEN 1 AND 10"); // establish the snapshot
            // Another session commits a row that lands in the span after the snapshot.
            try (Connection other = connect()) {
                exec(other, "INSERT INTO ris_rr VALUES (3000, 0, 0, 'later')");
            }
            // The repeatable-read reader must not see it, through the span or the scan.
            assertEquals(0, rows("SELECT id FROM ris_rr WHERE id BETWEEN 3000 AND 3000").size());
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
        // The other session committed the row and this reader's transaction is over, so
        // a fresh read committed after the rollback sees it now.
        assertEquals(1, rows("SELECT id FROM ris_rr WHERE id BETWEEN 3000 AND 3000").size());
    }

    @Test
    void rangeReadNeverEscapesRowLevelSecurity() throws Exception {
        exec("DROP TABLE IF EXISTS ris_rls CASCADE");
        exec("CREATE TABLE ris_rls (id BIGINT PRIMARY KEY, owner TEXT)");
        for (int i = 1; i <= 20; i++) {
            exec("INSERT INTO ris_rls VALUES (" + i + ", '" + (i % 2 == 0 ? "rls_reader" : "someone_else") + "')");
        }
        exec("ALTER TABLE ris_rls ENABLE ROW LEVEL SECURITY");
        exec("CREATE ROLE rls_reader LOGIN PASSWORD 'rls_reader'");
        exec("GRANT SELECT ON ris_rls TO rls_reader");
        exec("CREATE POLICY rls_owner_only ON ris_rls FOR SELECT USING (owner = current_user)");
        try (Connection reader = DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + memgres.getPort() + "/test", "rls_reader", "rls_reader")) {
            // Alice's rows are the even ids; the span must not leak Bob's.
            List<String> seen = rows(reader, "SELECT id FROM ris_rls WHERE id BETWEEN 1 AND 20");
            assertEquals(10, seen.size());
            for (String r : seen) {
                assertTrue(Integer.parseInt(r.split("\\|")[0]) % 2 == 0,
                        "RLS leaked a row through the range probe: " + r);
            }
        }
    }
}
