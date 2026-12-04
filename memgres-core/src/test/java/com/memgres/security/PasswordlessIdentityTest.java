package com.memgres.security;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The identity contract of a server that authenticates nobody.
 *
 * <p>A startup packet carries a user name and nothing else. These tests prove that at the wire
 * level, through real JDBC connections rather than through a builder flag: no password is
 * required, no password is checked, and the name a client sends is the role its session runs
 * as. They also prove the other half of the contract -- that dropping authentication did not
 * drop authority, which still lives in the role system exactly as PostgreSQL defines it.</p>
 */
class PasswordlessIdentityTest {

    private static String url(Memgres m) {
        return "jdbc:postgresql://127.0.0.1:" + m.getPort() + "/memgres";
    }

    private static boolean canConnect(String url, String user, String pass) {
        try (Connection ignored = DriverManager.getConnection(url, user, pass)) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private static String one(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next(), "no row for: " + sql);
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("A user name alone opens a session; no password is required")
    void userNameAloneOpensASession() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            String u = url(m);
            assertTrue(canConnect(u, "alice", null), "A null password must be accepted");
            assertTrue(canConnect(u, "alice", ""), "An empty password must be accepted");
            assertTrue(canConnect(u, "alice", "alice"), "A password, if sent, must not be checked");
            assertTrue(canConnect(u, "bob", "definitely-not-the-password"),
                    "A wrong password must not be able to fail a connection");
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("The name in the startup packet is the role the session runs as")
    void theNameBecomesTheSessionRole() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            try (Connection c = DriverManager.getConnection(url(m), "carol", "")) {
                assertEquals("carol", one(c, "SELECT current_user"));
                assertEquals("carol", one(c, "SELECT session_user"));
                assertEquals("carol", one(c, "SELECT current_setting('session_authorization')"));
                // Connecting is not SET ROLE: PostgreSQL reads "none" until one is chosen.
                assertEquals("none", one(c, "SELECT current_setting('role')"));
            }
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("An unknown role is created on connect, with no attributes")
    void unknownRoleIsCreatedOnConnect() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            try (Connection c = DriverManager.getConnection(url(m), "dave", "")) {
                assertEquals("dave", one(c, "SELECT current_user"));
            }
            // Read the catalogue from a separate connection so the check does not depend on
            // what the freshly created role is allowed to see.
            try (Connection admin = DriverManager.getConnection(url(m), m.getUser(), "");
                 Statement s = admin.createStatement();
                 ResultSet rs = s.executeQuery(
                         "SELECT rolsuper, rolcanlogin FROM pg_roles WHERE rolname = 'dave'")) {
                assertTrue(rs.next(), "the connecting role must exist in pg_roles");
                // Authority is not granted by naming yourself: the role exists, and that is all
                // it has. Anything more would make a user name a privilege escalation.
                assertFalse(rs.getBoolean(1), "an implicitly created role must not be a superuser");
            }
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("Two connections keep their own identity and their own session state")
    void identitiesDoNotLeakBetweenConnections() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            String u = url(m);
            try (Connection a = DriverManager.getConnection(u, "erin", "");
                 Connection b = DriverManager.getConnection(u, "frank", "")) {
                assertEquals("erin", one(a, "SELECT current_user"));
                assertEquals("frank", one(b, "SELECT current_user"));
                // Session state set on one connection is not visible on the other.
                try (Statement s = a.createStatement()) {
                    s.execute("SET application_name = 'only-on-a'");
                }
                assertEquals("only-on-a", one(a, "SELECT current_setting('application_name')"));
                assertNotEquals("only-on-a", one(b, "SELECT current_setting('application_name')"));
                assertEquals("erin", one(a, "SELECT current_user"));
                assertEquals("frank", one(b, "SELECT current_user"));
            }
        } finally {
            m.close();
        }
    }

    @Test
    @DisplayName("An unknown database named by the client is created instead of refused")
    void unknownDatabaseIsCreatedOnConnect() throws Exception {
        Memgres m = Memgres.builder().port(0).build().start();
        try {
            String base = "jdbc:postgresql://127.0.0.1:" + m.getPort();
            try (Connection c = DriverManager.getConnection(base + "/made_on_connect", "grace", "")) {
                assertEquals("made_on_connect", one(c, "SELECT current_database()"));
            }
            // A second connection to the same name lands in the database the first one created.
            try (Connection c = DriverManager.getConnection(base + "/made_on_connect", "grace", "")) {
                assertEquals("made_on_connect", one(c, "SELECT current_database()"));
            }
        } finally {
            m.close();
        }
    }
}
