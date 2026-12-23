package com.memgres.engine;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry of named databases within a single Memgres server instance.
 * Each database is fully isolated: separate tables, schemas, sequences, etc.
 */
public class DatabaseRegistry {

    private final ConcurrentHashMap<String, Database> databases = new ConcurrentHashMap<>();
    private final String defaultDbName;
    private int maxConnections = 100;
    private int maxPreparedTransactions = 0;
    /**
     * Ceiling on the number of databases one client can cause to be created. A startup packet
     * names a database and an unknown name is created, so without a bound a client could grow
     * this map without limit simply by connecting with a new name each time.
     */
    private int maxDatabases = 100;

    public DatabaseRegistry(String defaultDbName) {
        this.defaultDbName = defaultDbName;
        Database defaultDb = new Database();
        defaultDb.setMaxConnections(maxConnections);
        defaultDb.setDatabaseRegistry(this);
        databases.put(defaultDbName, defaultDb);
    }

    /** Returns the default database (for backward compatibility). */
    public Database getDefaultDatabase() {
        return databases.get(defaultDbName);
    }

    public String getDefaultDatabaseName() {
        return defaultDbName;
    }

    /** Look up a database by name (case-sensitive). Returns null if not found. */
    public Database getDatabase(String name) {
        return databases.get(name);
    }

    /** Disk persistence for the databases of this registry, or null in in-memory mode. */
    private volatile ServerPersistence serverPersistence;

    public void setServerPersistence(ServerPersistence serverPersistence) {
        this.serverPersistence = serverPersistence;
    }

    /** Create a new database. Returns false if it already exists or the instance is full. */
    public boolean createDatabase(String name) {
        if (databases.size() >= maxDatabases) {
            throw new MemgresException("database limit reached: at most " + maxDatabases
                    + " databases may exist", "53300");
        }
        Database db = new Database();
        db.setMaxConnections(maxConnections);
        db.setMaxPreparedTransactions(maxPreparedTransactions);
        db.setDatabaseRegistry(this);
        if (databases.putIfAbsent(name, db) != null) return false;
        ServerPersistence sp = serverPersistence;
        if (sp != null) {
            try {
                sp.onDatabaseCreated(name, db);
            } catch (RuntimeException e) {
                databases.remove(name, db);
                throw e;
            }
        }
        return true;
    }

    /**
     * Register a database found on disk during startup. No persistence hook fires: the caller
     * (the persistence layer) opens its storage itself.
     */
    public Database addRecoveredDatabase(String name) {
        Database db = new Database();
        db.setMaxConnections(maxConnections);
        db.setMaxPreparedTransactions(maxPreparedTransactions);
        db.setDatabaseRegistry(this);
        databases.put(name, db);
        return db;
    }

    /** Drop a database. Returns false if it doesn't exist. */
    public boolean dropDatabase(String name) {
        Database removed = databases.remove(name);
        if (removed == null) return false;
        ServerPersistence sp = serverPersistence;
        if (sp != null) sp.onDatabaseDropped(name, removed);
        return true;
    }

    /** Rename a database. Returns false if old doesn't exist or new already exists. */
    public boolean renameDatabase(String oldName, String newName) {
        Database db = databases.get(oldName);
        if (db == null) return false;
        if (databases.containsKey(newName)) return false;
        ServerPersistence sp = serverPersistence;
        if (sp != null) sp.onDatabaseRenamed(oldName, newName, db);
        if (databases.putIfAbsent(newName, db) != null) return false;
        databases.remove(oldName);
        return true;
    }

    /** Every database currently registered. */
    public java.util.Collection<Database> getAllDatabases() {
        return databases.values();
    }

    /** Check if a database exists. */
    public boolean exists(String name) {
        return databases.containsKey(name);
    }

    /** Get all database names. */
    public java.util.Set<String> getDatabaseNames() {
        return databases.keySet();
    }

    public void setMaxConnections(int max) {
        this.maxConnections = max;
        for (Database db : databases.values()) {
            db.setMaxConnections(max);
        }
    }

    /**
     * How many two-phase transactions may be prepared at once. PostgreSQL fixes this at server
     * start, so it is set when the server is built and refused to a client that asks for it.
     */
    public void setMaxPreparedTransactions(int max) {
        this.maxPreparedTransactions = max;
        for (Database db : databases.values()) {
            db.setMaxPreparedTransactions(max);
        }
    }
}
