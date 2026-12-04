package com.memgres.locks;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Row deadlock behaviour is decided the way PostgreSQL decides it: a waiting backend runs the
 * deadlock detector only after its own {@code deadlock_timeout} has expired, the session whose
 * walk of the wait-for graph arrives back where it started is the one told {@code 40P01}, and
 * every other session in the cycle completes as soon as the victim's locks are released.
 *
 * <p>Two properties are checked here rather than the identity of the victim, because which of
 * two sessions whose timers expire in the same window is aborted is a race in PostgreSQL as well:
 * that some session is told {@code 40P01}, and that the other session's statement completes
 * instead of hanging.</p>
 */
class DeadlockVictimTest {

    private static Memgres memgres;

    @BeforeAll
    static void setUp() {
        memgres = Memgres.builder().port(0).build().start();
    }

    @AfterAll
    static void tearDown() {
        if (memgres != null) memgres.close();
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), "");
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Two sessions take the same two rows in opposite order: one of them must see 40P01. */
    @Test
    void rowDeadlockReportsToTheSessionWhoseTimerExpired() throws Exception {
        try (Connection a = open(); Connection b = open()) {
            exec(a, "DROP TABLE IF EXISTS dv_rows");
            exec(a, "CREATE TABLE dv_rows (id int primary key, v int)");
            exec(a, "INSERT INTO dv_rows VALUES (1, 0), (2, 0)");
            // Both timers well inside the test's patience, so the check really runs.
            exec(a, "SET deadlock_timeout = '100ms'");
            exec(b, "SET deadlock_timeout = '100ms'");

            a.setAutoCommit(false);
            b.setAutoCommit(false);
            exec(a, "UPDATE dv_rows SET v = 10 WHERE id = 1");
            exec(b, "UPDATE dv_rows SET v = 20 WHERE id = 2");

            ExecutorService pool = Executors.newSingleThreadExecutor();
            Future<String> first = pool.submit(() -> {
                try {
                    exec(b, "UPDATE dv_rows SET v = 21 WHERE id = 1");
                    return "acquired";
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            });
            // Let the first waiter stand in the wait-for graph before the cycle is closed.
            Thread.sleep(50);

            String second;
            long start = System.nanoTime();
            try {
                exec(a, "UPDATE dv_rows SET v = 11 WHERE id = 2");
                second = "acquired";
            } catch (SQLException e) {
                second = e.getSQLState();
            }
            long ms = (System.nanoTime() - start) / 1_000_000;
            String firstOutcome = first.get(10, TimeUnit.SECONDS);
            pool.shutdown();

            // One of the two deadlocked statements is refused; the other completes. Neither of
            // them may hang waiting for a lock the aborted session stopped holding.
            boolean oneRefused = "acquired".equals(firstOutcome) && !"acquired".equals(second)
                    || !"acquired".equals(firstOutcome) && "acquired".equals(second);
            assertTrue(oneRefused,
                    "exactly one side of a row deadlock completes; got first=" + firstOutcome
                            + " second=" + second);
            assertTrue("40P01".equals(firstOutcome) || "40P01".equals(second),
                    "the refused side is told 40P01 deadlock detected; got first=" + firstOutcome
                            + " second=" + second);
            // A session refused within its own deadlock_timeout would have refused work that was
            // about to finish; the check that fires must be the timer, not the poll loop.
            assertTrue(ms >= 40, "detection waited for the timer, not the poll loop ("
                    + ms + "ms)");

            try { a.rollback(); } catch (SQLException ignored) { }
            try { b.rollback(); } catch (SQLException ignored) { }
        }
    }

    /**
     * Contention that resolves before deadlock_timeout expires is an ordinary wait: the blocked
     * statement completes with the holder's work committed, and no error of any kind appears.
     */
    @Test
    void aWaitThatResolvesBeforeTheTimerExpiresIsNotAnError() throws Exception {
        try (Connection a = open(); Connection b = open()) {
            exec(a, "DROP TABLE IF EXISTS dv_brief");
            exec(a, "CREATE TABLE dv_brief (id int primary key, v int)");
            exec(a, "INSERT INTO dv_brief VALUES (1, 0)");
            exec(b, "SET deadlock_timeout = '100ms'");

            a.setAutoCommit(false);
            exec(a, "UPDATE dv_brief SET v = 1 WHERE id = 1");

            // The holder commits while b is still inside its deadlock_timeout window.
            Thread committer = new Thread(() -> {
                try {
                    Thread.sleep(50);
                    a.commit();
                } catch (Exception ignored) { }
            });
            committer.start();

            b.setAutoCommit(false);
            long start = System.nanoTime();
            exec(b, "UPDATE dv_brief SET v = 2 WHERE id = 1");
            long ms = (System.nanoTime() - start) / 1_000_000;
            b.commit();
            committer.join();

            assertTrue(ms < 5_000, "the wait ended when the holder committed, after " + ms + "ms");
            try (Statement s = b.createStatement();
                 ResultSet rs = s.executeQuery("SELECT v FROM dv_brief WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1), "the blocked statement's own write stands");
            }
        }
    }

    /**
     * A wait that outlives lock_timeout is cut short by {@code 55P03} before any deadlock
     * question can be asked: the holder never committed, so the cycle never mattered.
     */
    @Test
    void lockTimeoutStillCutsAPlainContentionWaitShort() throws Exception {
        try (Connection a = open(); Connection b = open()) {
            exec(a, "DROP TABLE IF EXISTS dv_timeout");
            exec(a, "CREATE TABLE dv_timeout (id int primary key, v int)");
            exec(a, "INSERT INTO dv_timeout VALUES (1, 0)");

            a.setAutoCommit(false);
            exec(a, "UPDATE dv_timeout SET v = 1 WHERE id = 1");
            exec(b, "SET lock_timeout = '150ms'");
            long start = System.nanoTime();
            SQLException refused = assertThrows(SQLException.class,
                    () -> exec(b, "UPDATE dv_timeout SET v = 2 WHERE id = 1"));
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertEquals("55P03", refused.getSQLState(),
                    "a plain wait ends with lock timeout, not deadlock");
            assertTrue(ms >= 100 && ms < 5_000, "the wait lasted its lock_timeout, was "
                    + ms + "ms");
            a.rollback();
        }
    }
}
