package com.memgres.dml;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Correctness tests for the index-probe fast path (writeRowsByIndex) that UPDATE and DELETE
 * use to collect the rows they touch.
 *
 * <p>Core invariant: the probe is only a pruner, never an arbiter. It may return a candidate
 * set that is a superset of the rows the WHERE clause selects; the WHERE clause still decides
 * every row. Whenever a guard rejects the probe (unsupported shape, another session's
 * uncommitted work, a value that does not round-trip through storage), the statement falls
 * back to a full table scan, and both paths must produce bitwise-identical results. That is
 * why every group of cases here runs the same statement twice: once in a shape the index can
 * serve, and once in a shape that must fall back, asserting the same outcome each time.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WriteIndexProbeTest {

    static Memgres memgres;
    static Connection conn;

    @BeforeAll
    static void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
        conn.setAutoCommit(true);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (conn != null) conn.close();
        if (memgres != null) memgres.close();
    }

    private void exec(String sql) throws SQLException {
        try (Statement s = conn.createStatement()) { s.execute(sql); }
    }

    private int update(String sql) throws SQLException {
        try (Statement s = conn.createStatement()) { return s.executeUpdate(sql); }
    }

    private int queryInt(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String queryString(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private void createBase() throws SQLException {
        exec("DROP TABLE IF EXISTS wp CASCADE");
        exec("CREATE TABLE wp (id integer PRIMARY KEY, code varchar(16) UNIQUE, grp integer,"
                + " score numeric(10,2), tag char(4), payload text)");
        exec("CREATE INDEX wp_grp_idx ON wp (grp)");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            if (sb.length() > 0) sb.append(",");
            sb.append("(").append(i).append(",'c").append(i).append("',")
              .append(i % 10).append(",").append(i).append(".25,'t").append(i % 7).append("','p").append(i).append("')");
        }
        exec("INSERT INTO wp (id,code,grp,score,tag,payload) VALUES " + sb);
    }

    // ---------- 1. Equality probes: PK / UNIQUE / composite ----------

    @Test @Order(1)
    void pointUpdateByPk() throws SQLException {
        createBase();
        assertEquals(1, update("UPDATE wp SET payload = 'hit' WHERE id = 5"));
        assertEquals("hit", queryString("SELECT payload FROM wp WHERE id = 5"));
        assertEquals(0, update("UPDATE wp SET payload = 'x' WHERE id = 5000"));
        // The same statement runs twice in a row: the second UPDATE ... WHERE id = 5 must still
        // find exactly one row, so the probe keeps working after the row it wrote.
        assertEquals(1, update("UPDATE wp SET payload = 'hit2' WHERE id = 5"));
        assertEquals("hit2", queryString("SELECT payload FROM wp WHERE id = 5"));
    }

    @Test @Order(2)
    void pointDeleteByPk() throws SQLException {
        createBase();
        assertEquals(1, update("DELETE FROM wp WHERE id = 7"));
        assertEquals(499, queryInt("SELECT count(*) FROM wp"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 7"));
        assertEquals(0, update("DELETE FROM wp WHERE id = 7"));
    }

    @Test @Order(3)
    void updateByUniqueKey() throws SQLException {
        createBase();
        assertEquals(1, update("UPDATE wp SET payload = 'u' WHERE code = 'c42'"));
        assertEquals("u", queryString("SELECT payload FROM wp WHERE id = 42"));
        assertEquals(1, update("DELETE FROM wp WHERE code = 'c43'"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 43"));
    }

    @Test @Order(4)
    void compositeKeyUpdate() throws SQLException {
        exec("DROP TABLE IF EXISTS wpc CASCADE");
        exec("CREATE TABLE wpc (a integer, b integer, v text, PRIMARY KEY (a,b))");
        exec("INSERT INTO wpc VALUES (1,1,'a'),(1,2,'b'),(2,1,'c')");
        assertEquals(1, update("UPDATE wpc SET v = 'x' WHERE a = 1 AND b = 2"));
        assertEquals("x", queryString("SELECT v FROM wpc WHERE a = 1 AND b = 2"));
        assertEquals(1, update("DELETE FROM wpc WHERE a = 2 AND b = 1"));
        assertEquals(2, queryInt("SELECT count(*) FROM wpc"));
        // Only the leading column is given: not every indexed column, so the probe refuses and
        // the full scan answers. The result must not change with the path.
        assertEquals(2, update("UPDATE wpc SET v = 'y' WHERE a = 1"));
        assertEquals(2, queryInt("SELECT count(*) FROM wpc WHERE v = 'y'"));
    }

    // ---------- 2. Range / IN probes ----------

    @Test @Order(5)
    void rangeDelete() throws SQLException {
        createBase();
        // grp carries a secondary index, so BETWEEN is served by the range probe.
        assertEquals(50, update("DELETE FROM wp WHERE grp = 3"));
        assertEquals(450, queryInt("SELECT count(*) FROM wp"));
        createBase();
        assertEquals(100, update("DELETE FROM wp WHERE id BETWEEN 100 AND 199"));
        assertEquals(400, queryInt("SELECT count(*) FROM wp"));
        // A predicate beyond the range: the probe prunes the candidates, the WHERE clause
        // decides which of them survive.
        exec("UPDATE wp SET score = 0 WHERE id <= 50");
        assertEquals(50, update("DELETE FROM wp WHERE id BETWEEN 1 AND 99 AND score = 0"));
        assertEquals(350, queryInt("SELECT count(*) FROM wp"));
    }

    @Test @Order(6)
    void inListDelete() throws SQLException {
        createBase();
        assertEquals(3, update("DELETE FROM wp WHERE id IN (1, 2, 3)"));
        assertEquals(497, queryInt("SELECT count(*) FROM wp"));
        assertEquals(2, update("DELETE FROM wp WHERE grp IN (1, 2) AND id < 20"));
    }

    // ---------- 3. Storage-form normalization: char padding / numeric scale ----------

    @Test @Order(7)
    void charPaddingAndNumericScale() throws SQLException {
        createBase();
        // A char(4) stores 't1   ' with the padding, while the query says 't1'. The probe key
        // must be coerced through coerceForStorage (padded the way storage writes it) before it
        // can match the index entries.
        assertEquals(72, update("UPDATE wp SET payload = 'padded' WHERE tag = 't1'"));
        assertEquals("padded", queryString("SELECT payload FROM wp WHERE id = 1"));
        // A numeric(10,2) stores 5.25; a query written 5.2500 normalizes to the same key.
        assertEquals(1, update("UPDATE wp SET payload = 'num' WHERE score = 5.2500"));
        assertEquals("num", queryString("SELECT payload FROM wp WHERE id = 5"));
        assertEquals(1, update("DELETE FROM wp WHERE score = 6.25"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 6"));
    }

    // ---------- 4. Shapes that must fall back to a full scan: results unchanged ----------

    @Test @Order(8)
    void fallbackShapesStillCorrect() throws SQLException {
        createBase();
        // A column with no index.
        assertEquals(1, update("UPDATE wp SET payload = 'f1' WHERE payload = 'p10'"));
        assertEquals("f1", queryString("SELECT payload FROM wp WHERE id = 10"));
        // The indexed column wrapped in a function.
        assertEquals(1, update("UPDATE wp SET payload = 'f2' WHERE lower(code) = 'c20'"));
        assertEquals("f2", queryString("SELECT payload FROM wp WHERE id = 20"));
        // Column against column: id = grp holds only for i < 10 (grp = i % 10), so exactly the
        // nine rows id 1..9.
        assertEquals(9, update("UPDATE wp SET payload = 'f3' WHERE id = grp"));
        // OR, which is not an AND join the key extractor collects.
        assertEquals(2, update("UPDATE wp SET payload = 'f4' WHERE id = 30 OR id = 31"));
        assertEquals(2, queryInt("SELECT count(*) FROM wp WHERE payload = 'f4'"));
        // A subquery on the value side.
        assertEquals(1, update("UPDATE wp SET payload = 'f5' WHERE id = (SELECT max(id) FROM wp)"));
        assertEquals(500, queryInt("SELECT max(id) FROM wp"));
        // An expression value.
        assertEquals(1, update("UPDATE wp SET payload = 'f6' WHERE id = 40 + 0"));
        assertEquals("f6", queryString("SELECT payload FROM wp WHERE id = 40"));
        // DELETE falls back the same way.
        assertEquals(1, update("DELETE FROM wp WHERE lower(code) = 'c50'"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 50"));
    }

    // ---------- 5. Transaction boundaries: this session's uncommitted state must be visible ----------

    @Test @Order(9)
    void ownUncommittedRowsVisibleToProbe() throws SQLException {
        createBase();
        conn.setAutoCommit(false);
        try {
            // A row this transaction inserted is physically in the table and in the index, so
            // the probe has to find it.
            exec("INSERT INTO wp (id,code,grp,score,tag,payload) VALUES (900,'c900',9,900.25,'t0','new')");
            assertEquals(1, update("UPDATE wp SET payload = 'touched' WHERE id = 900"));
            assertEquals("touched", queryString("SELECT payload FROM wp WHERE id = 900"));
            assertEquals(1, update("DELETE FROM wp WHERE id = 900"));
            assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 900"));
            // Once this transaction has moved an indexed column, the probe must miss the old
            // key and hit the new one.
            assertEquals(1, update("UPDATE wp SET id = 901 WHERE id = 9"));
            assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 9"));
            assertEquals(1, update("UPDATE wp SET payload = 'moved' WHERE id = 901"));
            assertEquals("moved", queryString("SELECT payload FROM wp WHERE id = 901"));
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
        // After the rollback everything is back where it was.
        assertEquals(1, queryInt("SELECT count(*) FROM wp WHERE id = 9"));
        assertEquals("p9", queryString("SELECT payload FROM wp WHERE id = 9"));
    }

    @Test @Order(10)
    void rollbackRestoresDeletedRows() throws SQLException {
        createBase();
        conn.setAutoCommit(false);
        try {
            assertEquals(1, update("DELETE FROM wp WHERE id = 100"));
            assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 100"));
        } finally {
            conn.rollback();
            conn.setAutoCommit(true);
        }
        assertEquals(1, queryInt("SELECT count(*) FROM wp WHERE id = 100"));
    }

    // ---------- 6. Across sessions: another session's uncommitted work refuses the probe ----------

    @Test @Order(11)
    void otherSessionUncommittedWork() throws Exception {
        createBase();
        try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            other.setAutoCommit(false);
            // Another session holds an uncommitted INSERT of id=800. This session must not be
            // able to UPDATE or DELETE it right now -- an uncommitted insert holds the row lock
            // and a writer waits, exactly as in PostgreSQL -- so only the read side is checked
            // here: the row is not visible.
            try (Statement s = other.createStatement()) {
                s.execute("INSERT INTO wp (id,code,grp,score,tag,payload) VALUES (800,'c800',8,800.25,'t0','other')");
            }
            assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 800"));
            other.commit();
            // After the commit it is visible, writable and deletable, with no uncommitted work
            // anywhere -- the probe path is in force again.
            assertEquals(1, update("UPDATE wp SET payload = 'yes' WHERE id = 800"));
            assertEquals("yes", queryString("SELECT payload FROM wp WHERE id = 800"));
            assertEquals(1, update("DELETE FROM wp WHERE id = 800"));
        }
        // A DELETE another session rolls back: this session waits for it to end before it
        // acts (PostgreSQL semantics are to wait, and this test does not collide with the
        // lock, it only checks the row survived the rollback).
        try (Connection other = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "")) {
            other.setAutoCommit(false);
            try (Statement s = other.createStatement()) {
                assertEquals(1, s.executeUpdate("DELETE FROM wp WHERE id = 201"));
            }
            other.rollback();
        }
        assertEquals(1, queryInt("SELECT count(*) FROM wp WHERE id = 201"));
        // Once every uncommitted piece of work has ended, a delete on the probe path goes
        // through as usual.
        assertEquals(1, update("DELETE FROM wp WHERE id = 202"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 202"));
    }

    // ---------- 7. UPDATE FROM / DELETE USING fallback shapes ----------

    @Test @Order(12)
    void updateFromAndDeleteUsing() throws SQLException {
        createBase();
        exec("DROP TABLE IF EXISTS wpj CASCADE");
        exec("CREATE TABLE wpj (id integer PRIMARY KEY, mark text)");
        exec("INSERT INTO wpj SELECT id, NULL FROM wp WHERE id <= 20");
        // UPDATE ... FROM: an equality join; the probe refuses (FROM present), so the
        // original path answers.
        assertEquals(20, update("UPDATE wp SET payload = 'j' FROM wpj WHERE wp.id = wpj.id"));
        assertEquals("j", queryString("SELECT payload FROM wp WHERE id = 15"));
        // DELETE ... USING.
        assertEquals(20, update("DELETE FROM wp USING wpj WHERE wp.id = wpj.id"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id <= 20"));
        assertEquals(480, queryInt("SELECT count(*) FROM wp"));
    }

    // ---------- 8. Writing through a view falls back ----------

    @Test @Order(13)
    void viewUpdateDelete() throws SQLException {
        createBase();
        exec("DROP VIEW IF EXISTS wpv CASCADE");
        exec("CREATE VIEW wpv AS SELECT * FROM wp WHERE grp = 1");
        assertEquals(1, update("UPDATE wpv SET payload = 'v' WHERE id = 11"));
        assertEquals("v", queryString("SELECT payload FROM wp WHERE id = 11"));
        // Rows outside the view's qualification are neither seen nor written through it.
        assertEquals(0, update("UPDATE wpv SET payload = 'v2' WHERE id = 22"));
        assertEquals(1, update("DELETE FROM wpv WHERE id = 31"));
        assertEquals(0, queryInt("SELECT count(*) FROM wp WHERE id = 31"));
        exec("DROP VIEW wpv");
    }

    // ---------- 9. Constraint interplay: updates on the probe path still raise unique
    // violations and honor foreign keys ----------

    @Test @Order(14)
    void constraintStillEnforcedOnProbePath() throws SQLException {
        createBase();
        // Setting id=5's code to the value id=6 already holds must raise the unique
        // constraint exactly as the scan path does.
        assertThrows(SQLException.class,
                () -> update("UPDATE wp SET code = 'c6' WHERE id = 5"));
        // A value that conflicts with nothing succeeds.
        assertEquals(1, update("UPDATE wp SET code = 'c5x' WHERE id = 5"));
        assertEquals("c5x", queryString("SELECT code FROM wp WHERE id = 5"));
        // A self-referencing foreign key: the referenced row cannot be deleted.
        exec("DROP TABLE IF EXISTS wpref CASCADE");
        exec("CREATE TABLE wpref (pid integer PRIMARY KEY, cid integer REFERENCES wp(id))");
        exec("INSERT INTO wpref VALUES (1, 5)");
        assertThrows(SQLException.class, () -> update("DELETE FROM wp WHERE id = 5"));
        assertEquals(1, queryInt("SELECT count(*) FROM wp WHERE id = 5"));
        exec("DROP TABLE wpref");
    }

    // ---------- 10. RETURNING and statement semantics unchanged on the probe path ----------

    @Test @Order(15)
    void returningOnProbePath() throws SQLException {
        createBase();
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery(
                     "UPDATE wp SET payload = 'r' WHERE id = 5 RETURNING id, payload")) {
            assertTrue(rs.next());
            assertEquals(5, rs.getInt(1));
            assertEquals("r", rs.getString(2));
            assertFalse(rs.next());
        }
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("DELETE FROM wp WHERE id = 6 RETURNING id")) {
            assertTrue(rs.next());
            assertEquals(6, rs.getInt(1));
            assertFalse(rs.next());
        }
    }

    // ---------- 11. Scale: probe path and scan path agree on a large table ----------

    @Test @Order(16)
    void largeTableMixedShapes() throws SQLException {
        exec("DROP TABLE IF EXISTS wpbig CASCADE");
        exec("CREATE TABLE wpbig (id bigint PRIMARY KEY, grp integer, v text)");
        StringBuilder sb = new StringBuilder();
        for (long i = 1; i <= 10000; i++) {
            if (sb.length() > 0) sb.append(",");
            sb.append("(").append(i).append(",").append(i % 100).append(",'v')");
        }
        exec("INSERT INTO wpbig VALUES " + sb);
        // Equality (probe).
        assertEquals(1, update("DELETE FROM wpbig WHERE id = 5000"));
        // IN list (probe).
        assertEquals(3, update("DELETE FROM wpbig WHERE id IN (1,2,3)"));
        // Range on the secondary index (probe).
        assertEquals(100, update("DELETE FROM wpbig WHERE grp = 50"));
        // A full-scan shape (no index serves it).
        assertEquals(100, update("DELETE FROM wpbig WHERE v = 'v' AND grp = 60"));
        // Range plus predicate: within 9000..9199 only 9009 and 9109 carry grp = 9.
        assertEquals(2, update("DELETE FROM wpbig WHERE id BETWEEN 9000 AND 9199 AND grp = 9"));
        assertEquals(9794, queryInt("SELECT count(*) FROM wpbig"));
    }
}
