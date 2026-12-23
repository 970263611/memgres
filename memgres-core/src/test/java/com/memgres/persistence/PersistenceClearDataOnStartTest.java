package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Explicit {@code clearDataOnStart} switch: the persistence directory is wiped after the directory
 * lock is acquired and before recovery, so the instance starts as an empty database with LSN 1.
 */
class PersistenceClearDataOnStartTest {

    private static Connection connect(Memgres db, String database) throws Exception {
        return DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + db.getPort() + "/" + database, db.getUser(), "");
    }

    private static Connection connect(Memgres db) throws Exception {
        return connect(db, "memgres");
    }

    private static void exec(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static List<String> rows(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
            var out = new ArrayList<String>();
            while (rs.next()) {
                out.add(rs.getString(1) + "|" + rs.getString(2));
            }
            return out;
        }
    }

    private static Memgres open(Path dir, boolean clearDataOnStart) {
        return Memgres.builder().port(0)
                .persistenceEnabled(true).dataDir(dir.toString())
                .clearDataOnStart(clearDataOnStart)
                .build().start();
    }

    @Test
    void defaultSwitchKeepsDataAcrossRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir, false);
        assertFalse(a.isClearDataOnStart());
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE keep_t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO keep_t VALUES (1, 'kept')");
        }
        a.abandon();

        Memgres b = open(dir, false);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|kept"), rows(c, "SELECT id, v FROM keep_t"));
        }
        b.close();
    }

    @Test
    void clearDataOnStartWipesDefaultAndExtraDatabases(@TempDir Path dir) throws Exception {
        Memgres a = open(dir, false);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE old_t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO old_t VALUES (1, 'old')");
            exec(c, "CREATE DATABASE extra");
        }
        try (Connection c = connect(a, "extra")) {
            exec(c, "CREATE TABLE extra_t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO extra_t VALUES (2, 'extra-old')");
        }
        a.abandon();
        assertTrue(Files.exists(dir.resolve("pgcache.wal")));
        assertTrue(Files.exists(dir.resolve("databases")));

        Memgres b = open(dir, true);
        assertTrue(b.isClearDataOnStart());
        assertTrue(Files.exists(dir.resolve("pgcache.lock")), "the lock file must be preserved");
        assertFalse(Files.exists(dir.resolve("databases")), "extra database directories must be removed");
        try (Connection c = connect(b)) {
            assertThrows(SQLException.class, () -> rows(c, "SELECT id, v FROM old_t"));
        }
        // Connecting to an unknown database name auto-creates an empty one, so verify the wiped
        // database has no tables rather than expecting the connection itself to fail.
        try (Connection c = connect(b, "extra")) {
            assertThrows(SQLException.class, () -> rows(c, "SELECT id, v FROM extra_t"));
        }

        try (Connection c = connect(b)) {
            exec(c, "CREATE TABLE new_t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO new_t VALUES (3, 'new')");
        }
        b.abandon();

        Memgres c = open(dir, false);
        try (Connection conn = connect(c)) {
            assertEquals(List.of("3|new"), rows(conn, "SELECT id, v FROM new_t"));
            assertThrows(SQLException.class, () -> rows(conn, "SELECT id, v FROM old_t"));
        }
        c.close();
    }

    @Test
    void clearDataOnStartRecoversFromCorruptedCheckpointAndWal(@TempDir Path dir) throws Exception {
        Memgres a = open(dir, false);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE before_corruption (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO before_corruption VALUES (1, 'gone')");
        }
        a.abandon();

        byte[] garbage = "corrupted-persistence-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("pgcache.ckpt"), garbage);
        Files.write(dir.resolve("pgcache.wal"), garbage);
        Files.write(dir.resolve("pgcache.ckpt.prev"), garbage);

        Memgres b = open(dir, true);
        try (Connection c = connect(b)) {
            assertThrows(SQLException.class, () -> rows(c, "SELECT id, v FROM before_corruption"));
            exec(c, "CREATE TABLE fresh (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO fresh VALUES (9, 'clean')");
        }
        b.abandon();

        Memgres c = open(dir, false);
        try (Connection conn = connect(c)) {
            assertEquals(List.of("9|clean"), rows(conn, "SELECT id, v FROM fresh"));
        }
        c.close();
    }

    @Test
    void clearDataOnStartRequiresPersistenceEnabled(@TempDir Path dir) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Memgres.builder().port(0).clearDataOnStart(true).build().start());
        assertTrue(e.getMessage().contains("persistenceEnabled"), e.getMessage());
        assertFalse(Files.exists(dir.resolve("pgcache.wal")));
    }

    @Test
    void clearDataOnStartFailsWhenAnotherInstanceHoldsLock(@TempDir Path dir) throws Exception {
        Memgres a = open(dir, false);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE live_t (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO live_t VALUES (1, 'untouched')");
        }
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> open(dir, true));
        assertTrue(e.getMessage().contains("failed to open persistence directory"), e.getMessage());
        try (Connection c = connect(a)) {
            assertEquals(List.of("1|untouched"), rows(c, "SELECT id, v FROM live_t"));
        }
        a.close();
    }
}
