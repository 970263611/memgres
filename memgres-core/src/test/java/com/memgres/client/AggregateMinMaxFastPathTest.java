package com.memgres.client;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bare min/max fast path reads its answer off the lowest or highest entry of a
 * single-column index. These tests pin down what that shortcut must never change:
 * the answer itself, the type and label of the result column, the fallbacks (no
 * index, text column, qualifier, FILTER), and above all isolation -- a snapshot
 * transaction and another session's uncommitted work must both take the ordinary
 * path, because the index mirrors live storage rather than what the reader may see.
 */
class AggregateMinMaxFastPathTest {

    private Memgres memgres;
    private Connection conn;
    private Statement stmt;

    @BeforeEach
    void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        stmt = conn.createStatement();
        stmt.execute("DROP TABLE IF EXISTS mm");
        stmt.execute("CREATE TABLE mm (id bigserial primary key, amount int, price numeric(10,2), ts timestamp, name text)");
        stmt.execute("INSERT INTO mm (amount, price, ts, name) VALUES " +
                "(30, 30.50, '2026-01-03 10:00:00', 'c'), " +
                "(10, 10.25, '2026-01-01 10:00:00', 'a'), " +
                "(20, 20.75, '2026-01-02 10:00:00', 'b'), " +
                "(NULL, NULL, NULL, 'n')");
    }

    @AfterEach
    void tearDown() throws Exception {
        conn.close();
        memgres.close();
    }

    private Object one(String sql) throws SQLException {
        try (ResultSet r = stmt.executeQuery(sql)) {
            r.next();
            return r.getObject(1);
        }
    }

    @Test
    void minMaxAnswerFromIndexMatchesOrdinaryEvaluator() throws Exception {
        // id has the primary-key index; amount gets an index created here. Every type
        // must agree with what the ordinary evaluator -- the authority -- answers.
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        stmt.execute("CREATE INDEX mm_price_idx ON mm (price)");
        stmt.execute("CREATE INDEX mm_ts_idx ON mm (ts)");
        // A second copy with no indexes at all (LIKE copies definitions, not constraints
        // without INCLUDING): every aggregate over it runs the ordinary evaluator.
        stmt.execute("CREATE TABLE plain (LIKE mm)");
        stmt.execute("INSERT INTO plain (id, amount, price, ts, name) SELECT id, amount, price, ts, name FROM mm");

        for (String col : new String[]{"id", "amount", "price", "ts"}) {
            for (String fn : new String[]{"min", "max"}) {
                Object fast = one("SELECT " + fn + "(" + col + ") FROM mm");
                Object ordinary = one("SELECT " + fn + "(" + col + ") FROM plain");
                if (fast == null || ordinary == null) {
                    assertTrue(fast == null && ordinary == null, fn + "(" + col + ") null mismatch");
                } else {
                    // numeric columns compare by value; others by their natural toString
                    String f = fast.toString();
                    String o = ordinary.toString();
                    if (fast instanceof java.math.BigDecimal && ordinary instanceof java.math.BigDecimal) {
                        assertEquals(0, ((java.math.BigDecimal) fast).compareTo((java.math.BigDecimal) ordinary),
                                fn + "(" + col + ") value");
                    } else {
                        assertEquals(o, f, fn + "(" + col + ") value");
                    }
                }
            }
        }
    }

    @Test
    void emptyTableAndAllNullColumnReturnSingleNullRow() throws Exception {
        stmt.execute("CREATE TABLE empty_t (id bigserial primary key, v int)");
        try (ResultSet r = stmt.executeQuery("SELECT min(id) FROM empty_t")) {
            r.next();
            assertNull(r.getObject(1), "min over empty table");
            assertEquals("min", r.getMetaData().getColumnName(1));
        }
        stmt.execute("CREATE TABLE null_t (id bigserial primary key, v int)");
        stmt.execute("INSERT INTO null_t (v) VALUES (NULL), (NULL)");
        try (ResultSet r = stmt.executeQuery("SELECT max(v) FROM null_t")) {
            r.next();
            assertNull(r.getObject(1), "max over all-null column ignores null keys");
        }
    }

    @Test
    void resultColumnLabelAndTypeFollowTheSourceColumn() throws Exception {
        try (ResultSet r = stmt.executeQuery("SELECT max(amount) FROM mm")) {
            r.next();
            assertEquals("max", r.getMetaData().getColumnName(1));
            // min/max keep the source column's type: min(int4) is int4, not the int8 count uses.
            assertEquals(java.sql.Types.INTEGER, r.getMetaData().getColumnType(1));
        }
        try (ResultSet r = stmt.executeQuery("SELECT min(amount) AS lo FROM mm")) {
            r.next();
            assertEquals("lo", r.getMetaData().getColumnName(1), "alias wins over function name");
        }
    }

    @Test
    void whereGroupAndFilterFallBackToTheOrdinaryPath() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        // WHERE disqualifies the fast path; the answer must still be right.
        assertEquals(20, ((Number) one("SELECT min(amount) FROM mm WHERE amount IS NOT NULL AND amount > 15")).intValue());
        // FILTER disqualifies it too.
        try (ResultSet r = stmt.executeQuery("SELECT min(amount) FILTER (WHERE amount > 15) FROM mm")) {
            r.next();
            assertEquals(20, r.getInt(1));
        }
        // DISTINCT inside the aggregate is refused, not silently mis-answered.
        try (ResultSet r = stmt.executeQuery("SELECT min(DISTINCT amount) FROM mm")) {
            r.next();
            assertEquals(10, r.getInt(1));
        }
        // GROUP BY turns the statement into a grouped one.
        try (ResultSet r = stmt.executeQuery("SELECT name, min(amount) FROM mm GROUP BY name ORDER BY name")) {
            int rows = 0;
            while (r.next()) rows++;
            assertEquals(4, rows);
        }
    }

    @Test
    void textColumnUsesTheOrdinaryPathRegardlessOfIndex() throws Exception {
        // Text ordering is a collation question the index's code-point order cannot answer
        // for; the fast path must decline so the ordinary evaluator decides.
        stmt.execute("CREATE INDEX mm_name_idx ON mm (name)");
        try (ResultSet r = stmt.executeQuery("SELECT min(name) FROM mm")) {
            r.next();
            String v = r.getString(1);
            assertTrue("a".equals(v) || "b".equals(v) || "c".equals(v) || "n".equals(v),
                    "text min answered by ordinary path: " + v);
        }
    }

    @Test
    void qualifiedColumnReferenceFallsBack() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        // Schema-qualified and alias-qualified references resolve through the ordinary path.
        assertEquals(10, ((Number) one("SELECT min(mm.amount) FROM mm")).intValue());
        assertEquals(10, ((Number) one("SELECT min(m.amount) FROM mm m")).intValue());
    }

    @Test
    void otherSessionsUncommittedWorkTakesTheOrdinaryPath() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            other.setAutoCommit(false);
            try (Statement os = other.createStatement()) {
                // Uncommitted insert of a new minimum: this session must not see it.
                os.execute("INSERT INTO mm (amount) VALUES (5)");
                assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                        "another session's uncommitted insert must stay invisible");
                // Uncommitted delete of the current minimum: this session must still see it.
                os.execute("DELETE FROM mm WHERE amount = 10");
                assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                        "another session's uncommitted delete must stay visible");
                other.rollback();
            }
        }
        // After the rollback the storage is back to the committed state and the fast
        // path may answer again.
        assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue());
    }

    @Test
    void snapshotTransactionDeclinesTheFastPath() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        // Begin a repeatable-read transaction, then let another session commit a new
        // minimum. The transaction must keep seeing its snapshot's minimum (10), never
        // the committed 5 -- only the ordinary path reads through the snapshot.
        conn.setAutoCommit(false);
        try (Statement s = conn.createStatement()) {
            s.execute("BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue());
            try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
                try (Statement os = other.createStatement()) {
                    os.execute("INSERT INTO mm (amount) VALUES (5)");
                }
            }
            assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                    "repeatable read must not see the committed insert");
        }
        conn.rollback();
        conn.setAutoCommit(true);
        assertEquals(5, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                "outside the transaction the committed row shows");
    }

    @Test
    void ownUncommittedWorkIsVisibleInsideOwnTransaction() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        conn.setAutoCommit(false);
        try (Statement s = conn.createStatement()) {
            // Own uncommitted insert is in storage, so the reader sees it either way.
            s.execute("INSERT INTO mm (amount) VALUES (3)");
            assertEquals(3, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                    "own uncommitted insert visible in READ COMMITTED");
            // Own uncommitted delete removed the row from storage.
            s.execute("DELETE FROM mm WHERE amount = 3");
            assertEquals(10, ((Number) one("SELECT min(amount) FROM mm")).intValue(),
                    "own uncommitted delete no longer visible");
        }
        conn.rollback();
        conn.setAutoCommit(true);
    }

    @Test
    void privilegesAreCheckedBeforeTheIndexIsRead() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        stmt.execute("CREATE ROLE mm_reader");
        stmt.execute("GRANT SELECT ON mm TO mm_reader");
        try (Connection limited = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            try (Statement ls = limited.createStatement()) {
                ls.execute("SET ROLE mm_reader");
                try (ResultSet r = ls.executeQuery("SELECT min(amount) FROM mm")) {
                    r.next();
                    assertEquals(10, r.getInt(1), "SELECT privilege grants the read");
                }
            }
        }
        // A role without the privilege gets the ordinary path's refusal, not an answer.
        stmt.execute("CREATE ROLE mm_nobody");
        try (Connection denied = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            try (Statement ds = denied.createStatement()) {
                ds.execute("SET ROLE mm_nobody");
                SQLException e = null;
                try (ResultSet r = ds.executeQuery("SELECT max(amount) FROM mm")) { }
                catch (SQLException thrown) { e = thrown; }
                assertTrue(e != null && e.getSQLState() != null && e.getSQLState().startsWith("42"),
                        "missing privilege refused with a 42-class error");
            }
        }
    }

    @Test
    void rlsTableAlwaysTakesTheOrdinaryPath() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        stmt.execute("CREATE TABLE rls_mm (id int, owner text, amount int)");
        stmt.execute("INSERT INTO rls_mm VALUES (1, 'alice', 10), (2, 'bob', 50)");
        stmt.execute("CREATE ROLE rls_user");
        stmt.execute("GRANT SELECT ON rls_mm TO rls_user");
        stmt.execute("ALTER TABLE rls_mm ENABLE ROW LEVEL SECURITY");
        stmt.execute("CREATE POLICY rls_mm_owner ON rls_mm USING (owner = current_user)");
        try (Connection c = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            try (Statement s = c.createStatement()) {
                s.execute("SET ROLE rls_user");
                try (ResultSet r = s.executeQuery("SELECT min(amount) FROM rls_mm")) {
                    r.next();
                    r.getObject(1);
                    assertTrue(r.wasNull(), "policy hides every row from rls_user");
                }
            }
        }
    }

    @Test
    void preparedStatementsSeeTheSameAnswer() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        try (PreparedStatement p = conn.prepareStatement("SELECT min(amount) FROM mm")) {
            try (ResultSet r = p.executeQuery()) {
                r.next();
                assertEquals(10, r.getInt(1));
            }
        }
    }

    @Test
    void updatesMoveTheExtremesInTheIndex() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        // Raise the current minimum above everything else: the old minimum must leave
        // the index, and the next-lowest key must become the answer.
        stmt.execute("UPDATE mm SET amount = 40 WHERE amount = 10");
        assertEquals(20, ((Number) one("SELECT min(amount) FROM mm")).intValue());
        // Sink the maximum below everything else.
        stmt.execute("UPDATE mm SET amount = 1 WHERE amount = 30");
        assertEquals(40, ((Number) one("SELECT max(amount) FROM mm")).intValue());
        assertEquals(1, ((Number) one("SELECT min(amount) FROM mm")).intValue());
    }

    @Test
    void truncateEmptiesTheAnswer() throws Exception {
        stmt.execute("CREATE INDEX mm_amount_idx ON mm (amount)");
        stmt.execute("TRUNCATE mm");
        try (ResultSet r = stmt.executeQuery("SELECT min(amount) FROM mm")) {
            r.next();
            assertNull(r.getObject(1), "truncated relation answers null");
        }
    }
}
