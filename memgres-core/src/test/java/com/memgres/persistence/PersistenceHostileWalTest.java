package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Adversarial WAL content that a simple bit-flip never produces: frames whose checksum is
 * perfectly valid but whose header or payload is hostile or nonsensical. This covers what a
 * duplicated sector, a rogue writer or a future format version could leave behind: duplicated
 * frames, frames from a newer format version or an unknown type, valid-checksum frames with
 * undecodable payloads, and mutation of a frame's semantic target while keeping the length and
 * checksum intact.
 *
 * <p>For all of these the contract is the same: recovery must not crash, must not lose valid
 * commits that surround the hostile frame, and must keep accepting new commits that survive the
 * next restart.</p>
 */
class PersistenceHostileWalTest {

    private static final int MAGIC_WAL = 0x50474C47;
    private static final int VERSION = 3;
    private static final int FRAME_HEADER = 24;

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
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
                    String v = rs.getString(i);
                    sb.append(v == null ? "<NULL>" : v);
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

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void writeLong(byte[] b, int off, long v) {
        writeInt(b, off, (int) (v >>> 32));
        writeInt(b, off + 4, (int) v);
    }

    /** One frame located in a WAL byte array. */
    private static final class Fr {
        int start, end, version, type;
        long lsn;
        byte[] payload;
    }

    private static List<Fr> parseWal(byte[] wal) {
        List<Fr> frames = new ArrayList<>();
        int off = 0;
        while (off + FRAME_HEADER <= wal.length) {
            int magic = readInt(wal, off);
            int version = readInt(wal, off + 4);
            int type = readInt(wal, off + 8);
            long lsn = readLong(wal, off + 12);
            int len = readInt(wal, off + 20);
            if (magic != MAGIC_WAL || version != VERSION || (type != 1 && type != 2)
                    || len < 0 || off + FRAME_HEADER + len + 4 > wal.length) break;
            Fr f = new Fr();
            f.start = off;
            f.end = off + FRAME_HEADER + len + 4;
            f.version = version;
            f.type = type;
            f.lsn = lsn;
            f.payload = Arrays.copyOfRange(wal, off + FRAME_HEADER, off + FRAME_HEADER + len);
            frames.add(f);
            off = f.end;
        }
        return frames;
    }

    private static byte[] buildFrame(int version, int type, long lsn, byte[] payload) {
        byte[] f = new byte[FRAME_HEADER + payload.length + 4];
        writeInt(f, 0, MAGIC_WAL);
        writeInt(f, 4, version);
        writeInt(f, 8, type);
        writeLong(f, 12, lsn);
        writeInt(f, 20, payload.length);
        System.arraycopy(payload, 0, f, FRAME_HEADER, payload.length);
        CRC32 crc = new CRC32();
        crc.update(f, 0, FRAME_HEADER + payload.length);
        writeInt(f, FRAME_HEADER + payload.length, (int) crc.getValue());
        return f;
    }

    private static void append(Path file, byte[] bytes) throws Exception {
        Files.write(file, bytes, StandardOpenOption.APPEND);
    }

    private static void replaceAll(byte[] data, byte[] from, byte[] to) {
        int hits = 0;
        outer:
        for (int i = 0; i + from.length <= data.length; i++) {
            for (int j = 0; j < from.length; j++) {
                if (data[i + j] != from[j]) continue outer;
            }
            System.arraycopy(to, 0, data, i, to.length);
            hits++;
            i += from.length - 1;
        }
        assertTrue(hits > 0, "test setup expected the marker bytes to occur in the payload");
    }

    // ------------------------------------------------------------------------------------------
    // 1. Duplicated frame bytes
    // ------------------------------------------------------------------------------------------

