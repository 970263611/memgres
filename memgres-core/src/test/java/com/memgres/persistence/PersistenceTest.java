package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;
import com.memgres.core.Memgres;

import java.io.StringReader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for disk persistence: a clean restart, an abandoned ("killed") instance whose
 * WAL was never checkpointed, rollback, transactional DDL, sequences and COPY FROM.
 */
class PersistenceTest {

    private static Connection connect(Memgres db) throws Exception {
        return DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
    }

    @Test
    void cleanRestartKeepsRowsSequencesAndTypes(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE items (id serial PRIMARY KEY, name text NOT NULL,"
                    + " price numeric(10,2), flag boolean, tags text[], meta jsonb, raw bytea)");
            s.execute("INSERT INTO items (name, price, flag, tags, meta, raw) VALUES"
                    + " ('alpha', 12.50, true, ARRAY['x','y'], '{\"k\":1}', '\\xdeadbeef'::bytea),"
                    + " ('beta', 7.25, false, ARRAY['z'], '{\"k\":2}', '\\x00'::bytea),"
                    + " ('gamma', NULL, NULL, NULL, NULL, NULL)");
            s.execute("UPDATE items SET name = 'beta-2' WHERE name = 'beta'");
            s.execute("DELETE FROM items WHERE name = 'gamma'");
        }
        a.close();

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT id, name, price, flag, tags, meta, raw FROM items ORDER BY id")) {
                while (rs.next()) {
                    rows.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4)
                            + "|" + rs.getString(5) + "|" + rs.getString(6) + "|" + hex(rs.getBytes(7)));
                }
            }
            assertEquals(2, rows.size(), "rows after restart: " + rows);
            assertTrue(rows.get(0).startsWith("1|alpha|12.50|t|{x,y}|{\"k\": 1}|deadbeef"), rows.get(0));
            assertTrue(rows.get(1).startsWith("2|beta-2|7.25|f|{z}|{\"k\": 2}|00"), rows.get(1));

            // The serial sequence must continue after the restart: three ids were consumed (the
            // third row was deleted, which does not reclaim its id), so the next one is 4 - not 1.
            try (ResultSet rs = s.executeQuery("INSERT INTO items (name) VALUES ('delta') RETURNING id")) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }
        }
        b.close();
    }

    @Test
    void killedInstanceLosesNothingCommitted(@TempDir Path dir) throws Exception {
        // Instance A is never closed: it stands in for a process killed with SIGKILL. Everything
        // that returned to the client must be readable by instance B from disk alone.
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (id int PRIMARY KEY, label text)");
            s.execute("INSERT INTO t VALUES (1, 'autocommit')");
            s.execute("BEGIN");
            s.execute("INSERT INTO t VALUES (2, 'tx-1')");
            s.execute("INSERT INTO t VALUES (3, 'tx-2')");
            s.execute("COMMIT");
            s.execute("UPDATE t SET label = 'tx-2-updated' WHERE id = 3");
        }
        a.abandon(); // stands in for a process killed before a clean shutdown

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT id, label FROM t ORDER BY id")) {
                while (rs.next()) rows.add(rs.getInt(1) + "=" + rs.getString(2));
            }
            assertEquals(List.of("1=autocommit", "2=tx-1", "3=tx-2-updated"), rows);
        }
        b.close();
    }

    @Test
    void rollbackIsNotPersistedAndTransactionalDdlIs(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE q (id int)");
            s.execute("BEGIN");
            s.execute("INSERT INTO q VALUES (1)");
            s.execute("ROLLBACK");
            s.execute("BEGIN");
            s.execute("INSERT INTO q VALUES (2)");
            s.execute("COMMIT");
            s.execute("BEGIN");
            s.execute("ALTER TABLE q ADD COLUMN note text");
            s.execute("INSERT INTO q VALUES (3, 'x')");
            s.execute("COMMIT");
        }
        a.abandon(); // rely on the write-ahead log alone for the committed DDL + rows

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT id, note FROM q ORDER BY id")) {
                while (rs.next()) rows.add(rs.getInt(1) + "=" + rs.getString(2));
            }
            assertEquals(List.of("2=null", "3=x"), rows);
        }
        b.close();
    }

    @Test
    void copyFromIsPersisted(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE c (id int, v text)");
            CopyManager cm = c.unwrap(PGConnection.class).getCopyAPI();
            cm.copyIn("COPY c (id, v) FROM STDIN", new StringReader("10\tten\n20\ttwenty\n"));
        }
        a.abandon(); // stands in for a process killed before a clean shutdown

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT count(*), min(v), max(id) FROM c")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals("ten", rs.getString(2));
                assertEquals(20, rs.getInt(3));
            }
        }
        b.close();
    }

    @Test
    void realKilledProcessLosesNothingCommitted(@TempDir Path dir) throws Exception {
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isEmpty()) cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", cp,
                PersistenceKillMain.class.getName(), dir.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes());
        int code = proc.waitFor();
        assertTrue(out.contains("READY"), "child output: " + out);
        assertEquals(9, code, "child exit code: " + code + " out=" + out);

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            List<String> rows = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT id, v FROM k ORDER BY id")) {
                while (rs.next()) rows.add(rs.getInt(1) + "=" + rs.getString(2));
            }
            assertEquals(List.of("1=one", "2=two", "3=three"), rows);
        }
        b.close();
    }

    @Test
    void tinyCheckpointThresholdRepeatedCheckpointsStayCorrect(@TempDir Path dir) throws Exception {
        // A 1-byte threshold forces a checkpoint after every frame: the WAL is repeatedly
        // rewritten and truncated, and a kill right after must still recover everything.
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).walCheckpointBytes(1).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE m (id int PRIMARY KEY, v text)");
            for (int i = 1; i <= 20; i++) {
                s.execute("INSERT INTO m VALUES (" + i + ", 'v" + i + "')");
            }
            s.execute("DELETE FROM m WHERE id % 2 = 0");
            s.execute("UPDATE m SET v = v || '!' WHERE id = 1");
        }
        a.abandon(); // stands in for a process killed before a clean shutdown

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT count(*), min(id), max(id) FROM m")) {
                assertTrue(rs.next());
                assertEquals(10, rs.getInt(1));
                assertEquals(1, rs.getInt(2));
                assertEquals(19, rs.getInt(3));
            }
            try (ResultSet rs = s.executeQuery("SELECT v FROM m WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("v1!", rs.getString(1));
            }
        }
        b.close();
    }

    @Test
    void searchPathSessionSettingIsReplayedAroundDdl(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA app");
            s.execute("SET search_path TO app");
            // Unqualified name: lands in app only because search_path was set in an earlier
            // autocommit statement, which must therefore be part of the replayed DDL stream.
            s.execute("CREATE TABLE t (id int, v text)");
            s.execute("INSERT INTO t VALUES (1, 'in-app')");
        }
        a.abandon(); // stands in for a process killed before a clean shutdown

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT v FROM app.t WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("in-app", rs.getString(1));
            }
        }
        b.close();
    }

    private static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }
}
