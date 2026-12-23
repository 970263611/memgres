package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Faults inside the multi-database layout: one database's files being unrecoverable, unusual
 * database names, foreign entries under {@code databases/}, renaming a database that has a
 * prepared transaction, and per-database sequence state.
 */
class PersistenceMultiDatabaseFaultTest {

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

    /**
     * Encode a directory name the same way the server does, so the test can locate the storage of
     * a database whose name is not plain ASCII.
     */
    private static String dbDirName(String name) {
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder("d");
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------------------------------
    // 1. One unrecoverable database must not take healthy ones down silently
    // ------------------------------------------------------------------------------------------

    @Test
    void unrecoverableDatabaseFailsStartupLoudlyAndHealthyFilesRemainIntact(@TempDir Path dir)
            throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE d (id int)");
            exec(c, "INSERT INTO d VALUES (1)");
            exec(c, "CREATE DATABASE keep");
            exec(c, "CREATE DATABASE boom");
        }
        try (Connection k = connectDb(a, "keep")) {
            exec(k, "CREATE TABLE k (id int)");
            exec(k, "INSERT INTO k VALUES (7)");
        }
        try (Connection b = connectDb(a, "boom")) {
            exec(b, "CREATE TABLE x (id int)");
            exec(b, "INSERT INTO x VALUES (1)");
        }
        a.close(); // generation 1 for each database

        // Second generation for boom: WAL starts after its first checkpoint, so corrupting both
        // checkpoints leaves no recoverable base.
        Memgres a2 = open(dir);
        try (Connection b = connectDb(a2, "boom")) {
            exec(b, "INSERT INTO x VALUES (2)");
        }
        a2.close();

        Path boomDir = dir.resolve("databases").resolve(dbDirName("boom"));
        for (String f : new String[]{"pgcache.ckpt", "pgcache.ckpt.prev"}) {
            Path p = boomDir.resolve(f);
            if (Files.exists(p)) {
                byte[] bytes = Files.readAllBytes(p);
                bytes[bytes.length / 2] ^= 0x55;
                Files.write(p, bytes);
            }
        }

        // The damaged database cannot be recovered, so startup must fail as a whole rather than
        // come up missing one database's data.
        assertThrows(RuntimeException.class, () -> open(dir),
                "an unrecoverable database must fail startup loudly");

        // The failed start must have released every lock it took: removing the damaged database
        // directory lets the server open again, with the healthy data untouched.
        Files.delete(boomDir.resolve("pgcache.lock"));
        deleteTree(boomDir);

