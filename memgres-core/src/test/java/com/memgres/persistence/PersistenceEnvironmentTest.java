package com.memgres.persistence;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Failures that come from the environment around the data directory rather than from the bytes
 * inside it: a second instance competing for the same directory, a directory that is read-only,
 * leftovers from a crash in the middle of a checkpoint rotation, missing files, and repeated
 * crash/recover cycles. The contract: refuse to start loudly instead of silently diverging or
 * running in memory, never damage the files that were already durable, and never hold the
 * directory lock after a failed start.
 */
class PersistenceEnvironmentTest {

    private static final String WAL = "pgcache.wal";
    private static final String CKPT = "pgcache.ckpt";
    private static final String PREV = "pgcache.ckpt.prev";
    private static final String WAL_TMP = "pgcache.wal.tmp";
    private static final String CKPT_TMP = "pgcache.ckpt.tmp";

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

    // ------------------------------------------------------------------------------------------
    // 1. Two instances on one directory
    // ------------------------------------------------------------------------------------------

    @Test
    void secondInstanceOnSameDirectoryIsRefusedAndFirstKeepsWorking(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int)");
            exec(c, "INSERT INTO t VALUES (1)");
        }

        assertThrows(RuntimeException.class, () -> open(dir),
                "a second instance must be refused while the first holds the directory lock");

        try (Connection c = connect(a)) {
            exec(c, "INSERT INTO t VALUES (2)");
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "the refused second start must not disturb the running instance");
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "commits made after a refused second start must still be durable");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // 2. Read-only directory
    // ------------------------------------------------------------------------------------------

    @Test
    void readOnlyDataDirectoryRefusesToStartAndLeavesDataIntact(@TempDir Path dir)
            throws Exception {
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "permission checks are meaningless when running as root");

        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'durable')");
        }
        a.close();

        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.collect(Collectors.toList());
        }
        Set<PosixFilePermission> ro = PosixFilePermissions.fromString("r--r--r--");
        Set<PosixFilePermission> rw = PosixFilePermissions.fromString("rw-r--r--");
        Set<PosixFilePermission> roDir = PosixFilePermissions.fromString("r-xr-xr-x");
        Set<PosixFilePermission> rwDir = PosixFilePermissions.fromString("rwxr-xr-x");

        // Make the files read-only first, then the directory: a partially locked directory is
        // still writable, so the order matters for the setup itself.
        for (Path f : files) Files.setPosixFilePermissions(f, ro);
        Files.setPosixFilePermissions(dir, roDir);
        try {
            assertThrows(RuntimeException.class, () -> open(dir),
                    "persistence must fail loudly on an unwritable directory instead of silently "
                            + "running without durability");
        } finally {
            Files.setPosixFilePermissions(dir, rwDir);
            for (Path f : files) Files.setPosixFilePermissions(f, rw);
        }

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|durable"), rows(c, "SELECT id, v FROM t"),
                    "a refused start on a read-only directory must not alter the durable files");
            exec(c, "INSERT INTO t VALUES (2, 'still writable')");
        }
        b.close();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|durable", "2|still writable"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"));
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 3. Leftover temporary files
    // ------------------------------------------------------------------------------------------

    @Test
    void leftoverTemporaryFilesFromInterruptedCheckpointAreIgnored(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int)");
            exec(c, "INSERT INTO t VALUES (1)");
            exec(c, "INSERT INTO t VALUES (2)");
        }
        a.close();

        // Simulate a crash that left both temporary files behind: a garbage partial WAL rewrite
        // and a complete-but-never-renamed checkpoint.
        Files.write(dir.resolve(WAL_TMP), "partial-wal-rewrite".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        Files.copy(dir.resolve(CKPT), dir.resolve(CKPT_TMP),
                StandardCopyOption.REPLACE_EXISTING);

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "leftover temporary files must not be mistaken for the real WAL or checkpoint");
            exec(c, "INSERT INTO t VALUES (3)");
        }
        b.close();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1", "2", "3"), rows(c, "SELECT id FROM t ORDER BY id"));
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 4. Crash between rotating the checkpoint files
    // ------------------------------------------------------------------------------------------

    @Test
    void missingCurrentCheckpointAfterRotationRecoversFromPreviousPlusWal(@TempDir Path dir)
            throws Exception {
        // Generation 1: checkpoint C1, no previous checkpoint yet.
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int, v text)");
            exec(c, "INSERT INTO t VALUES (1, 'one')");
        }
        a.close();

        // Generation 2: C1 is rotated to ckpt.prev, C2 becomes ckpt, and the WAL is trimmed to the
        // frames after C1. A crash right after the rotation and before C2 lands leaves ckpt
        // missing while ckpt.prev and the trimmed WAL are both intact.
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO t VALUES (2, 'two')");
        }
        b.close();
        assertTrue(Files.exists(dir.resolve(PREV)), "second close must have rotated a previous checkpoint");
        Files.delete(dir.resolve(CKPT));

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|one", "2|two"), rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "a missing current checkpoint must fall back to ckpt.prev plus the retained WAL");
            exec(c, "INSERT INTO t VALUES (3, 'three')");
        }
        d.close();

        Memgres e = open(dir);
        try (Connection c = connect(e)) {
            assertEquals(List.of("1|one", "2|two", "3|three"),
                    rows(c, "SELECT id, v FROM t ORDER BY id"));
        }
        e.close();
    }

    // ------------------------------------------------------------------------------------------
    // 5. Missing WAL next to an existing checkpoint
    // ------------------------------------------------------------------------------------------

    @Test
    void missingWalFileWhileCheckpointExistsIsRefused(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int)");
            exec(c, "INSERT INTO t VALUES (1)");
        }
        a.close(); // checkpoint holds row 1

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO t VALUES (2)"); // only in the WAL
        }
        b.abandon();

        Path wal = dir.resolve(WAL);
        byte[] saved = Files.readAllBytes(wal);
        Files.delete(wal);

        // The checkpoint alone is missing an acknowledged commit. Silently starting from it would
        // lose row 2 without any trace, so startup must refuse instead.
        assertThrows(RuntimeException.class, () -> open(dir),
                "a checkpoint without its WAL file must be refused, not silently accepted");

        Files.write(wal, saved, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM t ORDER BY id"),
                    "once the WAL is back, recovery must return the acknowledged commits");
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 6. Data directory path is a plain file
    // ------------------------------------------------------------------------------------------

    @Test
    void dataDirectoryPathThatIsAFileFailsStartup(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("not-a-directory");
        Files.writeString(file, "important payload");
        assertThrows(RuntimeException.class, () -> open(file),
                "a plain file at the data directory path must fail startup");
        assertEquals("important payload", Files.readString(file),
                "the failing start must not overwrite the file that sits at the data directory path");
    }

    // ------------------------------------------------------------------------------------------
    // 7. Repeated crash/recover cycles after a mid-WAL corruption
    // ------------------------------------------------------------------------------------------

    @Test
    void repeatedAbandonImmediatelyAfterRecoveryIsStable(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE t (id int, v text)");
            for (int i = 1; i <= 5; i++) {
                exec(c, "INSERT INTO t VALUES (" + i + ", 'r" + i + "')");
            }
        }
        a.abandon();

        // Corrupt the insert-3 frame payload so recovery has to resynchronise.
        Path wal = dir.resolve(WAL);
        byte[] raw = Files.readAllBytes(wal);
        int off = 0;
        int frameIndex = 0;
        while (off + 24 <= raw.length) {
            int len = ((raw[off + 20] & 0xFF) << 24) | ((raw[off + 21] & 0xFF) << 16)
                    | ((raw[off + 22] & 0xFF) << 8) | (raw[off + 23] & 0xFF);
            if (frameIndex == 3) {
                raw[off + 24 + len / 2] ^= 0x40; // inside the payload, keeps frame length
                break;
            }
            off += 24 + len + 4;
            frameIndex++;
        }
        Files.write(wal, raw, StandardOpenOption.TRUNCATE_EXISTING);

        List<String> expected = List.of("1|r1", "2|r2", "4|r4", "5|r5");
        for (int cycle = 0; cycle < 3; cycle++) {
            Memgres r = open(dir);
            try (Connection c = connect(r)) {
                assertEquals(expected, rows(c, "SELECT id, v FROM t ORDER BY id"),
                        "recovery cycle " + cycle + " must reproduce the same state");
            }
            r.abandon(); // crash again right after recovery, before any new commit
        }

        Memgres last = open(dir);
        try (Connection c = connect(last)) {
            exec(c, "INSERT INTO t VALUES (6, 'r6')");
        }
        last.abandon();

        Memgres fin = open(dir);
        try (Connection c = connect(fin)) {
            List<String> all = new ArrayList<>(expected);
            all.add("6|r6");
            assertEquals(all, rows(c, "SELECT id, v FROM t ORDER BY id"),
                    "a new commit after repeated recovery cycles must persist");
        }
        fin.close();
    }
}
