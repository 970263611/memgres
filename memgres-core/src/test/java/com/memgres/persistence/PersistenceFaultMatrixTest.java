package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Systematic combinations of two or three faults at once, instead of single-fault tests. Each case
 * starts from the same three-generation base (two checkpoint generations plus a tail of WAL frames)
 * and applies a combination of: a damaged/missing current checkpoint, a damaged previous checkpoint,
 * a corrupted middle WAL frame, a truncated WAL tail, a forged future-version frame, and leftover
 * temporary files.
 *
 * <p>The contract for every case is binary: either startup refuses cleanly (and releases the
 * directory lock), or recovery produces the exact set of acknowledged commits that survive the
 * combined faults and the recovered instance keeps accepting new commits that survive another
 * crash. A case must never silently come up with an empty or stale database, resurrect old frames
 * after a new commit, or lose commits that were intact on disk.</p>
 */
class PersistenceFaultMatrixTest {

    private static final String WAL = "pgcache.wal";
    private static final String CKPT = "pgcache.ckpt";
    private static final String PREV = "pgcache.ckpt.prev";
    private static final String WAL_TMP = "pgcache.wal.tmp";
    private static final String CKPT_TMP = "pgcache.ckpt.tmp";
    private static final int MAGIC_WAL = 0x50474C47;
    private static final int HEADER = 24;
    private static final int CKPT_HEADER = 20;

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

    private static final class Fr {
        int start, end, version, type;
        long lsn;
        byte[] payload;
    }

    private static List<Fr> parseWal(byte[] wal) {
        List<Fr> frames = new ArrayList<>();
        int off = 0;
        while (off + HEADER <= wal.length) {
            int magic = readInt(wal, off);
            int version = readInt(wal, off + 4);
            int type = readInt(wal, off + 8);
            long lsn = readLong(wal, off + 12);
            int len = readInt(wal, off + 20);
            if (magic != MAGIC_WAL || version != 3 || (type != 1 && type != 2)
                    || len < 0 || off + HEADER + len + 4 > wal.length) break;
            Fr f = new Fr();
            f.start = off;
            f.end = off + HEADER + len + 4;
            f.version = version;
            f.type = type;
            f.lsn = lsn;
            f.payload = Arrays.copyOfRange(wal, off + HEADER, off + HEADER + len);
            frames.add(f);
            off = f.end;
        }
        return frames;
    }

    private static byte[] buildFrame(int version, int type, long lsn, byte[] payload) {
        byte[] f = new byte[HEADER + payload.length + 4];
        writeInt(f, 0, MAGIC_WAL);
        writeInt(f, 4, version);
        writeInt(f, 8, type);
        writeLong(f, 12, lsn);
        writeInt(f, 20, payload.length);
        System.arraycopy(payload, 0, f, HEADER, payload.length);
        CRC32 crc = new CRC32();
        crc.update(f, 0, HEADER + payload.length);
        writeInt(f, HEADER + payload.length, (int) crc.getValue());
        return f;
    }

    private static List<String> expectedRows(int... ids) {
        List<String> out = new ArrayList<>();
        for (int id : ids) out.add(id + "|r" + id);
        return out;
    }

    private static List<String> allRows() {
        return expectedRows(1, 2, 3, 4, 5, 6, 7, 8, 9);
    }

