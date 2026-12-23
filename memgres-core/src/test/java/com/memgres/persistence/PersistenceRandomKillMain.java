package com.memgres.persistence;

import com.memgres.core.Memgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

/**
 * Child process for the random-timing real SIGKILL test. Each numbered step is one committed
 * transaction mixing inserts, sequence consumption, updates, deletes, scratch DDL, a counter
 * update and durable DDL. After every acknowledged commit it prints "OK &lt;step&gt;" and flushes,
 * so the parent knows exactly which commits were acknowledged before it sent SIGKILL.
 */
public final class PersistenceRandomKillMain {

    private PersistenceRandomKillMain() {}

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        int maxSteps = Integer.parseInt(args[1]);
        long checkpointBytes = Long.parseLong(args[2]);
        Memgres db = Memgres.builder().port(0).dataDir(dir).persistenceEnabled(true)
                .walCheckpointBytes(checkpointBytes).build().start();
        Set<Integer> alive = new HashSet<>();
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE k (id int PRIMARY KEY, v text, sn int)");
            s.execute("CREATE TABLE cnt (c int)");
            s.execute("INSERT INTO cnt VALUES (0)");
            s.execute("CREATE SEQUENCE s");
            for (int step = 1; step <= maxSteps; step++) {
                s.execute("BEGIN");
                s.execute("INSERT INTO k VALUES (" + step + ", 'v" + step + "', nextval('s')::int)");
                alive.add(step);
                if (step % 3 == 0 && alive.contains(step - 1)) {
                    s.execute("UPDATE k SET v = 'u" + step + "' WHERE id = " + (step - 1));
                }
                if (step % 5 == 0) {
                    int id = step - 4;
                    s.execute("DELETE FROM k WHERE id = " + id);
                    alive.remove(id);
                }
                if (step % 7 == 0) {
                    s.execute("CREATE TABLE scratch_" + step + " (x int)");
                    s.execute("DROP TABLE scratch_" + step);
                }
                if (step % 9 == 0) {
                    s.execute("UPDATE cnt SET c = c + 1");
                }
                if (step % 13 == 0) {
                    s.execute("CREATE TABLE extra_" + step + " (x int)");
                }
                s.execute("COMMIT");
                System.out.println("OK " + step);
                System.out.flush();
            }
        }
        System.out.println("DONE");
        System.out.flush();
    }
}
