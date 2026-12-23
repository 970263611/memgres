package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Coverage for the previously open durability gaps: databases created at runtime, row-level WAL
 * deltas instead of whole-table images, DDL history compaction, recovery past a corrupted middle
 * WAL frame, read-only behaviour after a failed disk write, sequence values consumed by a
 * transaction that was killed before ending, and prepared transactions surviving a crash.
 */
class PersistenceRemainingIssuesTest {

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static Connection connectDb(Memgres m, String db) throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + m.getPort() + "/" + db;
        return DriverManager.getConnection(url, m.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
    }

    private static Memgres openWithPrepared(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).build().start();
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

    /** Parse valid frames from a WAL byte array: each entry {start, end, lsn, type}. */
    private static List<long[]> parseFrames(byte[] wal) {
        List<long[]> frames = new ArrayList<>();
        int off = 0;
        while (off + 24 <= wal.length) {
            int magic = readInt(wal, off);
            int version = readInt(wal, off + 4);
            int type = readInt(wal, off + 8);
            long lsn = readLong(wal, off + 12);
            int len = readInt(wal, off + 20);
            if (magic != 0x50474C47 || version != 3 || (type != 1 && type != 2)
                    || len < 0 || off + 24 + len + 4 > wal.length) break;
            int end = off + 24 + len + 4;
            frames.add(new long[]{off, end, lsn, type});
            off = end;
        }
        return frames;
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        return ((long) readInt(b, off) << 32) | (readInt(b, off + 4) & 0xFFFFFFFFL);
    }

    // ------------------------------------------------------------------------------------------
    // 1. Databases created at runtime
    // ------------------------------------------------------------------------------------------

