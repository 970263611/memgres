package com.memgres.persistence;

import com.memgres.core.Memgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * Child-process server for the concurrent real-SIGKILL test. Opens the data directory with a
 * small checkpoint threshold, creates the table, prints its JDBC URL and then serves until the
 * parent kills the JVM with SIGKILL. Nothing here shuts down cleanly, so whatever the parent sees
 * after restart came from disk alone.
 */
public final class PersistenceConcurrentKillMain {

    private PersistenceConcurrentKillMain() {}

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        long checkpointBytes = Long.parseLong(args[1]);
        Memgres db = Memgres.builder()
                .port(0)
                .dataDir(dir).persistenceEnabled(true)
                .walCheckpointBytes(checkpointBytes)
                .build()
                .start();
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE k (id int PRIMARY KEY, v text)");
            s.execute("INSERT INTO k VALUES (-1, 'seed')");
        }
        System.out.println("URL " + db.getJdbcUrl());
        System.out.println("USER " + db.getUser());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }
}
