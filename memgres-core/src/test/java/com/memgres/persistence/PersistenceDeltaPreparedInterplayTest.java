package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Targeted stress for the two layers with the most moving parts:
 *
 * <ul>
 *   <li>row-level deltas: repeated updates of one row, insert-then-delete, delete-then-reinsert,
 *       primary-key moves, null and delimiter-like text, savepoint rollbacks, ON CONFLICT DO
 *       UPDATE and UPDATE ... FROM, serial counters, TRUNCATE inside a transaction, and
 *       concurrent deltas on one table with checkpoints firing underneath;</li>
 *   <li>prepared transactions across checkpoint rotation: prepared state must survive checkpoints
 *       written after the PREPARE frame, apply exactly once when committed, stay gone when
 *       rolled back, cover DDL, allow several pending transactions, and keep every step durable
 *       across yet another crash.</li>
 * </ul>
 */
class PersistenceDeltaPreparedInterplayTest {

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
    }

    private static Memgres openWithThreshold(Path dir, long checkpointBytes) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).walCheckpointBytes(checkpointBytes).build().start();
    }

    private static void exec(Connection c, String... sqls) throws Exception {
        try (Statement s = c.createStatement()) {
            for (String sql : sqls) s.execute(sql);
        }
    }

    private static List<String> rows(Connection c, String sql) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) sb.append('|');
                    String v = rs.getString(i);
                    sb.append(v == null ? "<NULL>" : v);
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private static String scalar(Connection c, String sql) throws Exception {
        List<String> r = rows(c, sql);
        return r.isEmpty() ? null : r.get(0);
    }

    // ------------------------------------------------------------------------------------------
    // Row-delta edge cases
    // ------------------------------------------------------------------------------------------

    @Test
    void mixedDeltaOperationsInOneTransactionSurviveCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text, n int)");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO t VALUES (1, 'one', 1)");
            exec(c, "INSERT INTO t VALUES (2, 'two', 2)");
            exec(c, "INSERT INTO t VALUES (3, 'three', 3)");
            exec(c, "COMMIT");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO t VALUES (4, 'four', 4)");
            exec(c, "UPDATE t SET v = 'four-1' WHERE id = 4");
            exec(c, "UPDATE t SET v = 'four-2', n = n + 1 WHERE id = 4");
            exec(c, "UPDATE t SET v = NULL WHERE id = 1");
            exec(c, "UPDATE t SET id = 20 WHERE id = 2");
            exec(c, "DELETE FROM t WHERE id = 3");
            exec(c, "INSERT INTO t VALUES (5, 'five', 5)");
            exec(c, "DELETE FROM t WHERE id = 5");
            exec(c, "UPDATE t SET v = 'one-back', n = n + 10 WHERE id = 1");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one-back|11", "4|four-2|5", "20|two|2"),
                    rows(c, "SELECT id, v, n FROM t ORDER BY id"),
                    "net effect of inserts, repeated updates, PK move, null round-trip and deletes");
        }
        b.close();
    }

    @Test
    void savepointRollbackDiscardsRolledBackUpdatesFromDelta(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text, n int)");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO t VALUES (1, 'a', 1)");
            exec(c, "INSERT INTO t VALUES (2, 'b', 2)");
            exec(c, "INSERT INTO t VALUES (3, 'c', 3)");
            exec(c, "COMMIT");
            exec(c, "BEGIN");
            exec(c, "UPDATE t SET v = 'first' WHERE id = 1");
            exec(c, "SAVEPOINT s1");
            exec(c, "UPDATE t SET v = 'second', n = n + 100 WHERE id = 1");
            exec(c, "UPDATE t SET v = 'gone' WHERE id = 2");
            exec(c, "INSERT INTO t VALUES (4, 'd', 4)");
            exec(c, "ROLLBACK TO SAVEPOINT s1");
            exec(c, "SAVEPOINT s2");
            exec(c, "UPDATE t SET n = n + 5 WHERE id = 3");
            exec(c, "ROLLBACK TO SAVEPOINT s2");
            exec(c, "UPDATE t SET v = 'last' WHERE id = 2");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|first|1", "2|last|2", "3|c|3"),
                    rows(c, "SELECT id, v, n FROM t ORDER BY id"),
                    "only work outside the rolled-back savepoints may reach disk");
        }
        b.close();
    }

    @Test
    void nullTransitionsAndDelimiterLikeTextSurviveDeltaRoundTrip(@TempDir Path dir) throws Exception {
        String longText = "x".repeat(300);
        String longTail = longText + "-tail";
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE n (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO n VALUES (1, 'a:b')");
            exec(c, "INSERT INTO n VALUES (2, '1:a')");
            exec(c, "INSERT INTO n VALUES (3, '2:ab')");
            exec(c, "INSERT INTO n VALUES (4, '')");
            exec(c, "INSERT INTO n VALUES (5, '" + longText + "')");
            exec(c, "INSERT INTO n VALUES (6, '中文🙂值')");
            exec(c, "INSERT INTO n VALUES (7, ' spaced ')");
            exec(c, "INSERT INTO n VALUES (8, NULL)");
            exec(c, "BEGIN");
            exec(c, "UPDATE n SET v = NULL WHERE id = 1");
            exec(c, "UPDATE n SET v = '1:ab' WHERE id = 2");
            exec(c, "UPDATE n SET v = NULL WHERE id = 3");
            exec(c, "UPDATE n SET v = 'was null' WHERE id = 8");
            exec(c, "UPDATE n SET v = '" + longTail + "' WHERE id = 5");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of(
                            "1|<NULL>", "2|1:ab", "3|<NULL>", "4|", "5|" + longTail,
                            "6|中文🙂值", "7| spaced ", "8|was null"),
                    rows(c, "SELECT id, v FROM n ORDER BY id"),
                    "null, empty string, colon/length prefixes and long unicode text must round-trip");
        }
        b.close();
    }

    @Test
    void largeBatchUpdateAndDeleteInOneTransactionSurvivesCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE big (id int PRIMARY KEY, n int, v text)");
            exec(c, "BEGIN");
            for (int i = 0; i < 200; i++) {
                exec(c, "INSERT INTO big VALUES (" + i + ", " + i + ", 'payload-" + i + "')");
            }
            exec(c, "COMMIT");
        }
        a.close(); // checkpoint the 200-row baseline

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "BEGIN");
            exec(c, "UPDATE big SET n = n * 2 + 1");
            exec(c, "UPDATE big SET v = 'patched' WHERE id % 3 = 0");
            exec(c, "DELETE FROM big WHERE id >= 150");
            exec(c, "COMMIT");
        }
        b.abandon();

        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals("150", scalar(c, "SELECT count(*) FROM big"));
            assertEquals("11175", scalar(c, "SELECT sum(id) FROM big"));
            assertEquals("22500", scalar(c, "SELECT sum(n) FROM big"));
            assertEquals("patched", scalar(c, "SELECT v FROM big WHERE id = 3"));
            assertEquals("payload-1", scalar(c, "SELECT v FROM big WHERE id = 1"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM big WHERE id >= 150"));
        }
        c2.close();
    }

    @Test
    void onConflictUpdateAndUpdateFromProduceCorrectDeltas(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text, n int)");
            exec(c, "CREATE TABLE src (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'a', 10)");
            exec(c, "INSERT INTO t VALUES (2, 'b', 20)");
            exec(c, "INSERT INTO t VALUES (3, 'c', 30)");
            exec(c, "INSERT INTO src VALUES (2, 'from-src')");
            exec(c, "INSERT INTO src VALUES (3, 'from-src3')");
            exec(c, "INSERT INTO src VALUES (4, 'ignored')");
            exec(c, "BEGIN");
            exec(c, "UPDATE t SET v = s.v FROM src s WHERE t.id = s.id");
            exec(c, "INSERT INTO t VALUES (2, 'dup', 99) ON CONFLICT (id) DO UPDATE SET v = excluded.v, n = t.n + 1");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a|10", "2|dup|21", "3|from-src3|30"),
                    rows(c, "SELECT id, v, n FROM t ORDER BY id"),
                    "UPDATE FROM and ON CONFLICT DO UPDATE must persist their net row changes");
        }
        b.close();
    }

    @Test
    void serialColumnAfterDeltaDeleteAndInsertDoesNotRewind(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE s (id serial PRIMARY KEY, v text)");
            exec(c, "INSERT INTO s (v) VALUES ('a')");
            exec(c, "INSERT INTO s (v) VALUES ('b')");
            exec(c, "BEGIN");
            exec(c, "UPDATE s SET v = 'b2' WHERE id = 2");
            exec(c, "DELETE FROM s WHERE id = 1");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("2|b2"), rows(c, "SELECT id, v FROM s ORDER BY id"));
            exec(c, "INSERT INTO s (v) VALUES ('c')");
            assertEquals("3", scalar(c, "SELECT id FROM s WHERE v = 'c'"),
                    "deleting a row must not rewind the serial counter across a crash");
        }
        b.abandon();

        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("2|b2", "3|c"), rows(c, "SELECT id, v FROM s ORDER BY id"));
        }
        c2.close();
    }

    @Test
    void truncateThenRefillInSameTransactionSurvivesCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'one')");
            exec(c, "INSERT INTO t VALUES (2, 'two')");
            exec(c, "INSERT INTO t VALUES (3, 'three')");
            exec(c, "BEGIN");
            exec(c, "TRUNCATE t");
            exec(c, "INSERT INTO t VALUES (9, 'nine')");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("9|nine"), rows(c, "SELECT id, v FROM t ORDER BY id"));
        }
        b.close();
    }

    @Test
    void concurrentDeltaUpdatesOnSameTableLoseNothing(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 2048);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE acc (id int PRIMARY KEY, n int)");
            for (int t = 0; t < 4; t++) exec(c, "INSERT INTO acc VALUES (" + t + ", 0)");
        }
        int threads = 4;
        int iters = 15;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try (Connection c = connect(a)) {
                    go.await();
                    for (int i = 0; i < iters; i++) {
                        exec(c, "BEGIN");
                        exec(c, "UPDATE acc SET n = n + 1 WHERE id = " + tid);
                        exec(c, "INSERT INTO acc VALUES (" + (1000 + tid * 100 + i) + ", 1)");
                        exec(c, "COMMIT");
                    }
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                pool.shutdownNow();
                throw new AssertionError("concurrent writer failed", e);
            }
        }
        pool.shutdown();
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("4", scalar(c, "SELECT count(*) FROM acc WHERE id < 4 AND n = " + iters),
                    "each thread's counter must have absorbed every one of its commits");
            assertEquals(String.valueOf(4 + threads * iters), scalar(c, "SELECT count(*) FROM acc"));
            assertEquals(String.valueOf(4 * iters + threads * iters), scalar(c, "SELECT sum(n) FROM acc"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM acc WHERE id < 0"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Prepared transactions across checkpoint rotation
    // ------------------------------------------------------------------------------------------

    private static void padTraffic(Connection c, String table, int count) throws Exception {
        for (int i = 0; i < count; i++) {
            exec(c, "INSERT INTO " + table + " VALUES (" + (100 + i) + ", " + i + ")");
        }
    }

    @Test
    void preparedTransactionSurvivesRepeatedCheckpointsAndCommitsOnce(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 512);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE pc (id int PRIMARY KEY, n int)");
            exec(c, "INSERT INTO pc VALUES (1, 1)");
            exec(c, "INSERT INTO pc VALUES (2, 0)");
            exec(c, "BEGIN");
            exec(c, "UPDATE pc SET n = n + 5 WHERE id = 1");
            exec(c, "INSERT INTO pc VALUES (3, 30)");
            exec(c, "PREPARE TRANSACTION 'g1'");
            // traffic after the prepare frame forces several checkpoint rotations while pending
            exec(c, "INSERT INTO pc VALUES (4, 40)");
            exec(c, "UPDATE pc SET n = n + 1 WHERE id = 2");
            padTraffic(c, "pc", 12);
            assertEquals(List.of("g1"), rows(c, "SELECT gid FROM pg_prepared_xacts ORDER BY gid"));
            assertEquals("15", scalar(c, "SELECT count(*) FROM pc"));
        }
        a.abandon();

        Memgres b = openWithThreshold(dir, 512);
        try (Connection c = connect(b)) {
            assertEquals(List.of("g1"), rows(c, "SELECT gid FROM pg_prepared_xacts ORDER BY gid"),
                    "the prepared transaction must survive checkpoint rotation and the crash");
            assertEquals("1", scalar(c, "SELECT n FROM pc WHERE id = 1"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM pc WHERE id = 3"));
            assertEquals("15", scalar(c, "SELECT count(*) FROM pc"));
            exec(c, "COMMIT PREPARED 'g1'");
            assertEquals("6", scalar(c, "SELECT n FROM pc WHERE id = 1"));
            assertEquals("30", scalar(c, "SELECT n FROM pc WHERE id = 3"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        b.abandon();

        Memgres c2 = openWithThreshold(dir, 512);
        try (Connection c = connect(c2)) {
            assertEquals("6", scalar(c, "SELECT n FROM pc WHERE id = 1"),
                    "the recovered commit must be applied exactly once, not twice");
            assertEquals("1", scalar(c, "SELECT count(*) FROM pc WHERE id = 3"));
            assertEquals("16", scalar(c, "SELECT count(*) FROM pc"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedCommitAfterRecoverySurvivesFurtherCheckpoints(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 512);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE pc (id int PRIMARY KEY, n int)");
            exec(c, "INSERT INTO pc VALUES (1, 1)");
            exec(c, "BEGIN");
            exec(c, "UPDATE pc SET n = n + 10 WHERE id = 1");
            exec(c, "INSERT INTO pc VALUES (2, 2)");
            exec(c, "PREPARE TRANSACTION 'g2'");
        }
        a.abandon();

        Memgres b = openWithThreshold(dir, 512);
        try (Connection c = connect(b)) {
            exec(c, "COMMIT PREPARED 'g2'");
            padTraffic(c, "pc", 12); // rotate checkpoints after the recovered commit
        }
        b.abandon();

        Memgres c2 = openWithThreshold(dir, 512);
        try (Connection c = connect(c2)) {
            assertEquals("11", scalar(c, "SELECT n FROM pc WHERE id = 1"));
            assertEquals("1", scalar(c, "SELECT count(*) FROM pc WHERE id = 2"));
            assertEquals("14", scalar(c, "SELECT count(*) FROM pc"));
            assertEquals("79", scalar(c, "SELECT sum(n) FROM pc"),
                    "double application would raise the sum by another 10");
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedRollbackAfterRecoveryStaysRolledBackAcrossCheckpoints(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 512);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE pc (id int PRIMARY KEY, n int)");
            exec(c, "INSERT INTO pc VALUES (1, 1)");
            exec(c, "BEGIN");
            exec(c, "UPDATE pc SET n = n + 10 WHERE id = 1");
            exec(c, "INSERT INTO pc VALUES (2, 2)");
            exec(c, "PREPARE TRANSACTION 'g3'");
        }
        a.abandon();

        Memgres b = openWithThreshold(dir, 512);
        try (Connection c = connect(b)) {
            exec(c, "ROLLBACK PREPARED 'g3'");
            padTraffic(c, "pc", 12);
        }
        b.abandon();

        Memgres c2 = openWithThreshold(dir, 512);
        try (Connection c = connect(c2)) {
            assertEquals("1", scalar(c, "SELECT n FROM pc WHERE id = 1"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM pc WHERE id = 2"));
            assertEquals("13", scalar(c, "SELECT count(*) FROM pc"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
            try (Connection bad = connect(c2)) {
                assertThrows(SQLException.class, () -> exec(bad, "COMMIT PREPARED 'g3'"),
                        "a resolved GID must not be resurrected by later checkpoints");
            }
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedDdlAcrossCheckpointsCommitsExactlyOnce(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 512);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE basep (id int PRIMARY KEY, n int)");
            exec(c, "INSERT INTO basep VALUES (1, 1)");
            exec(c, "BEGIN");
            exec(c, "CREATE TABLE pddl (id int, v text)");
            exec(c, "INSERT INTO pddl VALUES (1, 'x')");
            exec(c, "INSERT INTO pddl VALUES (2, 'y')");
            exec(c, "PREPARE TRANSACTION 'g4'");
        }
        a.abandon();

        Memgres b = openWithThreshold(dir, 512);
        try (Connection c = connect(b)) {
            assertThrows(SQLException.class, () -> rows(c, "SELECT * FROM pddl"),
                    "prepared DDL must stay invisible before COMMIT PREPARED");
            padTraffic(c, "basep", 12); // checkpoints written while the prepared DDL is pending
        }
        b.abandon();

        Memgres c2 = openWithThreshold(dir, 512);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("g4"), rows(c, "SELECT gid FROM pg_prepared_xacts ORDER BY gid"));
            assertThrows(SQLException.class, () -> rows(c, "SELECT * FROM pddl"));
            exec(c, "COMMIT PREPARED 'g4'");
            assertEquals(List.of("1|x", "2|y"), rows(c, "SELECT id, v FROM pddl ORDER BY id"));
        }
        c2.abandon();

        Memgres d = openWithThreshold(dir, 512);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|x", "2|y"), rows(c, "SELECT id, v FROM pddl ORDER BY id"),
                    "the DDL and its rows must be replayed exactly once after the resolve");
            assertEquals("13", scalar(c, "SELECT count(*) FROM basep"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        d.close();
    }

    @Test
    void twoPreparedTransactionsOnDisjointRowsResolveIndependently(@TempDir Path dir) throws Exception {
        Memgres a = openWithThreshold(dir, 512);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, n int)");
            exec(c, "INSERT INTO t VALUES (1, 0)");
            exec(c, "INSERT INTO t VALUES (2, 0)");
            exec(c, "INSERT INTO t VALUES (3, 0)");
            exec(c, "BEGIN");
            exec(c, "UPDATE t SET n = n + 10 WHERE id = 1");
            exec(c, "PREPARE TRANSACTION 'gA'");
            exec(c, "BEGIN");
            exec(c, "UPDATE t SET n = n + 7 WHERE id = 2");
            exec(c, "PREPARE TRANSACTION 'gB'");
            for (int i = 0; i < 12; i++) {
                exec(c, "INSERT INTO t VALUES (" + (100 + i) + ", " + i + ")");
            }
            assertEquals(List.of("gA", "gB"), rows(c, "SELECT gid FROM pg_prepared_xacts ORDER BY gid"));
        }
        a.abandon();

        Memgres b = openWithThreshold(dir, 512);
        try (Connection c = connect(b)) {
            assertEquals(List.of("gA", "gB"), rows(c, "SELECT gid FROM pg_prepared_xacts ORDER BY gid"));
            assertEquals("0", scalar(c, "SELECT n FROM t WHERE id = 1"));
            assertEquals("0", scalar(c, "SELECT n FROM t WHERE id = 2"));
            exec(c, "COMMIT PREPARED 'gB'");
            exec(c, "ROLLBACK PREPARED 'gA'");
            assertEquals(List.of("1|0", "2|7", "3|0"),
                    rows(c, "SELECT id, n FROM t WHERE id < 100 ORDER BY id"),
                    "only the committed prepared transaction may change rows");
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
            assertEquals("15", scalar(c, "SELECT count(*) FROM t"));
        }
        b.abandon();

        Memgres c2 = openWithThreshold(dir, 512);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|0", "2|7", "3|0"),
                    rows(c, "SELECT id, n FROM t WHERE id < 100 ORDER BY id"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }
}