    @Test
    void runtimeCreatedDatabaseRowsSurviveCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection d = connect(a)) {
            exec(d, "CREATE DATABASE other");
        }
        try (Connection o = connectDb(a, "other")) {
            exec(o, "CREATE TABLE notes (id int PRIMARY KEY, body text)");
            exec(o, "INSERT INTO notes VALUES (1, 'in other')");
            exec(o, "INSERT INTO notes VALUES (2, 'still other')");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection o = connectDb(b, "other")) {
            assertEquals(List.of("1|in other", "2|still other"),
                    rows(o, "SELECT id, body FROM notes ORDER BY id"),
                    "a database created at runtime must come back with its data");
        }
        b.close();
    }

    @Test
    void droppedAndRenamedRuntimeDatabasesSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection d = connect(a)) {
            exec(d, "CREATE DATABASE kept");
            exec(d, "CREATE DATABASE gone");
            exec(d, "ALTER DATABASE kept RENAME TO renamed");
        }
        try (Connection c = connectDb(a, "renamed")) {
            exec(c, "CREATE TABLE k (id int)");
            exec(c, "INSERT INTO k VALUES (9)");
        }
        try (Connection c = connectDb(a, "gone")) {
            exec(c, "CREATE TABLE g (id int)");
        }
        try (Connection d = connect(a)) {
            exec(d, "DROP DATABASE gone");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connectDb(b, "renamed")) {
            assertEquals(List.of("9"), rows(c, "SELECT id FROM k"),
                    "rename must carry the database's storage along");
        }
        // "gone" was dropped: connecting re-creates an empty database, so its table is absent.
        try (Connection c = connectDb(b, "gone")) {
            SQLException e = assertThrows(SQLException.class,
                    () -> rows(c, "SELECT id FROM g"));
            assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // 2. Row-level deltas instead of whole-table images
    // ------------------------------------------------------------------------------------------

    @Test
    void singleRowUpdateAndDeleteWriteSmallDeltas(@TempDir Path dir) throws Exception {
        String pad = "x".repeat(80);
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE big (id int PRIMARY KEY, v text)");
            exec(c, "BEGIN");
            for (int i = 0; i < 400; i++) {
                exec(c, "INSERT INTO big VALUES (" + i + ", '" + pad + i + "')");
            }
            exec(c, "COMMIT");
            exec(c, "DELETE FROM big WHERE id = 399");
        }
        a.close(); // checkpoint 1: the 400-row baseline
        Memgres b = open(dir);
        b.close(); // checkpoint 2: baseline becomes the fallback and the WAL is trimmed
        assertEquals(0L, Files.size(dir.resolve("pgcache.wal")), "baseline frames trimmed after 2 checkpoints");

        Memgres c0 = open(dir);
        try (Connection c = connect(c0)) {
            exec(c, "UPDATE big SET v = 'changed' WHERE id = 42");
            exec(c, "DELETE FROM big WHERE id = 7");
        }
        c0.abandon();

        byte[] wal = Files.readAllBytes(dir.resolve("pgcache.wal"));
        List<long[]> frames = parseFrames(wal);
        assertTrue(frames.size() >= 2, "expected a frame per autocommit statement, got " + frames.size());
        for (int i = 0; i < frames.size(); i++) {
            long size = frames.get(i)[1] - frames.get(i)[0];
            assertTrue(size < 2048, "frame " + i + " should be a row delta, not a 400-row image: "
                    + size + " bytes");
        }

        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals("changed", scalar(c, "SELECT v FROM big WHERE id = 42"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM big WHERE id = 7"));
            assertEquals("398", scalar(c, "SELECT count(*) FROM big"));
            assertEquals("x".repeat(80) + "398", scalar(c, "SELECT v FROM big WHERE id = 398"));
        }
        c2.close();
    }

    // ------------------------------------------------------------------------------------------
    // 3. DDL history compaction
    // ------------------------------------------------------------------------------------------

    @Test
    void deadObjectDdlIsCompactedOutOfTheCheckpoint(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE live_table (id int, v text)");
            exec(c, "INSERT INTO live_table VALUES (1, 'kept')");
            for (int i = 0; i < 40; i++) {
                exec(c, "CREATE TABLE scratch_" + i + " (id int, payload text)");
                exec(c, "INSERT INTO scratch_" + i + " VALUES (" + i + ", 'x')");
                exec(c, "DROP TABLE scratch_" + i);
            }
        }
        a.close();
        byte[] ckpt = Files.readAllBytes(dir.resolve("pgcache.ckpt"));
        String text = new String(ckpt, StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("live_table"), "live object DDL must remain in the checkpoint");
        assertFalse(text.contains("scratch_0"), "dropped table DDL should be compacted out");
        assertFalse(text.contains("scratch_39"), "dropped table DDL should be compacted out");

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|kept"), rows(c, "SELECT id, v FROM live_table"));
            SQLException e = assertThrows(SQLException.class, () -> rows(c, "SELECT * FROM scratch_0"));
            assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
            exec(c, "INSERT INTO live_table VALUES (2, 'after')");
        }
        b.close();
    }

    @Test
    void compactionKeepsObjectsReferencedByLiveSchema(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE base (id int)");
            exec(c, "INSERT INTO base VALUES (1)");
            exec(c, "CREATE VIEW keep_view AS SELECT id FROM base");
            exec(c, "CREATE TABLE temp_child (id int)");
            exec(c, "DROP TABLE temp_child");
        }
        a.close();
        byte[] ckpt = Files.readAllBytes(dir.resolve("pgcache.ckpt"));
        String text = new String(ckpt, StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("base"), "referenced table kept");
        assertTrue(text.contains("keep_view"), "view kept");
        assertFalse(text.contains("temp_child"), "unreferenced dropped table compacted");

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM keep_view"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // 4. Corruption in the middle of the WAL
    // ------------------------------------------------------------------------------------------

    @Test
    void corruptMiddleFrameLosesOnlyThatCommit(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY)");
            exec(c, "INSERT INTO t VALUES (1)");
            exec(c, "INSERT INTO t VALUES (2)");
            exec(c, "INSERT INTO t VALUES (3)");
            exec(c, "INSERT INTO t VALUES (4)");
        }
        a.abandon();

        Path wal = dir.resolve("pgcache.wal");
        byte[] bytes = Files.readAllBytes(wal);
        List<long[]> frames = parseFrames(bytes);
        assertEquals(5, frames.size(), "create + four inserts");
        int frame2Start = (int) frames.get(2)[0];
        int frame2End = (int) frames.get(2)[1];
        // Flip a byte in the middle of the payload of the frame holding INSERT 2.
        bytes[(frame2Start + frame2End) / 2] ^= 0x5A;
        Files.write(wal, bytes);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1", "3", "4"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "only the damaged commit may be lost; commits behind it must survive");
            exec(c, "INSERT INTO t VALUES (5)");
        }
        b.abandon();

        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1", "3", "4", "5"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "appends after a resynchronised recovery must persist");
        }
        c2.close();
    }

    // ------------------------------------------------------------------------------------------
    // 5. Disk write failure -> read-only, no silent divergence
    // ------------------------------------------------------------------------------------------

    @Test
    void failedWalWriteSwitchesDatabaseToReadOnly(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int)");
            exec(c, "INSERT INTO t VALUES (1)");
        }
        assertFalse(a.getPersistence().isFailed());
        a.getPersistence().injectWriteFailureForTesting(new IOException("simulated disk full"));

        try (Connection c = connect(a)) {
            SQLException e = assertThrows(SQLException.class,
                    () -> exec(c, "INSERT INTO t VALUES (2)"));
            assertEquals("58030", e.getSQLState(), e.getMessage());
            assertTrue(a.getPersistence().isFailed(), "a failed WAL write must mark persistence failed");

            // The failed statement had already been applied in memory before its WAL write failed;
            // reads still work and show that, while further writes are refused before they can
            // widen the divergence.
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM t"));
            SQLException again = assertThrows(SQLException.class,
                    () -> exec(c, "UPDATE t SET id = 10"));
            assertEquals("58030", again.getSQLState(), again.getMessage());
        }
        a.close(); // closing a failed instance must not overwrite good disk state

        // Only the commit acknowledged before the failure is durable.
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM t"),
                    "acknowledged commit survives; the failed write leaves no half state");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // 6. nextval consumed by an unfinished transaction
    // ------------------------------------------------------------------------------------------

    @Test
    void nextvalInKilledUnfinishedTransactionIsNotReissued(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SEQUENCE s");
            assertEquals("1", scalar(c, "SELECT nextval('s')"));
            exec(c, "BEGIN");
            assertEquals("2", scalar(c, "SELECT nextval('s')"));
            // killed mid-transaction: no commit, no rollback, no explicit flush
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("3", scalar(c, "SELECT nextval('s')"),
                    "a value consumed by a transaction that never finished must not be handed out again");
        }
        b.abandon();

        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals("4", scalar(c, "SELECT nextval('s')"));
        }
        c2.close();
    }

    @Test
    void serialInsertInKilledUnfinishedTransactionLeavesGapNotDuplicate(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id serial PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t (v) VALUES ('ok')");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO t (v) VALUES ('uncommitted')");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO t (v) VALUES ('second')");
            assertEquals(List.of("1|ok", "3|second"), rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "the rolled-away insert's id 2 must not be reused");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // 7. Prepared transactions across a crash
    // ------------------------------------------------------------------------------------------

    @Test
    void preparedTransactionSurvivesCrashAndCanBeCommitted(@TempDir Path dir) throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE p (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO p VALUES (1, 'one')");
            exec(c, "BEGIN");
            exec(c, "UPDATE p SET v = 'prepared' WHERE id = 1");
            exec(c, "INSERT INTO p VALUES (2, 'two')");
            exec(c, "PREPARE TRANSACTION 'g_commit'");
        }
        a.abandon();

        Memgres b = openWithPrepared(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("g_commit"), rows(c, "SELECT gid FROM pg_prepared_xacts"),
                    "a prepared transaction must survive a crash");
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM p ORDER BY id"),
                    "a prepared transaction's changes stay invisible until COMMIT PREPARED");
            // A commit landing after recovery must not be clobbered when the prepared image applies.
            exec(c, "INSERT INTO p VALUES (3, 'later')");
            exec(c, "COMMIT PREPARED 'g_commit'");
            assertEquals(List.of("1|prepared", "2|two", "3|later"),
                    rows(c, "SELECT id, v FROM p ORDER BY id"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        b.abandon();

        Memgres c2 = openWithPrepared(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|prepared", "2|two", "3|later"),
                    rows(c, "SELECT id, v FROM p ORDER BY id"),
                    "the recovered COMMIT PREPARED must itself be durable");
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedTransactionSurvivesCrashAndCanBeRolledBack(@TempDir Path dir) throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE p (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO p VALUES (1, 'one')");
            exec(c, "BEGIN");
            exec(c, "DELETE FROM p WHERE id = 1");
            exec(c, "INSERT INTO p VALUES (2, 'two')");
            exec(c, "PREPARE TRANSACTION 'g_rollback'");
        }
        a.abandon();

        Memgres b = openWithPrepared(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("g_rollback"), rows(c, "SELECT gid FROM pg_prepared_xacts"));
            exec(c, "ROLLBACK PREPARED 'g_rollback'");
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM p ORDER BY id"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        b.abandon();

        Memgres c2 = openWithPrepared(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM p ORDER BY id"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedTransactionWithDdlSurvivesCrash(@TempDir Path dir) throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "BEGIN");
            exec(c, "CREATE TABLE pddl (id int, v text)");
            exec(c, "INSERT INTO pddl VALUES (1, 'from-prepared')");
            exec(c, "PREPARE TRANSACTION 'g_ddl'");
        }
        a.abandon();

        Memgres b = openWithPrepared(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("g_ddl"), rows(c, "SELECT gid FROM pg_prepared_xacts"));
            SQLException missing = assertThrows(SQLException.class, () -> rows(c, "SELECT * FROM pddl"));
            assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());
            exec(c, "COMMIT PREPARED 'g_ddl'");
            assertEquals(List.of("1|from-prepared"), rows(c, "SELECT id, v FROM pddl"));
        }
        b.abandon();

        Memgres c2 = openWithPrepared(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|from-prepared"), rows(c, "SELECT id, v FROM pddl"));
            assertEquals(List.of(), rows(c, "SELECT gid FROM pg_prepared_xacts"));
        }
        c2.close();
    }

    @Test
    void preparedTransactionConsumedSequenceIsNotReissued(@TempDir Path dir) throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SEQUENCE ps");
            exec(c, "BEGIN");
            assertEquals("1", scalar(c, "SELECT nextval('ps')"));
            exec(c, "PREPARE TRANSACTION 'g_seq'");
        }
        a.abandon();

        Memgres b = openWithPrepared(dir);
        try (Connection c = connect(b)) {
            assertEquals("2", scalar(c, "SELECT nextval('ps')"),
                    "a value prepared before the crash must not be handed out twice");
            exec(c, "ROLLBACK PREPARED 'g_seq'");
        }
        b.close();
    }
}
