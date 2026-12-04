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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * count(*) over a FROM subquery dissolves to the same shortcut the direct form takes
 * when the subquery is a plain pass-through over one relation. The tests pin the
 * answers, the fallbacks (anything that could change the row count stays on the
 * ordinary path), and the isolation behavior -- the dissolved relation must obey the
 * same visibility rules the direct count does, because after dissolving it *is* the
 * direct count.
 */
class SubqueryCountDissolveTest {

    private Memgres memgres;
    private Connection conn;
    private Statement stmt;

    @BeforeEach
    void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        stmt = conn.createStatement();
        stmt.execute("DROP TABLE IF EXISTS sq");
        stmt.execute("CREATE TABLE sq (id bigserial primary key, amount int, name text)");
        stmt.execute("INSERT INTO sq (amount, name) VALUES " +
                "(30, 'c'), (10, 'a'), (20, 'b'), (10, 'd')");
    }

    @AfterEach
    void tearDown() throws Exception {
        conn.close();
        memgres.close();
    }

    private long one(String sql) throws SQLException {
        try (ResultSet r = stmt.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test
    void passthroughSubqueriesDissolveToTheSameAnswer() throws Exception {
        assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"), "star pass-through");
        assertEquals(4, one("SELECT count(*) FROM (SELECT id, amount, name FROM sq) x"), "column list");
        assertEquals(4, one("SELECT count(*) FROM (SELECT amount + 1 AS a, id * 2 AS b FROM sq) x"),
                "projection arithmetic keeps the count");
        assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM (SELECT * FROM sq) inner_q) outer_q"),
                "nested pass-through unwinds");
        assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) AS x"), "AS spelling");
        assertEquals(3, one("SELECT count(*) FROM (SELECT DISTINCT amount FROM sq) x"),
                "DISTINCT inside changes the count and must NOT dissolve -- ordinary path answers 3");
    }

    @Test
    void countShapesInsideTheDissolvedForm() throws Exception {
        assertEquals(4, one("SELECT count(1) FROM (SELECT * FROM sq) x"), "count(1) over subquery");
        assertEquals("4", String.valueOf(one("SELECT COUNT(*) FROM (SELECT * FROM sq) x")), "case-insensitive");
    }

    @Test
    void aggregatesAndWindowsInsideStayOnTheOrdinaryPath() throws Exception {
        // An aggregate with no GROUP BY collapses to one row: the answer would be 1,
        // never 4 -- the ordinary path computes it.
        assertEquals(1, one("SELECT count(*) FROM (SELECT sum(amount) FROM sq) x"),
                "aggregate target collapses the subquery to a single row");
        assertEquals(1, one("SELECT count(*) FROM (SELECT count(*) FROM sq) x"),
                "nested count collapses too");
    }

    @Test
    void whereAndLimitInsideStayOnTheOrdinaryPath() throws Exception {
        assertEquals(2, one("SELECT count(*) FROM (SELECT * FROM sq WHERE amount = 10) x"),
                "inner WHERE filters rows");
        assertEquals(2, one("SELECT count(*) FROM (SELECT * FROM sq LIMIT 2) x"),
                "inner LIMIT caps rows");
        assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq OFFSET 0) x"),
                "OFFSET 0 keeps all rows but takes the ordinary path");
    }

    @Test
    void joinsDoNotDissolve() throws Exception {
        stmt.execute("CREATE TABLE sq2 (id int)");
        stmt.execute("INSERT INTO sq2 VALUES (1), (2)");
        assertEquals(8, one("SELECT count(*) FROM (SELECT * FROM sq, sq2) x"),
                "cross join multiplies rows");
        assertEquals(8, one("SELECT count(*) FROM (SELECT s.* FROM sq s JOIN sq2 ON true) x"),
                "join inside stays with the ordinary path (4 x 2 rows)");
    }

    @Test
    void dissolvedFormRespectsOtherSessionsUncommittedWork() throws Exception {
        try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            other.setAutoCommit(false);
            try (Statement os = other.createStatement()) {
                os.execute("INSERT INTO sq (amount) VALUES (5)");
                assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"),
                        "another session's uncommitted insert invisible through the dissolved form");
                os.execute("DELETE FROM sq WHERE amount = 10");
                assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"),
                        "another session's uncommitted delete still visible");
                other.rollback();
            }
        }
        assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"));
    }

    @Test
    void dissolvedFormRespectsTheSnapshot() throws Exception {
        conn.setAutoCommit(false);
        try (Statement s = conn.createStatement()) {
            s.execute("BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"));
            try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
                try (Statement os = other.createStatement()) {
                    os.execute("INSERT INTO sq (amount) VALUES (5)");
                }
            }
            assertEquals(4, one("SELECT count(*) FROM (SELECT * FROM sq) x"),
                    "repeatable read hides the committed insert through the dissolved form");
        }
        conn.rollback();
        conn.setAutoCommit(true);
        assertEquals(5, one("SELECT count(*) FROM (SELECT * FROM sq) x"));
    }

    @Test
    void missingInnerRelationRaisesTheOrdinaryError() throws Exception {
        SQLException e = null;
        try (ResultSet r = stmt.executeQuery("SELECT count(*) FROM (SELECT * FROM no_such_table) x")) { }
        catch (SQLException thrown) { e = thrown; }
        assertTrue(e != null && e.getSQLState() != null && e.getSQLState().startsWith("42"),
                "missing relation refused with a 42-class error");
        assertTrue(e != null && e.getMessage().contains("no_such_table"),
                "error names the inner relation, as the ordinary path does");
    }

    @Test
    void privilegesCarryThroughTheDissolution() throws Exception {
        stmt.execute("CREATE ROLE sq_reader");
        try (Connection limited = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            try (Statement ls = limited.createStatement()) {
                ls.execute("SET ROLE sq_reader");
                SQLException e = null;
                try (ResultSet r = ls.executeQuery("SELECT count(*) FROM (SELECT * FROM sq) x")) { }
                catch (SQLException thrown) { e = thrown; }
                assertTrue(e != null && e.getSQLState() != null && e.getSQLState().startsWith("42"),
                        "no SELECT privilege -- refused through the dissolved form too");
            }
        }
    }
}
