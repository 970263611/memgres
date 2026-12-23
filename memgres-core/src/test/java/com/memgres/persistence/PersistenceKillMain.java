package com.memgres.persistence;

import com.memgres.core.Memgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * Child-process driver for the real-SIGKILL test: writes a few committed rows to the data
 * directory given as args[0], then halts the JVM without running close() or shutdown hooks.
 */
public final class PersistenceKillMain {

    private PersistenceKillMain() {}

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        Memgres db = Memgres.builder().port(0).dataDir(dir).persistenceEnabled(true).build().start();
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE k (id int PRIMARY KEY, v text)");
            s.execute("INSERT INTO k VALUES (1, 'one')");
            s.execute("BEGIN");
            s.execute("INSERT INTO k VALUES (2, 'two')");
            s.execute("INSERT INTO k VALUES (3, 'three')");
            s.execute("COMMIT");
        }
        System.out.println("READY");
        System.out.flush();
        // Die like SIGKILL: no close(), no shutdown hooks, no finalizers.
        Runtime.getRuntime().halt(9);
    }
}
