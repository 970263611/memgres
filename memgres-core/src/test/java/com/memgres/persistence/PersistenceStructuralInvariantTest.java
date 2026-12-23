package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Structural audit of the bytes on disk, independent of what SQL queries return. Functional tests
 * can pass while the log's LSN sequence, checksum coverage, checkpoint rotation or WAL trimming
 * quietly drift. This suite parses every frame and every checkpoint file directly and asserts the
 * format invariants that recovery relies on:
 *
 * <ul>
 *   <li>magic, version, type, length and CRC32 over header + payload on every frame and checkpoint;</li>
 *   <li>strictly consecutive LSNs, +1 per frame, with no gaps or duplicates;</li>
 *   <li>checkpoint LSN equals the last WAL frame, and WAL starts at {@code prev.lsn + 1}
 *       (or at 1 when there is no previous checkpoint);</li>
 *   <li>no temporary files left behind after a clean close;</li>
 *   <li>the same invariants hold in every per-database directory, not just the root.</li>
 * </ul>
 */
class PersistenceStructuralInvariantTest {

    private static final String WAL = "pgcache.wal";
    private static final String CKPT = "pgcache.ckpt";
    private static final String PREV = "pgcache.ckpt.prev";
    private static final String WAL_TMP = "pgcache.wal.tmp";
    private static final String CKPT_TMP = "pgcache.ckpt.tmp";
    private static final String LOCK = "pgcache.lock";
    private static final int MAGIC_WAL = 0x50474C47;
    private static final int MAGIC_CKPT = 0x50434B50;
    private static final int VERSION = 3;
    private static final int FRAME_HEADER = 24;
    private static final int CKPT_HEADER = 20;

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static Connection connectDb(Memgres m, String db) throws Exception {
        return DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + m.getPort() + "/" + db, m.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
    }

    private static Memgres openWithTinyCheckpoints(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .walCheckpointBytes(1024).build().start();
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

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        return ((long) readInt(b, off) << 32) | (readInt(b, off + 4) & 0xFFFFFFFFL);
    }

    private static int crc(byte[] b, int off, int len) {
        CRC32 c = new CRC32();
        c.update(b, off, len);
        return (int) c.getValue();
    }

    private static final class Audit {
        long ckptLsn = -1;
        long prevLsn = -1;
        long firstFrameLsn = -1;
        long lastFrameLsn = -1;
        int frames = 0;
        int preparedFrames = 0;
        byte[] ckptPayload = new byte[0];
    }

    private static long checkCkpt(Path file) throws Exception {
        if (!Files.exists(file)) return -1;
        byte[] all = Files.readAllBytes(file);
        assertTrue(all.length >= CKPT_HEADER + 4, "checkpoint too short: " + file);
        assertEquals(MAGIC_CKPT, readInt(all, 0), "checkpoint magic: " + file);
        assertEquals(VERSION, readInt(all, 4), "checkpoint version: " + file);
        long lsn = readLong(all, 8);
        int len = readInt(all, 16);
        assertTrue(lsn >= 1, "checkpoint LSN must be positive: " + file);
        assertEquals(all.length, CKPT_HEADER + len + 4, "checkpoint length: " + file);
        assertEquals(crc(all, 0, CKPT_HEADER + len), readInt(all, CKPT_HEADER + len),
                "checkpoint CRC must cover header + payload: " + file);
        return lsn;
    }

