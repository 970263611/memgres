package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Byte-level corruption fuzz of the two on-disk formats.
 *
 * <p>Every single-bit flip or truncation must either be recognised as damage and recovered
 * through a clean fallback (previous checkpoint + retained WAL, or resynchronisation on the next
 * intact WAL frame), or fail loudly. It must never open successfully and silently return a
 * different history than the commits the flip can possibly have touched. Flipping a bit inside a
 * frame header (notably its LSN) is the interesting case: the header is as load-bearing as the
 * payload.</p>
 */
class PersistenceCorruptionFuzzTest {

    private static final String WAL = "pgcache.wal";
    private static final String CKPT = "pgcache.ckpt";
    private static final String PREV = "pgcache.ckpt.prev";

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

    private static void copyBase(Path base, Path target) throws IOException {
        Files.createDirectories(target);
        for (String f : new String[]{CKPT, PREV, WAL}) {
            Path src = base.resolve(f);
            if (Files.exists(src)) Files.copy(src, target.resolve(f));
        }
    }

    private static void flipBit(Path file, int offset) throws IOException {
        byte[] b = Files.readAllBytes(file);
        b[offset] ^= 0x01;
        Files.write(file, b, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        return ((long) readInt(b, off) << 32) | (readInt(b, off + 4) & 0xFFFFFFFFL);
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

    // ------------------------------------------------------------------------------------------
    // WAL bit flips
    // ------------------------------------------------------------------------------------------

    /**
     * Layout: frame 1 creates the table (protected, lives only in the WAL); frames 2..13 are one
     * autocommit INSERT each (row id = frame list index). Flipping any single byte of frame k must
     * lose at most that one commit: every other row must come back with its exact text.
     */
    @Test
    void walBitFlipsAtAnyByteDropOnlyTheTouchedCommit(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base");
        Files.createDirectories(base);
        Memgres a = open(base);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE w (id int PRIMARY KEY, v text)");
        }
        a.close(); // checkpoint C1 at lsn 1; the create frame stays in the WAL

        Memgres b = open(base);
        try (Connection c = connect(b)) {
            for (int i = 1; i <= 12; i++) {
                exec(c, "INSERT INTO w VALUES (" + i + ", 'row-" + i + "-"
                        + "z".repeat(8 + i * 3) + "-end')");
            }
        }
        b.abandon();

        byte[] wal = Files.readAllBytes(base.resolve(WAL));
        List<long[]> frames = parseFrames(wal);
        assertEquals(13, frames.size(), "one create frame plus one frame per autocommit insert");

        List<int[]> cases = new ArrayList<>(); // {offset, damagedRowId}
        for (int k = 1; k <= 12; k++) {
            long start = frames.get(k)[0];
            long end = frames.get(k)[1];
            if (k == 6) {
                // byte-by-byte across every header, payload and CRC byte of one whole frame
                for (long p = start; p < end; p++) cases.add(new int[]{(int) p, k});
            } else {
                long payloadStart = start + 24;
                long mid = payloadStart + (end - payloadStart - 4) / 2;
                for (long p : new long[]{start, start + 1, start + 2, start + 4, start + 8,
                        start + 12, start + 15, start + 16, start + 20, start + 23,
                        payloadStart, mid, end - 4, end - 1}) {
                    cases.add(new int[]{(int) p, k});
                }
            }
        }

        int run = 0;
        for (int[] cs : cases) {
            int offset = cs[0];
            int damagedRow = cs[1];
            Path caseDir = dir.resolve("walcase" + (run++));
            copyBase(base, caseDir);
            flipBit(caseDir.resolve(WAL), offset);

            List<String> expected = new ArrayList<>();
            for (int i = 1; i <= 12; i++) {
                if (i == damagedRow) continue;
                expected.add(i + "|row-" + i + "-" + "z".repeat(8 + i * 3) + "-end");
            }
            String where = "bit flip at WAL offset " + offset + " (frame for row " + damagedRow + ")";

            Memgres db;
            try {
                db = open(caseDir);
            } catch (RuntimeException e) {
                throw new AssertionError(where + ": a corrupt WAL frame must be skipped, not fail startup", e);
            }
            boolean abandoned = false;
            try (Connection c = connect(db)) {
                assertEquals(expected, rows(c, "SELECT id, v FROM w ORDER BY id"), where);
                if (run % 5 == 1) {
                    // the recovered instance must still accept new commits that survive a crash
                    exec(c, "INSERT INTO w VALUES (99, 'after-corruption')");
                    db.abandon();
                    abandoned = true;
                    Memgres again = open(caseDir);
                    try (Connection c2 = connect(again)) {
                        List<String> withNew = new ArrayList<>(expected);
                        withNew.add("99|after-corruption");
                        assertEquals(withNew, rows(c2, "SELECT id, v FROM w ORDER BY id"), where + " + new row");
                    }
                    again.close();
                }
            }
            if (!abandoned) db.close();
        }
    }

    // ------------------------------------------------------------------------------------------
    // Checkpoint bit flips and truncations
    // ------------------------------------------------------------------------------------------

    /**
     * Layout: C1 holds rows 1..5; C2 holds rows 1..10; C2.prev is C1; the WAL retains only the
     * frame that added rows 6..10. Any single-bit flip or truncation of the current checkpoint
     * must fall back to C1 + WAL and still return exactly rows 1..10.
     */
    @Test
    void checkpointBitFlipsAndTruncationsAlwaysFallBackToFullState(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base");
        Files.createDirectories(base);
        Memgres a = open(base);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE ck (id int PRIMARY KEY, v text)");
            exec(c, "BEGIN");
            for (int i = 1; i <= 5; i++) exec(c, "INSERT INTO ck VALUES (" + i + ", 'v-" + i + "')");
            exec(c, "COMMIT");
        }
        a.close(); // C1: rows 1..5

        Memgres b = open(base);
        try (Connection c = connect(b)) {
            exec(c, "BEGIN");
            for (int i = 6; i <= 10; i++) exec(c, "INSERT INTO ck VALUES (" + i + ", 'v-" + i + "')");
            exec(c, "COMMIT");
        }
        b.close(); // C2: rows 1..10, prev=C1, WAL trimmed to the 6..10 frame

        assertTrue(Files.exists(base.resolve(CKPT)), "current checkpoint must exist");
        assertTrue(Files.exists(base.resolve(PREV)), "previous checkpoint must exist");
        assertTrue(Files.size(base.resolve(WAL)) > 0, "WAL must retain the frames above the previous checkpoint");

        List<String> full = new ArrayList<>();
        for (int i = 1; i <= 10; i++) full.add(i + "|v-" + i);

        byte[] ckpt = Files.readAllBytes(base.resolve(CKPT));
        Set<Integer> offsets = new LinkedHashSet<>();
        // header: magic, version, the whole 8-byte LSN, the length; then body, middle, tail
        for (int p : new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
                16, 17, 18, 19, 20, 21, 22, 23}) offsets.add(p);
        for (int i = 0; i <= 24; i++) offsets.add(24 + (ckpt.length - 28) * i / 24);
        offsets.add(ckpt.length - 5);
        offsets.add(ckpt.length - 4);
        offsets.add(ckpt.length - 1);
        offsets.removeIf(p -> p < 0 || p >= ckpt.length);

