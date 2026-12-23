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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Semantic equivalence of DDL history compaction: after aggressive pruning of dead objects and
 * repeated checkpoint rotations plus crashes, every live schema object, its shape, its data and
 * its behaviour must be identical to the uncompacted history.
 */
class PersistenceDdlCompactionSemanticsTest {

    private static final long CHECKPOINT_BYTES = 1024;

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .walCheckpointBytes(CHECKPOINT_BYTES).build().start();
    }

    private static void exec(Connection c, String... sqls) throws Exception {
        try (Statement s = c.createStatement()) {
            for (String sql : sqls) s.execute(sql);
        }
    }

    private static String scalar(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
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

    private static String checkpointPayload(Path dir) throws Exception {
        byte[] all = Files.readAllBytes(dir.resolve("pgcache.ckpt"));
        int len = ((all[16] & 0xff) << 24) | ((all[17] & 0xff) << 16)
                | ((all[18] & 0xff) << 8) | (all[19] & 0xff);
        return new String(all, 20, len, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void complexSchemaSurvivesCompactionChurnAndRepeatedCrashes(@TempDir Path dir) throws Exception {
        Memgres db = open(dir);
        Connection c = connect(db);
        try {
            exec(c,
                    "CREATE SCHEMA app",
                    "CREATE TYPE app.mood AS ENUM ('sad','ok','happy')",
                    "CREATE DOMAIN app.posint AS int CHECK (VALUE > 0)",
                    "CREATE SEQUENCE app.s1 START 10",
                    "CREATE TABLE app.base (id int PRIMARY KEY, m app.mood, d app.posint, note text)",
                    "CREATE INDEX idx_base_note ON app.base(note)",
                    "CREATE VIEW app.v_base AS SELECT id, note FROM app.base",
                    "CREATE MATERIALIZED VIEW app.mv_base AS SELECT id, note FROM app.base",
                    "CREATE FUNCTION app.bump() RETURNS trigger AS $$ BEGIN NEW.note := NEW.note || '!'; RETURN NEW; END; $$ LANGUAGE plpgsql",
                    "CREATE TRIGGER base_bump BEFORE INSERT ON app.base FOR EACH ROW EXECUTE FUNCTION app.bump()",
                    "COMMENT ON TABLE app.base IS 'keep me'",
                    "ALTER TABLE app.base ADD COLUMN extra text",
                    "INSERT INTO app.base VALUES (1, 'happy', 5, 'first', 'e1')",
                    "ALTER TABLE app.base DROP COLUMN extra",
                    "CREATE TABLE app.keep2 (id int PRIMARY KEY, label text)",
                    "INSERT INTO app.keep2 VALUES (1, 'keep')");
            for (int i = 0; i < 24; i++) {
                exec(c, "CREATE TABLE app.scratch_" + i + " (x int, y text)",
                        "INSERT INTO app.scratch_" + i + " VALUES (1, 'temp')",
                        "ALTER TABLE app.scratch_" + i + " ADD COLUMN z int",
                        "DROP TABLE app.scratch_" + i);
                if (i % 6 == 5) {
                    c.close();
                    db.abandon();
                    db = open(dir);
                    c = connect(db);
                }
            }
            exec(c, "INSERT INTO app.base VALUES (2, 'ok', 7, 'second')",
                    "INSERT INTO app.keep2 VALUES (2, 'also-keep')",
                    "REFRESH MATERIALIZED VIEW app.mv_base");
        } finally {
            c.close();
        }
        db.abandon();

        int lastSeq = 0;
        for (int round = 0; round < 3; round++) {
            Memgres check = open(dir);
            try (Connection cc = connect(check)) {
                assertEquals(List.of("1|happy|5|first!", "2|ok|7|second!"),
                        rows(cc, "SELECT id, m, d, note FROM app.base ORDER BY id"),
                        "round " + round + ": table rows and trigger behaviour");
                assertEquals(List.of("1|keep", "2|also-keep"),
                        rows(cc, "SELECT id, label FROM app.keep2 ORDER BY id"),
                        "round " + round + ": second table");
                assertEquals(List.of("1|first!", "2|second!"),
                        rows(cc, "SELECT id, note FROM app.v_base ORDER BY id"),
                        "round " + round + ": view contents");
                assertEquals(List.of("1|first!", "2|second!"),
                        rows(cc, "SELECT id, note FROM app.mv_base ORDER BY id"),
                        "round " + round + ": materialized view contents");
                int nextSeq = Integer.parseInt(scalar(cc, "SELECT nextval('app.s1')"));
                assertTrue(nextSeq > lastSeq,
                        "round " + round + ": sequence must advance across crashes");
                lastSeq = nextSeq;
                assertEquals("1", scalar(cc, "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_base_note'"),
                        "round " + round + ": index survives");
                assertEquals("1", scalar(cc, "SELECT count(*) FROM pg_trigger WHERE tgname = 'base_bump'"),
                        "round " + round + ": trigger survives");
                assertEquals("0", scalar(cc, "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'app' AND table_name = 'base' AND column_name = 'extra'"),
                        "round " + round + ": dropped column stays dropped");
                assertEquals("0", scalar(cc, "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'app' AND table_name LIKE 'scratch_%'"),
                        "round " + round + ": no scratch table resurrects");
            }
            if (round < 2) check.abandon();
            else check.close();
        }
        String payloadText = checkpointPayload(dir);
        assertTrue(payloadText.contains("app.base"), "checkpoint keeps live DDL");
        assertFalse(payloadText.contains("scratch_0"), "dead scratch DDL is compacted away");
        assertFalse(payloadText.contains("scratch_23"), "every generation of dead DDL is compacted away");
    }

    @Test
    void chainedViewDependenciesProtectTheirBaseTables(@TempDir Path dir) throws Exception {
        Memgres db = open(dir);
        try (Connection c = connect(db)) {
            exec(c,
                    "CREATE TABLE chain0 (id int PRIMARY KEY, v text)",
                    "CREATE VIEW chain1 AS SELECT id, v FROM chain0",
                    "CREATE VIEW chain2 AS SELECT id, v FROM chain1",
                    "CREATE VIEW chain3 AS SELECT id FROM chain2",
                    "INSERT INTO chain0 VALUES (7, 'deep')");
            for (int i = 0; i < 30; i++) {
                exec(c, "CREATE TABLE noise_" + i + " (x int)", "DROP TABLE noise_" + i);
            }
            exec(c, "INSERT INTO chain0 VALUES (8, 'deeper')");
        }
        db.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("7|deep", "8|deeper"), rows(c, "SELECT id, v FROM chain2 ORDER BY id"));
            assertEquals(List.of("7", "8"), rows(c, "SELECT id FROM chain3 ORDER BY id"));
            exec(c, "INSERT INTO chain0 VALUES (9, 'after-crash')");
            assertEquals("3", scalar(c, "SELECT count(*) FROM chain3"));
        }
        b.abandon();

        Memgres d = open(dir);
        try (Connection c = connect(d)) {
            assertEquals(List.of("7|deep", "8|deeper", "9|after-crash"),
                    rows(c, "SELECT id, v FROM chain2 ORDER BY id"));
        }
        d.close();
        String payloadText = checkpointPayload(dir);
        assertFalse(payloadText.contains("noise_0"), "dead noise DDL pruned");
        assertTrue(payloadText.contains("chain0"), "base table of a live view chain is protected");
    }

    @Test
    void renameAndRecreateChurnKeepsTheLatestShape(@TempDir Path dir) throws Exception {
        Memgres db = open(dir);
        try (Connection c = connect(db)) {
            exec(c, "CREATE TABLE shape (a int, b text)");
            for (int i = 0; i < 10; i++) {
                exec(c, "ALTER TABLE shape RENAME COLUMN b TO b" + i,
                        "ALTER TABLE shape RENAME COLUMN b" + i + " TO b",
                        "CREATE TABLE ephemeral (q int)",
                        "DROP TABLE ephemeral");
            }
            exec(c, "INSERT INTO shape VALUES (1, 'ok')",
                    "DROP TABLE shape",
                    "CREATE TABLE shape (id int PRIMARY KEY, label text, extra bool)",
                    "INSERT INTO shape VALUES (2, 'fresh', true)");
        }
        db.abandon();

        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("2|fresh|t"), rows(c, "SELECT id, label, extra FROM shape"));
            assertEquals("0", scalar(c, "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_name = 'shape' AND column_name = 'b'"));
            assertEquals("3", scalar(c, "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_name = 'shape'"));
        }
        b.close();
    }
}