    /** Audit every structural invariant of one persistence directory and return its metadata. */
    private static Audit auditDirectory(Path dir) throws Exception {
        Audit a = new Audit();
        assertFalse(Files.exists(dir.resolve(WAL_TMP)), "no WAL temp file may remain: " + dir);
        assertFalse(Files.exists(dir.resolve(CKPT_TMP)), "no checkpoint temp file may remain: " + dir);
        assertTrue(Files.exists(dir.resolve(LOCK)), "lock file must exist: " + dir);
        assertTrue(Files.exists(dir.resolve(WAL)), "WAL file must exist: " + dir);

        a.ckptLsn = checkCkpt(dir.resolve(CKPT));
        a.prevLsn = checkCkpt(dir.resolve(PREV));
        if (a.ckptLsn > 0 && a.prevLsn > 0) {
            assertTrue(a.ckptLsn >= a.prevLsn, "current checkpoint must not precede prev: " + dir);
        }
        if (Files.exists(dir.resolve(CKPT))) {
            byte[] all = Files.readAllBytes(dir.resolve(CKPT));
            int len = readInt(all, 16);
            a.ckptPayload = Arrays.copyOfRange(all, CKPT_HEADER, CKPT_HEADER + len);
        }

        byte[] wal = Files.readAllBytes(dir.resolve(WAL));
        int off = 0;
        long expectedLsn = -1;
        while (off < wal.length) {
            assertTrue(off + FRAME_HEADER + 4 <= wal.length, "torn frame header at " + off + " in " + dir);
            assertEquals(MAGIC_WAL, readInt(wal, off), "frame magic at " + off + " in " + dir);
            assertEquals(VERSION, readInt(wal, off + 4), "frame version at " + off + " in " + dir);
            int type = readInt(wal, off + 8);
            assertTrue(type == 1 || type == 2, "frame type at " + off + " in " + dir);
            long lsn = readLong(wal, off + 12);
            int len = readInt(wal, off + 20);
            assertTrue(len >= 0 && off + FRAME_HEADER + len + 4 <= wal.length,
                    "frame length at " + off + " in " + dir);
            int end = off + FRAME_HEADER + len + 4;
            assertEquals(crc(wal, off, FRAME_HEADER + len), readInt(wal, off + FRAME_HEADER + len),
                    "frame CRC must cover header + payload at " + off + " in " + dir);
            if (expectedLsn < 0) expectedLsn = lsn;
            assertEquals(expectedLsn, lsn, "frame LSNs must be strictly consecutive in " + dir);
            expectedLsn++;
            if (type == 2) a.preparedFrames++;
            if (a.frames == 0) a.firstFrameLsn = lsn;
            a.lastFrameLsn = lsn;
            a.frames++;
            off = end;
        }
        assertEquals(wal.length, off, "WAL must parse cleanly to EOF in " + dir);
        // After a clean close, the checkpoint folds every frame that has been written, and the WAL
        // keeps exactly the frames after the previous generation's checkpoint.
        if (a.ckptLsn > 0 && a.frames > 0) {
            assertEquals(a.ckptLsn, a.lastFrameLsn,
                    "current checkpoint LSN must equal the last WAL frame in " + dir);
        }
        if (a.prevLsn > 0 && a.frames > 0) {
            assertEquals(a.prevLsn + 1, a.firstFrameLsn,
                    "WAL must start right after ckpt.prev in " + dir);
        } else if (a.frames > 0) {
            assertEquals(1L, a.firstFrameLsn,
                    "without a previous checkpoint the WAL must start at LSN 1 in " + dir);
        }
        return a;
    }

    // ------------------------------------------------------------------------------------------
    // 1. Mixed workload with repeated checkpoints
    // ------------------------------------------------------------------------------------------

