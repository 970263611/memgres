package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Second-wave durability probes: replay context edge cases, row-shape changes, identity and enum
 * arrays, materialized views across checkpoints, multi-statement DDL, and concurrent committers.
 */
class PersistenceEdgeTest {

    private static Connection connect(Memgres db) throws Exception {
        return DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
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

    private static String scalar(Connection c, String sql) throws Exception {
        List<String> r = rows(c, sql);
        return r.isEmpty() ? null : r.get(0);
    }

    @Test
    void quotedSchemaInSearchPathReplays(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA \"My Space\"");
            exec(c, "SET search_path TO \"My Space\"");
            exec(c, "CREATE TABLE \"Odd Tbl\" (id int, v text)");
            exec(c, "INSERT INTO \"Odd Tbl\" VALUES (1, 'quoted')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|quoted"), rows(c, "SELECT id, v FROM \"My Space\".\"Odd Tbl\""));
        }
        b.close();
    }

    @Test
    void multiSchemaSearchPathReplaysInOrder(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA s1");
            exec(c, "SET search_path TO s1, public");
            exec(c, "CREATE TABLE t_two (id int)");
            exec(c, "INSERT INTO t_two VALUES (2)");
            exec(c, "RESET search_path");
            exec(c, "CREATE TABLE t_one (id int)");
            exec(c, "INSERT INTO t_one VALUES (1)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("2"), rows(c, "SELECT id FROM s1.t_two"));
            assertEquals(List.of("1"), rows(c, "SELECT id FROM public.t_one"));
            assertEquals("t", scalar(c, "SELECT to_regclass('public.t_two') IS NULL"));
        }
        b.close();
    }

    @Test
    void transactionalSearchPathIsAttachedToEachDdl(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA txsp");
            exec(c, "CREATE SCHEMA txsp2");
            exec(c, "BEGIN");
            exec(c, "SET LOCAL search_path TO txsp");
            exec(c, "CREATE TABLE a_tbl (id int)");
            exec(c, "INSERT INTO a_tbl VALUES (1)");
            exec(c, "SET LOCAL search_path TO txsp2");
            exec(c, "CREATE TABLE b_tbl (id int)");
            exec(c, "INSERT INTO b_tbl VALUES (2)");
            exec(c, "COMMIT");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM txsp.a_tbl"));
            assertEquals(List.of("2"), rows(c, "SELECT id FROM txsp2.b_tbl"));
        }
        b.close();
    }

    @Test
    void rolledBackDdlAndLocalSearchPathLeaveNothing(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA rb");
            exec(c, "BEGIN");
            exec(c, "SET LOCAL search_path TO rb");
            exec(c, "CREATE TABLE gone (id int)");
            exec(c, "INSERT INTO gone VALUES (1)");
            exec(c, "ROLLBACK");
            exec(c, "CREATE TABLE stay (id int)");
            exec(c, "INSERT INTO stay VALUES (9)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("9"), rows(c, "SELECT id FROM public.stay"));
            assertEquals("t", scalar(c, "SELECT to_regclass('rb.gone') IS NULL"));
        }
        b.close();
    }

    @Test
    void droppedColumnRowsSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE dc (a int, b text, c int)");
            exec(c, "INSERT INTO dc VALUES (1, 'x', 3)");
            exec(c, "ALTER TABLE dc DROP COLUMN b");
            exec(c, "INSERT INTO dc VALUES (2, 4)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|3", "2|4"), rows(c, "SELECT a, c FROM dc ORDER BY a"));
        }
        b.close();
    }

    @Test
    void addColumnWithDefaultBackfillsOldRowsAcrossRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE ac (id int)");
            exec(c, "INSERT INTO ac VALUES (1), (2)");
            exec(c, "ALTER TABLE ac ADD COLUMN v text DEFAULT 'd'");
            exec(c, "UPDATE ac SET v = 'u' WHERE id = 1");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|u", "2|d"), rows(c, "SELECT id, v FROM ac ORDER BY id"));
        }
        b.close();
    }

    @Test
    void renameTableAndColumnReplayBeforeRowImages(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE rn (a int, b text)");
            exec(c, "INSERT INTO rn VALUES (1, 'one')");
            exec(c, "ALTER TABLE rn RENAME TO rn2");
            exec(c, "ALTER TABLE rn2 RENAME COLUMN b TO bb");
            exec(c, "INSERT INTO rn2 VALUES (2, 'two')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one", "2|two"), rows(c, "SELECT a, bb FROM rn2 ORDER BY a"));
            assertEquals("t", scalar(c, "SELECT to_regclass('rn') IS NULL"));
        }
        b.close();
    }

    @Test
    void identityColumnContinuesAfterRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE idn (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v text)");
            exec(c, "INSERT INTO idn (v) VALUES ('a'), ('b')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "INSERT INTO idn (v) VALUES ('c')");
            assertEquals(List.of("1|a", "2|b", "3|c"), rows(c, "SELECT id, v FROM idn ORDER BY id"));
        }
        b.close();
    }

    @Test
    void enumArrayAndDomainArraySurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TYPE color AS ENUM ('red', 'green', 'blue')");
            exec(c, "CREATE DOMAIN smallint_pos AS int CHECK (VALUE > 0)");
            exec(c, "CREATE TABLE ea (id int, cs color[], ds smallint_pos[])");
            exec(c, "INSERT INTO ea VALUES (1, ARRAY['red','blue']::color[], ARRAY[1,2]::smallint_pos[])");
            exec(c, "INSERT INTO ea VALUES (2, NULL, '{}')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|{red,blue}|{1,2}", "2|null|{}"),
                    rows(c, "SELECT id, cs, ds FROM ea ORDER BY id"));
        }
        b.close();
    }

    @Test
    void materializedViewSurvivesCheckpointAndNoDataFlag(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).walCheckpointBytes(1).build().start();
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE mvb (id int)");
            exec(c, "INSERT INTO mvb VALUES (1), (2)");
            exec(c, "CREATE MATERIALIZED VIEW mv_ck AS SELECT id FROM mvb");
            exec(c, "INSERT INTO mvb VALUES (3)");
            exec(c, "REFRESH MATERIALIZED VIEW mv_ck");
            exec(c, "CREATE MATERIALIZED VIEW mv_nodata AS SELECT id FROM mvb WITH NO DATA");
        }
        a.abandon();
        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).walCheckpointBytes(1).build().start();
        try (Connection c = connect(b)) {
            assertEquals(List.of("1", "2", "3"), rows(c, "SELECT id FROM mv_ck ORDER BY id"));
            try {
                rows(c, "SELECT id FROM mv_nodata");
                fail("unpopulated materialized view returned rows after restart");
            } catch (Exception expected) {
                assertTrue(String.valueOf(expected.getMessage()).contains("not been populated")
                        || String.valueOf(expected.getMessage()).contains("55000")
                        || String.valueOf(expected.getMessage()).toLowerCase().contains("refresh"), expected.getMessage());
            }
            // Refresh after restart must make the unpopulated view usable again.
            exec(c, "REFRESH MATERIALIZED VIEW mv_nodata");
            assertEquals(List.of("1", "2", "3"), rows(c, "SELECT id FROM mv_nodata ORDER BY id"));
        }
        b.close();
    }

    @Test
    void multiStatementBatchDdlAndRowsPersist(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE ms1 (id int); INSERT INTO ms1 VALUES (1);"
                    + " CREATE TABLE ms2 AS SELECT * FROM ms1; INSERT INTO ms2 VALUES (2)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM ms1"));
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM ms2 ORDER BY id"));
        }
        b.close();
    }

    @Test
    void concurrentCommittersLoseNoRowsAcrossCrash(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection setup = connect(a)) {
            exec(setup, "CREATE TABLE conc (worker int, n int, v text, PRIMARY KEY (worker, n))");
        }
        int workers = 4;
        int perWorker = 40;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            final int worker = w;
            futures.add(pool.submit(() -> {
                try (Connection c = connect(a)) {
                    start.await(10, TimeUnit.SECONDS);
                    for (int n = 0; n < perWorker; n++) {
                        if (n % 10 == 0) exec(c, "BEGIN");
                        exec(c, "INSERT INTO conc VALUES (" + worker + ", " + n + ", 'w" + worker + "-" + n + "')");
                        if (n % 10 == 9) exec(c, "COMMIT");
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(String.valueOf(workers * perWorker), scalar(c, "SELECT count(*) FROM conc"));
            assertEquals(String.valueOf(workers * perWorker), scalar(c, "SELECT count(DISTINCT worker || ':' || n) FROM conc"));
        }
        b.close();
    }
}