        Memgres c = open(dir);
        try (Connection dc = connect(c)) {
            assertEquals(List.of("1"), rows(dc, "SELECT id FROM d ORDER BY id"),
                    "the default database must be intact after a failed multi-database start");
            assertEquals(List.of("keep"), rows(dc,
                    "SELECT datname FROM pg_database WHERE datname = 'keep'"));
            assertEquals(List.of(), rows(dc,
                    "SELECT datname FROM pg_database WHERE datname = 'boom'"),
                    "a database whose directory was removed must not reappear");
        }
        try (Connection k = connectDb(c, "keep")) {
            assertEquals(List.of("7"), rows(k, "SELECT id FROM k ORDER BY id"),
                    "the healthy database's rows must survive the failed start and the restart");
        }
        c.close();
    }

    private static void deleteTree(Path dir) throws Exception {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).collect(Collectors.toList())) {
                Files.deleteIfExists(p);
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // 2. Unusual database names
    // ------------------------------------------------------------------------------------------

    @Test
    void databaseNamesWithNonAsciiAndMixedCaseRoundTrip(@TempDir Path dir) throws Exception {
        List<String> names = List.of("中文库", "MixedCase", "with.dot", "a-b");
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            for (String n : names) exec(c, "CREATE DATABASE \"" + n + "\"");
        }
        for (int i = 0; i < names.size(); i++) {
            String n = names.get(i);
            try (Connection db = connectDb(a, n)) {
                exec(db, "CREATE TABLE t (id int, v text)");
                exec(db, "INSERT INTO t VALUES (" + i + ", '" + n + "')");
            }
        }
        a.abandon();

        try (Stream<Path> s = Files.list(dir.resolve("databases"))) {
            assertEquals(names.size(), s.filter(Files::isDirectory).count(),
                    "one storage directory per non-default database");
        }

        Memgres b = open(dir);
        for (int i = 0; i < names.size(); i++) {
            String n = names.get(i);
            try (Connection db = connectDb(b, n)) {
                assertEquals(List.of(i + "|" + n), rows(db, "SELECT id, v FROM t"),
                        "database '" + n + "' must come back after restart");
            }
        }
        // dropping one unusual name removes only its directory
        try (Connection c = connect(b)) {
            exec(c, "DROP DATABASE \"MixedCase\"");
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(names.size() - 1,
                    rows(c, "SELECT datname FROM pg_database WHERE datistemplate = false").size() - 1,
                    "after dropping one database, the rest plus the default database remain");
        }
        for (String n : names) {
            if (n.equals("MixedCase")) continue;
            try (Connection db = connectDb(d, n)) {
                int idx = names.indexOf(n);
                assertEquals(List.of(idx + "|" + n), rows(db, "SELECT id, v FROM t"),
                        "database '" + n + "' must still be intact after another one was dropped");
            }
        }
        d.close();
    }

    // ------------------------------------------------------------------------------------------
    // 3. Foreign entries under databases/
    // ------------------------------------------------------------------------------------------

    @Test
    void unrecognisedEntriesUnderDatabasesDirectoryAreIgnored(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE DATABASE real");
        }
        a.abandon();

        Path dbs = dir.resolve("databases");
        Files.createDirectories(dbs.resolve("junk"));
        Files.createDirectories(dbs.resolve("d"));       // prefix only
        Files.createDirectories(dbs.resolve("dzz"));     // not hex
        Files.createDirectories(dbs.resolve("d123"));    // odd number of hex digits
        Files.createDirectory(dbs.resolve("d80"));       // 0x80 alone: not valid UTF-8
        Files.writeString(dbs.resolve("d6162"), "plain file, not a directory");

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            List<String> names = rows(c, "SELECT datname FROM pg_database WHERE datistemplate = false ORDER BY datname");
            assertTrue(names.contains("real"), "the genuine database must still be recovered: " + names);
            for (String n : names) {
                assertFalse(n.contains("\uFFFD"),
                        "no database may be fabricated from a directory name that is not valid UTF-8: " + names);
            }
            assertEquals(2, names.size(),
                    "only the default database and 'real' may exist, got " + names);
        }
        b.close();
        assertTrue(Files.isDirectory(dbs.resolve("d80")),
                "a directory that is not a valid database name must be left alone");
    }

    // ------------------------------------------------------------------------------------------
    // 4. Prepared transaction across a database rename and a crash
    // ------------------------------------------------------------------------------------------

    @Test
    void preparedTransactionBlocksRenameUntilResolvedAndRenameIsDurableAfterwards(@TempDir Path dir)
            throws Exception {
        Memgres a = openWithPrepared(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE DATABASE prep");
        }
        try (Connection p = connectDb(a, "prep")) {
            exec(p, "CREATE TABLE p (id int PRIMARY KEY, v text)");
            exec(p, "BEGIN");
            exec(p, "INSERT INTO p VALUES (1, 'held')");
            exec(p, "PREPARE TRANSACTION 'g_ren'");
        }
        // A prepared transaction still holds the database open, so a rename must be refused while
        // it is unresolved: moving the storage under a live prepared transaction's feet would
        // leave its effects pointing at the wrong directory.
        try (Connection c = connect(a)) {
            assertThrows(java.sql.SQLException.class,
                    () -> exec(c, "ALTER DATABASE prep RENAME TO prep2"),
                    "renaming a database with an unresolved prepared transaction must be refused");
        }
        // Resolve it (durably recorded), then the rename can proceed.
        try (Connection p = connectDb(a, "prep")) {
            exec(p, "COMMIT PREPARED 'g_ren'");
            assertEquals(List.of("1|held"), rows(p, "SELECT id, v FROM p"));
        }
        try (Connection c = connect(a)) {
            exec(c, "ALTER DATABASE prep RENAME TO prep2");
        }
        a.abandon();

        Memgres b = openWithPrepared(dir);
        try (Connection p = connectDb(b, "prep2")) {
            assertEquals(List.of("1|held"), rows(p, "SELECT id, v FROM p ORDER BY id"),
                    "the committed prepared transaction must move with the renamed database");
            assertEquals(List.of(), rows(p, "SELECT gid FROM pg_prepared_xacts"));
            exec(p, "INSERT INTO p VALUES (2, 'after')");
        }
        b.abandon();

        Memgres c = openWithPrepared(dir);
        try (Connection p = connectDb(c, "prep2")) {
            assertEquals(List.of("1|held", "2|after"), rows(p, "SELECT id, v FROM p ORDER BY id"),
                    "the renamed database must keep accepting commits after a crash");
        }
        try (Connection c2 = connect(c)) {
            assertEquals(List.of(), rows(c2, "SELECT datname FROM pg_database WHERE datname = 'prep'"),
                    "the old name must not come back after restart");
        }
        c.close();
    }

    // ------------------------------------------------------------------------------------------
    // 5. Per-database sequences
    // ------------------------------------------------------------------------------------------

    @Test
    void perDatabaseSequencesAreIndependentAndSurviveCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE DATABASE s1");
            exec(c, "CREATE DATABASE s2");
        }
        try (Connection s1 = connectDb(a, "s1")) {
            exec(s1, "CREATE SEQUENCE seq");
            assertEquals("1", scalar(s1, "SELECT nextval('seq')"));
            assertEquals("2", scalar(s1, "SELECT nextval('seq')"));
            assertEquals("3", scalar(s1, "SELECT nextval('seq')"));
            exec(s1, "BEGIN");
            assertEquals("4", scalar(s1, "SELECT nextval('seq')")); // never committed
        }
        try (Connection s2 = connectDb(a, "s2")) {
            exec(s2, "CREATE SEQUENCE seq");
            assertEquals("1", scalar(s2, "SELECT nextval('seq')"));
            assertEquals("2", scalar(s2, "SELECT nextval('seq')"));
        }
        a.abandon();

        Memgres b = open(dir);
        try (Connection s1 = connectDb(b, "s1")) {
            assertEquals("5", scalar(s1, "SELECT nextval('seq')"),
                    "s1 must continue after the value consumed by the killed transaction");
        }
        try (Connection s2 = connectDb(b, "s2")) {
            assertEquals("3", scalar(s2, "SELECT nextval('seq')"),
                    "s2's sequence must be independent of s1's");
        }
        b.abandon();

        Memgres c = open(dir);
        try (Connection s1 = connectDb(c, "s1")) {
            assertEquals("6", scalar(s1, "SELECT nextval('seq')"));
        }
        try (Connection s2 = connectDb(c, "s2")) {
            assertEquals("4", scalar(s2, "SELECT nextval('seq')"));
        }
        c.close();
    }
}