    @Test
    void mixedWorkloadWithRepeatedCheckpointsPreservesEveryFormatInvariant(@TempDir Path dir)
            throws Exception {
        Memgres a = openWithTinyCheckpoints(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            exec(c, "CREATE SEQUENCE s");
            for (int i = 1; i <= 30; i++) {
                exec(c, "INSERT INTO t VALUES (" + i + ", 'row-" + i + "')");
                if (i % 3 == 0) exec(c, "UPDATE t SET v = 'upd-" + i + "' WHERE id = " + i);
                if (i % 7 == 0) exec(c, "DELETE FROM t WHERE id = " + (i - 1));
                exec(c, "SELECT nextval('s')");
            }
            assertEquals(List.of("26"), rows(c, "SELECT count(*) FROM t"),
                    "30 inserts minus 4 deletes expected");
        }
        a.close();

        Audit a1 = auditDirectory(dir);
        assertTrue(a1.frames > 0, "WAL must retain frames after the previous checkpoint");
        assertTrue(a1.ckptLsn > 0 && a1.prevLsn > 0, "both checkpoint generations must exist");

        // Reopen and clean-close without new writes: the WAL can now be fully trimmed.
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("upd-30", rows(c, "SELECT v FROM t WHERE id = 30").get(0));
        }
        b.close();
        Audit a2 = auditDirectory(dir);
        assertEquals(0, a2.frames, "a clean close with no new writes must leave an empty WAL");
        assertEquals(a1.ckptLsn, a2.ckptLsn, "a no-op close must not change the checkpoint LSN");
    }

    // ------------------------------------------------------------------------------------------
    // 2. Prepared transactions and their frames
    // ------------------------------------------------------------------------------------------

    @Test
    void preparedFramesAndResolutionFramesObeyTheSameInvariants(@TempDir Path dir)
            throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE p (id int PRIMARY KEY, v text)");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO p VALUES (1, 'held')");
            exec(c, "PREPARE TRANSACTION 'g_audit'");
        }
        a.abandon();

        Audit before = auditDirectory(dir);
        assertTrue(before.preparedFrames >= 1, "a PREPARE frame must be present on disk");
        assertEquals(1, before.frames - before.preparedFrames,
                "only the CREATE frame and the PREPARE frame are expected before resolution");

        Memgres b = openWithPrepared(dir);
        try (Connection c = connect(b)) {
            exec(c, "COMMIT PREPARED 'g_audit'");
            assertEquals(List.of("1|held"), rows(c, "SELECT id, v FROM p"));
        }
        b.close();
        Audit after = auditDirectory(dir);
        assertTrue(after.preparedFrames >= 1, "historical PREPARE frames stay in the trimmed WAL");
        assertTrue(after.ckptLsn > before.ckptLsn,
                "resolving the prepared transaction must advance the checkpoint LSN");
    }

    // ------------------------------------------------------------------------------------------
    // 3. One directory per database
    // ------------------------------------------------------------------------------------------

    @Test
    void everyDatabaseDirectoryObeysTheSameFormatInvariants(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE DATABASE one");
            exec(c, "CREATE DATABASE two");
            exec(c, "CREATE TABLE d (id int)");
            exec(c, "INSERT INTO d VALUES (1)");
        }
        try (Connection one = connectDb(a, "one"); Connection two = connectDb(a, "two")) {
            exec(one, "CREATE TABLE t (id int)");
            exec(one, "INSERT INTO t VALUES (10)");
            exec(two, "CREATE TABLE t (id int)");
            exec(two, "INSERT INTO t VALUES (20)");
        }
        a.close();

        auditDirectory(dir);
        List<Path> subdirs = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir.resolve("databases"))) {
            for (Path p : ds) if (Files.isDirectory(p)) subdirs.add(p);
        }
        assertEquals(2, subdirs.size(), "one subdirectory per non-default database");
        for (Path sub : subdirs) {
            Audit audited = auditDirectory(sub);
            assertTrue(audited.ckptLsn > 0, "every database must have its own checkpoint: " + sub);
        }
    }

    // ------------------------------------------------------------------------------------------
    // 4. Dead DDL is absent from the checkpoint payload on disk
    // ------------------------------------------------------------------------------------------

    @Test
    void checkpointPayloadOnDiskContainsNoDeadDdl(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE live_table (id int PRIMARY KEY)");
            exec(c, "INSERT INTO live_table VALUES (1)");
            for (int i = 0; i < 30; i++) {
                exec(c, "CREATE TABLE scratch_" + i + " (id int)");
                exec(c, "DROP TABLE scratch_" + i);
            }
        }
        a.close();

        Audit audited = auditDirectory(dir);
        String payloadText = new String(audited.ckptPayload, StandardCharsets.UTF_8);
        assertTrue(payloadText.contains("live_table"),
                "the surviving table's DDL must be in the checkpoint payload");
        assertFalse(payloadText.contains("scratch_0"),
                "dropped scratch tables must be compacted out of the checkpoint payload");
        assertFalse(payloadText.contains("scratch_29"),
                "no generation of dead DDL may remain in the checkpoint payload");
    }
}
