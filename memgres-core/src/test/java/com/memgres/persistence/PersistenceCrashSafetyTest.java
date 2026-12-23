package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;
import com.memgres.core.Memgres;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Third-wave probes, aimed at the disk and transaction boundaries rather than at SQL features:
 *
 * <ul>
 *   <li>subtransactions: DDL done inside a savepoint and rolled back must leave no ghost object
 *       after restart, and a re-created object must keep its final shape;</li>
 *   <li>non-transactional counters: a sequence advanced inside a rolled-back or rolled-back
 *       prepared transaction must not be handed out twice after a crash;</li>
 *   <li>physical damage: a WAL truncated at every byte of its final frame, a bit flipped inside
 *       a frame, and a damaged checkpoint file;</li>
 *   <li>a real SIGKILL against a server with concurrent TCP clients and checkpoints firing.</li>
 * </ul>
 */
class PersistenceCrashSafetyTest {

    private static Connection connect(Memgres db) throws Exception {
        return DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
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
                    sb.append(rs.getString(i));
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
    // Subtransactions
    // ------------------------------------------------------------------------------------------

    @Test
    void rolledBackSavepointDdlLeavesNoGhostAfterRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE base (id int)");
            exec(c, "INSERT INTO base VALUES (1)");
            exec(c, "BEGIN");
            exec(c, "SAVEPOINT s");
            exec(c, "CREATE TABLE ghost (id int)");
            exec(c, "CREATE INDEX ghost_idx ON ghost (id)");
            exec(c, "CREATE VIEW ghost_view AS SELECT id FROM ghost");
            exec(c, "CREATE SEQUENCE ghost_seq");
            exec(c, "ROLLBACK TO SAVEPOINT s");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM base"));
            assertEquals("t", scalar(c, "SELECT to_regclass('ghost') IS NULL"), "table ghost resurrected");
            assertEquals("t", scalar(c, "SELECT to_regclass('ghost_idx') IS NULL"), "index ghost_idx resurrected");
            assertEquals("t", scalar(c, "SELECT to_regclass('ghost_view') IS NULL"), "view ghost_view resurrected");
            assertEquals("t", scalar(c, "SELECT to_regclass('ghost_seq') IS NULL"), "sequence ghost_seq resurrected");
        }
        b.close();
    }

    @Test
    void rolledBackSavepointDdlRecreatedKeepsLatestShape(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "BEGIN");
            exec(c, "SAVEPOINT s");
            exec(c, "CREATE TABLE g (id int)");
            exec(c, "ROLLBACK TO SAVEPOINT s");
            exec(c, "CREATE TABLE g (id int, label text)");
            exec(c, "INSERT INTO g VALUES (1, 'new-shape')");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|new-shape"), rows(c, "SELECT id, label FROM g"));
        }
        b.close();
    }

    @Test
    void nestedSavepointsTrimOnlyTheRolledBackWork(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE root (id int)");
            exec(c, "BEGIN");
            exec(c, "SAVEPOINT outer_sp");
            exec(c, "CREATE TABLE g_one (id int)");
            exec(c, "SAVEPOINT inner_sp");
            exec(c, "CREATE TABLE g_two (id int)");
            exec(c, "RELEASE SAVEPOINT inner_sp");
            exec(c, "ROLLBACK TO SAVEPOINT outer_sp");
            exec(c, "CREATE TABLE kept_after (id int)");
            exec(c, "INSERT INTO kept_after VALUES (1)");
            exec(c, "COMMIT");

            exec(c, "BEGIN");
            exec(c, "SAVEPOINT c");
            exec(c, "CREATE TABLE keep_before_inner (id int)");
            exec(c, "SAVEPOINT d");
            exec(c, "CREATE TABLE g_three (id int)");
            exec(c, "ROLLBACK TO SAVEPOINT d");
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM kept_after"));
            assertEquals("t", scalar(c, "SELECT to_regclass('g_one') IS NULL"), "g_one resurrected");
            assertEquals("t", scalar(c, "SELECT to_regclass('g_two') IS NULL"), "g_two resurrected");
            assertEquals("t", scalar(c, "SELECT to_regclass('g_three') IS NULL"), "g_three resurrected");
            assertEquals("f", scalar(c, "SELECT to_regclass('keep_before_inner') IS NULL"),
                    "kept DDL before inner savepoint was dropped");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // PL/pgSQL exception subtransactions
    // ------------------------------------------------------------------------------------------

    @Test
    void doBlockExceptionSubtransactionRollsBackDdlInLog(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "DO $$ BEGIN CREATE TABLE do_keep (id int); INSERT INTO do_keep VALUES (1); END $$");
            exec(c, "DO $$ BEGIN CREATE TABLE inner_ghost (id int); RAISE EXCEPTION 'boom';"
                    + " EXCEPTION WHEN others THEN NULL; END $$");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM do_keep"),
                    "DML inside a DO block must not be applied twice by replay");
            assertEquals("t", scalar(c, "SELECT to_regclass('inner_ghost') IS NULL"),
                    "DDL undone by a PL/pgSQL exception block resurrected after restart");
        }
        b.close();
    }

    @Test
    void procedureAndFunctionDdlSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE PROCEDURE mk_tbl() LANGUAGE plpgsql AS $$"
                    + " BEGIN CREATE TABLE made_in_proc (id int); INSERT INTO made_in_proc VALUES (1); END $$");
            exec(c, "CALL mk_tbl()");
            exec(c, "CREATE FUNCTION mk_tbl2() RETURNS void LANGUAGE plpgsql AS $$"
                    + " BEGIN CREATE TABLE made_in_func (id int); END $$");
            exec(c, "SELECT mk_tbl2()");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM made_in_proc"),
                    "table created by a procedure lost on restart");
            assertEquals(List.of(), rows(c, "SELECT id FROM made_in_func"),
                    "table created by a function lost on restart");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Non-transactional counters across rollback
    // ------------------------------------------------------------------------------------------

    @Test
    void rollbackDoesNotRewindSequenceAcrossCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int)");
            exec(c, "CREATE SEQUENCE sq");
            assertEquals("1", scalar(c, "SELECT nextval('sq')"));
            exec(c, "BEGIN");
            assertEquals("2", scalar(c, "SELECT nextval('sq')"));
            exec(c, "INSERT INTO t VALUES (1)");
            exec(c, "ROLLBACK");
            exec(c, "BEGIN");
            assertEquals("3", scalar(c, "SELECT nextval('sq')"));
            exec(c, "ROLLBACK");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            // 1, 2 and 3 were handed out; none may come back after the crash.
            assertEquals("4", scalar(c, "SELECT nextval('sq')"));
            assertTrue(rows(c, "SELECT id FROM t").isEmpty(), "rolled-back row persisted");
        }
        b.close();
    }

    @Test
    void rollbackPreparedDoesNotRewindSequenceAcrossCrash(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(5).build().start();
        try (Connection c = connect(a)) {
            exec(c, "CREATE SEQUENCE psq");
            assertEquals("1", scalar(c, "SELECT nextval('psq')"));
            exec(c, "BEGIN");
            assertEquals("2", scalar(c, "SELECT nextval('psq')"));
            exec(c, "PREPARE TRANSACTION 'g1'");
            exec(c, "ROLLBACK PREPARED 'g1'");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("3", scalar(c, "SELECT nextval('psq')"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // COPY inside a transaction
    // ------------------------------------------------------------------------------------------

    @Test
    void copyInsideRolledBackTransactionLeavesNoRows(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE cp (id int, v text)");
            CopyManager cm = c.unwrap(PGConnection.class).getCopyAPI();
            cm.copyIn("COPY cp FROM STDIN", new StringReader("1\ta\n2\tb\n"));
            exec(c, "BEGIN");
            cm.copyIn("COPY cp FROM STDIN", new StringReader("3\tc\n4\td\n"));
            exec(c, "ROLLBACK");
            exec(c, "BEGIN");
            cm.copyIn("COPY cp FROM STDIN", new StringReader("5\te\n"));
            exec(c, "COMMIT");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "2|b", "5|e"), rows(c, "SELECT id, v FROM cp ORDER BY id"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Physical damage
    // ------------------------------------------------------------------------------------------

    /** Start/end offsets of every WAL frame in the given file image. */
    private static List<int[]> parseFrames(byte[] wal) {
        List<int[]> out = new ArrayList<>();
        ByteBuffer b = ByteBuffer.wrap(wal);
        int off = 0;
        while (off + 24 <= wal.length) {
            int magic = b.getInt(off);
            int version = b.getInt(off + 4);
            int type = b.getInt(off + 8);
            int len = b.getInt(off + 20);
            if (magic != 0x50474C47 || version != 3 || (type != 1 && type != 2) || len < 0
                    || (long) off + 24 + len + 4 > wal.length) {
                break;
            }
            int end = off + 24 + len + 4;
            out.add(new int[] {off, end});
            off = end;
        }
        return out;
    }

    private static void copyDir(Path src, Path dst) throws Exception {
        Files.createDirectories(dst);
        try (var stream = Files.list(src)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (Files.isRegularFile(p)) {
                    Files.copy(p, dst.resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    @Test
    void walTruncatedAtEveryByteOfFinalFrameRecoversCleanly(@TempDir Path dir, @TempDir Path work)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE w (id int, v text)");
            exec(c, "INSERT INTO w VALUES (1, 'one')");
            exec(c, "INSERT INTO w VALUES (2, 'two')");
            exec(c, "INSERT INTO w VALUES (3, 'three')");
        }
        a.abandon();

        byte[] wal = Files.readAllBytes(dir.resolve("pgcache.wal"));
        List<int[]> frames = parseFrames(wal);
        assertEquals(4, frames.size(), "expected one frame per autocommit statement");
        int lastStart = frames.get(3)[0];
        int totalBytes = wal.length;
        assertTrue(totalBytes - lastStart > 24, "last frame should have a payload to tear");

        for (int cut = lastStart; cut <= totalBytes; cut++) {
            Path snap = work.resolve("cut-" + cut);
            copyDir(dir, snap);
            if (cut < totalBytes) {
                Files.write(snap.resolve("pgcache.wal"), Arrays.copyOf(wal, cut));
            }
            Memgres b;
            try {
                b = open(snap);
            } catch (Throwable t) {
                fail("recovery failed for WAL truncated at byte " + cut + " of " + totalBytes, t);
                return;
            }
            try (Connection c = connect(b)) {
                List<String> expected = cut == totalBytes
                        ? List.of("1|one", "2|two", "3|three")
                        : List.of("1|one", "2|two");
                assertEquals(expected, rows(c, "SELECT id, v FROM w ORDER BY id"),
                        "wrong rows for WAL truncated at byte " + cut);
            }
            b.abandon();
        }
    }

    @Test
    void recoveredTornWalAcceptsNewCommits(@TempDir Path dir, @TempDir Path work) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE w (id int, v text)");
            exec(c, "INSERT INTO w VALUES (1, 'one')");
            exec(c, "INSERT INTO w VALUES (2, 'two')");
        }
        a.abandon();
        byte[] wal = Files.readAllBytes(dir.resolve("pgcache.wal"));
        int lastStart = parseFrames(wal).get(2)[0];
        int torn = lastStart + 30; // middle of the final frame

        Path snap = work.resolve("torn");
        copyDir(dir, snap);
        Files.write(snap.resolve("pgcache.wal"), Arrays.copyOf(wal, torn));

        Memgres b = open(snap);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM w ORDER BY id"));
            exec(c, "INSERT INTO w VALUES (4, 'four')");
        }
        b.abandon();

        Memgres c2 = open(snap);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|one", "4|four"), rows(c, "SELECT id, v FROM w ORDER BY id"));
        }
        c2.close();
    }

    @Test
    void bitFlipInFinalFrameDropsThatFrameAndKeepsAppending(@TempDir Path dir, @TempDir Path work)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE w (id int, v text)");
            exec(c, "INSERT INTO w VALUES (1, 'one')");
            exec(c, "INSERT INTO w VALUES (2, 'two')");
        }
        a.abandon();
        byte[] wal = Files.readAllBytes(dir.resolve("pgcache.wal"));
        int lastStart = parseFrames(wal).get(2)[0];
        int flipAt = lastStart + 30; // inside the payload of the final frame
        byte[] damaged = wal.clone();
        damaged[flipAt] ^= 0x5A;

        Path snap = work.resolve("flipped");
        copyDir(dir, snap);
        Files.write(snap.resolve("pgcache.wal"), damaged);

        Memgres b = open(snap);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM w ORDER BY id"),
                    "damaged frame should be dropped");
            exec(c, "INSERT INTO w VALUES (3, 'three')");
        }
        b.abandon();

        Memgres c2 = open(snap);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|one", "3|three"), rows(c, "SELECT id, v FROM w ORDER BY id"),
                    "new commits after a damaged tail must survive");
        }
        c2.close();
    }

    @Test
    void damagedCheckpointRecoversFromWalWhenNoPreviousCheckpointExists(@TempDir Path dir, @TempDir Path work)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE cp (id int)");
            exec(c, "INSERT INTO cp VALUES (7)");
        }
        a.close(); // writes pgcache.ckpt; no previous generation yet, WAL still starts at LSN 1
        Path ckpt = dir.resolve("pgcache.ckpt");
        assertTrue(Files.size(ckpt) > 30, "checkpoint should exist after clean close");
        assertFalse(Files.exists(dir.resolve("pgcache.ckpt.prev")), "first checkpoint has no predecessor");
        byte[] bytes = Files.readAllBytes(ckpt);

        // Truncated checkpoint: rebuilt from the complete WAL behind it.
        Path truncated = work.resolve("ckpt-truncated");
        copyDir(dir, truncated);
        Files.write(truncated.resolve("pgcache.ckpt"), Arrays.copyOf(bytes, bytes.length / 2));
        Memgres t = open(truncated);
        try (Connection c = connect(t)) {
            assertEquals(List.of("7"), rows(c, "SELECT id FROM cp"));
        }
        t.close();

        // Single bit flipped in the payload.
        Path flipped = work.resolve("ckpt-flipped");
        copyDir(dir, flipped);
        byte[] bad = bytes.clone();
        bad[30] ^= 0x01;
        Files.write(flipped.resolve("pgcache.ckpt"), bad);
        Memgres f = open(flipped);
        try (Connection c = connect(f)) {
            assertEquals(List.of("7"), rows(c, "SELECT id FROM cp"));
        }
        f.close();
    }

    @Test
    void damagedCurrentCheckpointFallsBackToPreviousPlusWal(@TempDir Path dir, @TempDir Path work)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE cp (id int)");
            exec(c, "INSERT INTO cp VALUES (7)");
        }
        a.close(); // generation 1
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO cp VALUES (8)");
        }
        b.close(); // generation 2: pgcache.ckpt.prev = generation 1, WAL trimmed to frames after it
        assertTrue(Files.exists(dir.resolve("pgcache.ckpt.prev")), "second checkpoint keeps the previous one");

        Path broken = work.resolve("cur-broken");
        copyDir(dir, broken);
        Path ckpt = broken.resolve("pgcache.ckpt");
        byte[] bad = Files.readAllBytes(ckpt);
        bad[30] ^= 0x01;
        Files.write(ckpt, bad);

        Memgres c = open(broken);
        try (Connection conn = connect(c)) {
            assertEquals(List.of("7", "8"), rows(conn, "SELECT id FROM cp ORDER BY id"),
                    "previous checkpoint + retained WAL must rebuild both commits");
        }
        c.close();
    }

    @Test
    void damagedCheckpointWithDamagedFallbackFailsLoudlyAndReleasesTheLock(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE cp (id int)");
            exec(c, "INSERT INTO cp VALUES (7)");
        }
        a.close();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO cp VALUES (8)");
        }
        b.close();
        Path ckpt = dir.resolve("pgcache.ckpt");
        Path prev = dir.resolve("pgcache.ckpt.prev");
        assertTrue(Files.exists(prev), "second checkpoint keeps the previous one");
        byte[] goodCkpt = Files.readAllBytes(ckpt);
        byte[] goodPrev = Files.readAllBytes(prev);
        byte[] badCkpt = goodCkpt.clone();
        badCkpt[30] ^= 0x01;
        Files.write(ckpt, badCkpt);
        byte[] badPrev = goodPrev.clone();
        badPrev[30] ^= 0x01;
        Files.write(prev, badPrev);

        assertThrows(RuntimeException.class, () -> open(dir),
                "with both checkpoints unusable and the WAL no longer complete, startup must fail");

        // Repairing the files afterwards must let the same directory open: a failed recovery
        // has to release the directory lock it took.
        Files.write(ckpt, goodCkpt);
        Files.write(prev, goodPrev);
        Memgres fixed = open(dir);
        try (Connection c = connect(fixed)) {
            assertEquals(List.of("7", "8"), rows(c, "SELECT id FROM cp ORDER BY id"));
        }
        fixed.close();
    }

    // ------------------------------------------------------------------------------------------
    // Real SIGKILL under concurrent TCP load with checkpoints firing
    // ------------------------------------------------------------------------------------------

    @Test
    void realSigkillUnderConcurrentCommitsLosesNoAcknowledgedRow(@TempDir Path dir) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path");
        if (classpath == null || classpath.isEmpty()) classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath,
                PersistenceConcurrentKillMain.class.getName(), dir.toString(), "24576");
        pb.redirectErrorStream(true);
        Process proc = pb.start();

        String url;
        String user;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            url = null;
            user = null;
            StringBuilder prelude = new StringBuilder();
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("URL ")) {
                    url = line.substring(4).trim();
                } else if (line.startsWith("USER ")) {
                    user = line.substring(5).trim();
                } else {
                    prelude.append(line).append('\n');
                }
                if (url != null && user != null) break;
            }
            if (url == null || user == null) {
                fail("child did not start: " + prelude);
            }
        }

        final String jdbcUrl = url;
        final String jdbcUser = user;
        final String pad = "x".repeat(120);
        final int workers = 4;
        final int perWorker = 60;
        final List<Integer> ackedIds = Collections.synchronizedList(new ArrayList<>());
        final AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(workers);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        for (int w = 0; w < workers; w++) {
            final int worker = w;
            pool.submit(() -> {
                try (Connection c = DriverManager.getConnection(jdbcUrl, jdbcUser, "");
                     Statement s = c.createStatement()) {
                    started.countDown();
                    for (int i = 0; i < perWorker && !stop.get(); i++) {
                        int id = worker * 1000 + i;
                        String value = "w" + worker + "-" + i + "-" + pad;
                        s.execute("INSERT INTO k VALUES (" + id + ", '" + value + "')");
                        ackedIds.add(id); // row is durable: the server answered before this
                    }
                } catch (Exception ignored) {
                    // connection died with the server, or the test stopped the worker
                }
            });
        }
        assertTrue(started.await(20, TimeUnit.SECONDS), "workers could not connect to child");

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (ackedIds.size() < 30 && System.nanoTime() < deadline && proc.isAlive()) {
            Thread.sleep(5);
        }
        int ackedAtKill = ackedIds.size();
        assertTrue(ackedAtKill >= 30, "only " + ackedAtKill + " rows acknowledged before timeout");
        assertTrue(proc.isAlive(), "child exited before the kill; output unavailable");

        // SIGKILL on macOS/Linux: destroyForcibly() sends SIGKILL.
        proc.destroyForcibly();
        assertTrue(proc.waitFor(10, TimeUnit.SECONDS), "child did not die");
        stop.set(true);
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);

        List<Integer> acked = new ArrayList<>(ackedIds);
        assertTrue(acked.size() >= ackedAtKill);

        Memgres b = open(dir);
        Map<Integer, String> actual = readK(b);
        try {
            assertTrue(actual.containsKey(-1), "seed row lost");
            assertEquals("seed", actual.get(-1));
            for (int id : acked) {
                String expected = expectedValue(id, pad);
                assertEquals(expected, actual.get(id), "acknowledged row lost: id=" + id);
            }
            // Any extra row came from a commit whose client never saw the answer; it must still
            // be a complete, well-formed row and never a torn write.
            for (Map.Entry<Integer, String> e : actual.entrySet()) {
                int id = e.getKey();
                if (id == -1) continue;
                assertTrue(id >= 0 && id < workers * 1000, "unexpected id " + id);
                assertEquals(expectedValue(id, pad), e.getValue(), "malformed row id=" + id);
            }
            assertTrue(actual.size() >= acked.size() + 1);
        } finally {
            b.close(); // checkpoints what was recovered
        }

        // Restart once more: the recovered + newly checkpointed state must be stable.
        Memgres c2 = open(dir);
        try {
            assertEquals(new TreeSet<>(actual.keySet()), new TreeSet<>(readK(c2).keySet()));
        } finally {
            c2.close();
        }
    }

    private static Map<Integer, String> readK(Memgres db) throws Exception {
        Map<Integer, String> out = new LinkedHashMap<>();
        try (Connection c = connect(db);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, v FROM k ORDER BY id")) {
            while (rs.next()) out.put(rs.getInt(1), rs.getString(2));
        }
        return out;
    }

    private static String expectedValue(int id, String pad) {
        int worker = id / 1000;
        int i = id % 1000;
        return "w" + worker + "-" + i + "-" + pad;
    }
}
