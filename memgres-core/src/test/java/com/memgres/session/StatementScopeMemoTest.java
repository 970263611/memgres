package com.memgres.session;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What one statement worked out about its own expressions must not answer for the next one.
 *
 * <p>Reading a literal and resolving an operand's type are constant across the rows of a
 * statement, so they are computed once per statement and reused; the maps that hold them are
 * dropped when the statement ends. These tests read the boundary from the client's side: change a
 * setting that decides an answer, and the next statement answers differently again.</p>
 */
class StatementScopeMemoTest {

    private static Memgres memgres;
    private static Connection conn;

    @BeforeAll
    static void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (conn != null) conn.close();
        if (memgres != null) memgres.close();
    }

    private static Object one(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next(), sql + " returned no row");
            return rs.getObject(1);
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute(sql);
        }
    }

    /**
     * A date literal is read with the DateStyle in force when its statement runs. The value is
     * computed once per statement; a changed DateStyle has to change the reading, which it cannot
     * if the previous statement's answer was still standing.
     */
    @Test
    void aDateLiteralIsReadAgainUnderTheNextDateStyle() throws Exception {
        exec("SET datestyle = 'DMY'");
        Object dmy = one("SELECT '13/02/2026'::date");
        assertEquals(java.time.LocalDate.of(2026, 2, 13).toString(), String.valueOf(dmy),
                "DMY reads 13/02/2026 as day 13, month 02");
        // Under MDY the same text is no longer a date at all: month 13 does not exist. That the
        // second statement fails rather than repeating the first statement's answer is the proof
        // the first statement's reading was not kept.
        exec("SET datestyle = 'MDY'");
        SQLException refused = assertThrows(SQLException.class,
                () -> one("SELECT '13/02/2026'::date"));
        assertEquals("22008", refused.getSQLState(),
                "MDY refuses 13/02/2026 as an out-of-range date instead of reusing the DMY reading");
    }

    /**
     * The operator a comparison resolves to is decided from the operand types. A pair with no
     * operator is refused every time it is met, not just the first.
     */
    @Test
    void anOperatorlessPairIsRefusedOnEveryStatement() throws Exception {
        MemgresExceptionProbe probe = new MemgresExceptionProbe();
        probe.expect("SELECT xmlcomment('x') = 1", "42883");
        probe.expect("SELECT xmlcomment('x') = 1", "42883");
        probe.expect("SELECT 1 = 1", null);
        probe.expect("SELECT xmlcomment('x') = 1", "42883");
    }

    /** Runs statements and collects each one's SQLSTATE, null where none was raised. */
    private static final class MemgresExceptionProbe {
        void expect(String sql, String state) {
            try (Statement s = conn.createStatement()) {
                s.execute(sql);
                assertNull(state, sql + " should have been refused with " + state);
            } catch (SQLException e) {
                assertEquals(state, e.getSQLState(), sql + " was refused with the wrong state");
            }
        }
    }

    /**
     * Repeating the same filtered scan in one session answers identically: the verdict an early
     * row cached for the comparison must not change what a later row sees.
     */
    @Test
    void repeatedScansOverTheSameTableAnswerIdentically() throws Exception {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS memo_scan");
            s.execute("CREATE TABLE memo_scan (id int primary key, v int)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO memo_scan VALUES (?, ?)")) {
                for (int i = 0; i < 1000; i++) {
                    ps.setInt(1, i);
                    ps.setInt(2, i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        long first = ((Number) one("SELECT count(*) FROM memo_scan WHERE v < 500")).longValue();
        long second = ((Number) one("SELECT count(*) FROM memo_scan WHERE v < 500")).longValue();
        assertEquals(first, second);
        assertEquals(500, first);
        // A scan whose comparison never ran in the earlier statements is answered on its own terms.
        assertEquals(500L, ((Number) one("SELECT count(*) FROM memo_scan WHERE v >= 500")).longValue());
    }

    /**
     * A prepared statement executed twice sees the second execution's parameters: the literal and
     * type facts were dropped when the first execution ended, so the second is read afresh.
     */
    @Test
    void aPreparedStatementReadsEachExecutionOnItsOwn() throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT ?::int + 1")) {
            ps.setInt(1, 41);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(42, rs.getInt(1));
            }
            ps.setInt(1, 43);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(44, rs.getInt(1), "the second execution uses its own parameters");
            }
        }
    }
}
