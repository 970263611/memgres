package com.memgres.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Disk persistence for a whole {@link DatabaseRegistry}: the default database keeps its files in
 * the data directory root (as it always did), every other database lives in its own subdirectory
 * below {@code databases/}. Creating, dropping and renaming databases moves the corresponding
 * subdirectory with them, so databases created at runtime ({@code CREATE DATABASE} or a client
 * connecting to a new name) survive a restart like the default one.
 *
 * <p>The set of databases is the set of directories present: there is no separate catalogue file
 * that could disagree with the directories after a crash. A database directory is created before
 * the CREATE DATABASE is acknowledged and removed after DROP DATABASE is acknowledged, so a crash
 * in between leaves either a valid empty database or a directory that is gone.</p>
 */
public final class ServerPersistence implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(ServerPersistence.class);

    private static final String DATABASES_DIR = "databases";
    private static final String DB_DIR_PREFIX = "d";

    private final Path rootDir;
    private final Path databasesRoot;
    private final boolean fsync;
    private final long checkpointBytes;
    private final DatabaseRegistry registry;
    private final Persistence defaultPersistence;
    /** Non-default databases, name -> its persistence layer. */
    private final Map<String, Persistence> databases = new ConcurrentHashMap<>();
    private volatile boolean closed = false;

    private ServerPersistence(DatabaseRegistry registry, Path rootDir, boolean fsync,
                              long checkpointBytes, Persistence defaultPersistence) {
        this.registry = registry;
        this.rootDir = rootDir;
        this.databasesRoot = rootDir.resolve(DATABASES_DIR);
        this.fsync = fsync;
        this.checkpointBytes = checkpointBytes;
        this.defaultPersistence = defaultPersistence;
    }

    /**
     * Open persistence for the registry, recover the default database from the root directory and
     * every other database found under {@code databases/}, then start persisting new databases.
     */
    public static ServerPersistence open(DatabaseRegistry registry, Path rootDir, boolean fsync,
                                         long checkpointBytes) throws IOException {
        return open(registry, rootDir, fsync, checkpointBytes, false);
    }

    /**
     * Open persistence for the registry. When {@code clearDataOnStart} is true, the root directory
     * is cleared after its lock is acquired and before recovery, removing the default database's
     * checkpoint/WAL as well as every database directory under {@code databases/}.
     */
    public static ServerPersistence open(DatabaseRegistry registry, Path rootDir, boolean fsync,
                                         long checkpointBytes, boolean clearDataOnStart) throws IOException {
        Files.createDirectories(rootDir);
        Database defaultDb = registry.getDefaultDatabase();
        Persistence defaultP = Persistence.open(defaultDb, rootDir, fsync, checkpointBytes, clearDataOnStart);
        defaultDb.setPersistence(defaultP);
        ServerPersistence sp = new ServerPersistence(registry, rootDir, fsync, checkpointBytes, defaultP);
        try {
            sp.recoverDatabases();
        } catch (IOException | RuntimeException e) {
            try {
                defaultP.abandon();
            } catch (IOException ignored) {
                // best effort while failing startup
            }
            defaultDb.setPersistence(null);
            sp.abandonExtras();
            throw e;
        }
        registry.setServerPersistence(sp);
        return sp;
    }

    private void recoverDatabases() throws IOException {
        if (!Files.isDirectory(databasesRoot)) return;
        List<Path> dirs = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(databasesRoot)) {
            for (Path p : ds) {
                if (Files.isDirectory(p)) dirs.add(p);
            }
        }
        for (Path dir : dirs) {
            String name = decodeDirName(dir.getFileName().toString());
            if (name == null || name.isEmpty()) {
                LOG.warn("persistence: ignoring unrecognised database directory {}", dir);
                continue;
            }
            if (name.equals(registry.getDefaultDatabaseName()) || registry.exists(name)) continue;
            Database db = registry.addRecoveredDatabase(name);
            Persistence p = Persistence.open(db, dir, fsync, checkpointBytes);
            db.setPersistence(p);
            databases.put(name, p);
            LOG.info("persistence: recovered database '{}' from {}", name, dir);
        }
    }

    /** The persistence layer of the default database. */
    public Persistence getDefaultPersistence() {
        return defaultPersistence;
    }

    // ------------------------------------------------------------------------------------------
    // Hooks called by DatabaseRegistry
    // ------------------------------------------------------------------------------------------

    /** A database was just added to the registry: give it a directory and an empty WAL. */
    public void onDatabaseCreated(String name, Database db) {
        if (name.equals(registry.getDefaultDatabaseName())) {
            db.setPersistence(defaultPersistence);
            return;
        }
        Path dir = dbDir(name);
        Persistence p = null;
        try {
            Files.createDirectories(databasesRoot);
            p = Persistence.open(db, dir, fsync, checkpointBytes);
        } catch (IOException e) {
            LOG.error("persistence: could not create storage for database '{}'", name, e);
            throw new MemgresException("could not persist database \"" + name + "\": " + e.getMessage(), "58030");
        }
        db.setPersistence(p);
        databases.put(name, p);
    }

    /** A database was removed from the registry: release its files and delete its directory. */
    public void onDatabaseDropped(String name, Database db) {
        Persistence p = databases.remove(name);
        if (p == null) p = db.getPersistence();
        if (p != null) {
            try {
                p.abandon();
            } catch (IOException e) {
                LOG.warn("persistence: could not close storage of dropped database '{}'", name, e);
            }
        }
        db.setPersistence(null);
        if (name.equals(registry.getDefaultDatabaseName())) return;
        deleteTree(dbDir(name));
    }

    /**
     * A database is about to be renamed in the registry: move its directory and re-bind the
     * persistence layer to the same live database without replaying anything.
     */
    public void onDatabaseRenamed(String oldName, String newName, Database db) {
        if (oldName.equals(registry.getDefaultDatabaseName())) {
            LOG.warn("persistence: renaming the default database '{}' does not move its storage", oldName);
            return;
        }
        Persistence p = databases.remove(oldName);
        if (p == null) return;
        long currentLsn = p.currentLsn();
        Path from = dbDir(oldName);
        Path to = dbDir(newName);
        try {
            p.abandon();
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Put the database back on its old storage as far as possible.
            try {
                if (Files.exists(from)) {
                    Persistence restored = Persistence.attachExisting(db, from, fsync, checkpointBytes, currentLsn);
                    db.setPersistence(restored);
                    databases.put(oldName, restored);
                } else if (Files.exists(to)) {
                    Persistence restored = Persistence.attachExisting(db, to, fsync, checkpointBytes, currentLsn);
                    db.setPersistence(restored);
                    databases.put(oldName, restored);
                }
            } catch (IOException ignored) {
                LOG.error("persistence: could not restore storage after failed rename of '{}'", oldName, ignored);
            }
            throw new MemgresException("could not rename database \"" + oldName + "\": " + e.getMessage(), "58030");
        }
        try {
            Persistence renamed = Persistence.attachExisting(db, to, fsync, checkpointBytes, currentLsn);
            db.setPersistence(renamed);
            databases.put(newName, renamed);
        } catch (IOException e) {
            LOG.error("persistence: could not re-open storage after rename '{}' -> '{}'", oldName, newName, e);
            throw new MemgresException("could not rename database \"" + oldName + "\": " + e.getMessage(), "58030");
        }
    }

    // ------------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------------

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException first = null;
        for (Persistence p : databases.values()) {
            try {
                p.close();
            } catch (IOException e) {
                if (first == null) first = e;
                LOG.error("persistence: failed to flush database storage on close", e);
            }
        }
        databases.clear();
        for (Database db : registry.getAllDatabases()) {
            if (db.getPersistence() != defaultPersistence) db.setPersistence(null);
        }
        try {
            defaultPersistence.close();
        } catch (IOException e) {
            if (first == null) first = e;
        } finally {
            registry.getDefaultDatabase().setPersistence(null);
        }
        if (first != null) throw first;
    }

    /** Test hook: drop all instances without writing final checkpoints. */
    public void abandon() throws IOException {
        if (closed) return;
        closed = true;
        IOException first = null;
        for (Persistence p : databases.values()) {
            try {
                p.abandon();
            } catch (IOException e) {
                if (first == null) first = e;
            }
        }
        databases.clear();
        for (Database db : registry.getAllDatabases()) {
            if (db.getPersistence() != defaultPersistence) db.setPersistence(null);
        }
        try {
            defaultPersistence.abandon();
        } catch (IOException e) {
            if (first == null) first = e;
        } finally {
            registry.getDefaultDatabase().setPersistence(null);
        }
        if (first != null) throw first;
    }

    private void abandonExtras() {
        for (Persistence p : databases.values()) {
            try {
                p.abandon();
            } catch (IOException ignored) {
                // best effort
            }
        }
        databases.clear();
    }

    // ------------------------------------------------------------------------------------------
    // Directory naming
    // ------------------------------------------------------------------------------------------

    private Path dbDir(String name) {
        return databasesRoot.resolve(encodeDirName(name));
    }

    /** Hex of the UTF-8 bytes: injective, safe on every filesystem, no path separators. */
    static String encodeDirName(String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(DB_DIR_PREFIX.length() + bytes.length * 2);
        sb.append(DB_DIR_PREFIX);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    static String decodeDirName(String dirName) {
        if (dirName == null || dirName.length() <= DB_DIR_PREFIX.length()
                || !dirName.startsWith(DB_DIR_PREFIX)) return null;
        String hex = dirName.substring(DB_DIR_PREFIX.length());
        if ((hex.length() & 1) != 0) return null;
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            bytes[i] = (byte) ((hi << 4) | lo);
        }
        // Strict decoding: a byte sequence that is not valid UTF-8 must not collapse into
        // replacement characters, or two foreign directories could fabricate a phantom database.
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }

    private void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    LOG.warn("persistence: could not delete {}", p, e);
                }
            });
        } catch (IOException e) {
            LOG.warn("persistence: could not walk {}", dir, e);
        }
    }
}
