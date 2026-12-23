package com.memgres.engine;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.memgres.engine.parser.Parser;
import com.memgres.engine.parser.ast.AlterDefaultPrivilegesStmt;
import com.memgres.engine.parser.ast.CallStmt;
import com.memgres.engine.parser.ast.CloseStmt;
import com.memgres.engine.parser.ast.CopyStmt;
import com.memgres.engine.parser.ast.DeclareCursorStmt;
import com.memgres.engine.parser.ast.DeallocateStmt;
import com.memgres.engine.parser.ast.DeleteStmt;
import com.memgres.engine.parser.ast.DiscardStmt;
import com.memgres.engine.parser.ast.ExecuteStmt;
import com.memgres.engine.parser.ast.ExplainStmt;
import com.memgres.engine.parser.ast.FetchStmt;
import com.memgres.engine.parser.ast.InsertStmt;
import com.memgres.engine.parser.ast.ListenStmt;
import com.memgres.engine.parser.ast.LockStmt;
import com.memgres.engine.parser.ast.MaintenanceStmt;
import com.memgres.engine.parser.ast.MergeStmt;
import com.memgres.engine.parser.ast.NotifyStmt;
import com.memgres.engine.parser.ast.PrepareStmt;
import com.memgres.engine.parser.ast.RefreshMaterializedViewStmt;
import com.memgres.engine.parser.ast.SelectStmt;
import com.memgres.engine.parser.ast.SetOpStmt;
import com.memgres.engine.parser.ast.SetStmt;
import com.memgres.engine.parser.ast.Statement;
import com.memgres.engine.parser.ast.TransactionStmt;
import com.memgres.engine.parser.ast.TruncateStmt;
import com.memgres.engine.parser.ast.UnlistenStmt;
import com.memgres.engine.parser.ast.UpdateStmt;
import com.memgres.pgwire.PgWireValueFormatter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Crash-safe disk persistence for one {@link Database}: a checkpoint snapshot plus an append-only
 * write-ahead log (WAL).
 *
 * <h2>Durability model</h2>
 *
 * <p>Every committed change is appended as one {@code TXN} frame and, with {@code fsync} on, forced
 * to the storage device <em>before</em> the commit returns to the client. A process killed after
 * that point - {@code kill -9}, power loss of the process, panic - finds the frame again on the
 * next start: the header is complete, the CRC matches, and the record is replayed. A frame torn
 * while being written (the kill landed mid-write) fails the length/CRC check; the damaged region
 * is skipped and the scan resynchronises on the next intact frame, so a corrupted middle frame
 * loses only itself rather than every commit behind it. Garbage or a torn tail with no frame
 * behind it is dropped.</p>
 *
 * <h2>What a record carries</h2>
 *
 * <ul>
 *   <li><b>DDL</b> as the original statement text, replayed in order on a fresh database.</li>
 *   <li><b>Row changes</b>: either a whole table image (a transaction that touched schema state)
 *       or row-level additions/removals (a DML-only transaction), so a single-row update does not
 *       rewrite the whole table. Values are encoded with the same text format {@code COPY} uses
 *       and read back through {@link TypeCoercion#coerceForStorage}.</li>
 *   <li><b>Sequence counters</b> (whole set; small) so a {@code nextval} never hands the same value
 *       twice across a restart - written immediately when a sequence advances, not lazily at
 *       commit, so a value consumed by a transaction that never finishes is not reused.</li>
 *   <li><b>Large objects</b> (whole set) when one changed.</li>
 *   <li><b>Prepared transactions</b> ({@code PREPARE TRANSACTION}) so they survive a crash and can
 *       still be committed or rolled back afterwards.</li>
 * </ul>
 *
 * <h2>Files</h2>
 *
 * <pre>
 *   dataDir/pgcache.wal        append-only frames: magic(4) version(4) type(4) lsn(8) len(4) payload crc32(4)
 *                              (the CRC covers the 24-byte header plus the payload)
 *   dataDir/pgcache.ckpt       current checkpoint  (magic, version, lsn, len, payload, crc32 over header+payload)
 *   dataDir/pgcache.ckpt.prev  previous checkpoint (fallback when the current one is damaged)
 *   dataDir/pgcache.lock       advisory lock held for the lifetime of the instance
 * </pre>
 *
 * <p>A checkpoint is produced by replaying the on-disk checkpoint plus the WAL into a private,
 * offline {@link Database} - never by reading the live one - so concurrent writers cannot tear it.
 * It is written to a temporary file, forced, then atomically renamed. The previous checkpoint is
 * kept as a fallback, and the WAL is trimmed only up to the previous checkpoint's LSN, so a damaged
 * current checkpoint can always be rebuilt from {@code ckpt.prev} plus the retained WAL frames.</p>
 */
public final class Persistence implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(Persistence.class);

    private static final int MAGIC_WAL = 0x50474C47;   // "PGLG"
    private static final int MAGIC_CKPT = 0x50434B50;  // "PCKP"
    private static final int VERSION = 3;
    private static final int FRAME_TXN = 1;
    private static final int FRAME_PREPARE = 2;
    /** magic(4) + version(4) + type(4) + lsn(8) + len(4) */
    private static final int FRAME_HEADER = 24;
    private static final int CKPT_HEADER = 4 + 4 + 8 + 4; // magic + version + lsn + len

    private static final String WAL_FILE = "pgcache.wal";
    private static final String WAL_TMP = "pgcache.wal.tmp";
    private static final String CKPT_FILE = "pgcache.ckpt";
    private static final String CKPT_PREV = "pgcache.ckpt.prev";
    private static final String CKPT_TMP = "pgcache.ckpt.tmp";
    private static final String LOCK_FILE = "pgcache.lock";

    private final Database database;
    private final Path dir;
    private final Path walPath;
    private final Path ckptPath;
    private final Path ckptPrevPath;
    private final boolean fsync;
    private final long checkpointBytes;
    private final Object lock = new Object();

    private FileChannel walChannel;
    /** Exclusive advisory lock on the data directory: two live instances on one directory each
     *  appending frames would interleave LSNs and tear each other's log. Held for the instance's
     *  lifetime; the OS releases it when a killed process dies. */
    private FileChannel lockChannel;
    private java.nio.channels.FileLock dirLock;
    private long lsn = 0;
    private long walBytes = 0;
    /** WAL bytes appended since the last checkpoint. Retained WAL for the previous generation
     *  stays on disk, so the file size alone cannot be used as the checkpoint trigger. */
    private long walBytesSinceCheckpoint = 0;
    private boolean closed = false;

    /** Set once a disk write failed: the on-disk state can no longer be trusted to reflect memory. */
    private volatile boolean failed = false;
    private volatile String failureMessage;
    /** Test hook: next append fails with this error without touching the disk. */
    private IOException injectedWriteFailure;

    private Persistence(Database database, Path dir, boolean fsync, long checkpointBytes) {
        this.database = database;
        this.dir = dir;
        this.walPath = dir.resolve(WAL_FILE);
        this.ckptPath = dir.resolve(CKPT_FILE);
        this.ckptPrevPath = dir.resolve(CKPT_PREV);
        this.fsync = fsync;
        this.checkpointBytes = checkpointBytes;
    }

    /**
     * Open (or create) the persistence directory and recover the database from it. Recovery runs
     * to completion on the given, still empty, database before this returns.
     */
    public static Persistence open(Database database, Path dir, boolean fsync, long checkpointBytes)
            throws IOException {
        return open(database, dir, fsync, checkpointBytes, false);
    }

    /**
     * Open (or create) the persistence directory. When {@code clearDataOnStart} is true, all
     * persisted data in {@code dir} is deleted after the directory lock is acquired and before
     * recovery, so the database starts empty and the LSN sequence restarts from 1. The lock file
     * itself is preserved to keep mutual exclusion with any other live instance.
     */
    public static Persistence open(Database database, Path dir, boolean fsync, long checkpointBytes,
                                   boolean clearDataOnStart) throws IOException {
        Files.createDirectories(dir);
        Persistence p = new Persistence(database, dir, fsync, checkpointBytes);
        p.acquireDirectoryLock();
        try {
            if (clearDataOnStart) p.clearDataOnStart();
            p.recover();
        } catch (IOException | RuntimeException e) {
            p.releaseDirectoryLock();
            throw e;
        }
        return p;
    }

    /** Delete every persisted file and subdirectory except the lock file held by this instance. */
    private void clearDataOnStart() throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path entry : ds) {
                if (entry.getFileName().toString().equals(LOCK_FILE)) continue;
                deleteRecursively(entry);
            }
        }
        LOG.info("persistence: cleared existing data in {} on startup", dir);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (Files.isDirectory(path) && !Files.isSymbolicLink(path)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(path)) {
                for (Path child : ds) deleteRecursively(child);
            }
        }
        Files.deleteIfExists(path);
    }

    /**
     * Bind a persistence layer to a database whose state is already in memory and whose files were
     * moved as a unit (a renamed database). No recovery is performed: the in-memory database is
     * authoritative and the WAL keeps appending where it left off.
     */
    public static Persistence attachExisting(Database database, Path dir, boolean fsync,
                                             long checkpointBytes, long lsn) throws IOException {
        Files.createDirectories(dir);
        Persistence p = new Persistence(database, dir, fsync, checkpointBytes);
        p.acquireDirectoryLock();
        try {
            if (!Files.exists(p.walPath)) Files.createFile(p.walPath);
            p.walChannel = FileChannel.open(p.walPath, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            long size = p.walChannel.size();
            p.walChannel.position(size);
            p.lsn = lsn;
            p.walBytes = size;
        } catch (IOException e) {
            p.releaseDirectoryLock();
            throw e;
        }
        return p;
    }

    private void acquireDirectoryLock() throws IOException {
        lockChannel = FileChannel.open(dir.resolve(LOCK_FILE),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            dirLock = lockChannel.tryLock();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            dirLock = null;
        }
        if (dirLock == null) {
            lockChannel.close();
            lockChannel = null;
            throw new IOException("persistence directory is already in use by another instance: " + dir);
        }
    }

    private void releaseDirectoryLock() {
        try {
            if (dirLock != null && dirLock.isValid()) dirLock.release();
        } catch (IOException ignored) {
            // releasing an already broken lock is harmless
        }
        dirLock = null;
        try {
            if (lockChannel != null) lockChannel.close();
        } catch (IOException ignored) {
            // closing the lock file is best effort
        }
        lockChannel = null;
    }

    // ------------------------------------------------------------------------------------------
    // Failure state
    // ------------------------------------------------------------------------------------------

    /** True when a disk write failed and the database has been switched to read-only. */
    public boolean isFailed() { return failed; }

    /** The disk error that put this persistence layer into the failed state, or null. */
    public String getFailureMessage() { return failureMessage; }

    /**
     * Test hook: make the next WAL append fail with the given error, as a full or broken disk
     * would, without touching any file.
     */
    public void injectWriteFailureForTesting(IOException error) {
        synchronized (lock) {
            this.injectedWriteFailure = error;
        }
    }

    private void markFailed(IOException e) {
        failed = true;
        failureMessage = e.getMessage() != null ? e.getMessage() : e.toString();
        LOG.error("persistence failed for {} - database is now read-only", dir, e);
    }

    private void ensureWritable() {
        if (failed) {
            throw new MemgresException("persistence is unavailable, database is read-only: "
                    + failureMessage, "58030");
        }
    }

    private static MemgresException ioFailure(String what, IOException e) {
        return new MemgresException("could not persist " + what + ": " + e.getMessage(), "58030");
    }

    // ------------------------------------------------------------------------------------------
    // Recovery
    // ------------------------------------------------------------------------------------------

    private void recover() throws IOException {
        ReplayResult rr = replayDiskInto(database);
        // Any valid checkpoint has lsn >= 1; baseLsn == 0 therefore means neither checkpoint was
        // usable (missing or damaged). In that case the WAL must contain the complete history
        // starting at lsn 1 - otherwise accepting a truncated log would start from an empty
        // database, assign lsn 1 to new commits behind the existing frames, and then resurrect
        // those old frames on the next restart while dropping the new commits.
        if (rr.baseLsn == 0 && !rr.acceptedRanges.isEmpty() && !walStartsAtBeginning(rr)) {
            throw new IOException("no usable checkpoint and WAL does not start from the beginning: "
                    + dir);
        }
        if (rr.curCorrupt && Files.exists(ckptPath)) {
            try {
                Files.delete(ckptPath);
            } catch (IOException e) {
                LOG.warn("persistence: could not remove damaged checkpoint {}", ckptPath, e);
            }
            LOG.error("persistence: damaged checkpoint discarded; recovered from {}",
                    rr.baseFromPrev ? "previous checkpoint + WAL" : "WAL alone");
        }
        long retainFrom = 0;
        if (rr.baseFromPrev) {
            retainFrom = rr.baseLsn;
        } else if (rr.baseFromCur && Files.exists(ckptPrevPath)) {
            try {
                Checkpoint prev = readCheckpointFile(ckptPrevPath);
                if (prev != null) retainFrom = prev.lsn;
            } catch (IOException e) {
                LOG.warn("persistence: previous checkpoint unreadable, keeping whole WAL", e);
            }
        }
        database.clearDirtyVolatileState();
        synchronized (lock) {
            this.lsn = rr.lsn;
            rewriteWalFromReplay(rr, retainFrom);
        }
        // Prepared transactions that were never resolved are reinstated as pending records; their
        // effects are not applied until COMMIT PREPARED.
        for (PreparedRecord pr : rr.prepared.values()) {
            try {
                Database.PreparedTransaction pt = new Database.PreparedTransaction(
                        pr.gid, pr.transactionId,
                        OffsetDateTime.ofInstant(Instant.ofEpochMilli(pr.preparedAtMillis), ZoneOffset.UTC),
                        pr.owner, pr.databaseName,
                        new ArrayList<Session.UndoEntry>(), new ArrayList<Session.SqlRecord>(),
                        null,
                        new java.util.concurrent.ConcurrentHashMap<String, Set<Object[]>>(),
                        new java.util.concurrent.ConcurrentHashMap<String, Map<Object[], Object[]>>(),
                        new java.util.concurrent.ConcurrentHashMap<String, List<Object[]>>());
                pt.recoveredImage = pr;
                database.addPreparedTransaction(pt);
            } catch (RuntimeException e) {
                LOG.error("persistence: could not reinstate prepared transaction {}", pr.gid, e);
            }
        }
        LOG.info("persistence recovered: dir={} lsn={} ddlHistory={} walBytes={} prepared={} failed={}",
                dir, lsn, rr.ddlHistory.size(), walBytes, rr.prepared.size(), failed);
    }

    /** True when the scanned WAL starts with the very first frame (LSN 1 at offset 0). */
    private static boolean walStartsAtBeginning(ReplayResult rr) {
        if (rr.acceptedRanges.isEmpty()) return false;
        return rr.acceptedRanges.get(0)[0] == 0
                && rr.acceptedLsns.get(0) == 1L;
    }

    /** Result of replaying checkpoint + WAL from disk into a target database. */
    private static final class ReplayResult {
        long lsn = 0;
        long baseLsn = 0;
        boolean baseFromCur = false;
        boolean baseFromPrev = false;
        boolean curCorrupt = false;
        IOException curError;
        /** Frames accepted by the scan, in file order: {start, end} and their LSNs. */
        final List<int[]> acceptedRanges = new ArrayList<>();
        final List<Long> acceptedLsns = new ArrayList<>();
        byte[] walData = new byte[0];
        final List<String> ddlHistory = new ArrayList<>();
        final Map<String, PreparedRecord> prepared = new LinkedHashMap<>();
    }

    /**
     * Replay the on-disk checkpoint (falling back to {@code ckpt.prev} when the current one is
     * damaged) and then the WAL into {@code target}. Does not modify any file.
     */
    private ReplayResult replayDiskInto(Database target) throws IOException {
        ReplayResult rr = new ReplayResult();
        rr.walData = Files.exists(walPath) ? Files.readAllBytes(walPath) : new byte[0];

        Checkpoint base = null;
        try {
            base = readCheckpointFile(ckptPath);
        } catch (IOException e) {
            rr.curCorrupt = true;
            rr.curError = e;
            LOG.error("persistence: current checkpoint is damaged: {}", ckptPath, e);
        }
        if (base == null) {
            try {
                Checkpoint prev = readCheckpointFile(ckptPrevPath);
                if (prev != null) {
                    base = prev;
                    rr.baseFromPrev = true;
                    LOG.warn("persistence: recovering from previous checkpoint (lsn={})", prev.lsn);
                }
            } catch (IOException e) {
                LOG.error("persistence: previous checkpoint is damaged: {}", ckptPrevPath, e);
            }
        }
        if (base != null) {
            rr.baseLsn = base.lsn;
            rr.lsn = base.lsn;
            rr.baseFromCur = !rr.baseFromPrev;
            // A checkpoint without a WAL file means the log was removed or lost: silently starting
            // from the checkpoint alone would drop every commit written after it. Refuse instead.
            if (!Files.exists(walPath)) {
                throw new IOException("write-ahead log is missing while a checkpoint exists: " + walPath);
            }
        }

        Session session = new Session(target);
        try {
            if (base != null) {
                for (String ddl : base.ddl) {
                    execDdl(session, ddl);
                }
                applyTables(target, base.tables);
                applyViews(target, base.views);
                applySequences(target, base.sequences);
                if (base.lobs != null) {
                    target.getLargeObjectStore().restoreFromPersistence(base.lobs.objects, base.lobs.nextOid);
                }
                rr.ddlHistory.addAll(base.ddl);
                for (PreparedRecord pr : base.prepared) {
                    rr.prepared.put(pr.gid, pr);
                }
            }
            scanWal(target, session, rr);
        } finally {
            target.unregisterSession(session);
        }
        return rr;
    }

    private static final class Frame {
        int type;
        long lsn;
        int payloadStart;
        int payloadLen;
        int end;
    }

    /** Parse one frame at {@code off}; null when the bytes there are not a valid, intact frame. */
    private static Frame parseFrame(byte[] all, int off) {
        if (off < 0 || off + FRAME_HEADER > all.length) return null;
        int magic = readInt(all, off);
        int ver = readInt(all, off + 4);
        if (magic != MAGIC_WAL || ver != VERSION) return null;
        int type = readInt(all, off + 8);
        if (type != FRAME_TXN && type != FRAME_PREPARE) return null;
        long frameLsn = readLong(all, off + 12);
        int len = readInt(all, off + 20);
        if (len < 0 || (long) off + FRAME_HEADER + len + 4 > all.length) return null;
        int payloadStart = off + FRAME_HEADER;
        int crc = readInt(all, payloadStart + len);
        // The checksum covers the header as well as the payload: a flipped LSN byte would
        // otherwise pass as a valid frame, and the scan skips every later frame whose LSN looks
        // smaller than the corrupted one - silently losing acknowledged commits.
        if (crc != crc32(all, off, FRAME_HEADER + len)) return null;
        Frame f = new Frame();
        f.type = type;
        f.lsn = frameLsn;
        f.payloadStart = payloadStart;
        f.payloadLen = len;
        f.end = payloadStart + len + 4;
        return f;
    }

    /** Scan forward for the next intact frame; -1 when none exists. */
    private static int findNextValidFrame(byte[] all, int from) {
        byte[] magic = new byte[]{(byte) (MAGIC_WAL >>> 24), (byte) (MAGIC_WAL >>> 16),
                (byte) (MAGIC_WAL >>> 8), (byte) MAGIC_WAL};
        int limit = all.length - FRAME_HEADER - 4;
        for (int i = Math.max(0, from); i <= limit; i++) {
            if (all[i] != magic[0] || all[i + 1] != magic[1]
                    || all[i + 2] != magic[2] || all[i + 3] != magic[3]) continue;
            if (parseFrame(all, i) != null) return i;
        }
        return -1;
    }

    private void scanWal(Database target, Session session, ReplayResult rr) {
        byte[] all = rr.walData;
        int off = 0;
        while (off + FRAME_HEADER <= all.length) {
            Frame f = parseFrame(all, off);
            if (f == null) {
                int next = findNextValidFrame(all, off + 1);
                if (next < 0) {
                    if (off < all.length) {
                        LOG.error("persistence: dropping corrupt/torn WAL tail at offset {} ({} bytes)",
                                off, all.length - off);
                    }
                    break;
                }
                LOG.error("persistence: corrupt WAL region at offset {}..{}; resynchronising at {}"
                        + " (commits in the damaged region are lost)", off, next, next);
                off = next;
                continue;
            }
            rr.acceptedRanges.add(new int[]{off, f.end});
            rr.acceptedLsns.add(f.lsn);
            off = f.end;
            if (f.lsn <= rr.lsn) continue; // already contained in the checkpoint
            try {
                applyFrame(target, session, rr, f);
            } catch (IOException | RuntimeException e) {
                LOG.error("persistence: WAL frame at lsn {} could not be replayed", f.lsn, e);
            }
        }
    }

    private void applyFrame(Database target, Session session, ReplayResult rr, Frame f) throws IOException {
        byte[] payload = Arrays.copyOfRange(rr.walData, f.payloadStart, f.payloadStart + f.payloadLen);
        if (f.type == FRAME_PREPARE) {
            PreparedRecord pr = decodePrepared(new DataInputStream(new ByteArrayInputStream(payload)));
            rr.prepared.put(pr.gid, pr);
            rr.lsn = f.lsn;
            return;
        }
        Record rec = decodeRecord(new DataInputStream(new ByteArrayInputStream(payload)));
        if (rec.resolveGid != null) {
            PreparedRecord pending = rr.prepared.remove(rec.resolveGid);
            if (rec.resolveCommit) {
                if (hasBody(rec)) {
                    applyRecordBody(target, session, rec, rr);
                } else if (pending != null) {
                    applyPreparedImage(target, session, pending, rr);
                }
            }
        } else {
            applyRecordBody(target, session, rec, rr);
        }
        // Sequences and large objects are restored after the body, once any DDL in this record
        // has created the objects they belong to.
        if (!rec.sequences.isEmpty()) applySequences(target, rec.sequences);
        if (rec.lobs != null) {
            target.getLargeObjectStore().restoreFromPersistence(rec.lobs.objects, rec.lobs.nextOid);
        }
        rr.lsn = f.lsn;
    }

    private static boolean hasBody(Record rec) {
        return !rec.ddl.isEmpty() || !rec.tables.isEmpty()
                || !rec.deltas.isEmpty() || !rec.views.isEmpty();
    }

    private static void applyRecordBody(Database target, Session session, Record body, ReplayResult rr) {
        if (!body.ddl.isEmpty()) {
            for (String ddl : body.ddl) execDdl(session, ddl);
            if (rr != null) rr.ddlHistory.addAll(body.ddl);
        }
        if (!body.tables.isEmpty()) applyTables(target, body.tables);
        if (!body.deltas.isEmpty()) applyDeltas(target, body.deltas);
        if (!body.views.isEmpty()) applyViews(target, body.views);
    }

    private static void applyPreparedImage(Database target, Session session, PreparedRecord pr, ReplayResult rr) {
        applyRecordBody(target, session, pr.body, rr);
    }

    /**
     * Apply the stored effect of a prepared transaction to the live database (COMMIT PREPARED of a
     * transaction recovered from disk after a crash).
     */
    public void applyRecoveredPrepared(Database db, Object image) {
        if (!(image instanceof PreparedRecord)) return;
        PreparedRecord pr = (PreparedRecord) image;
        Session session = new Session(db);
        try {
            applyRecordBody(db, session, pr.body, null);
        } finally {
            db.unregisterSession(session);
        }
    }

    /**
     * Rebuild the WAL from the frames the scan accepted, keeping only frames with {@code lsn >
     * retainFrom}. When nothing is dropped and no garbage is present the file is left in place.
     * Leaves {@link #walChannel} open at the end of the resulting file.
     */
    private long rewriteWalFromReplay(ReplayResult rr, long retainFrom) throws IOException {
        List<int[]> kept = new ArrayList<>();
        boolean droppedAnything = false;
        for (int i = 0; i < rr.acceptedRanges.size(); i++) {
            if (rr.acceptedLsns.get(i) <= retainFrom) {
                droppedAnything = true;
                continue;
            }
            kept.add(rr.acceptedRanges.get(i));
        }
        boolean contiguous = true;
        int pos = 0;
        for (int[] r : kept) {
            if (r[0] != pos) {
                contiguous = false;
                break;
            }
            pos = r[1];
        }
        boolean unchanged = !droppedAnything && contiguous && kept.size() == rr.acceptedRanges.size()
                && pos == rr.walData.length;

        if (!unchanged) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            for (int[] r : kept) {
                bos.write(rr.walData, r[0], r[1] - r[0]);
            }
            byte[] out = bos.toByteArray();
            Path tmp = dir.resolve(WAL_TMP);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(ch, ByteBuffer.wrap(out));
                if (fsync) ch.force(true);
            }
            if (walChannel != null && walChannel.isOpen()) walChannel.close();
            atomicMove(tmp, walPath);
            walChannel = FileChannel.open(walPath, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            walChannel.position(out.length);
            walBytes = out.length;
            return out.length;
        }

        if (!Files.exists(walPath)) Files.createFile(walPath);
        if (walChannel == null || !walChannel.isOpen()) {
            walChannel = FileChannel.open(walPath, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
        }
        long size = rr.walData.length;
        if (walChannel.size() > size) {
            walChannel.truncate(size);
            if (fsync) walChannel.force(true);
        }
        walChannel.position(size);
        walBytes = size;
        return size;
    }

    private static void execDdl(Session session, String ddl) {
        try {
            session.execute(ddl);
        } catch (RuntimeException e) {
            // Keep replaying the rest of the log: a statement whose object already exists (or
            // whose dependency this build does not have) must not take the whole database down.
            LOG.error("persistence replay: DDL failed, continuing: {}", ddl, e);
        }
    }

    private static void applyTables(Database db, List<TableImage> tables) {
        if (tables == null) return;
        for (TableImage ti : tables) {
            Schema schema = db.getSchema(ti.schema);
            Table table = schema != null ? schema.getTable(ti.name) : null;
            if (table == null) {
                LOG.error("persistence replay: table {}.{} does not exist, {} rows skipped",
                        ti.schema, ti.name, ti.rows.size());
                continue;
            }
            List<Column> cols = table.getColumns();
            List<Object[]> rows = new ArrayList<>(ti.rows.size());
            for (String[] vals : ti.rows) {
                rows.add(decodeRow(cols, vals));
            }
            table.replaceAllRowsAndRebuildIndexes(rows);
            table.resetSerialCounter(ti.serialCounter);
        }
    }

    /** Turn one encoded row back into typed values for the table's columns. */
    private static Object[] decodeRow(List<Column> cols, String[] vals) {
        Object[] row = new Object[vals.length];
        for (int i = 0; i < vals.length; i++) {
            String text = vals[i];
            if (text == null) {
                row[i] = null;
            } else if (i < cols.size()) {
                row[i] = TypeCoercion.coerceForStorage(text, cols.get(i));
            } else {
                row[i] = text;
            }
        }
        return row;
    }

    /**
     * Restore the stored contents of materialized views. Replay re-executes CREATE MATERIALIZED
     * VIEW before any row image is applied, so the rows it computed at creation time are wrong
     * for every view that was later refreshed (or that was built on tables restored afterwards);
     * the image captured at commit time replaces them, keeping stale views stale.
     */
    private static void applyViews(Database db, List<ViewImage> views) {
        if (views == null) return;
        for (ViewImage vi : views) {
            Database.ViewDef existing = db.getView(vi.schema, vi.name);
            if (existing == null) {
                LOG.warn("persistence replay: materialized view {}.{} does not exist, {} rows skipped",
                        vi.schema, vi.name, vi.rows.size());
                continue;
            }
            List<Column> cols = existing.cachedColumns() != null
                    ? existing.cachedColumns() : Collections.<Column>emptyList();
            List<Object[]> rows = new ArrayList<>(vi.rows.size());
            for (String[] vals : vi.rows) {
                rows.add(decodeRow(cols, vals));
            }
            db.addView(new Database.ViewDef(existing.name(), existing.schemaName(), existing.query(),
                    existing.orReplace(), true, cols, rows, existing.sourceSQL(), existing.checkOption(),
                    existing.reloptions(), vi.populated));
        }
    }

    /**
     * Apply row-level changes: remove one matching occurrence of every removed row, then insert the
     * added rows. Matching is by the row's stored text form, which is how it was captured.
     */
    private static void applyDeltas(Database db, List<TableDelta> deltas) {
        if (deltas == null) return;
        for (TableDelta td : deltas) {
            Schema schema = db.getSchema(td.schema);
            Table table = schema != null ? schema.getTable(td.name) : null;
            if (table == null) {
                LOG.error("persistence replay: table {}.{} does not exist, {} row changes skipped",
                        td.schema, td.name, td.removed.size() + td.added.size());
                continue;
            }
            List<Column> cols = table.getColumns();
            if (!td.removed.isEmpty()) {
                Map<String, Deque<Object[]>> byKey = new HashMap<>();
                for (Object[] row : table.getRows()) {
                    String k = rowKey(row);
                    Deque<Object[]> q = byKey.get(k);
                    if (q == null) {
                        q = new ArrayDeque<>();
                        byKey.put(k, q);
                    }
                    q.add(row);
                }
                for (String[] vals : td.removed) {
                    String k = keyOfValues(vals);
                    Deque<Object[]> q = byKey.get(k);
                    Object[] match = (q != null && !q.isEmpty()) ? q.poll() : null;
                    if (match == null) {
                        // Text form differs in representation: fall back to typed equality.
                        Object[] typed = decodeRow(cols, vals);
                        for (Object[] row : table.getRows()) {
                            if (Arrays.deepEquals(row, typed)) {
                                match = row;
                                break;
                            }
                        }
                    }
                    if (match == null) {
                        LOG.warn("persistence replay: row to remove not found in {}.{}: {}",
                                td.schema, td.name, Arrays.toString(vals));
                        continue;
                    }
                    table.removeRow(match);
                }
            }
            for (String[] vals : td.added) {
                table.insertRow(decodeRow(cols, vals));
            }
            if (td.serialCounter > 0) table.resetSerialCounter(td.serialCounter);
        }
    }

    private static String rowKey(Object[] row) {
        StringBuilder sb = new StringBuilder();
        for (Object v : row) {
            String s = v == null ? null : PgWireValueFormatter.formatForStorage(v);
            appendKeyPart(sb, s);
        }
        return sb.toString();
    }

    private static String keyOfValues(String[] vals) {
        StringBuilder sb = new StringBuilder();
        for (String s : vals) {
            appendKeyPart(sb, s);
        }
        return sb.toString();
    }

    private static void appendKeyPart(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("-1:");
        } else {
            sb.append(s.length()).append(':').append(s);
        }
    }

    private static void applySequences(Database db, List<SeqImage> seqs) {
        if (seqs == null) return;
        for (SeqImage si : seqs) {
            Sequence seq = db.getSequence(si.schema, si.name);
            if (seq == null) {
                LOG.warn("persistence replay: sequence {}.{} does not exist, skipping state", si.schema, si.name);
                continue;
            }
            seq.setCurrentValue(si.value, si.called);
        }
    }

    // ------------------------------------------------------------------------------------------
    // Commit path (called from Session)
    // ------------------------------------------------------------------------------------------

    /**
     * Persist one explicit transaction that has just committed. {@code undo} and {@code sqlLog}
     * are the session's transaction buffers; the caller clears them after this returns.
     *
     * <p>The whole capture-then-append sequence runs under {@link #lock}. Capturing outside the
     * lock let two committing sessions reorder themselves: one captured the table before the
     * other had published its rows, then appended its older image at a higher LSN, and replay
     * applied the stale image last - losing a commit the client had already been told succeeded.
     * Holding the lock across capture makes capture order equal LSN order, and each capture sees
     * every commit whose frame was appended before it.</p>
     */
    public void persistCommit(Session session, List<Session.UndoEntry> undo, List<Session.SqlRecord> sqlLog) {
        synchronized (lock) {
            if (closed) return;
            Record r = new Record();
            boolean schemaTouched = collectSchemaEffects(r, sqlLog, undo);
            boolean viewsTouched = collectViewsTouched(sqlLog);
            boolean dirtyVolatile = database.hasDirtyVolatileState();
            if (r.ddl.isEmpty() && !schemaTouched && !viewsTouched
                    && (undo == null || undo.isEmpty()) && !dirtyVolatile) {
                return;
            }
            if (schemaTouched) {
                r.tables = captureAllTables(database, session);
                r.views = captureViews(database);
            } else {
                captureRowChanges(database, session, undo, r.tables, r.deltas);
                if (viewsTouched) r.views = captureViews(database);
            }
            if (r.tables.isEmpty() && r.deltas.isEmpty() && r.views.isEmpty() && r.ddl.isEmpty()
                    && !dirtyVolatile) {
                return;
            }
            appendRecord(r, dirtyVolatile);
        }
    }

    /**
     * Persist a transaction that was prepared earlier and has just been committed by COMMIT
     * PREPARED. The session that ran the work is gone; its undo log and SQL log live on the
     * prepared-transaction record, so they are passed in directly. The record also resolves the
     * prepared GID so recovery does not apply the prepared image a second time.
     */
    public void persistPreparedCommit(Database db, String gid, Session self,
                                      List<Session.UndoEntry> undo,
                                      List<Session.SqlRecord> sqlLog) {
        synchronized (lock) {
            if (closed) return;
            Record r = new Record();
            boolean schemaTouched = collectSchemaEffects(r, sqlLog, undo);
            boolean viewsTouched = collectViewsTouched(sqlLog);
            boolean dirtyVolatile = db.hasDirtyVolatileState();
            if (schemaTouched) {
                r.tables = captureAllTables(db, self);
                r.views = captureViews(db);
            } else {
                captureRowChanges(db, self, undo, r.tables, r.deltas);
                if (viewsTouched) r.views = captureViews(db);
            }
            r.resolveGid = gid;
            r.resolveCommit = true;
            appendRecord(r, dirtyVolatile);
        }
    }

    /** Record that a prepared transaction was rolled back (or, for a recovered image, committed). */
    public void persistResolvePrepared(Database db, String gid, boolean commit) {
        synchronized (lock) {
            if (closed) return;
            Record r = new Record();
            r.resolveGid = gid;
            r.resolveCommit = commit;
            appendRecord(r, false);
        }
    }

    /**
     * Persist a PREPARE TRANSACTION: the GID and the transaction's net effect (DDL, row changes,
     * materialized view contents) captured against the committed state. The effects are applied
     * only when a later COMMIT PREPARED resolves it, in this run or after a crash.
     */
    public void persistPrepare(Database db, Session session, String gid, long transactionId,
                               String owner, String dbName, OffsetDateTime preparedAt,
                               List<Session.UndoEntry> undo, List<Session.SqlRecord> sqlLog) {
        synchronized (lock) {
            if (closed) return;
            ensureWritable();
            Record body = new Record();
            boolean schemaTouched = collectSchemaEffects(body, sqlLog, undo);
            boolean viewsTouched = collectViewsTouched(sqlLog);
            if (schemaTouched) {
                // Only the tables this transaction actually changed belong in the prepared image.
                // The image is applied later, possibly after a crash and after other transactions
                // committed rows; substituting a snapshot of every table would silently erase
                // those later commits in tables this transaction never touched.
                body.tables = tablesChangedByTransaction(
                        captureAllTables(db, null), captureAllTables(db, session));
                body.views = preparedViews(db, sqlLog);
            } else {
                captureRowChanges(db, session, undo, body.tables, body.deltas);
                if (viewsTouched) body.views = preparedViews(db, sqlLog);
            }
            PreparedRecord pr = new PreparedRecord();
            pr.gid = gid;
            pr.owner = owner;
            pr.databaseName = dbName;
            pr.transactionId = transactionId;
            pr.preparedAtMillis = preparedAt != null ? preparedAt.toInstant().toEpochMilli()
                    : System.currentTimeMillis();
            pr.body = body;
            byte[] payload;
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
                DataOutputStream out = new DataOutputStream(bos);
                encodePrepared(out, pr);
                out.flush();
                payload = bos.toByteArray();
            } catch (IOException e) {
                throw new IllegalStateException("failed to encode prepared transaction", e);
            }
            appendFrame(FRAME_PREPARE, payload);
        }
    }

    /**
     * Persist an autocommit statement. {@code deltaUndo} is null when the statement failed or
     * recorded nothing. Sequence and large-object movement is persisted even for a failed
     * statement: PostgreSQL never rolls back nextval, and losing a consumed value across a
     * restart would hand it out twice.
     */
    public void persistAutocommit(Session session, List<Session.UndoEntry> deltaUndo,
                                  boolean failed, Session.SqlRecord sqlRecord,
                                  List<Session.SqlRecord> stmtSql) {
        synchronized (lock) {
            if (closed) return;
            boolean dirtyVolatile = database.hasDirtyVolatileState();
            if (failed) {
                if (!dirtyVolatile) return;
                appendRecord(new Record(), true);
                return;
            }
            Record r = new Record();
            boolean schemaTouched;
            if (stmtSql != null && !stmtSql.isEmpty()) {
                schemaTouched = collectSchemaEffects(r, stmtSql, deltaUndo);
            } else {
                schemaTouched = collectSchemaEffects(r, sqlRecord != null
                        ? Collections.singletonList(sqlRecord) : null, deltaUndo);
            }
            boolean viewsTouched = collectViewsTouched(stmtSql != null && !stmtSql.isEmpty() ? stmtSql
                    : (sqlRecord != null ? Collections.singletonList(sqlRecord) : null));
            boolean hasRowUndo = hasRowUndo(deltaUndo);
            if (r.ddl.isEmpty() && !hasRowUndo && !viewsTouched && !dirtyVolatile) return;
            if (schemaTouched) {
                r.tables = captureAllTables(database, session);
                r.views = captureViews(database);
            } else {
                if (hasRowUndo) {
                    captureRowChanges(database, session, deltaUndo, r.tables, r.deltas);
                }
                if (viewsTouched) r.views = captureViews(database);
            }
            if (r.tables.isEmpty() && r.deltas.isEmpty() && r.views.isEmpty() && r.ddl.isEmpty()
                    && !dirtyVolatile) {
                return;
            }
            appendRecord(r, dirtyVolatile);
        }
    }

    /**
     * Persist the rows written by a COPY FROM that ran outside an explicit transaction (the
     * session never entered one, so no commit() will fire). Called before the client is told the
     * COPY succeeded.
     */
    public void persistBulkCopy(Session session, String tableName) {
        synchronized (lock) {
            if (closed || tableName == null) return;
            Table table;
            try {
                table = session.resolveTable(tableName);
            } catch (RuntimeException e) {
                LOG.warn("persistence: cannot resolve COPY target {}", tableName, e);
                return;
            }
            if (table == null) return;
            String schemaName = table.getSchemaName() != null ? table.getSchemaName() : "public";
            if (isSystemSchema(schemaName)) return;
            Record r = new Record();
            r.tables = Collections.singletonList(captureTable(database, schemaName, table, session));
            appendRecord(r, database.hasDirtyVolatileState());
        }
    }

    /** Collect the schema DDL of these statements into {@code r.ddl}; returns schemaTouched. */
    private static boolean collectSchemaEffects(Record r, List<Session.SqlRecord> records,
                                                List<Session.UndoEntry> undo) {
        boolean schemaTouched = hasNonRowUndo(undo);
        if (records != null) {
            for (Session.SqlRecord rec : records) {
                if (rec == null) continue;
                if (classify(rec.sql) == DdlClass.SCHEMA) {
                    addDdl(r.ddl, rec);
                    schemaTouched = true;
                }
            }
        }
        return schemaTouched;
    }

    private static boolean collectViewsTouched(List<Session.SqlRecord> records) {
        if (records == null) return false;
        boolean touched = false;
        for (Session.SqlRecord rec : records) {
            if (rec != null && isRefreshMaterializedView(rec.sql)) touched = true;
        }
        return touched;
    }

    /** Append a DDL entry together with the search_path it was written under. The wrapper
     *  statements are ordinary SQL, so the flat string list on disk keeps replaying correctly. */
    private static void addDdl(List<String> out, Session.SqlRecord rec) {
        if (rec.searchPath != null && !rec.searchPath.isEmpty()) {
            out.add("SET search_path TO " + rec.searchPath);
            out.add(rec.sql);
            out.add("RESET search_path");
        } else {
            out.add(rec.sql);
        }
    }

    /**
     * Write a record holding only the volatile counters (sequences, large objects) when they
     * moved without a commit to carry them -- a rolled-back transaction that called nextval,
     * a failed statement, a rolled-back prepared transaction. PostgreSQL lets those survive the
     * abort; a crash before the next commit would otherwise hand out the same value twice.
     * Does nothing when nothing is dirty.
     */
    public void persistVolatile() {
        synchronized (lock) {
            if (closed) return;
            if (!database.hasDirtyVolatileState()) return;
            appendRecord(new Record(), true);
        }
    }

    /**
     * Best-effort volatile flush for rollback paths: a disk error is logged (and switches the
     * database to read-only) but must not turn the ROLLBACK itself into an error.
     */
    public void persistVolatileQuietly() {
        try {
            persistVolatile();
        } catch (RuntimeException e) {
            LOG.warn("persistence: volatile flush during rollback failed", e);
        }
    }

    private void appendRecord(Record r, boolean includeVolatile) {
        if (includeVolatile) {
            // Clear the dirty marks BEFORE reading the values: a nextval or lo_put landing after
            // the clear sets the mark again and gets its own record, while one that landed before
            // is in the snapshot read here. Clearing after the snapshot could swallow a change
            // that arrived in between and lose that sequence value across a crash.
            database.clearDirtyVolatileState();
            r.sequences = captureSequences(database);
            r.lobs = captureLobs(database);
        }
        byte[] payload;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
            DataOutputStream out = new DataOutputStream(bos);
            encodeRecord(out, r);
            out.flush();
            payload = bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("failed to encode persistence record", e);
        }
        appendFrame(FRAME_TXN, payload);
    }

    // ------------------------------------------------------------------------------------------
    // Frame writing
    // ------------------------------------------------------------------------------------------

    private long appendFrame(int type, byte[] payload) {
        synchronized (lock) {
            if (closed || walChannel == null) {
                throw new IllegalStateException("persistence is closed");
            }
            ensureWritable();
            IOException injected = injectedWriteFailure;
            if (injected != null) {
                injectedWriteFailure = null;
                markFailed(injected);
                throw ioFailure("write-ahead log frame", injected);
            }
            long frameLsn = lsn + 1;
            try {
                byte[] frame = new byte[FRAME_HEADER + payload.length + 4];
                writeInt(frame, 0, MAGIC_WAL);
                writeInt(frame, 4, VERSION);
                writeInt(frame, 8, type);
                writeLong(frame, 12, frameLsn);
                writeInt(frame, 20, payload.length);
                System.arraycopy(payload, 0, frame, FRAME_HEADER, payload.length);
                writeInt(frame, FRAME_HEADER + payload.length, crc32(frame, 0, FRAME_HEADER + payload.length));
                writeFully(walChannel, ByteBuffer.wrap(frame));
                if (fsync) walChannel.force(false);
                lsn = frameLsn;
                walBytes += frame.length;
                walBytesSinceCheckpoint += frame.length;
            } catch (IOException e) {
                markFailed(e);
                throw ioFailure("write-ahead log frame", e);
            }
            if (checkpointBytes > 0 && walBytesSinceCheckpoint >= checkpointBytes) {
                try {
                    runCheckpoint();
                } catch (IOException e) {
                    markFailed(e);
                    throw ioFailure("checkpoint", e);
                }
            }
            return frameLsn;
        }
    }

    // ------------------------------------------------------------------------------------------
    // Checkpoint
    // ------------------------------------------------------------------------------------------

    /**
     * Fold the checkpoint + WAL on disk into a fresh checkpoint: replay into an offline database,
     * snapshot its state, write the file atomically, rotate the previous checkpoint, then trim
     * the WAL frames up to the previous checkpoint. Runs under {@code lock}.
     */
    private void runCheckpoint() throws IOException {
        Database offline = new Database();
        ReplayResult rr = replayDiskInto(offline);
        Record ck = new Record();
        ck.ddl = compactDdlHistory(rr.ddlHistory);
        ck.tables = captureAllTablesRaw(offline);
        ck.views = captureViews(offline);
        ck.sequences = captureSequences(offline);
        ck.lobs = captureLobs(offline);
        ck.prepared = new ArrayList<>(rr.prepared.values());
        byte[] payload;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
        DataOutputStream out = new DataOutputStream(bos);
        encodeRecord(out, ck);
        out.flush();
        payload = bos.toByteArray();

        byte[] file = new byte[CKPT_HEADER + payload.length + 4];
        writeInt(file, 0, MAGIC_CKPT);
        writeInt(file, 4, VERSION);
        writeLong(file, 8, rr.lsn);
        writeInt(file, 16, payload.length);
        System.arraycopy(payload, 0, file, CKPT_HEADER, payload.length);
        writeInt(file, CKPT_HEADER + payload.length, crc32(file, 0, CKPT_HEADER + payload.length));

        Path tmp = dir.resolve(CKPT_TMP);
        try (FileChannel ch = FileChannel.open(tmp,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            writeFully(ch, ByteBuffer.wrap(file));
            ch.force(true);
        }
        long prevLsn = 0;
        if (rr.baseFromCur && Files.exists(ckptPath)) {
            // Keep the previous generation as fallback; its LSN bounds which WAL frames stay.
            prevLsn = rr.baseLsn;
            atomicMove(ckptPath, ckptPrevPath);
        } else if (rr.baseFromPrev) {
            prevLsn = rr.baseLsn;
        }
        atomicMove(tmp, ckptPath);
        rewriteWalFromReplay(rr, prevLsn);
        lsn = Math.max(lsn, rr.lsn);
        walBytesSinceCheckpoint = 0;
        LOG.info("persistence checkpoint written: lsn={} ddlHistory={} tables={} prepared={} walBytes={}",
                lsn, ck.ddl.size(), ck.tables.size(), ck.prepared.size(), walBytes);
    }

    /**
     * Write every byte of the buffer. {@link FileChannel#write(ByteBuffer)} is allowed to perform
     * a short write; ignoring its return value would let a torn WAL frame or checkpoint be treated
     * as a completed, acknowledged commit.
     */
    private static void writeFully(java.nio.channels.WritableByteChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = ch.write(buf);
            if (n <= 0) {
                throw new IOException("short write: " + buf.remaining() + " bytes left");
            }
        }
    }

    private static void atomicMove(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Checkpoint readCheckpointFile(Path path) throws IOException {
        if (!Files.exists(path)) return null;
        byte[] all = Files.readAllBytes(path);
        if (all.length < CKPT_HEADER + 4) {
            throw new IOException("checkpoint file is truncated: " + path);
        }
        int magic = readInt(all, 0);
        int ver = readInt(all, 4);
        if (magic != MAGIC_CKPT || ver != VERSION) {
            throw new IOException("checkpoint file has an unrecognised header: " + path);
        }
        long ckLsn = readLong(all, 8);
        int len = readInt(all, 16);
        if (len < 0 || (long) CKPT_HEADER + len + 4 > all.length) {
            throw new IOException("checkpoint file length is invalid: " + path);
        }
        byte[] payload = Arrays.copyOfRange(all, CKPT_HEADER, CKPT_HEADER + len);
        int crc = readInt(all, CKPT_HEADER + len);
        // Checksum the header too: its LSN decides which WAL frames count as already applied, so
        // a corrupted LSN that still passed the check could silently skip or duplicate commits.
        if (crc != crc32(all, 0, CKPT_HEADER + len)) {
            throw new IOException("checkpoint file failed its checksum: " + path);
        }
        Checkpoint ck = new Checkpoint();
        ck.lsn = ckLsn;
        try {
            Record rd = decodeRecord(new DataInputStream(new ByteArrayInputStream(payload)));
            ck.ddl = rd.ddl;
            ck.tables = rd.tables;
            ck.views = rd.views;
            ck.sequences = rd.sequences;
            ck.lobs = rd.lobs;
            ck.prepared = rd.prepared;
        } catch (RuntimeException e) {
            throw new IOException("checkpoint payload is damaged: " + path, e);
        }
        return ck;
    }

    /**
     * Drop this instance without writing a checkpoint: stops accepting writes, closes the file
     * handles and releases the directory lock, leaving the files exactly as the last durable WAL
     * write left them. Used to simulate a process crash in tests.
     */
    public void abandon() throws IOException {
        synchronized (lock) {
            if (closed) return;
            try {
                if (walChannel != null) walChannel.close();
            } finally {
                closed = true;
                walChannel = null;
                releaseDirectoryLock();
            }
        }
    }

    /** The LSN of the last durable frame written by this instance. */
    public long currentLsn() {
        synchronized (lock) {
            return lsn;
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (lock) {
            if (closed) return;
            try {
                if (walChannel != null && walChannel.isOpen() && !failed) {
                    runCheckpoint();
                }
            } finally {
                try {
                    if (walChannel != null) walChannel.close();
                } finally {
                    closed = true;
                    walChannel = null;
                    releaseDirectoryLock();
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Capture: table images, row changes, views, sequences, large objects
    // ------------------------------------------------------------------------------------------

    private static List<TableImage> captureAllTables(Database db, Session self) {
        List<TableImage> out = new ArrayList<>();
        for (Map.Entry<String, Schema> se : db.getSchemas().entrySet()) {
            String sn = se.getKey();
            if (isSystemSchema(sn)) continue;
            for (Map.Entry<String, Table> te : se.getValue().getTables().entrySet()) {
                out.add(captureTable(db, sn, te.getValue(), self));
            }
        }
        return out;
    }

    private static List<TableImage> captureAllTablesRaw(Database db) {
        return captureAllTables(db, null);
    }

    /**
     * Tables whose contents differ between the committed state ({@code before}, taken with no
     * session so every session's uncommitted work is hidden) and the state this transaction sees
     * ({@code after}). A prepared transaction must persist images only for these: an image of an
     * untouched table applied at COMMIT PREPARED time would overwrite rows other transactions
     * committed after the prepare.
     */
    private static List<TableImage> tablesChangedByTransaction(List<TableImage> before,
                                                              List<TableImage> after) {
        Map<String, TableImage> prior = new HashMap<>();
        for (TableImage t : before) prior.put(t.schema + "\u0000" + t.name, t);
        List<TableImage> changed = new ArrayList<>();
        for (TableImage a : after) {
            TableImage b = prior.get(a.schema + "\u0000" + a.name);
            if (b == null || !sameTableImage(a, b)) changed.add(a);
        }
        return changed;
    }

    private static boolean sameTableImage(TableImage a, TableImage b) {
        if (a.colCount != b.colCount || a.serialCounter != b.serialCounter) return false;
        if (a.rows.size() != b.rows.size()) return false;
        for (int i = 0; i < a.rows.size(); i++) {
            if (!Arrays.equals(a.rows.get(i), b.rows.get(i))) return false;
        }
        return true;
    }

    /**
     * Materialized-view snapshots that a prepared transaction is responsible for. Capturing every
     * view would let a later COMMIT PREPARED replace rows of views refreshed by other sessions
     * after the prepare; only views named by the transaction's own statements are included.
     */
    private static List<ViewImage> preparedViews(Database db, List<Session.SqlRecord> sqlLog) {
        List<ViewImage> all = captureViews(db);
        if (all.isEmpty()) return all;
        if (sqlLog == null || sqlLog.isEmpty()) return all;
        List<ViewImage> out = new ArrayList<>();
        for (ViewImage vi : all) {
            for (Session.SqlRecord rec : sqlLog) {
                if (rec != null && rec.sql != null && mention(rec.sql, vi.name)) {
                    out.add(vi);
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Snapshot every materialized view's stored rows. Regular views hold no data and are rebuilt
     * from their definition during DDL replay, so only materialized ones need an image.
     */
    private static List<ViewImage> captureViews(Database db) {
        List<ViewImage> out = new ArrayList<>();
        for (Database.ViewDef v : db.getViews().values()) {
            if (!v.materialized()) continue;
            String sn = v.schemaName() != null ? v.schemaName() : "public";
            if (isSystemSchema(sn)) continue;
            ViewImage vi = new ViewImage();
            vi.schema = sn;
            vi.name = v.name();
            vi.populated = v.populated();
            List<String[]> encoded = new ArrayList<>();
            List<Object[]> rows = v.cachedRows();
            if (rows != null) {
                for (Object[] row : rows) {
                    encoded.add(encodeValues(row));
                }
            }
            vi.rows = encoded;
            out.add(vi);
        }
        return out;
    }

    private static String[] encodeValues(Object[] row) {
        String[] vals = new String[row.length];
        for (int i = 0; i < row.length; i++) {
            Object v = row[i];
            vals[i] = v == null ? null : PgWireValueFormatter.formatForStorage(v);
        }
        return vals;
    }

    /** One table's committed work inside a transaction, as row-level changes. */
    private static final class TableWork {
        final String schema;
        final String name;
        final Map<Object[], RowState> states = new IdentityHashMap<>();
        final List<Object[]> order = new ArrayList<>();
        boolean fallback; // values could not be determined reliably: write a full image instead

        TableWork(String schema, String name) {
            this.schema = schema;
            this.name = name;
        }

        RowState state(Object[] row) {
            RowState st = states.get(row);
            if (st == null) {
                st = new RowState(row);
                states.put(row, st);
                order.add(row);
            }
            return st;
        }
    }

    private static final class RowState {
        final Object[] row;
        boolean inserted;
        boolean updated;
        boolean deleted;
        Object[] firstPre;
        Object[] lastNew;
        Object[] deletedValues;

        RowState(Object[] row) {
            this.row = row;
        }
    }

    /**
     * Turn the undo log into net row-level changes per table: each row the transaction touched
     * becomes a removal of its pre-transaction values and/or an addition of its final values.
     * When the final values of an updated row cannot be determined the table falls back to a
     * whole-table image.
     */
    private static void captureRowChanges(Database db, Session self, List<Session.UndoEntry> undo,
                                          List<TableImage> fullOut, List<TableDelta> deltaOut) {
        if (undo == null || undo.isEmpty()) return;
        Map<String, TableWork> works = new LinkedHashMap<>();
        for (Session.UndoEntry e : undo) {
            if (e instanceof Session.InsertUndo) {
                Session.InsertUndo iu = (Session.InsertUndo) e;
                String sn = iu.schema != null ? iu.schema : "public";
                TableWork w = works.computeIfAbsent(sn + "\u0000" + iu.tableName,
                        k -> new TableWork(sn, iu.tableName));
                RowState st = w.state(iu.row);
                st.inserted = true;
                if (st.lastNew == null) {
                    Object[] snap = iu.afterImage();
                    if (snap != null) st.lastNew = snap;
                }
            } else if (e instanceof Session.UpdateUndo) {
                Session.UpdateUndo uu = (Session.UpdateUndo) e;
                String sn = uu.schema != null ? uu.schema : "public";
                TableWork w = works.computeIfAbsent(sn + "\u0000" + uu.tableName,
                        k -> new TableWork(sn, uu.tableName));
                RowState st = w.state(uu.row);
                st.updated = true;
                if (st.firstPre == null && uu.oldValues != null) {
                    st.firstPre = Arrays.copyOf(uu.oldValues, uu.oldValues.length);
                }
                Object[] after = uu.afterImage();
                if (after != null) {
                    st.lastNew = Arrays.copyOf(after, after.length);
                } else if (st.lastNew == null) {
                    w.fallback = true;
                }
            } else if (e instanceof Session.DeleteUndo) {
                Session.DeleteUndo du = (Session.DeleteUndo) e;
                String sn = du.schema != null ? du.schema : "public";
                TableWork w = works.computeIfAbsent(sn + "\u0000" + du.tableName,
                        k -> new TableWork(sn, du.tableName));
                for (Object[] row : du.rows) {
                    RowState st = w.state(row);
                    st.deleted = true;
                    if (st.deletedValues == null) {
                        st.deletedValues = Arrays.copyOf(row, row.length);
                    }
                }
            }
        }
        for (TableWork w : works.values()) {
            if (isSystemSchema(w.schema)) continue;
            Schema schema = db.getSchema(w.schema);
            Table table = schema != null ? schema.getTable(w.name) : null;
            if (table == null) continue;
            if (w.fallback) {
                fullOut.add(captureTable(db, w.schema, table, self));
                continue;
            }
            TableDelta delta = new TableDelta();
            delta.schema = w.schema;
            delta.name = w.name;
            delta.serialCounter = table.getSerialCounter();
            for (Object[] row : w.order) {
                RowState st = w.states.get(row);
                if (st.inserted) {
                    if (st.deleted) continue; // inserted then deleted in the same transaction
                    Object[] vals = st.lastNew != null ? st.lastNew : Arrays.copyOf(row, row.length);
                    delta.added.add(encodeValues(vals));
                } else if (st.deleted) {
                    Object[] vals = st.firstPre != null ? st.firstPre : st.deletedValues;
                    delta.removed.add(encodeValues(vals));
                } else if (st.updated) {
                    Object[] pre = st.firstPre != null ? st.firstPre : Arrays.copyOf(row, row.length);
                    Object[] post = st.lastNew != null ? st.lastNew : Arrays.copyOf(row, row.length);
                    if (!Arrays.deepEquals(pre, post)) {
                        delta.removed.add(encodeValues(pre));
                        delta.added.add(encodeValues(post));
                    }
                }
            }
            if (!delta.removed.isEmpty() || !delta.added.isEmpty()) {
                deltaOut.add(delta);
            }
        }
    }

    private static TableImage captureTable(Database db, String schemaName, Table table, Session self) {
        List<Object[]> rows = committedRows(db, schemaName, table, self);
        List<Column> cols = table.getColumns();
        int colCount = cols.size();
        List<String[]> encoded = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            int len = row.length;
            if (len != colCount) {
                LOG.warn("persistence: table {}.{} row width {} differs from column count {}; keeping row as stored",
                        schemaName, table.getName(), len, colCount);
            }
            encoded.add(encodeValues(row));
        }
        TableImage ti = new TableImage();
        ti.schema = schemaName;
        ti.name = table.getName();
        ti.serialCounter = table.getSerialCounter();
        ti.colCount = colCount;
        ti.rows = encoded;
        return ti;
    }

    /**
     * The rows of one table as the given session sees them: other sessions' uncommitted INSERTs
     * dropped, their uncommitted UPDATE after-images replaced by the pre-image, and their
     * uncommitted DELETEs added back. Mirrors {@link Database#exportSnapshot(Session)}.
     */
    private static List<Object[]> committedRows(Database db, String schemaName, Table table, Session self) {
        String key = schemaName + "." + table.getName();
        List<Object[]> rows = table.getRows();
        Set<Object[]> otherInserts = Collections.newSetFromMap(new IdentityHashMap<Object[], Boolean>());
        Map<Object[], Object[]> otherUpdates = new IdentityHashMap<>();
        List<Object[]> otherDeletes = new ArrayList<>();
        for (Session other : db.getActiveSessions()) {
            if (other == self || !other.isInTransaction()) continue;
            otherInserts.addAll(other.getUncommittedInserts(key));
            otherUpdates.putAll(other.getUncommittedUpdates(key));
            otherDeletes.addAll(other.getUncommittedDeletes(key));
        }
        if (otherInserts.isEmpty() && otherUpdates.isEmpty() && otherDeletes.isEmpty()) {
            List<Object[]> copy = new ArrayList<>(rows.size());
            for (Object[] row : rows) {
                copy.add(Arrays.copyOf(row, row.length));
            }
            return copy;
        }
        List<Object[]> copy = new ArrayList<>(rows.size() + otherDeletes.size());
        for (Object[] row : rows) {
            if (otherInserts.contains(row)) continue;
            Object[] before = otherUpdates.get(row);
            Object[] visible = before != null ? before : row;
            copy.add(Arrays.copyOf(visible, visible.length));
        }
        for (Object[] deleted : otherDeletes) {
            if (!otherInserts.contains(deleted)) {
                Object[] before = otherUpdates.get(deleted);
                Object[] visible = before != null ? before : deleted;
                copy.add(Arrays.copyOf(visible, visible.length));
            }
        }
        return copy;
    }

    private static List<SeqImage> captureSequences(Database db) {
        List<SeqImage> out = new ArrayList<>();
        for (Sequence seq : db.getSequences().values()) {
            SeqImage si = new SeqImage();
            si.schema = seq.getSchemaName() != null ? seq.getSchemaName() : "public";
            si.name = seq.getName();
            si.value = seq.currValRaw();
            si.called = seq.isCalled();
            out.add(si);
        }
        return out;
    }

    private static LobImage captureLobs(Database db) {
        LargeObjectStore los = db.getLargeObjectStore();
        return new LobImage(los.snapshotForPersistence(), los.nextOidForPersistence());
    }

    private static boolean isSystemSchema(String name) {
        return name == null || name.equals("pg_catalog") || name.equals("information_schema")
                || name.startsWith("pg_toast") || name.startsWith("pg_temp");
    }

    // ------------------------------------------------------------------------------------------
    // DDL history compaction
    // ------------------------------------------------------------------------------------------

    /**
     * Drop statements that only concern objects which no longer exist. A workload that creates
     * and drops relations (scratch tables, rebuilt indexes, migration churn) otherwise leaves the
     * whole dead history in every checkpoint, and every restart replays all of it.
     *
     * <p>Only pairs that are provably self-contained are removed: the statement's every
     * mentioned object name is dead, and no kept statement mentions any of those names anywhere
     * in its text. Anything uncertain (unparseable statement, reference inside a function body,
     * multi-object statement touching a live object) keeps its history untouched. Objects that
     * still exist are never removed - their DDL is replayed as before.</p>
     */
    private static List<String> compactDdlHistory(List<String> history) {
        int n = history.size();
        if (n == 0) return new ArrayList<>(history);
        // For each statement: the object names it defines/drops/alters (empty when unknown).
        List<String[]> stmtNames = new ArrayList<>(n);
        Map<String, Boolean> alive = new LinkedHashMap<>(); // name -> true when its last event existed at end
        for (int i = 0; i < n; i++) {
            String sql = history.get(i);
            DdlNames dn = extractDdlNames(sql);
            stmtNames.add(dn.names);
            for (String nm : dn.names) {
                if (dn.creates.contains(nm)) alive.put(nm, true);
                if (dn.drops.contains(nm)) alive.put(nm, false);
            }
        }
        // Iteratively prune: a dead name can be pruned only while no kept statement mentions it.
        boolean[] removed = new boolean[n];
        boolean changed = true;
        while (changed) {
            changed = false;
            Set<String> dead = new LinkedHashSet<>();
            for (Map.Entry<String, Boolean> e : alive.entrySet()) {
                if (!e.getValue()) dead.add(e.getKey());
            }
            if (dead.isEmpty()) break;
            // Keep-set text: every non-removed statement.
            for (int i = 0; i < n; i++) {
                if (removed[i]) continue;
                String[] names = stmtNames.get(i);
                if (names.length == 0) continue;
                boolean allDead = true;
                boolean anyDead = false;
                for (String nm : names) {
                    if (dead.contains(nm)) anyDead = true;
                    else allDead = false;
                }
                if (allDead && anyDead) {
                    removed[i] = true;
                    changed = true;
                }
            }
            // Any dead name still mentioned by a kept statement must stay in history (the kept
            // statement may depend on it), which un-deads everything mentioning that name.
            Set<String> referenced = new LinkedHashSet<>();
            // Compute over statements that would remain if the current removals stand.
            for (int i = 0; i < n; i++) {
                if (removed[i]) continue;
                for (String nm : dead) {
                    if (mention(history.get(i), nm)) referenced.add(nm);
                }
            }
            for (String nm : referenced) {
                if (dead.contains(nm)) {
                    alive.put(nm, true); // protect: stop pruning this name
                    // restore statements we just removed that mention it
                    for (int i = 0; i < n; i++) {
                        if (removed[i] && mentionsName(stmtNames.get(i), nm)) removed[i] = false;
                    }
                    changed = true;
                }
            }
            if (!changed) break;
        }
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (!removed[i]) out.add(history.get(i));
        }
        if (out.size() != n) {
            LOG.info("persistence: compacted DDL history from {} to {} statements", n, out.size());
        }
        return out;
    }

    private static boolean mentionsName(String[] names, String name) {
        for (String nm : names) {
            if (nm.equals(name)) return true;
        }
        return false;
    }

    private static final class DdlNames {
        String[] names = new String[0];
        Set<String> creates = new LinkedHashSet<>();
        Set<String> drops = new LinkedHashSet<>();
    }

    /**
     * Best-effort object-name extraction from a DDL statement. Returns empty names when the
     * shape is not understood, so the statement and everything it mentions stay in history.
     */
    private static DdlNames extractDdlNames(String sql) {
        DdlNames out = new DdlNames();
        if (sql == null) return out;
        String text = sql.trim();
        if (text.endsWith(";")) text = text.substring(0, text.length() - 1).trim();
        if (text.isEmpty()) return out;
        java.util.List<String> tokens = tokenizeSql(text);
        if (tokens.isEmpty()) return out;
        int i = 0;
        String first = tokens.get(i).toUpperCase(java.util.Locale.ROOT);
        boolean isCreate = first.equals("CREATE");
        boolean isDrop = first.equals("DROP");
        boolean isAlter = first.equals("ALTER");
        boolean isComment = first.equals("COMMENT");
        if (!isCreate && !isDrop && !isAlter && !isComment) return out;
        i++;
        if (isCreate) {
            while (i < tokens.size()) {
                String t = tokens.get(i).toUpperCase(java.util.Locale.ROOT);
                if (t.equals("OR") || t.equals("REPLACE") || t.equals("TEMP") || t.equals("TEMPORARY")
                        || t.equals("UNLOGGED") || t.equals("UNIQUE") || t.equals("MATERIALIZED")
                        || t.equals("GLOBAL") || t.equals("LOCAL")) {
                    i++;
                } else {
                    break;
                }
            }
        }
        if (i >= tokens.size()) return out;
        if (isAlter || isComment) {
            // A statement that only targets an object: prunable with it, never creates or drops.
            if (isComment) {
                if (i < tokens.size() && tokens.get(i).equalsIgnoreCase("ON")) i++;
            }
            if (i + 1 < tokens.size() && tokens.get(i).equalsIgnoreCase("IF")
                    && tokens.get(i + 1).equalsIgnoreCase("EXISTS")) {
                i += 2;
            }
            if (i < tokens.size() && tokens.get(i).equalsIgnoreCase("ONLY")) i++;
            if (i < tokens.size()) {
                String kw = tokens.get(i).toUpperCase(java.util.Locale.ROOT);
                if (isObjectKind(kw)) i++;
            }
            String[] parsed = parseQualified(tokens, i);
            if (parsed != null) finishNames(out, new String[]{parsed[0]}, "", false, false);
            return out;
        }
        String kind = tokens.get(i).toUpperCase(java.util.Locale.ROOT);
        i++;
        if (kind.equals("MATERIALIZED")) {
            if (i >= tokens.size() || !tokens.get(i).equalsIgnoreCase("VIEW")) return out;
            i++;
            kind = "VIEW";
        }
        if (!isObjectKind(kind)) return out;
        if (kind.equals("SCHEMA") && i < tokens.size()
                && tokens.get(i).equalsIgnoreCase("AUTHORIZATION")) {
            return out;
        }
        if (i + 2 < tokens.size() && tokens.get(i).equalsIgnoreCase("IF")
                && tokens.get(i + 1).equalsIgnoreCase("NOT")
                && tokens.get(i + 2).equalsIgnoreCase("EXISTS")) {
            i += 3;
        } else if (i + 1 < tokens.size() && tokens.get(i).equalsIgnoreCase("IF")
                && tokens.get(i + 1).equalsIgnoreCase("EXISTS")) {
            i += 2;
        } else if (kind.equals("INDEX") && i < tokens.size()
                && tokens.get(i).equalsIgnoreCase("CONCURRENTLY")) {
            i++;
        }
        if (i >= tokens.size()) return out;
        List<String> names = new ArrayList<>();
        if (kind.equals("INDEX") || kind.equals("TRIGGER")) {
            String[] obj = parseQualified(tokens, i);
            if (obj == null) return out;
            names.add(obj[0]);
            for (int j = Integer.parseInt(obj[1]); j < tokens.size() - 1; j++) {
                if (tokens.get(j).equalsIgnoreCase("ON")) {
                    String[] rel = parseQualified(tokens, j + 1);
                    if (rel != null && !names.contains(rel[0])) names.add(rel[0]);
                    break;
                }
            }
            finishNames(out, names.toArray(new String[0]), kind, isCreate, isDrop);
            return out;
        }
        String[] firstObj = parseQualified(tokens, i);
        if (firstObj == null) return out;
        names.add(firstObj[0]);
        int next = Integer.parseInt(firstObj[1]);
        if (isDrop) {
            boolean multiKind = kind.equals("TABLE") || kind.equals("VIEW")
                    || kind.equals("SEQUENCE") || kind.equals("TYPE") || kind.equals("DOMAIN")
                    || kind.equals("INDEX") || kind.equals("SCHEMA");
            if (!multiKind) {
                // For routines/triggers the name may be followed by a signature or ON clause;
                // anything beyond the name is ignored (single name only).
            } else {
                while (next < tokens.size() && tokens.get(next).equals(",")) {
                    String[] more = parseQualified(tokens, next + 1);
                    if (more == null) return out; // cannot enumerate: do not prune anything
                    if (!names.contains(more[0])) names.add(more[0]);
                    next = Integer.parseInt(more[1]);
                }
            }
        }
        finishNames(out, names.toArray(new String[0]), kind, isCreate, isDrop);
        return out;
    }

    /**
     * Parse a possibly schema-qualified identifier starting at {@code idx}.
     * Returns {qualName, nextIndex} or null when there is no identifier there.
     */
    private static String[] parseQualified(java.util.List<String> tokens, int idx) {
        if (idx >= tokens.size()) return null;
        String a = normIdent(tokens.get(idx));
        if (a == null) return null;
        int next = idx + 1;
        if (idx + 2 < tokens.size() && tokens.get(idx + 1).equals(".")) {
            String b = normIdent(tokens.get(idx + 2));
            if (b == null) return null;
            return new String[]{a + "." + b, String.valueOf(idx + 3)};
        }
        return new String[]{a, String.valueOf(next)};
    }

    private static String normIdent(String tok) {
        if (tok == null || tok.isEmpty()) return null;
        if (tok.startsWith("\"")) {
            if (tok.length() < 3 && !tok.equals("\"\"")) return null;
            String inner = tok.length() >= 2 && tok.endsWith("\"")
                    ? tok.substring(1, tok.length() - 1) : tok.substring(1);
            return inner.replace("\"\"", "\"").toLowerCase(java.util.Locale.ROOT);
        }
        char c = tok.charAt(0);
        if (!(Character.isLetter(c) || c == '_' || c == '$')) return null;
        return tok.toLowerCase(java.util.Locale.ROOT);
    }

    /** Split SQL into words, quoted identifiers, dots and commas. */
    private static java.util.List<String> tokenizeSql(String s) {
        java.util.List<String> tokens = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch)) { i++; continue; }
            if (ch == '"') {
                int j = i + 1;
                while (j < n) {
                    if (s.charAt(j) == '"') {
                        if (j + 1 < n && s.charAt(j + 1) == '"') { j += 2; continue; }
                        break;
                    }
                    j++;
                }
                int end = Math.min(j + 1, n);
                tokens.add(s.substring(i, end));
                i = end;
                continue;
            }
            if (ch == '.' || ch == ',' || ch == ';') {
                tokens.add(String.valueOf(ch));
                i++;
                continue;
            }
            if (Character.isLetter(ch) || ch == '_' || ch == '$') {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_' || s.charAt(j) == '$')) j++;
                tokens.add(s.substring(i, j));
                i = j;
                continue;
            }
            tokens.add(String.valueOf(ch));
            i++;
        }
        return tokens;
    }

    private static boolean isObjectKind(String kw) {
        switch (kw) {
            case "TABLE": case "VIEW": case "MATERIALIZED": case "INDEX": case "SEQUENCE":
            case "TYPE": case "DOMAIN": case "SCHEMA": case "FUNCTION": case "PROCEDURE":
            case "TRIGGER": case "ROLE": case "USER": case "EXTENSION": case "POLICY":
            case "RULE": case "COLUMN": case "CONSTRAINT": case "DATABASE": case "STATISTICS":
                return true;
            default:
                return false;
        }
    }

    private static void finishNames(DdlNames out, String[] names, String kind, boolean isCreate, boolean isDrop) {
        out.names = names;
        if (isCreate) {
            for (String nm : names) out.creates.add(nm);
        } else if (isDrop) {
            for (String nm : names) out.drops.add(nm);
        }
    }

    private static boolean mention(String sql, String name) {
        if (sql == null || name == null || name.isEmpty()) return false;
        String lower = sql.toLowerCase(java.util.Locale.ROOT);
        String needle = name.toLowerCase(java.util.Locale.ROOT);
        int from = 0;
        while (true) {
            int at = lower.indexOf(needle, from);
            if (at < 0) return false;
            boolean leftOk = at == 0 || !isIdentChar(lower.charAt(at - 1));
            int end = at + needle.length();
            boolean rightOk = end >= lower.length() || !isIdentChar(lower.charAt(end));
            if (leftOk && rightOk) return true;
            from = at + 1;
        }
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    // ------------------------------------------------------------------------------------------
    // Statement classification
    // ------------------------------------------------------------------------------------------

    private enum DdlClass { NONE, SESSION_SETTING, SCHEMA }

    private static boolean hasRowUndo(List<Session.UndoEntry> undo) {
        if (undo == null) return false;
        for (Session.UndoEntry e : undo) {
            if (e instanceof Session.InsertUndo || e instanceof Session.UpdateUndo
                    || e instanceof Session.DeleteUndo) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonRowUndo(List<Session.UndoEntry> undo) {
        if (undo == null) return false;
        for (Session.UndoEntry e : undo) {
            if (!(e instanceof Session.InsertUndo) && !(e instanceof Session.UpdateUndo)
                    && !(e instanceof Session.DeleteUndo)) {
                return true;
            }
        }
        return false;
    }

    /** REFRESH MATERIALIZED VIEW moves stored view rows without an undo entry or DDL text. */
    private static boolean isRefreshMaterializedView(String sql) {
        if (sql == null) return false;
        String trimmed = sql.trim();
        if (trimmed.length() < 9) return false;
        if (!trimmed.regionMatches(true, 0, "REFRESH", 0, 7)) return false;
        try {
            return Parser.parse(trimmed) instanceof RefreshMaterializedViewStmt;
        } catch (RuntimeException | Error e) {
            return false;
        }
    }

    /** Whether the statement is replayed after a crash, and whether it may change schema state. */
    private static DdlClass classify(String sql) {
        if (sql == null) return DdlClass.NONE;
        String text = sql.trim();
        if (text.isEmpty()) return DdlClass.NONE;
        Statement st;
        try {
            st = Parser.parse(text);
        } catch (RuntimeException | Error e) {
            return DdlClass.NONE;
        }
        if (st == null) return DdlClass.NONE;
        if (st instanceof SetStmt) {
            // Only a setting that changes how unqualified names in later DDL are resolved has to
            // survive a restart; driver chatter (application_name, extra_float_digits) does not
            // affect replayed statements and would otherwise force a WAL frame per connection.
            String lower = text.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("search_path") || lower.startsWith("set schema")) {
                return DdlClass.SESSION_SETTING;
            }
            return DdlClass.NONE;
        }
        if (st instanceof SelectStmt || st instanceof SetOpStmt || st instanceof InsertStmt
                || st instanceof UpdateStmt || st instanceof DeleteStmt || st instanceof MergeStmt
                || st instanceof CopyStmt || st instanceof ExplainStmt || st instanceof TransactionStmt
                || st instanceof DiscardStmt || st instanceof PrepareStmt || st instanceof ExecuteStmt
                || st instanceof DeallocateStmt || st instanceof DeclareCursorStmt || st instanceof FetchStmt
                || st instanceof CloseStmt || st instanceof ListenStmt || st instanceof NotifyStmt
                || st instanceof UnlistenStmt || st instanceof CallStmt || st instanceof LockStmt
                || st instanceof MaintenanceStmt || st instanceof TruncateStmt
                || st instanceof RefreshMaterializedViewStmt || st instanceof AlterDefaultPrivilegesStmt) {
            return DdlClass.NONE;
        }
        return DdlClass.SCHEMA;
    }

    // ------------------------------------------------------------------------------------------
    // Binary encoding
    // ------------------------------------------------------------------------------------------

    /** One WAL record / checkpoint payload. Sections not used by a record stay empty. */
    private static final class Record {
        List<String> ddl = new ArrayList<>();
        List<TableImage> tables = new ArrayList<>();
        List<TableDelta> deltas = new ArrayList<>();
        List<ViewImage> views = new ArrayList<>();
        List<SeqImage> sequences = new ArrayList<>();
        LobImage lobs;
        String resolveGid;
        boolean resolveCommit;
        List<PreparedRecord> prepared = new ArrayList<>();
    }

    /** A prepared transaction captured at PREPARE TRANSACTION time. */
    private static final class PreparedRecord {
        String gid;
        String owner;
        String databaseName;
        long transactionId;
        long preparedAtMillis;
        Record body = new Record();
    }

    private static final class Checkpoint {
        long lsn;
        List<String> ddl;
        List<TableImage> tables;
        List<ViewImage> views;
        List<SeqImage> sequences;
        LobImage lobs;
        List<PreparedRecord> prepared;
    }

    private static final class ViewImage {
        String schema;
        String name;
        boolean populated;
        List<String[]> rows;
    }

    private static final class TableImage {
        String schema;
        String name;
        long serialCounter;
        int colCount;
        List<String[]> rows;
    }

    /** Row-level net changes to one table. */
    private static final class TableDelta {
        String schema;
        String name;
        long serialCounter;
        List<String[]> removed = new ArrayList<>();
        List<String[]> added = new ArrayList<>();
    }

    private static final class SeqImage {
        String schema;
        String name;
        long value;
        boolean called;
    }

    private static final class LobImage {
        final Map<Long, byte[]> objects;
        final long nextOid;

        LobImage(Map<Long, byte[]> objects, long nextOid) {
            this.objects = objects;
            this.nextOid = nextOid;
        }
    }

    private static void encodeRecord(DataOutputStream out, Record r) throws IOException {
        writeBody(out, r);
        out.writeInt(r.sequences != null ? r.sequences.size() : 0);
        if (r.sequences != null) {
            for (SeqImage si : r.sequences) {
                writeString(out, si.schema);
                writeString(out, si.name);
                out.writeLong(si.value);
                out.writeBoolean(si.called);
            }
        }
        writeLobs(out, r.lobs);
        writeNullableString(out, r.resolveGid);
        out.writeBoolean(r.resolveCommit);
        out.writeInt(r.prepared != null ? r.prepared.size() : 0);
        if (r.prepared != null) {
            for (PreparedRecord pr : r.prepared) writePreparedBody(out, pr);
        }
    }

    private static Record decodeRecord(DataInputStream in) throws IOException {
        Record r = new Record();
        readBody(in, r);
        int seqCount = readCount(in);
        for (int i = 0; i < seqCount; i++) {
            SeqImage si = new SeqImage();
            si.schema = readString(in);
            si.name = readString(in);
            si.value = in.readLong();
            si.called = in.readBoolean();
            r.sequences.add(si);
        }
        r.lobs = readLobs(in);
        r.resolveGid = readNullableString(in);
        r.resolveCommit = in.readBoolean();
        int prepCount = readCount(in);
        for (int i = 0; i < prepCount; i++) {
            r.prepared.add(readPreparedBody(in));
        }
        return r;
    }

    private static void encodePrepared(DataOutputStream out, PreparedRecord pr) throws IOException {
        writePreparedBody(out, pr);
    }

    private static PreparedRecord decodePrepared(DataInputStream in) throws IOException {
        return readPreparedBody(in);
    }

    private static void writePreparedBody(DataOutputStream out, PreparedRecord pr) throws IOException {
        writeString(out, pr.gid);
        writeString(out, pr.owner != null ? pr.owner : "");
        writeString(out, pr.databaseName != null ? pr.databaseName : "");
        out.writeLong(pr.transactionId);
        out.writeLong(pr.preparedAtMillis);
        writeBody(out, pr.body);
    }

    private static PreparedRecord readPreparedBody(DataInputStream in) throws IOException {
        PreparedRecord pr = new PreparedRecord();
        pr.gid = readString(in);
        pr.owner = readString(in);
        pr.databaseName = readString(in);
        pr.transactionId = in.readLong();
        pr.preparedAtMillis = in.readLong();
        readBody(in, pr.body);
        return pr;
    }

    /** Write {ddl}{tables}{deltas}{views}. */
    private static void writeBody(DataOutputStream out, Record r) throws IOException {
        out.writeInt(r.ddl.size());
        for (String s : r.ddl) writeString(out, s);
        out.writeInt(r.tables.size());
        for (TableImage ti : r.tables) {
            writeString(out, ti.schema);
            writeString(out, ti.name);
            out.writeLong(ti.serialCounter);
            out.writeInt(ti.colCount);
            writeRows(out, ti.rows);
        }
        out.writeInt(r.deltas.size());
        for (TableDelta td : r.deltas) {
            writeString(out, td.schema);
            writeString(out, td.name);
            out.writeLong(td.serialCounter);
            writeRows(out, td.removed);
            writeRows(out, td.added);
        }
        out.writeInt(r.views.size());
        for (ViewImage vi : r.views) {
            writeString(out, vi.schema);
            writeString(out, vi.name);
            out.writeBoolean(vi.populated);
            writeRows(out, vi.rows);
        }
    }

    private static void readBody(DataInputStream in, Record r) throws IOException {
        int ddlCount = readCount(in);
        for (int i = 0; i < ddlCount; i++) r.ddl.add(readString(in));
        int tableCount = readCount(in);
        for (int i = 0; i < tableCount; i++) {
            TableImage ti = new TableImage();
            ti.schema = readString(in);
            ti.name = readString(in);
            ti.serialCounter = in.readLong();
            ti.colCount = in.readInt();
            ti.rows = readRows(in);
            r.tables.add(ti);
        }
        int deltaCount = readCount(in);
        for (int i = 0; i < deltaCount; i++) {
            TableDelta td = new TableDelta();
            td.schema = readString(in);
            td.name = readString(in);
            td.serialCounter = in.readLong();
            td.removed = readRows(in);
            td.added = readRows(in);
            r.deltas.add(td);
        }
        int viewCount = readCount(in);
        for (int i = 0; i < viewCount; i++) {
            ViewImage vi = new ViewImage();
            vi.schema = readString(in);
            vi.name = readString(in);
            vi.populated = in.readBoolean();
            vi.rows = readRows(in);
            r.views.add(vi);
        }
    }

    private static void writeRows(DataOutputStream out, List<String[]> rows) throws IOException {
        out.writeInt(rows.size());
        for (String[] row : rows) {
            out.writeInt(row.length);
            for (String v : row) {
                if (v == null) {
                    out.writeByte(0);
                } else {
                    out.writeByte(1);
                    writeString(out, v);
                }
            }
        }
    }

    private static List<String[]> readRows(DataInputStream in) throws IOException {
        int rowCount = readCount(in);
        List<String[]> rows = new ArrayList<>(rowCount);
        for (int r = 0; r < rowCount; r++) {
            int width = readCount(in);
            if (width > 1_000_000) throw new IOException("corrupt record: row width " + width);
            String[] row = new String[width];
            for (int c = 0; c < width; c++) {
                byte present = in.readByte();
                row[c] = present == 0 ? null : readString(in);
            }
            rows.add(row);
        }
        return rows;
    }

    private static void writeLobs(DataOutputStream out, LobImage lobs) throws IOException {
        out.writeByte(lobs != null ? 1 : 0);
        if (lobs == null) return;
        out.writeInt(lobs.objects.size());
        for (Map.Entry<Long, byte[]> e : lobs.objects.entrySet()) {
            out.writeLong(e.getKey());
            out.writeInt(e.getValue().length);
            out.write(e.getValue());
        }
        out.writeLong(lobs.nextOid);
    }

    private static LobImage readLobs(DataInputStream in) throws IOException {
        if (in.readByte() == 0) return null;
        int lobCount = readCount(in);
        if (lobCount > 100_000) throw new IOException("corrupt record: lob count " + lobCount);
        Map<Long, byte[]> objects = new LinkedHashMap<>();
        for (int i = 0; i < lobCount; i++) {
            long oid = in.readLong();
            int len = readCount(in);
            byte[] data = new byte[len];
            in.readFully(data);
            objects.put(oid, data);
        }
        long nextOid = in.readLong();
        return new LobImage(objects, nextOid);
    }

    private static void writeNullableString(DataOutputStream out, String s) throws IOException {
        if (s == null) {
            out.writeByte(0);
        } else {
            out.writeByte(1);
            writeString(out, s);
        }
    }

    private static String readNullableString(DataInputStream in) throws IOException {
        return in.readByte() == 0 ? null : readString(in);
    }

    /** A count that cannot exceed the bytes left in the stream. */
    private static int readCount(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > in.available()) {
            throw new IOException("corrupt record: count " + n + " exceeds available bytes " + in.available());
        }
        return n;
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > in.available()) {
            throw new IOException("corrupt record: string length " + len + " exceeds available bytes " + in.available());
        }
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static int crc32(byte[] data) {
        return crc32(data, 0, data.length);
    }

    private static int crc32(byte[] data, int off, int len) {
        CRC32 c = new CRC32();
        c.update(data, off, len);
        return (int) c.getValue();
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        long hi = readInt(b, off);
        long lo = readInt(b, off + 4) & 0xFFFFFFFFL;
        return (hi << 32) | lo;
    }

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void writeLong(byte[] b, int off, long v) {
        writeInt(b, off, (int) (v >>> 32));
        writeInt(b, off + 4, (int) v);
    }
}
