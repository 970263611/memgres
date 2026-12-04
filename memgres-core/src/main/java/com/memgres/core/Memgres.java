package com.memgres.core;

import com.memgres.engine.Database;
import com.memgres.engine.DatabaseRegistry;
import com.memgres.engine.DatabaseSnapshot;
import com.memgres.pgwire.PgWireServer;

import java.io.Closeable;

/**
 * Main entry point for the in-memory PostgreSQL-compatible database.
 * Users create a Memgres instance, start it, and connect via standard JDBC.
 *
 * <pre>{@code
 * try (Memgres db = Memgres.builder().port(0).build().start()) {
 *     String jdbcUrl = db.getJdbcUrl();
 *     // use any PostgreSQL JDBC driver to connect
 * }
 * }</pre>
 *
 * <h2>Identity model</h2>
 *
 * <p>This server authenticates nobody. A startup packet carries a user name and nothing else:
 * the engine answers {@code AuthenticationOk} immediately and runs every connection as the role
 * named in that packet. There is no password to configure, store, compare or leak, and no
 * authentication switch that can be left in the wrong position.</p>
 *
 * <p>What the user name still buys is the role system: a connection runs under the role it
 * named, {@code GRANT}/{@code REVOKE}/{@code SET ROLE}/row-level security keep working exactly as
 * PostgreSQL defines them, and an unknown role is created on connect so that a client naming a
 * fresh role gets a working session rather than a catalogue error. Authority is therefore a
 * property of the session, not a credential presented at the door.</p>
 *
 * <p>Two settings that used to be configurable are now fixed, because a wrong value makes the
 * server either unreachable or surprising with no way for the caller to notice:</p>
 * <ul>
 *   <li>An unknown database name in a startup packet is created. A client that asks for a
 *       database has already stated which database it wants; refusing it with {@code 3D000}
 *       serves no one, and a test harness would have to pre-create every name it invents.</li>
 * </ul>
 *
 * <p>The listening address is not configurable either, and deliberately so: the server binds
 * loopback <em>and</em> the wildcard in every start, because remote clients are part of the
 * deployment contract. Identity is the user name alone, so nothing needs to be opened or closed
 * per deployment -- any host that can route to this machine can connect, and that is intended.</p>
 */
public class Memgres implements Closeable {

    /**
     * @deprecated Use {@link Builder#logAllStatements(boolean)} instead.
     */
    @Deprecated
    public static boolean logAllStatements = false;

    private final int requestedPort;
    private final boolean logStatements;
    private final String defaultDatabaseName;
    /**
     * The user name a client that sends no {@code user} startup parameter is given. It exists so
     * that every session has an identity to report in {@code session_authorization},
     * {@code current_user} and {@code pg_stat_activity}; it is not a credential.
     */
    private final String user;
    private final DatabaseRegistry registry;
    private final Database database;
    private PgWireServer server;
    private int actualPort;
    private DatabaseSnapshot snapshot;

    private Memgres(int port, int maxConnections, int maxPreparedTransactions, boolean logStatements,
                    String defaultDatabaseName, String user) {
        this.requestedPort = port;
        this.logStatements = logStatements;
        this.defaultDatabaseName = defaultDatabaseName;
        this.user = user;
        this.registry = new DatabaseRegistry(defaultDatabaseName);
        this.registry.setMaxConnections(maxConnections);
        this.registry.setMaxPreparedTransactions(maxPreparedTransactions);
        this.database = registry.getDefaultDatabase();
    }

    public Memgres start() {
        // Instance setting takes precedence; fall back to deprecated static field
        if (logStatements) logAllStatements = true;
        server = new PgWireServer(registry, user);
        actualPort = server.start(requestedPort);
        return this;
    }

    public int getPort() {
        return actualPort;
    }

    /**
     * The URL a client on this machine uses to reach the server: loopback by address, never by
     * name.
     *
     * <p>{@code localhost} is resolved by the client's resolver, not by the server, and it can
     * come back as {@code ::1} or {@code 127.0.0.1} depending on the host's ordering and the
     * client's address preference. The server listens on the wildcard, so both are reachable
     * in principle -- but a name also gives any process that took the other family's loopback
     * port on the same number a way to answer instead, which surfaces as an unexplained
     * "could not connect for SSL" or a hang. An address removes the choice: there is exactly one
     * socket this URL can reach, and it is the one this instance bound.</p>
     */
    public String getJdbcUrl() {
        return "jdbc:postgresql://127.0.0.1:" + actualPort + "/" + defaultDatabaseName;
    }

    /**
     * The user name a connection uses when its startup packet names none. A client that names
     * its own user is run as that role instead; this is only the fallback identity.
     */
    public String getUser() {
        return user;
    }

    public Database getDatabase() {
        return database;
    }

    /**
     * Captures a snapshot of all row data and sequence values.
     * Call after init scripts have run to establish a restore point.
     */
    public void snapshot() {
        this.snapshot = DatabaseSnapshot.capture(database);
    }

    /**
     * Restores the database to the last snapshot.
     * Schema/DDL is preserved; only row data and sequence values are rolled back.
     */
    public void restore() {
        if (snapshot == null) {
            throw new IllegalStateException("No snapshot to restore. Call snapshot() first.");
        }
        snapshot.restore(database);
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int port = 0;
        private int maxConnections = 100;
        private boolean logAllStatements = false;
        private String defaultDatabaseName = "memgres";
        private int maxPreparedTransactions = 0;
        private String user = "memgres";

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        /**
         * Set the maximum number of concurrent connections.
         * Default is 100. Use 0 for unlimited.
         */
        public Builder maxConnections(int maxConnections) {
            this.maxConnections = maxConnections;
            return this;
        }

        /**
         * How many two-phase transactions may be prepared at once.
         *
         * <p>PostgreSQL fixes this at server start and refuses SET for it, so a server that is to
         * allow PREPARE TRANSACTION is built with it rather than told about it afterwards.
         * Default is 0, which turns two-phase commit off exactly as PostgreSQL's default does.
         */
        public Builder maxPreparedTransactions(int maxPreparedTransactions) {
            this.maxPreparedTransactions = maxPreparedTransactions;
            return this;
        }

        /**
         * If true, logs every SQL statement and protocol message at INFO level.
         * Useful for debugging. Default is false.
         */
        public Builder logAllStatements(boolean logAllStatements) {
            this.logAllStatements = logAllStatements;
            return this;
        }

        /**
         * Set the name of the default database created on startup.
         * Default is {@code "memgres"}.
         */
        public Builder defaultDatabaseName(String defaultDatabaseName) {
            this.defaultDatabaseName = defaultDatabaseName;
            return this;
        }

        /**
         * Sets the user name a connection runs as when its startup packet names none. This is an
         * identity, not a credential: no password accompanies it, and a client that names its own
         * user runs as that role instead. Default {@code "memgres"}, which is created as a
         * superuser on startup, so a session with no role of its own still reaches everything it
         * was able to reach before.
         */
        public Builder user(String user) {
            this.user = user;
            return this;
        }

        public Memgres build() {
            return new Memgres(port, maxConnections, maxPreparedTransactions, logAllStatements,
                    defaultDatabaseName, user);
        }
    }
}