    /**
     * Reference on-disk state:
     *   ckpt.prev = C1 (lsn 4, rows 1..3)
     *   ckpt      = C2 (lsn 7, rows 1..6)
     *   WAL       = frames lsn 5..10 (inserts 4..9)
     */
    private static void buildBase(Path base) throws Exception {
        Memgres a = open(base);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int PRIMARY KEY, v text)");
            for (int i = 1; i <= 3; i++) exec(c, "INSERT INTO t VALUES (" + i + ", 'r" + i + "')");
        }
        a.close();

        Memgres b = open(base);
        try (Connection c = connect(b)) {
            for (int i = 4; i <= 6; i++) exec(c, "INSERT INTO t VALUES (" + i + ", 'r" + i + "')");
        }
        b.close();

        Memgres d = open(base);
        try (Connection c = connect(d)) {
            for (int i = 7; i <= 9; i++) exec(c, "INSERT INTO t VALUES (" + i + ", 'r" + i + "')");
        }
        d.abandon();

        List<Fr> frames = parseWal(Files.readAllBytes(base.resolve(WAL)));
        assertEquals(6, frames.size(), "base must have six WAL frames (inserts 4..9)");
        assertEquals(5L, frames.get(0).lsn, "WAL must start right after ckpt.prev");
        assertEquals(10L, frames.get(5).lsn, "WAL must end at the last acknowledged commit");
        assertTrue(Files.exists(base.resolve(CKPT)) && Files.exists(base.resolve(PREV)),
                "base must have both checkpoint generations");
    }

    private static final class Case {
        final String name;
        boolean curCorrupt;
        boolean curMissing;
        boolean prevCorrupt;
        boolean walMissing;
        Integer corruptWalFrame;
        Integer dropTailFrames;
        boolean forgeFutureVersion;
        boolean plantTmp;
        boolean expectFailure;
        List<String> expected;

        Case(String name) {
            this.name = name;
        }

        Case curCorrupt() { curCorrupt = true; return this; }
        Case curMissing() { curMissing = true; return this; }
        Case prevCorrupt() { prevCorrupt = true; return this; }
        Case walMissing() { walMissing = true; return this; }
        Case corruptWalFrame(int i) { corruptWalFrame = i; return this; }
        Case dropTailFrames(int n) { dropTailFrames = n; return this; }
        Case forgeFutureVersion() { forgeFutureVersion = true; return this; }
        Case plantTmp() { plantTmp = true; return this; }
        Case expectFailure() { expectFailure = true; return this; }
        Case rows(List<String> r) { expected = r; return this; }
    }

    private static void copyFile(Path from, Path to) throws Exception {
        if (Files.exists(from)) Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void flipChecksumCoverage(Path file) throws Exception {
        byte[] b = Files.readAllBytes(file);
        // Flip a byte inside the payload (covered by CRC) so the whole file is unmistakably bad.
        b[CKPT_HEADER + (b.length - CKPT_HEADER - 4) / 2] ^= 0x5A;
        Files.write(file, b, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void applyCase(Path base, Path caseDir, Case spec) throws Exception {
        Files.createDirectories(caseDir);
        copyFile(base.resolve(WAL), caseDir.resolve(WAL));
        copyFile(base.resolve(CKPT), caseDir.resolve(CKPT));
        copyFile(base.resolve(PREV), caseDir.resolve(PREV));

        if (spec.curMissing) Files.deleteIfExists(caseDir.resolve(CKPT));
        else if (spec.curCorrupt) flipChecksumCoverage(caseDir.resolve(CKPT));
        if (spec.prevCorrupt) flipChecksumCoverage(caseDir.resolve(PREV));

        if (spec.walMissing) {
            Files.deleteIfExists(caseDir.resolve(WAL));
        } else {
            Path wal = caseDir.resolve(WAL);
            byte[] raw = Files.readAllBytes(wal);
            List<Fr> frames = parseWal(raw);
            if (spec.corruptWalFrame != null) {
                Fr f = frames.get(spec.corruptWalFrame);
                raw[f.start + HEADER + f.payload.length / 2] ^= 0x5A;
            }
            if (spec.forgeFutureVersion) {
                // Copy the final frame's payload into a frame with version 4 and a valid CRC, then
                // splice it just before the final frame. Replay must skip the unsupported version
                // and still apply the genuine final frame.
                Fr last = frames.get(frames.size() - 1);
                byte[] forged = buildFrame(4, last.type, last.lsn, last.payload);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                bos.write(raw, 0, last.start);
                bos.write(forged);
                bos.write(raw, last.start, last.end - last.start);
                raw = bos.toByteArray();
            }
            if (spec.dropTailFrames != null) {
                frames = parseWal(raw);
                int keep = frames.size() - spec.dropTailFrames;
                raw = Arrays.copyOf(raw, frames.get(keep - 1).end);
            }
            Files.write(wal, raw, StandardOpenOption.TRUNCATE_EXISTING);
        }

        if (spec.plantTmp) {
            Files.write(caseDir.resolve(WAL_TMP), "half-written wal rewrite".getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.write(caseDir.resolve(CKPT_TMP), "half-written checkpoint".getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
    }

    private static void runCase(Path base, Path caseDir, Case spec) throws Exception {
        applyCase(base, caseDir, spec);
        if (spec.expectFailure) {
            assertThrows(RuntimeException.class, () -> open(caseDir),
                    spec.name + ": recovery must refuse to start instead of silently losing data");
            // A failed start must release the lock and leave the healthy files untouched.
            Files.deleteIfExists(caseDir.resolve(WAL));
            Files.deleteIfExists(caseDir.resolve(CKPT));
            Files.deleteIfExists(caseDir.resolve(PREV));
            Files.deleteIfExists(caseDir.resolve(WAL_TMP));
            Files.deleteIfExists(caseDir.resolve(CKPT_TMP));
            copyFile(base.resolve(WAL), caseDir.resolve(WAL));
            copyFile(base.resolve(CKPT), caseDir.resolve(CKPT));
            copyFile(base.resolve(PREV), caseDir.resolve(PREV));
            Memgres recovered = open(caseDir);
            try (Connection c = connect(recovered)) {
                assertEquals(allRows(), rows(c, "SELECT id, v FROM t ORDER BY id"),
                        spec.name + ": files must be intact after a refused start");
            }
            recovered.close();
            return;
        }

        Memgres a = open(caseDir);
        try (Connection c = connect(a)) {
            assertEquals(spec.expected, rows(c, "SELECT id, v FROM t ORDER BY id"), spec.name);
            exec(c, "INSERT INTO t VALUES (99, 'after')");
        }
        a.abandon();

        Memgres b = open(caseDir);
        try (Connection c = connect(b)) {
            List<String> expected = new ArrayList<>(spec.expected);
            expected.add("99|after");
            assertEquals(expected, rows(c, "SELECT id, v FROM t ORDER BY id"),
                    spec.name + " + new commit after crash");
        }
        b.close();
    }

    @TempDir Path temp;

    @Test
    void currentCheckpointDamageCombinedWithWalAndEnvironmentFaults(@TempDir Path base)
            throws Exception {
        buildBase(base);
        runCase(base, temp.resolve("c1"),
                new Case("cur ckpt + corrupt WAL frame lsn8")
                        .curCorrupt().corruptWalFrame(3)
                        .rows(expectedRows(1, 2, 3, 4, 5, 6, 8, 9)));
        runCase(base, temp.resolve("c2"),
                new Case("cur ckpt + leftover tmp files")
                        .curCorrupt().plantTmp()
                        .rows(allRows()));
        runCase(base, temp.resolve("c3"),
                new Case("cur ckpt + missing WAL")
                        .curCorrupt().walMissing()
                        .expectFailure());
    }

    @Test
    void bothCheckpointsDamagedOrMissingWithTruncatedWal(@TempDir Path base) throws Exception {
        buildBase(base);
        runCase(base, temp.resolve("c4"),
                new Case("both ckpts corrupt + corrupt WAL frame")
                        .curCorrupt().prevCorrupt().corruptWalFrame(3)
                        .expectFailure());
        runCase(base, temp.resolve("c5"),
                new Case("ckpt missing + prev corrupt")
                        .curMissing().prevCorrupt()
                        .expectFailure());
        runCase(base, temp.resolve("c6"),
                new Case("ckpt missing + prev corrupt + corrupt WAL frame")
                        .curMissing().prevCorrupt().corruptWalFrame(3)
                        .expectFailure());
    }

    @Test
    void missingCurrentCheckpointWithIntactFallback(@TempDir Path base) throws Exception {
        buildBase(base);
        runCase(base, temp.resolve("c7"),
                new Case("ckpt missing + prev intact")
                        .curMissing()
                        .rows(allRows()));
    }

    @Test
    void walDamageCombinedWithTruncationFutureVersionAndLeftovers(@TempDir Path base)
            throws Exception {
        buildBase(base);
        runCase(base, temp.resolve("c9"),
                new Case("mid WAL frame + tmp files + truncated tail")
                        .corruptWalFrame(3).plantTmp().dropTailFrames(1)
                        .rows(expectedRows(1, 2, 3, 4, 5, 6, 8)));
        runCase(base, temp.resolve("c10"),
                new Case("mid WAL frame + forged future-version frame")
                        .corruptWalFrame(3).forgeFutureVersion()
                        .rows(expectedRows(1, 2, 3, 4, 5, 6, 8, 9)));
        runCase(base, temp.resolve("c11"),
                new Case("prev ckpt corrupt + mid WAL frame")
                        .prevCorrupt().corruptWalFrame(3)
                        .rows(expectedRows(1, 2, 3, 4, 5, 6, 8, 9)));
        runCase(base, temp.resolve("c12"),
                new Case("cur ckpt corrupt + first retained WAL frame corrupt + tmp")
                        .curCorrupt().corruptWalFrame(0).plantTmp()
                        .rows(expectedRows(1, 2, 3, 5, 6, 7, 8, 9)));
        runCase(base, temp.resolve("c13"),
                new Case("truncated tail + tmp files")
                        .dropTailFrames(2).plantTmp()
                        .rows(expectedRows(1, 2, 3, 4, 5, 6, 7)));
    }
}