        int run = 0;
        for (int offset : offsets) {
            Path caseDir = dir.resolve("ckptcase" + (run++));
            copyBase(base, caseDir);
            flipBit(caseDir.resolve(CKPT), offset);
            String where = "bit flip at checkpoint offset " + offset;

            Memgres db;
            try {
                db = open(caseDir);
            } catch (RuntimeException e) {
                throw new AssertionError(where + ": a damaged current checkpoint must fall back to "
                        + "the previous one, not fail startup", e);
            }
            boolean abandoned = false;
            try (Connection c = connect(db)) {
                assertEquals(full, rows(c, "SELECT id, v FROM ck ORDER BY id"), where);
                if (run % 4 == 1) {
                    exec(c, "INSERT INTO ck VALUES (11, 'v-11')");
                    db.abandon();
                    abandoned = true;
                    Memgres again = open(caseDir);
                    try (Connection c2 = connect(again)) {
                        List<String> withNew = new ArrayList<>(full);
                        withNew.add("11|v-11");
                        assertEquals(withNew, rows(c2, "SELECT id, v FROM ck ORDER BY id"),
                                where + " + new row");
                    }
                    again.close();
                }
            }
            if (!abandoned) db.close();
        }

        // Truncations of the current checkpoint at header/payload/tail boundaries.
        int currentLen = ckpt.length;
        int[] truncations = {0, 1, 4, 8, 15, 19, 20, 21, 23, 24, 24 + (currentLen - 28) / 2,
                currentLen - 5, currentLen - 1};
        int trun = 0;
        for (int t : truncations) {
            if (t < 0 || t >= currentLen) continue;
            Path caseDir = dir.resolve("trunc" + (trun++));
            copyBase(base, caseDir);
            byte[] cut = new byte[t];
            System.arraycopy(ckpt, 0, cut, 0, t);
            Files.write(caseDir.resolve(CKPT), cut, StandardOpenOption.TRUNCATE_EXISTING);
            Memgres db = open(caseDir);
            try (Connection c = connect(db)) {
                assertEquals(full, rows(c, "SELECT id, v FROM ck ORDER BY id"),
                        "truncated current checkpoint at " + t + " bytes");
            }
            db.close();
        }
    }

    @Test
    void damagedPreviousCheckpointIsIgnoredWhileCurrentIsIntact(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base");
        buildTwoGenerations(base);

        byte[] prev = Files.readAllBytes(base.resolve(PREV));
        int[] offsets = {0, 2, 8, 11, 15, 19, 20, prev.length / 2, prev.length - 1};
        List<String> full = new ArrayList<>();
        for (int i = 1; i <= 10; i++) full.add(i + "|v-" + i);
        for (int offset : offsets) {
            Path caseDir = dir.resolve("prevcase" + offset);
            copyBase(base, caseDir);
            flipBit(caseDir.resolve(PREV), offset);
            Memgres db = open(caseDir);
            try (Connection c = connect(db)) {
                assertEquals(full, rows(c, "SELECT id, v FROM ck ORDER BY id"),
                        "damaged prev checkpoint at " + offset + " while current is intact");
            }
            db.close();
        }
    }

    @Test
    void damagedCurrentAndPreviousCheckpointFailLoudlyAndReleaseTheLock(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base");
        buildTwoGenerations(base);
        Path caseDir = dir.resolve("bothbad");
        copyBase(base, caseDir);
        int ckLen = (int) Files.size(caseDir.resolve(CKPT));
        int prevLen = (int) Files.size(caseDir.resolve(PREV));
        flipBit(caseDir.resolve(CKPT), Math.min(10, ckLen - 1));
        flipBit(caseDir.resolve(PREV), Math.min(10, prevLen - 1));

        assertThrows(RuntimeException.class, () -> open(caseDir),
                "both checkpoints damaged and the WAL trimmed: startup must fail loudly");

        // Restore the checkpoints in place (WAL left as the failed attempt left it): the directory
        // lock must have been released, otherwise this second open hangs/fails.
        Files.copy(base.resolve(CKPT), caseDir.resolve(CKPT), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.copy(base.resolve(PREV), caseDir.resolve(PREV), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Memgres db = open(caseDir);
        try (Connection c = connect(db)) {
            List<String> full = new ArrayList<>();
            for (int i = 1; i <= 10; i++) full.add(i + "|v-" + i);
            assertEquals(full, rows(c, "SELECT id, v FROM ck ORDER BY id"),
                    "directory must open once the checkpoints are repaired");
        }
        db.close();
    }

    @Test
    void fallbackToPreviousCheckpointWithDamagedWalLosesOnlyThatCommit(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("base");
        buildTwoGenerations(base);

        // damage the current checkpoint (forces fallback to C1, rows 1..5) and the retained WAL
        // frame (the commit adding 6..10)
        byte[] wal = Files.readAllBytes(base.resolve(WAL));
        List<long[]> frames = parseFrames(wal);
        assertTrue(!frames.isEmpty(), "WAL must contain the retained frame");
        long[] f = frames.get(frames.size() - 1);
        int payloadMid = (int) ((f[0] + 24 + f[1] - 4) / 2);

        Path caseDir = dir.resolve("combo");
        copyBase(base, caseDir);
        flipBit(caseDir.resolve(CKPT), 10);
        flipBit(caseDir.resolve(WAL), payloadMid);

        Memgres db = open(caseDir);
        try (Connection c = connect(db)) {
            List<String> expected = new ArrayList<>();
            for (int i = 1; i <= 5; i++) expected.add(i + "|v-" + i);
            assertEquals(expected, rows(c, "SELECT id, v FROM ck ORDER BY id"),
                    "previous checkpoint survives, damaged WAL commit is lost, nothing else is");
        }
        db.close();
    }

    /** Build the two-generation layout shared by the checkpoint tests. */
    private static void buildTwoGenerations(Path base) throws Exception {
        Files.createDirectories(base);
        Memgres a = open(base);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE ck (id int PRIMARY KEY, v text)");
            exec(c, "BEGIN");
            for (int i = 1; i <= 5; i++) exec(c, "INSERT INTO ck VALUES (" + i + ", 'v-" + i + "')");
            exec(c, "COMMIT");
        }
        a.close();
        Memgres b = open(base);
        try (Connection c = connect(b)) {
            exec(c, "BEGIN");
            for (int i = 6; i <= 10; i++) exec(c, "INSERT INTO ck VALUES (" + i + ", 'v-" + i + "')");
            exec(c, "COMMIT");
        }
        b.close();
    }
}
