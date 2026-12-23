package com.memgres.core;

import com.memgres.engine.Database;
import com.memgres.engine.DatabaseRegistry;
import com.memgres.engine.DatabaseSnapshot;
import com.memgres.engine.Persistence;
import com.memgres.engine.ServerPersistence;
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
    /** 监听地址限定；null 表示"回环 + 通配"。 */
    private final String bindAddress;
    /** 单次 COPY FROM STDIN 允许累积的最大输入字节数。 */
    private final long copyBufferLimitBytes;
    /** 是否启用磁盘持久化；默认 false（纯内存模式）。 */
    private final boolean persistenceEnabled;
    /** 磁盘持久化目录；仅在 persistenceEnabled=true 时使用。 */
    private final String dataDir;
    /** 启动时是否清空持久化目录中的全部数据；默认 false（恢复已有数据）。 */
    private final boolean clearDataOnStart;
    /** 每次提交是否 fsync 写前日志。true（默认）= 进程被 kill -9 不丢已提交事务。 */
    private final boolean walSync;
    /** WAL 累计超过该字节数时触发一次检查点（折叠为快照并截断日志）。 */
    private final long walCheckpointBytes;
    private ServerPersistence serverPersistence;
    private Persistence persistence;
    private PgWireServer server;
    private int actualPort;
    private DatabaseSnapshot snapshot;

    private Memgres(int port, int maxConnections, int maxPreparedTransactions, boolean logStatements,
                    String defaultDatabaseName, String user, String bindAddress,
                    long copyBufferLimitBytes, boolean persistenceEnabled, String dataDir,
                    boolean clearDataOnStart, boolean walSync, long walCheckpointBytes) {
        this.requestedPort = port;
        this.logStatements = logStatements;
        this.defaultDatabaseName = defaultDatabaseName;
        this.user = user;
        this.bindAddress = bindAddress;
        this.copyBufferLimitBytes = copyBufferLimitBytes;
        this.persistenceEnabled = persistenceEnabled;
        this.dataDir = dataDir;
        this.clearDataOnStart = clearDataOnStart;
        this.walSync = walSync;
        this.walCheckpointBytes = walCheckpointBytes;
        this.registry = new DatabaseRegistry(defaultDatabaseName);
        this.registry.setMaxConnections(maxConnections);
        this.registry.setMaxPreparedTransactions(maxPreparedTransactions);
        this.database = registry.getDefaultDatabase();
    }

    public Memgres start() {
        // Instance setting takes precedence; fall back to deprecated static field
        if (logStatements) logAllStatements = true;
        // Recovery runs before the server accepts a single connection: the default database is
        // rebuilt from the checkpoint and the write-ahead log, then the durability layer is bound.
        // Enablement is explicit, never inferred from whether a path happens to be set: a missing
        // or misspelled path must fail loudly instead of silently degrading to in-memory mode.
        boolean hasDataDir = dataDir != null && !dataDir.isEmpty();
        if (persistenceEnabled && !hasDataDir) {
            throw new IllegalStateException("persistenceEnabled=true requires a non-empty dataDir");
        }
        if (!persistenceEnabled && hasDataDir) {
            throw new IllegalStateException("dataDir is set but persistenceEnabled=false; "
                    + "enable persistence explicitly or remove dataDir");
        }
        if (clearDataOnStart && !persistenceEnabled) {
            throw new IllegalStateException("clearDataOnStart=true requires persistenceEnabled=true");
        }
        if (persistenceEnabled) {
            try {
                serverPersistence = ServerPersistence.open(registry, java.nio.file.Paths.get(dataDir),
                        walSync, walCheckpointBytes, clearDataOnStart);
                persistence = serverPersistence.getDefaultPersistence();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("failed to open persistence directory: " + dataDir, e);
            }
        }
        server = new PgWireServer(registry, user, copyBufferLimitBytes);
        actualPort = server.start(bindAddress, requestedPort);
        return this;
    }

    /** Whether disk persistence is enabled (explicit switch, default false). */
    public boolean isPersistenceEnabled() {
        return persistenceEnabled;
    }

    /** Whether all persisted data is cleared on startup (explicit switch, default false). */
    public boolean isClearDataOnStart() {
        return clearDataOnStart;
    }

    /** The durability layer, or null in in-memory mode. */
    public Persistence getPersistence() {
        return persistence;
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
            server = null;
        }
        if (serverPersistence != null) {
            try {
                serverPersistence.close();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("failed to flush persistence directory: " + dataDir, e);
            } finally {
                database.setPersistence(null);
                persistence = null;
                serverPersistence = null;
            }
        }
    }

    /**
     * Fault-injection / test helper: abandon this instance the way an abrupt process death would,
     * without writing a final checkpoint. Every commit already recorded in the WAL stays on disk
     * exactly as a killed process would leave it; the in-process directory lock and sockets are
     * released only because the test JVM outlives the "dead" instance. Never use in production -
     * use {@link #close()} for a clean shutdown.
     */
    public void abandon() {
        if (server != null) {
            server.stop();
            server = null;
        }
        if (serverPersistence != null) {
            try {
                serverPersistence.abandon();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("failed to abandon persistence directory: " + dataDir, e);
            } finally {
                database.setPersistence(null);
                persistence = null;
                serverPersistence = null;
            }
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
        /** 限定监听地址；null 表示保持"回环 + 通配"。 */
        private String bindAddress;
        /** 单次 COPY FROM STDIN 的输入上限，字节；缺省 64MB。 */
        private long copyBufferLimitBytes = 64L * 1024 * 1024;
        /** 是否启用磁盘持久化；默认 false（纯内存）。 */
        private boolean persistenceEnabled = false;
        /** 磁盘持久化目录；仅在 persistenceEnabled=true 时生效，且必须非空。 */
        private String dataDir;
        /** 启动时是否清空持久化目录中的全部数据；默认 false（恢复已有数据）。 */
        private boolean clearDataOnStart = false;
        /** 提交时是否 fsync 写前日志；默认 true。 */
        private boolean walSync = true;
        /** WAL 大小触发检查点的阈值，字节；默认 32MB。 */
        private long walCheckpointBytes = 32L * 1024 * 1024;

        /**
         * 显式启用或关闭磁盘持久化。默认 false（纯内存）。
         * 设为 true 时必须同时配置非空 dataDir；设为 false 时不允许配置 dataDir，
         * 避免路径拼写错误或被遗忘的开关导致静默退化为内存模式。
         */
        public Builder persistenceEnabled(boolean persistenceEnabled) {
            this.persistenceEnabled = persistenceEnabled;
            return this;
        }

        /**
         * 磁盘持久化目录，存放检查点快照与写前日志；必须与 {@link #persistenceEnabled(true)} 配合使用。
         * 启动时先恢复该目录中的数据，提交时先落盘再返回；进程被 kill -9 后重启不丢已提交事务。
         */
        public Builder dataDir(String dataDir) {
            this.dataDir = dataDir;
            return this;
        }

        /**
         * 启动时是否清空持久化目录中的全部数据（含检查点、WAL 与所有非默认库），以空库启动。
         * 默认 false（恢复已有数据）；设为 true 时必须同时 {@link #persistenceEnabled(true)}。
         * 清空发生在取得目录独占锁之后，不会误删另一个存活实例的数据；锁文件本身保留。
         */
        public Builder clearDataOnStart(boolean clearDataOnStart) {
            this.clearDataOnStart = clearDataOnStart;
            return this;
        }

        /** 每次提交是否 fsync 写前日志。默认 true；设为 false 可提速，但断电/强杀可能丢最后若干次提交。 */
        public Builder walSync(boolean walSync) {
            this.walSync = walSync;
            return this;
        }

        /** WAL 累计超过该字节数时触发一次检查点。默认 32MB。 */
        public Builder walCheckpointBytes(long walCheckpointBytes) {
            this.walCheckpointBytes = walCheckpointBytes;
            return this;
        }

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

        /**
         * 限定监听地址；不设置表示沿用"回环 + 通配"。
         *
         * <p>引擎本身没有凭据，通配绑定等于把缓存库的读写权限开放给同网段所有人。
         * 被 proxy 内嵌时应传 {@code cache.host}（出厂 {@code 127.0.0.1}），只绑该地址。</p>
         *
         * @param bindAddress 绑定地址，null/空表示不限定
         */
        public Builder bindAddress(String bindAddress) {
            this.bindAddress = bindAddress;
            return this;
        }

        /**
         * 设置单次 COPY FROM STDIN 允许累积的最大输入字节数。缺省 64MB。
         * 大表 COPY 会以 54000 被拒，除非调大该值；调大意味着 COPY 期间内存峰值上升。
         */
        public Builder copyBufferLimitBytes(long copyBufferLimitBytes) {
            this.copyBufferLimitBytes = copyBufferLimitBytes;
            return this;
        }

        public Memgres build() {
            return new Memgres(port, maxConnections, maxPreparedTransactions, logAllStatements,
                    defaultDatabaseName, user, bindAddress, copyBufferLimitBytes,
                    persistenceEnabled, dataDir, clearDataOnStart, walSync, walCheckpointBytes);
        }
    }
}
