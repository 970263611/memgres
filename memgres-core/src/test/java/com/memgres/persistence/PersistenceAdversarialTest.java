package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;
import com.memgres.core.Memgres;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Adversarial durability tests: scenarios the first persistence suite never exercised -
 * two-phase commit, replay context (search_path), materialized views, quoted identifiers, value
 * types, COPY inside transactions, failed statements, large objects, WAL damage, and competing
 * writers.
 */
class PersistenceAdversarialTest {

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

    // ------------------------------------------------------------------------------------------
    // Two-phase commit
    // ------------------------------------------------------------------------------------------

    @Test
    void commitPreparedTransactionIsDurable(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).build().start();
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE p2 (id int, v text)");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO p2 VALUES (1, 'prepared')");
            exec(c, "PREPARE TRANSACTION 'g1'");
            exec(c, "COMMIT PREPARED 'g1'");
        }
        // No a.close(): the committed prepared transaction must already be on disk.
        a.abandon();
        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).build().start();
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|prepared"), rows(c, "SELECT id, v FROM p2 ORDER BY id"));
        }
        b.close();
    }

    @Test
    void uncommittedPreparedTransactionLeavesNoRowsAfterCrash(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).build().start();
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE p3 (id int, v text)");
            exec(c, "INSERT INTO p3 VALUES (1, 'committed')");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO p3 VALUES (2, 'only-prepared')");
            exec(c, "PREPARE TRANSACTION 'g2'");
        }
        // The prepared-but-not-committed transaction must not reappear as committed data.
        a.abandon();
        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .maxPreparedTransactions(10).build().start();
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|committed"), rows(c, "SELECT id, v FROM p3 ORDER BY id"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Replay context: search_path
    // ------------------------------------------------------------------------------------------

    @Test
    void searchPathFromOneSessionDoesNotMisplaceAnotherSessionsDdl(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c1 = connect(a); Connection c2 = connect(a)) {
            exec(c1, "CREATE SCHEMA app2");
            exec(c1, "SET search_path TO app2");
            exec(c1, "CREATE TABLE in_app2 (id int)");
            exec(c1, "INSERT INTO in_app2 VALUES (1)");
            // c2 keeps the default search_path: its unqualified table belongs to public.
            exec(c2, "CREATE TABLE in_public2 (id int, v text)");
            exec(c2, "INSERT INTO in_public2 VALUES (1, 'pub')");
        }
        // No a.close().
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM app2.in_app2"));
            assertEquals(List.of("1|pub"), rows(c, "SELECT id, v FROM public.in_public2"));
        }
        b.close();
    }

    @Test
    void discardAllEndingSearchPathDoesNotLeakIntoReplay(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA app3");
            exec(c, "SET search_path TO app3");
            exec(c, "CREATE TABLE t_app3 (id int)");
            exec(c, "DISCARD ALL");
            exec(c, "CREATE TABLE t_public3 (id int, v text)");
            exec(c, "INSERT INTO t_public3 VALUES (7, 'seven')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("7|seven"), rows(c, "SELECT id, v FROM public.t_public3"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Materialized views
    // ------------------------------------------------------------------------------------------

    @Test
    void materializedViewContentsSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE mvbase (id int, v text)");
            exec(c, "INSERT INTO mvbase VALUES (1,'a'),(2,'b'),(3,'c')");
            exec(c, "CREATE MATERIALIZED VIEW mv1 AS SELECT id, v FROM mvbase");
            assertEquals(List.of("1|a", "2|b", "3|c"), rows(c, "SELECT id, v FROM mv1 ORDER BY id"));
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "2|b", "3|c"), rows(c, "SELECT id, v FROM mv1 ORDER BY id"));
        }
        b.close();
    }

    @Test
    void staleMaterializedViewStaysStaleAcrossRestart(@TempDir Path dir) throws Exception {
        // A materialized view is a snapshot: base-table changes after the last REFRESH must not
        // silently make the view look refreshed after a restart.
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE mvbase2 (id int, v text)");
            exec(c, "INSERT INTO mvbase2 VALUES (1,'a')");
            exec(c, "CREATE MATERIALIZED VIEW mv2 AS SELECT id, v FROM mvbase2");
            exec(c, "INSERT INTO mvbase2 VALUES (2,'b')");
            exec(c, "REFRESH MATERIALIZED VIEW mv2");
            exec(c, "INSERT INTO mvbase2 VALUES (3,'c')");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|a", "2|b"), rows(c, "SELECT id, v FROM mv2 ORDER BY id"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Identifiers
    // ------------------------------------------------------------------------------------------

    @Test
    void quotedMixedCaseAndUnicodeIdentifiersSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SCHEMA \"My Schema\"");
            exec(c, "CREATE TABLE \"My Schema\".\"Odd Table\" (\"Id\" int PRIMARY KEY, \"Select\" text, \"名字\" text)");
            exec(c, "INSERT INTO \"My Schema\".\"Odd Table\" VALUES (1, 'x', '值')");
            exec(c, "CREATE TABLE \"User\" (\"ID\" int)");
            exec(c, "INSERT INTO \"User\" VALUES (9)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|x|值"),
                    rows(c, "SELECT \"Id\", \"Select\", \"名字\" FROM \"My Schema\".\"Odd Table\""));
            assertEquals(List.of("9"), rows(c, "SELECT \"ID\" FROM \"User\""));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Values: every type round-trips through disk
    // ------------------------------------------------------------------------------------------

    @Test
    void valueTypesRoundTripThroughDisk(@TempDir Path dir) throws Exception {
        String[] cols = {
                "i int", "bi bigint", "n numeric", "n2 numeric(12,4)", "r real", "d double precision",
                "b boolean", "t text", "vc varchar(20)", "ch char(6)", "ba bytea", "u uuid",
                "dt date", "tm time", "ts timestamp", "tstz timestamptz", "iv interval",
                "jb jsonb", "j json", "ia int[]", "ta text[]", "tsa timestamp[]"
        };
        String[] inserts = {
                "INSERT INTO types VALUES ("
                        + "1, 1, 9223372036854775807, 12345678901234567890.123456789, 42.5000, 3.1415927,"
                        + " 1.7976931348623157e308, true, 'a''b\"c\\\\d', 'vc', 'ab',"
                        + " '\\x00ff5c'::bytea, '123e4567-e89b-12d3-a456-426614174000',"
                        + " '2024-02-29', '23:59:59.123456', '2024-01-02 03:04:05.654321',"
                        + " '2024-01-02 03:04:05.654321+05:30', '1 year 2 mons 3 days 04:05:06.789',"
                        + " '{\"a\":[1,null,\"x\"]}'::jsonb, '{\"k\":\"v\"}'::json,"
                        + " ARRAY[1,NULL,3], ARRAY['a,b','c\"d','NULL','',E'x\\\\y',NULL],"
                        + " ARRAY['2024-01-02 03:04:05'::timestamp])",
                "INSERT INTO types VALUES ("
                        + "-5, -5, -1, 0, -3.2500, '-Infinity'::real, 'NaN'::double precision,"
                        + " false, E'line1\\nline2\\ttab', '', NULL,"
                        + " '\\x'::bytea, NULL,"
                        + " 'infinity'::date, '00:00:00', '1970-01-01 00:00:00',"
                        + " '1999-12-31 23:59:59-08:00', '-1 mons +2 days',"
                        + " '{}'::jsonb, 'null'::json, '{}'::int[], '{}'::text[], NULL)",
                "INSERT INTO types VALUES ("
                        + "0, 0, 0, 'NaN'::numeric, 0, 'NaN'::real, '-0.0'::double precision,"
                        + " NULL, '中文😀', NULL, NULL, NULL,"
                        + " NULL, '0044-03-15 BC'::date, NULL, 'infinity'::timestamp, NULL, NULL,"
                        + " NULL, NULL, NULL, NULL, NULL)"
        };
        String select = "SELECT id, " + String.join(", ",
                "i", "bi", "n", "n2", "r", "d", "b", "t", "vc", "ch", "ba", "u",
                "dt", "tm", "ts", "tstz", "iv", "jb", "j", "ia", "ta", "tsa")
                + " FROM types ORDER BY id";
        List<String> before;
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "SET TIME ZONE 'UTC'");
            exec(c, "CREATE TABLE types (id int, " + String.join(", ", cols) + ")");
            for (String ins : inserts) exec(c, ins);
            before = rows(c, select);
            assertEquals(3, before.size(), "local rows: " + before);
        }
        // No a.close(): only the WAL carries the data.
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            exec(c, "SET TIME ZONE 'UTC'");
            List<String> after = rows(c, select);
            assertEquals(before, after);
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Transactions and failures
    // ------------------------------------------------------------------------------------------

    @Test
    void savepointRollbackPersistsOnlyCommittedRows(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE sp (id int PRIMARY KEY, v text)");
            exec(c, "BEGIN");
            exec(c, "INSERT INTO sp VALUES (1,'keep')");
            exec(c, "SAVEPOINT s1");
            exec(c, "INSERT INTO sp VALUES (2,'drop')");
            exec(c, "ROLLBACK TO SAVEPOINT s1");
            exec(c, "INSERT INTO sp VALUES (3,'keep-too')");
            exec(c, "COMMIT");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|keep", "3|keep-too"), rows(c, "SELECT id, v FROM sp ORDER BY id"));
        }
        b.close();
    }

    @Test
    void failedStatementLeavesNoPartialRowsButKeepsConsumedSequence(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE fs (id serial PRIMARY KEY, v text UNIQUE)");
            exec(c, "INSERT INTO fs (v) VALUES ('ok1')");
            // Multi-row insert fails on the second row: the first must not linger in memory or on disk.
            try {
                exec(c, "INSERT INTO fs (v) VALUES ('ok2'), ('ok1')");
                fail("expected unique violation");
            } catch (Exception expected) {
                // expected
            }
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|ok1"), rows(c, "SELECT id, v FROM fs ORDER BY id"));
            // nextval is never rolled back: the failed insert consumed 2 and 3.
            String next = scalar(c, "INSERT INTO fs (v) VALUES ('ok3') RETURNING id");
            assertEquals("4", next);
        }
        b.close();
    }

    @Test
    void copyInsideTransactionRespectsRollbackAndCommit(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE ct (id int PRIMARY KEY, v text)");
            CopyManager cm = c.unwrap(PGConnection.class).getCopyAPI();
            // COPY inside an explicit transaction that is then rolled back: nothing may persist.
            exec(c, "BEGIN");
            cm.copyIn("COPY ct (id, v) FROM STDIN", new StringReader("1\tone\n2\ttwo\n"));
            exec(c, "ROLLBACK");
            // COPY inside a transaction that commits: rows must survive a crash.
            exec(c, "BEGIN");
            cm.copyIn("COPY ct (id, v) FROM STDIN", new StringReader("3\tthree\n"));
            exec(c, "COMMIT");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("3|three"), rows(c, "SELECT id, v FROM ct ORDER BY id"));
        }
        b.close();
    }

    @Test
    void failedCopyLeavesNoPartialRowsOnDisk(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE fc (id int PRIMARY KEY, v text)");
            CopyManager cm = c.unwrap(PGConnection.class).getCopyAPI();
            cm.copyIn("COPY fc (id, v) FROM STDIN", new StringReader("1\tone\n"));
            try {
                cm.copyIn("COPY fc (id, v) FROM STDIN", new StringReader("2\ttwo\n1\tdup\n"));
                fail("expected unique violation");
            } catch (Exception expected) {
                // expected
            }
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM fc ORDER BY id"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Large objects and sequences
    // ------------------------------------------------------------------------------------------

    @Test
    void largeObjectsSurviveRestart(@TempDir Path dir) throws Exception {
        String oid;
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            oid = scalar(c, "SELECT lo_from_bytea(4242, '\\xdeadbeef'::bytea)");
            assertEquals("4242", oid);
            exec(c, "SELECT lo_put(4242, 2, '\\x0102'::bytea)");
            assertEquals("\\xdead0102", scalar(c, "SELECT lo_get(4242)"));
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("\\xdead0102", scalar(c, "SELECT lo_get(4242)"));
            exec(c, "SELECT lo_unlink(4242)");
        }
        b.abandon();
        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            try {
                rows(c, "SELECT lo_get(4242)");
                fail("unlinked large object still present after restart");
            } catch (Exception expected) {
                assertTrue(String.valueOf(expected.getMessage()).contains("does not exist"), expected.getMessage());
            }
        }
        c2.close();
    }

    @Test
    void sequencesAdvanceAcrossRestartEvenWhenTheirTransactionRollsBack(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE SEQUENCE sq1");
            assertEquals("1", scalar(c, "SELECT nextval('sq1')"));
            exec(c, "BEGIN");
            assertEquals("2", scalar(c, "SELECT nextval('sq1')"));
            exec(c, "ROLLBACK");
            exec(c, "SELECT setval('sq1', 40)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals("41", scalar(c, "SELECT nextval('sq1')"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Schema objects: views, triggers, enums, domains, truncate
    // ------------------------------------------------------------------------------------------

    @Test
    void viewTriggerEnumAndDomainSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TYPE mood AS ENUM ('sad','ok','happy')");
            exec(c, "CREATE DOMAIN posint AS int CHECK (VALUE > 0)");
            exec(c, "CREATE TABLE pp (id int, m mood, v posint)");
            exec(c, "INSERT INTO pp VALUES (1, 'happy', 5)");
            exec(c, "CREATE VIEW ppv AS SELECT id, m FROM pp");
            exec(c, "CREATE FUNCTION pp_bump() RETURNS trigger AS $$ BEGIN NEW.v := NEW.v + 1; RETURN NEW; END; $$ LANGUAGE plpgsql");
            exec(c, "CREATE TRIGGER pp_t BEFORE INSERT ON pp FOR EACH ROW EXECUTE FUNCTION pp_bump()");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|happy"), rows(c, "SELECT id, m FROM ppv"));
            assertTrue(rows(c, "SELECT id FROM pp WHERE m = 'sad'").isEmpty());
            String iv = scalar(c, "SELECT v FROM pp WHERE id = 1");
            assertEquals("5", iv);
            // The trigger and the domain must both still be enforced on new writes.
            exec(c, "INSERT INTO pp VALUES (2, 'ok', 9)");
            assertEquals("10", scalar(c, "SELECT v FROM pp WHERE id = 2"));
            try {
                exec(c, "INSERT INTO pp VALUES (3, 'ok', -1)");
                fail("domain check not re-enforced after restart");
            } catch (Exception expected) {
                // expected
            }
        }
        b.close();
    }

    @Test
    void truncateAndDropRecreateSurviveRestart(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE tr (id int)");
            exec(c, "INSERT INTO tr VALUES (1),(2),(3)");
            exec(c, "TRUNCATE tr");
            exec(c, "INSERT INTO tr VALUES (9)");
            exec(c, "CREATE TABLE dr (v text)");
            exec(c, "INSERT INTO dr VALUES ('first')");
            exec(c, "DROP TABLE dr");
            exec(c, "CREATE TABLE dr (v text)");
            exec(c, "INSERT INTO dr VALUES ('second')");
            exec(c, "CREATE TABLE cas AS SELECT id FROM tr");
            exec(c, "INSERT INTO cas VALUES (100)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("9"), rows(c, "SELECT id FROM tr ORDER BY id"));
            assertEquals(List.of("second"), rows(c, "SELECT v FROM dr"));
            assertEquals(List.of("9", "100"), rows(c, "SELECT id FROM cas ORDER BY id"));
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Protocol paths
    // ------------------------------------------------------------------------------------------

    @Test
    void preparedStatementAndMultiStatementQueryArePersisted(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE pr (id int PRIMARY KEY, v text)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO pr (id, v) VALUES (?, ?)")) {
                ps.setInt(1, 1);
                ps.setString(2, "via-prepared");
                ps.executeUpdate();
            }
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO pr VALUES (2, 'multi-a'); INSERT INTO pr VALUES (3, 'multi-b')");
            }
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|via-prepared", "2|multi-a", "3|multi-b"),
                    rows(c, "SELECT id, v FROM pr ORDER BY id"));
        }
        b.close();
    }

    @Test
    void temporaryTablesAreNeitherRestoredNorBreakingReplay(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE keep (id int)");
            exec(c, "INSERT INTO keep VALUES (1)");
            exec(c, "CREATE TEMP TABLE scratch (x int)");
            exec(c, "INSERT INTO scratch VALUES (1),(2)");
            exec(c, "CREATE TEMP TABLE keep (x int)");
        }
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM keep"));
            exec(c, "CREATE TEMP TABLE scratch (x int)");
        }
        b.close();
    }

    // ------------------------------------------------------------------------------------------
    // Disk damage
    // ------------------------------------------------------------------------------------------

    @Test
    void garbageAppendedToWalIsDiscardedAndFurtherWritesPersist(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE g (id int)");
            exec(c, "INSERT INTO g VALUES (1),(2)");
        }
        // No close: WAL holds the frames. Simulate a torn/scribbled tail.
        Path wal = dir.resolve("pgcache.wal");
        Files.write(wal, new byte[]{0x50, 0x47, 0x4c, 0x47, 9, 9, 9, 9, 1, 2, 3}, StandardOpenOption.APPEND);

        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1", "2"), rows(c, "SELECT id FROM g ORDER BY id"));
            exec(c, "INSERT INTO g VALUES (3)");
        }
        // b was closed cleanly -> checkpoint. Kill instead: open again without closing after a kill-like dump.
        b.abandon();
        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1", "2", "3"), rows(c, "SELECT id FROM g ORDER BY id"));
        }
        c2.close();
    }

    @Test
    void truncatedLastFrameIsDroppedWithoutLosingEarlierCommits(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE tw (id int, v text)");
            exec(c, "INSERT INTO tw VALUES (1,'first')");
            exec(c, "INSERT INTO tw VALUES (2,'second')");
        }
        Path wal = dir.resolve("pgcache.wal");
        byte[] bytes = Files.readAllBytes(wal);
        // Cut a few bytes off the final frame, as a kill mid-write would.
        Files.write(wal, Arrays.copyOf(bytes, bytes.length - 5), StandardOpenOption.TRUNCATE_EXISTING);

        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            List<String> r = rows(c, "SELECT id, v FROM tw ORDER BY id");
            // The first transaction must be intact; the torn last one is either fully there or absent.
            assertTrue(r.size() >= 1 && r.get(0).equals("1|first"), "first commit lost: " + r);
            assertTrue(r.size() <= 2, "unexpected rows: " + r);
            exec(c, "INSERT INTO tw VALUES (9,'after-repair')");
        }
        b.abandon();
        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            List<String> r = rows(c, "SELECT id, v FROM tw ORDER BY id");
            assertTrue(r.contains("9|after-repair"), "write after repair lost: " + r);
        }
        c2.close();
    }

    @Test
    void leftoverCheckpointTempFileIsIgnored(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE lt (id int)");
            exec(c, "INSERT INTO lt VALUES (1)");
        }
        a.close();
        Files.write(dir.resolve("pgcache.ckpt.tmp"), "half written garbage".getBytes(StandardCharsets.UTF_8));

        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM lt"));
        }
        b.close();
    }

    @Test
    void oldWalFramesAlreadyInCheckpointAreSkipped(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE sk (id int, v text)");
            exec(c, "INSERT INTO sk VALUES (1,'one')");
        }
        Path wal = dir.resolve("pgcache.wal");
        byte[] walBefore = Files.readAllBytes(wal);
        // Closing checkpoints. Frames at or below the previous checkpoint's LSN stay in the WAL
        // as a fallback for a damaged current checkpoint; put the older frames back as well to
        // imitate a kill between the checkpoint rename and the WAL trim.
        a.close();
        assertTrue(Files.size(wal) > 0, "WAL keeps the frames needed by the fallback checkpoint");

        Files.write(wal, walBefore);
        a.abandon();
        Memgres b = open(dir);
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one"), rows(c, "SELECT id, v FROM sk"));
            exec(c, "INSERT INTO sk VALUES (2,'two')");
        }
        b.abandon();
        Memgres c2 = open(dir);
        try (Connection c = connect(c2)) {
            assertEquals(List.of("1|one", "2|two"), rows(c, "SELECT id, v FROM sk ORDER BY id"));
        }
        c2.close();
    }

    @Test
    void secondInstanceOnSameDirectoryIsRejected(@TempDir Path dir) throws Exception {
        Memgres a = open(dir);
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE lk (id int)");
            exec(c, "INSERT INTO lk VALUES (1)");
        }
        try {
            Memgres second = open(dir);
            // Starting must not silently share (and corrupt) a live data directory.
            second.close();
            fail("second instance opened a live data directory");
        } catch (RuntimeException expected) {
            assertFalse(String.valueOf(expected.getMessage()).isEmpty());
        }
        // The first instance must still work and its data remain intact.
        try (Connection c = connect(a)) {
            assertEquals(List.of("1"), rows(c, "SELECT id FROM lk"));
        }
        a.close();
    }
}