    @Test
    void duplicatedFrameBytesAreSkippedOnReplay(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'a')");
            exec(c, "INSERT INTO t VALUES (2, 'b')");
            exec(c, "INSERT INTO t VALUES (3, 'c')");
        }
        a.abandon();

        Path wal = dir.resolve("pgcache.wal");
        byte[] raw = Files.readAllBytes(wal);
        List<Fr> frames = parseWal(raw);
        assertTrue(frames.size() >= 4, "expected one frame per statement, got " + frames.size());
        // Append an exact byte copy of the second insert frame at the end of the WAL.
        byte[] copy = Arrays.copyOfRange(raw, frames.get(2).start, frames.get(2).end);
        append(wal, copy);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "2|b", "3|c"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "a duplicated frame with an old LSN must be skipped, not applied twice");
            exec(c, "INSERT INTO t VALUES (4, 'd')");
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|a", "2|b", "3|c", "4|d"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "commits appended after a duplicated frame must survive a crash");
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 2. Unknown frame type / future format version
    // ------------------------------------------------------------------------------------------

    @Test
    void frameFromFutureVersionIsSkippedWithResync(@TempDir Path dir) throws Exception {
        verifyBadHeaderFrameIsSkippedAndResynced(dir, 4, 1);
    }

    @Test
    void frameWithUnknownTypeIsSkippedWithResync(@TempDir Path dir) throws Exception {
        verifyBadHeaderFrameIsSkippedAndResynced(dir, VERSION, 3);
    }

    private void verifyBadHeaderFrameIsSkippedAndResynced(Path dir, int version, int type)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'a')");
            exec(c, "INSERT INTO t VALUES (2, 'b')");
            exec(c, "INSERT INTO t VALUES (3, 'c')");
        }
        a.abandon();

        Path wal = dir.resolve("pgcache.wal");
        byte[] raw = Files.readAllBytes(wal);
        List<Fr> frames = parseWal(raw);
        assertEquals(4, frames.size(), "create + three inserts expected");
        // Rewrite the insert-2 frame with a valid checksum but an unsupported header field.
        Fr victim = frames.get(2);
        byte[] forged = buildFrame(version, type, victim.lsn, victim.payload);
        assertEquals(victim.end - victim.start, forged.length, "frame length must stay unchanged");
        System.arraycopy(forged, 0, raw, victim.start, forged.length);
        Files.write(wal, raw, StandardOpenOption.TRUNCATE_EXISTING);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "3|c"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "the frame with an unsupported header must be skipped; the frame after it must "
                            + "still be replayed after resynchronising");
            exec(c, "INSERT INTO t VALUES (4, 'd')");
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|a", "3|c", "4|d"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "after rewriting the WAL past the bad frame, new commits must persist");
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 3. Valid checksum, undecodable payload
    // ------------------------------------------------------------------------------------------

    @Test
    void validChecksumFrameWithUndecodablePayloadDoesNotStopReplay(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'a')");
            exec(c, "INSERT INTO t VALUES (2, 'b')");
        }
        a.abandon();

        Path wal = dir.resolve("pgcache.wal");
        byte[] raw = Files.readAllBytes(wal);
        List<Fr> frames = parseWal(raw);
        assertEquals(3, frames.size(), "create + two inserts expected");

        // A frame with valid magic/version/type/LSN/CRC whose payload claims a huge DDL count.
        byte[] garbagePayload = new byte[]{0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 0};
        byte[] garbage = buildFrame(VERSION, 1, 99, garbagePayload);

        // Splice it between the first insert and the second insert.
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(raw, 0, frames.get(1).end);
        bos.write(garbage);
        bos.write(raw, frames.get(2).start, frames.get(2).end - frames.get(2).start);
        Files.write(wal, bos.toByteArray(), StandardOpenOption.TRUNCATE_EXISTING);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "2|b"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "an undecodable frame must be logged and skipped, not abort replay of the rest");
            exec(c, "INSERT INTO t VALUES (3, 'c')");
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|a", "2|b", "3|c"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "the valid commits around an undecodable frame and later appends must survive");
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 4. Semantically retargeted delta
    // ------------------------------------------------------------------------------------------

    @Test
    void deltaFrameRetargetedToAMissingTableDoesNotBreakOtherCommits(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE tgt_table (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO tgt_table VALUES (1, 'a')");
            exec(c, "INSERT INTO tgt_table VALUES (2, 'b')");
            exec(c, "UPDATE tgt_table SET v = 'upd' WHERE id = 1");
            exec(c, "DELETE FROM tgt_table WHERE id = 2");
        }
        a.abandon();

        Path wal = dir.resolve("pgcache.wal");
        byte[] raw = Files.readAllBytes(wal);
        List<Fr> frames = parseWal(raw);
        assertTrue(frames.size() >= 5, "create + four statements expected, got " + frames.size());

        // Find the delete frame (the last one) and retarget its payload to a table that does not
        // exist, keeping the byte length identical and recomputing the checksum.
        Fr last = frames.get(frames.size() - 1);
        byte[] from = "tgt_table".getBytes(StandardCharsets.UTF_8);
        byte[] to = "tgt_tablx".getBytes(StandardCharsets.UTF_8);
        replaceAll(last.payload, from, to);
        byte[] forged = buildFrame(last.version, last.type, last.lsn, last.payload);
        assertEquals(last.end - last.start, forged.length, "payload length must stay identical");
        System.arraycopy(forged, 0, raw, last.start, forged.length);
        Files.write(wal, raw, StandardOpenOption.TRUNCATE_EXISTING);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|upd", "2|b"),
                    rows(c, "SELECT id, v FROM tgt_table ORDER BY id"),
                    "a delta for a table that does not exist must be skipped while the earlier "
                            + "update and inserts replay normally");
            exec(c, "INSERT INTO tgt_table VALUES (3, 'c')");
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|upd", "2|b", "3|c"),
                    rows(c, "SELECT id, v FROM tgt_table ORDER BY id"),
                    "new commits after a retargeted delta must persist");
        }
        d.close();
    }
}
