package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The persistence switch is explicit and never inferred from whether dataDir happens to be set.
 */
class PersistenceSwitchTest {

    private static Connection connect(Memgres db) throws Exception {
        return DriverManager.getConnection(db.getJdbcUrl(), db.getUser(), "");
    }

    private static List<String> rows(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
            var out = new java.util.ArrayList<String>();
            while (rs.next()) {
                out.add(rs.getString(1) + "|" + rs.getString(2));
            }
            return out;
        }
    }

    @Test
    void enabledWithDataDirPersistsAcrossCrash(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0)
                .persistenceEnabled(true).dataDir(dir.toString()).build().start();
        assertTrue(a.isPersistenceEnabled());
        assertNotNull(a.getPersistence());
        try (Connection c = connect(a); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE switched (id int PRIMARY KEY, v text)");
            s.execute("INSERT INTO switched VALUES (1, 'durable')");
        }
        a.abandon();

        Memgres b = Memgres.builder().port(0)
                .persistenceEnabled(true).dataDir(dir.toString()).build().start();
        assertTrue(b.isPersistenceEnabled());
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|durable"), rows(c, "SELECT id, v FROM switched"));
        }
        b.close();
    }

    @Test
    void enabledWithoutDataDirFailsLoudly() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Memgres.builder().port(0).persistenceEnabled(true).build().start());
        assertTrue(e.getMessage().contains("dataDir"), e.getMessage());
    }

    @Test
    void enabledWithEmptyDataDirFailsLoudly() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Memgres.builder().port(0).persistenceEnabled(true).dataDir("").build().start());
        assertTrue(e.getMessage().contains("dataDir"), e.getMessage());
    }

    @Test
    void disabledWithDataDirFailsLoudly(@TempDir Path dir) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Memgres.builder().port(0).persistenceEnabled(false)
                        .dataDir(dir.toString()).build().start());
        assertTrue(e.getMessage().contains("persistenceEnabled"), e.getMessage());
        assertFalse(Files.exists(dir.resolve("pgcache.wal")),
                "a rejected configuration must not create persistence files");
    }

    @Test
    void dataDirWithoutExplicitSwitchFailsLoudly(@TempDir Path dir) {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> Memgres.builder().port(0).dataDir(dir.toString()).build().start());
        assertTrue(e.getMessage().contains("persistenceEnabled"), e.getMessage());
        assertFalse(Files.exists(dir.resolve("pgcache.wal")));
    }

    @Test
    void defaultConfigurationIsInMemory() throws Exception {
        Memgres db = Memgres.builder().port(0).build().start();
        assertFalse(db.isPersistenceEnabled());
        assertNull(db.getPersistence());
        try (Connection c = connect(db); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE volatile_t (id int)");
            s.execute("INSERT INTO volatile_t VALUES (1)");
            try (var rs = s.executeQuery("SELECT count(*) FROM volatile_t")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
        db.close();
    }
}
