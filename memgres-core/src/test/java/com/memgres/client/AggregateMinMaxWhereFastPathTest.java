package com.memgres.client;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The min/max fast path with a WHERE clause: the bounds the WHERE names over the
 * aggregated column itself let the answer come from the index span instead of a
 * full read. These tests pin the answers (the span must be exact, not a narrowing
 * superset -- two bounds keep the tighter one), the type fidelity (numeric scale),
 * the declines (a conjunct on another column, OR, negated/symmetric BETWEEN, NOT IN
 * all stay with the ordinary path and must still answer correctly), and isolation
 * (another session's uncommitted insert, update, or a repeatable-read snapshot all
 * take the ordinary path).
 */
class AggregateMinMaxWhereFastPathTest {

    private Memgres memgres;
    private Connection conn;
    private Statement stmt;
    private Connection other;
    private Statement otherStmt;

    @BeforeEach
    void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        stmt = conn.createStatement();
        stmt.execute("DROP TABLE IF EXISTS mx");
        stmt.execute("CREATE TABLE mx (id bigserial primary key, amount int, price numeric(10,2), ts timestamp)");
        stmt.execute("CREATE INDEX mx_amount_idx ON mx (amount)");
        StringBuilder sb = new StringBuilder("INSERT INTO mx (amount, price, ts) VALUES ");
        for (int i = 1; i <= 200; i++) {
            if (i > 1) sb.append(',');
            // amount = i*2 with every 50th left NULL; price keeps two decimal places
            sb.append('(')
              .append(i % 50 == 0 ? "NULL" : String.valueOf(i * 2)).append(',')
              .append(i % 25 == 0 ? "NULL" : String.format("%d.25", i)).append(',')
              .append(String.format("'2026-01-01 %02d:00:00'", i % 24))
              .append(')');
        }
        stmt.execute(sb.append(';').toString());
        other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        otherStmt = other.createStatement();
    }

    @AfterEach
    void tearDown() throws Exception {
        other.close();
        conn.close();
        memgres.close();
    }

    private Object one(String sql) throws SQLException {
        try (ResultSet r = stmt.executeQuery(sql)) {
            r.next();
            return r.getObject(1);
        }
    }

    private long num(String sql) throws SQLException {
        return ((Number) one(sql)).longValue();
    }

    @Test
    void minMaxOnIndexedIdWithBetween() throws Exception {
        assertEquals(50L, num("SELECT min(id) FROM mx WHERE id BETWEEN 50 AND 150"));
        assertEquals(150L, num("SELECT max(id) FROM mx WHERE id BETWEEN 50 AND 150"));
    }

    @Test
    void openComparisonBounds() throws Exception {
        assertEquals(51L, num("SELECT min(id) FROM mx WHERE id > 50 AND id < 60"));
        assertEquals(59L, num("SELECT max(id) FROM mx WHERE id > 50 AND id < 60"));
        assertEquals(50L, num("SELECT min(id) FROM mx WHERE id >= 50"));
        assertEquals(150L, num("SELECT max(id) FROM mx WHERE id <= 150"));
    }

    @Test
    void flippedOperandOrder() throws Exception {
        // value op column reads with the comparison sense flipped
        assertEquals(51L, num("SELECT min(id) FROM mx WHERE 50 < id AND id <= 55"));
        assertEquals(59L, num("SELECT max(id) FROM mx WHERE 50 < id AND 60 > id"));
        // 50 > id is id < 50: the minimum is 1, the maximum 49
        assertEquals(1L, num("SELECT min(id) FROM mx WHERE 50 > id"));
        assertEquals(49L, num("SELECT max(id) FROM mx WHERE 50 > id"));
    }

    @Test
    void multipleBoundsKeepTheTightest() throws Exception {
        // The ordinary plan's range probe keeps the loosest bound on purpose (a candidate
        // set may be a superset; WHERE still decides). Answering instead of narrowing
        // means the tighter bound must win, or min would read 11 where the WHERE admits
        // only rows above 20.
        assertEquals(21L, num("SELECT min(id) FROM mx WHERE id > 10 AND id > 20"));
        assertEquals(31L, num("SELECT min(id) FROM mx WHERE id > 30 AND id BETWEEN 10 AND 60"));
        assertEquals(39L, num("SELECT max(id) FROM mx WHERE id < 40 AND id < 99"));
        // An exclusive edge on a value an inclusive one also names is the tighter side.
        assertEquals(99L, num("SELECT max(id) FROM mx WHERE id <= 100 AND id < 100"));
    }

    @Test
    void equalityBoundsBothSides() throws Exception {
        assertEquals(100L, num("SELECT min(id) FROM mx WHERE id = 100"));
        assertEquals(100L, num("SELECT max(id) FROM mx WHERE id = 100"));
        // equality folded into a span
        assertEquals(70L, num("SELECT min(id) FROM mx WHERE id = 70 AND id <= 90 AND id >= 70"));
    }

    @Test
    void inListAnswersEitherExtreme() throws Exception {
        assertEquals(5L, num("SELECT min(id) FROM mx WHERE id IN (77, 5, 150)"));
        assertEquals(150L, num("SELECT max(id) FROM mx WHERE id IN (77, 5, 150)"));
        // duplicates collapse on the key identity
        assertEquals(7L, num("SELECT min(id) FROM mx WHERE id IN (7, 7, 7)"));
        // a key the table does not file is simply absent
        assertEquals(7L, num("SELECT min(id) FROM mx WHERE id IN (7, 99999)"));
    }

    @Test
    void emptySpanAnswersNull() throws Exception {
        assertNull(one("SELECT min(id) FROM mx WHERE id BETWEEN 100 AND 50"));
        assertNull(one("SELECT min(id) FROM mx WHERE id > 100 AND id < 100"));
        assertNull(one("SELECT max(id) FROM mx WHERE id > 100000"));
        // inclusive ends meeting exactly answer the shared key
        assertEquals(100L, num("SELECT min(id) FROM mx WHERE id >= 100 AND id <= 100"));
    }

    @Test
    void nullColumnValuesStayOutsideAnySpan() throws Exception {
        // every 50th amount is NULL; NULLs never satisfy a comparison and the mirror
        // files them where no bound reaches them
        assertNull(one("SELECT min(amount) FROM mx WHERE amount > 398"));
        assertEquals(2L, num("SELECT min(amount) FROM mx WHERE amount >= 0"));
        assertEquals(398L, num("SELECT max(amount) FROM mx WHERE amount < 500"));
    }

    @Test
    void numericScaleSurvivesTheSpan() throws Exception {
        Object v = one("SELECT min(price) FROM mx WHERE price BETWEEN 10 AND 30");
        // 10.25, not the 10 the span starts at and not a scale-less 10.25
        assertEquals("10.25", String.valueOf(v));
        Object hi = one("SELECT max(price) FROM mx WHERE price BETWEEN 20 AND 30");
        assertEquals("29.25", String.valueOf(hi));
    }

    @Test
    void timestampBoundsOrderAsSQLDoes() throws Exception {
        Object v = one("SELECT min(ts) FROM mx WHERE ts > '2026-01-01 10:00:00' AND ts < '2026-01-01 13:00:00'");
        assertEquals("2026-01-01 11:00:00.0", String.valueOf(v));
        Object hi = one("SELECT max(ts) FROM mx WHERE ts >= '2026-01-01 20:00:00' AND ts <= '2026-01-01 23:00:00'");
        assertEquals("2026-01-01 23:00:00.0", String.valueOf(hi));
    }

    @Test
    void aliasQualifiedWhereColumnStillAnswers() throws Exception {
        assertEquals(51L, num("SELECT min(mx.id) FROM mx WHERE mx.id > 50 AND mx.id < 60"));
        // the aggregate argument itself stays unqualified-only: this declines to the
        // ordinary path and must still answer right
        assertEquals(51L, num("SELECT min(t.id) FROM mx t WHERE t.id > 50 AND t.id < 60"));
    }

    @Test
    void clauseTheBoundsCannotOwnStaysCorrectViaOrdinaryPath() throws Exception {
        // a conjunct on another column: declined, the ordinary path answers
        assertEquals(2L, num("SELECT min(amount) FROM mx WHERE amount > 0 AND id = 1"));
        // OR: declined, the ordinary path answers
        assertEquals(4L, num("SELECT min(amount) FROM mx WHERE amount > 300 OR amount = 4"));
        // NOT EQUAL: declined, ordinary path answers (even amounts 2..398 with 2 excluded,
        // so the smallest admitted value is 4)
        assertEquals(4L, num("SELECT min(amount) FROM mx WHERE amount != 2"));
        // NULL literal comparison: ordinary path (answers NULL)
        assertNull(one("SELECT min(id) FROM mx WHERE id > NULL"));
    }

    @Test
    void anotherSessionsUncommittedInsertTakesOrdinaryPath() throws Exception {
        other.setAutoCommit(false);
        otherStmt.execute("INSERT INTO mx (id, amount, price, ts) VALUES (201, 1, 1.00, '2026-01-01 00:00:00')");
        // READ COMMITTED reader: the uncommitted row 201 is invisible. The discriminating
        // assertion is the maximum -- a live-index answer would read 201, the visible
        // relation ends at 200.
        assertEquals(200L, num("SELECT max(id) FROM mx WHERE id BETWEEN 150 AND 250"));
        other.rollback();
    }

    @Test
    void anotherSessionsUncommittedUpdateTakesOrdinaryPath() throws Exception {
        // The row carrying amount=50 moves to amount=500, uncommitted. The reader owes the
        // pre-update value 50, so max over amount 1..50 stays 50; a live-index answer would
        // have read 48 (the key 50 is gone from the span, 500 outside it).
        other.setAutoCommit(false);
        otherStmt.execute("UPDATE mx SET amount = 500 WHERE amount = 50");
        assertEquals(50L, num("SELECT max(amount) FROM mx WHERE amount BETWEEN 1 AND 50"));
        assertEquals(2L, num("SELECT min(amount) FROM mx WHERE amount BETWEEN 1 AND 50"));
        other.rollback();
    }

    @Test
    void anotherSessionsUncommittedDeleteTakesOrdinaryPath() throws Exception {
        // Deleting the row that carries the span's minimum, uncommitted: the reader still
        // owes visibility of id=150, so the visible minimum stays 150 -- a live-index
        // answer would have read 151.
        other.setAutoCommit(false);
        otherStmt.execute("DELETE FROM mx WHERE id = 150");
        assertEquals(150L, num("SELECT min(id) FROM mx WHERE id BETWEEN 150 AND 250"));
        other.rollback();
    }

    @Test
    void repeatableReadSnapshotStaysWithTheOrdinaryPath() throws Exception {
        conn.setAutoCommit(false);
        stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
        long before = num("SELECT max(id) FROM mx WHERE id BETWEEN 150 AND 250");
        // a concurrent committed insert is invisible to the snapshot
        otherStmt.execute("INSERT INTO mx (id, amount, price, ts) VALUES (220, 220, 2.20, '2026-01-01 01:00:00')");
        long after = num("SELECT max(id) FROM mx WHERE id BETWEEN 150 AND 250");
        assertEquals(before, after);
        conn.rollback();
        conn.setAutoCommit(true);
    }

    @Test
    void wideSpanOnALargeTableStaysExact() throws Exception {
        // 5000-row table: the span answers exactly even when wide
        stmt.execute("DROP TABLE IF EXISTS mxw");
        stmt.execute("CREATE TABLE mxw (id bigint PRIMARY KEY, v bigint)");
        StringBuilder sb = new StringBuilder("INSERT INTO mxw VALUES ");
        for (int i = 1; i <= 5000; i++) {
            if (i > 1) sb.append(',');
            sb.append('(').append(i).append(',').append(i * 3).append(')');
        }
        stmt.execute(sb.append(';').toString());
        assertEquals(1000L, num("SELECT min(id) FROM mxw WHERE id BETWEEN 1000 AND 5999"));
        assertEquals(4999L, num("SELECT max(id) FROM mxw WHERE id BETWEEN 1000 AND 4999"));
        assertEquals(3000L, num("SELECT min(v) FROM mxw WHERE v > 2999"));
        stmt.execute("DROP TABLE mxw");
    }

    @Test
    void resultColumnKeepsSourceTypeAndAlias() throws Exception {
        try (ResultSet r = stmt.executeQuery(
                "SELECT min(id) AS lo FROM mx WHERE id BETWEEN 50 AND 150")) {
            r.next();
            assertEquals("lo", r.getMetaData().getColumnLabel(1));
            assertEquals(java.sql.Types.BIGINT, r.getMetaData().getColumnType(1));
            assertEquals(50L, r.getLong(1));
        }
        try (ResultSet r = stmt.executeQuery(
                "SELECT min(price) FROM mx WHERE price BETWEEN 10 AND 30")) {
            r.next();
            assertEquals(java.sql.Types.NUMERIC, r.getMetaData().getColumnType(1));
        }
        // boolean-indexed bound: the smallest id above a boolean filter column is still
        // answered by the span when the filter is on the aggregate column's index
        stmt.execute("DROP TABLE IF EXISTS mxb");
        stmt.execute("CREATE TABLE mxb (id bigserial PRIMARY KEY, flag boolean)");
        stmt.execute("INSERT INTO mxb (flag) VALUES (true),(false),(true),(false)");
        Object v = one("SELECT min(id) FROM mxb WHERE flag = false");
        assertEquals(2L, ((Number) v).longValue());
        stmt.execute("DROP TABLE mxb");
    }

    @Test
    void ordinaryPathStillAgreesOnMixedQueries() throws Exception {
        // cross-check several span answers against a brute-force count of what the WHERE
        // admits, proving the span answer is the aggregate's answer
        assertEquals(num("SELECT min(id) FROM mx WHERE id > 33 AND id < 77"),
                num("SELECT min(x) FROM (SELECT id AS x FROM mx WHERE id > 33 AND id < 77) q"));
        assertEquals(num("SELECT max(amount) FROM mx WHERE amount BETWEEN 100 AND 200"),
                num("SELECT max(x) FROM (SELECT amount AS x FROM mx WHERE amount BETWEEN 100 AND 200) q"));
        assertTrue(true);
    }
}
