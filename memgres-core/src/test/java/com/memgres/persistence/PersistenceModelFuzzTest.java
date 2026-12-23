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
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Model-based durability fuzz. A seeded workload of mixed transactions (inserts, repeated
 * updates, primary-key moves, null transitions, insert-then-delete, delete-then-reinsert,
 * savepoint rollbacks, rolled-back transactions consuming sequence values, scratch DDL) runs
 * against an in-memory expected state. At seeded points the instance is abandoned - sometimes
 * with an open uncommitted transaction holding writes and a sequence value - and restarted on
 * the same directory. After every restart, and after every step, the database must match the
 * model exactly and the sequence must hand out the next unused value.
 *
 * <p>Checkpoints are forced continuously with a 3 KB WAL threshold so restarts have to combine a
 * current checkpoint, a previous checkpoint and retained WAL frames instead of replaying a single
 * uninterrupted log.</p>
 */
class PersistenceModelFuzzTest {

    private static final long WAL_THRESHOLD = 3072;

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static Memgres open(Path dir) {
        return Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                .walCheckpointBytes(WAL_THRESHOLD).build().start();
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

    private static List<String> dump(Connection c) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, v, n FROM fuzz ORDER BY id")) {
            while (rs.next()) {
                String v = rs.getString(2);
                out.add(rs.getInt(1) + "|" + (v == null ? "<NULL>" : v) + "|" + rs.getInt(3));
            }
        }
        return out;
    }

    private static void closeQuietly(Connection c) {
        try {
            if (c != null) c.close();
        } catch (Exception ignored) {
            // the server is about to be abandoned; a broken socket is expected
        }
    }

    /** Expected state: id -> {v, n}. */
    private static final class Model {
        final TreeMap<Integer, Object[]> rows = new TreeMap<>();
        long seq = 0;

        void put(int id, String v, int n) {
            rows.put(id, new Object[]{v, n});
        }

        void remove(int id) {
            rows.remove(id);
        }

        int n(int id) {
            return (Integer) rows.get(id)[1];
        }

        Integer anyId(Random rnd) {
            if (rows.isEmpty()) return null;
            List<Integer> ids = new ArrayList<>(rows.keySet());
            return ids.get(rnd.nextInt(ids.size()));
        }

        List<String> dump() {
            List<String> out = new ArrayList<>();
            for (Map.Entry<Integer, Object[]> e : rows.entrySet()) {
                Object[] r = e.getValue();
                out.add(e.getKey() + "|" + (r[0] == null ? "<NULL>" : r[0]) + "|" + r[1]);
            }
            return out;
        }
    }

    private static String lit(String s) {
        return s == null ? "NULL" : "'" + s.replace("'", "''") + "'";
    }

    private static final String[] VALUES = {
            "alpha", "a:b", "1:a", "2:ab", "x".repeat(70), "中文值", " spaced ",
            "line\nbreak", "tab\tsep", "colon:and|pipe", ""
    };

    private static String randValue(Random rnd) {
        if (rnd.nextInt(100) < 12) return null;
        return VALUES[rnd.nextInt(VALUES.length)] + "-" + rnd.nextInt(1000);
    }

    @Test
    void randomizedWorkloadMatchesModelAcrossRandomKills(@TempDir Path dir) throws Exception {
        for (int seed = 1; seed <= 4; seed++) {
            Path d = dir.resolve("seed" + seed);
            Files.createDirectories(d);
            Random rnd = new Random(seed * 7919L + 17);
            Model m = new Model();
            Memgres db = open(d);
            Connection c = connect(db);
            exec(c, "CREATE TABLE fuzz (id int PRIMARY KEY, v text, n int)",
                    "CREATE SEQUENCE fz_seq");
            int idGen = 1;

            for (int step = 0; step < 20; step++) {
                int op = rnd.nextInt(100);
                String where = "seed " + seed + " step " + step + " op " + op;

                if (op < 16) {
                    // transaction inserting 1..2 new rows, often updating one inserted row again
                    exec(c, "BEGIN");
                    List<Integer> added = new ArrayList<>();
                    int count = 1 + rnd.nextInt(2);
                    for (int k = 0; k < count; k++) {
                        int id = idGen++;
                        String v = randValue(rnd);
                        int n = rnd.nextInt(100);
                        exec(c, "INSERT INTO fuzz VALUES (" + id + ", " + lit(v) + ", " + n + ")");
                        m.put(id, v, n);
                        added.add(id);
                    }
                    if (rnd.nextInt(100) < 60) {
                        int id = added.get(rnd.nextInt(added.size()));
                        String nv = randValue(rnd);
                        exec(c, "UPDATE fuzz SET v = " + lit(nv) + ", n = n + 1 WHERE id = " + id);
                        m.put(id, nv, m.n(id) + 1);
                    }
                    exec(c, "COMMIT");
                } else if (op < 34) {
                    Integer id = m.anyId(rnd);
                    if (id != null) {
                        exec(c, "BEGIN");
                        String nv = randValue(rnd);
                        int inc = 1 + rnd.nextInt(5);
                        exec(c, "UPDATE fuzz SET v = " + lit(nv) + ", n = n + " + inc
                                + " WHERE id = " + id);
                        m.put(id, nv, m.n(id) + inc);
                        if (rnd.nextInt(100) < 55) {
                            String nv2 = randValue(rnd);
                            exec(c, "UPDATE fuzz SET v = " + lit(nv2) + " WHERE id = " + id);
                            m.put(id, nv2, m.n(id));
                        }
                        exec(c, "COMMIT");
                    }
                } else if (op < 44) {
                    Integer id = m.anyId(rnd);
                    if (id != null) {
                        exec(c, "BEGIN");
                        exec(c, "DELETE FROM fuzz WHERE id = " + id);
                        m.remove(id);
                        exec(c, "COMMIT");
                    }
                } else if (op < 52) {
                    // insert then delete the same row in one transaction
                    int id = idGen++;
                    exec(c, "BEGIN");
                    exec(c, "INSERT INTO fuzz VALUES (" + id + ", 'gone', 7)");
                    exec(c, "DELETE FROM fuzz WHERE id = " + id);
                    exec(c, "COMMIT");
                } else if (op < 60) {
                    // delete then reinsert the same primary key in one transaction
                    Integer id = m.anyId(rnd);
                    if (id != null) {
                        String nv = randValue(rnd);
                        int nn = rnd.nextInt(100);
                        exec(c, "BEGIN");
                        exec(c, "DELETE FROM fuzz WHERE id = " + id);
                        exec(c, "INSERT INTO fuzz VALUES (" + id + ", " + lit(nv) + ", " + nn + ")");
                        m.put(id, nv, nn);
                        exec(c, "COMMIT");
                    }
                } else if (op < 68) {
                    // insert, update, delete, reinsert the same id all in one transaction
                    int id = idGen++;
                    String nv = randValue(rnd);
                    int nn = rnd.nextInt(100);
                    exec(c, "BEGIN");
                    exec(c, "INSERT INTO fuzz VALUES (" + id + ", 'tmp', 0)");
                    exec(c, "UPDATE fuzz SET v = 'tmp2' WHERE id = " + id);
                    exec(c, "DELETE FROM fuzz WHERE id = " + id);
                    exec(c, "INSERT INTO fuzz VALUES (" + id + ", " + lit(nv) + ", " + nn + ")");
                    exec(c, "COMMIT");
                    m.put(id, nv, nn);
                } else if (op < 78) {
                    // savepoint rollback keeps only the work before the savepoint
                    Integer id = m.anyId(rnd);
                    if (id != null) {
                        exec(c, "BEGIN");
                        String v1 = randValue(rnd);
                        exec(c, "UPDATE fuzz SET v = " + lit(v1) + ", n = n + 1 WHERE id = " + id);
                        m.put(id, v1, m.n(id) + 1);
                        exec(c, "SAVEPOINT sp1");
                        exec(c, "UPDATE fuzz SET v = 'rolled-back', n = n + 50 WHERE id = " + id);
                        int extra = idGen++;
                        exec(c, "INSERT INTO fuzz VALUES (" + extra + ", 'rolled-back', 50)");
                        exec(c, "ROLLBACK TO SAVEPOINT sp1");
                        if (rnd.nextBoolean()) {
                            Integer id2 = m.anyId(rnd);
                            if (id2 != null) {
                                String v3 = randValue(rnd);
                                exec(c, "UPDATE fuzz SET v = " + lit(v3) + " WHERE id = " + id2);
                                m.put(id2, v3, m.n(id2));
                            }
                        }
                        exec(c, "COMMIT");
                    }
                } else if (op < 85) {
                    // rolled-back transaction: writes vanish, the consumed sequence value does not
                    Integer id = m.anyId(rnd);
                    exec(c, "BEGIN");
                    int extra = idGen++;
                    exec(c, "INSERT INTO fuzz VALUES (" + extra + ", 'rolled-back', 1)");
                    if (id != null) exec(c, "UPDATE fuzz SET v = 'rolled-back' WHERE id = " + id);
                    assertEquals(String.valueOf(m.seq + 1), scalar(c, "SELECT nextval('fz_seq')"), where);
                    m.seq++;
                    exec(c, "ROLLBACK");
                } else if (op < 90) {
                    // update the primary key itself
                    Integer id = m.anyId(rnd);
                    if (id != null) {
                        int newId = idGen++;
                        String nv = randValue(rnd);
                        exec(c, "BEGIN");
                        exec(c, "UPDATE fuzz SET id = " + newId + ", v = " + lit(nv)
                                + " WHERE id = " + id);
                        Object[] old = m.rows.remove(id);
                        m.put(newId, nv, (Integer) old[1]);
                        exec(c, "COMMIT");
                    }
                } else if (op < 95) {
                    // autocommit single statement
                    int kind = rnd.nextInt(3);
                    if (kind == 0) {
                        int id = idGen++;
                        String v = randValue(rnd);
                        int nn = rnd.nextInt(100);
                        exec(c, "INSERT INTO fuzz VALUES (" + id + ", " + lit(v) + ", " + nn + ")");
                        m.put(id, v, nn);
                    } else {
                        Integer id = m.anyId(rnd);
                        if (id != null) {
                            if (kind == 1) {
                                String nv = randValue(rnd);
                                exec(c, "UPDATE fuzz SET v = " + lit(nv) + " WHERE id = " + id);
                                m.put(id, nv, m.n(id));
                            } else {
                                exec(c, "DELETE FROM fuzz WHERE id = " + id);
                                m.remove(id);
                            }
                        }
                    }
                } else {
                    // scratch DDL churn: must neither leak into nor break recovery
                    String name = "scratch_" + (idGen++);
                    exec(c, "CREATE TABLE " + name + " (x int)");
                    exec(c, "INSERT INTO " + name + " VALUES (1)");
                    exec(c, "DROP TABLE " + name);
                }

                assertEquals(m.dump(), dump(c), where + " (live)");

                int fate = rnd.nextInt(100);
                if (fate < 26) {
                    boolean withPending = rnd.nextBoolean() && !m.rows.isEmpty();
                    if (withPending) {
                        exec(c, "BEGIN");
                        exec(c, "INSERT INTO fuzz VALUES (" + (idGen + 900000)
                                + ", 'pending', 12345)");
                        Integer victim = m.anyId(rnd);
                        exec(c, "UPDATE fuzz SET v = 'pending-write' WHERE id = " + victim);
                        assertEquals(String.valueOf(m.seq + 1), scalar(c, "SELECT nextval('fz_seq')"),
                                where + " pending nextval");
                        m.seq++;
                    }
                    closeQuietly(c);
                    db.abandon();
                    db = open(d);
                    c = connect(db);
                    assertEquals(m.dump(), dump(c), where + " (after kill"
                            + (withPending ? " with open txn" : "") + ")");
                    assertEquals(String.valueOf(m.seq + 1), scalar(c, "SELECT nextval('fz_seq')"),
                            where + " (sequence after kill)");
                    m.seq++;
                } else if (fate < 40) {
                    closeQuietly(c);
                    db.close();
                    db = open(d);
                    c = connect(db);
                    assertEquals(m.dump(), dump(c), where + " (after clean restart)");
                }
                idGen++; // keep ids far apart even when an op consumed none
            }

            // Final crash without an open transaction; then append one committed row and restart.
            closeQuietly(c);
            db.abandon();
            db = open(d);
            c = connect(db);
            assertEquals(m.dump(), dump(c), "seed " + seed + " final state");
            int finalId = idGen + 500000;
            exec(c, "INSERT INTO fuzz VALUES (" + finalId + ", 'after-recovery', 1)");
            m.put(finalId, "after-recovery", 1);
            closeQuietly(c);
            db.abandon();
            db = open(d);
            c = connect(db);
            assertEquals(m.dump(), dump(c), "seed " + seed + " row committed after recovery");
            closeQuietly(c);
            db.close();
        }
    }
}
