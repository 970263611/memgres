package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;
import com.memgres.engine.Persistence;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * White-box tests for the lowest-level write primitive. FileChannel.write is permitted to return
 * after writing fewer bytes than requested; a torn frame that is acknowledged as committed loses
 * data on the next crash. These tests force short writes and zero-progress writes on the actual
 * WAL channel and verify the database degrades to read-only instead of acknowledging the commit.
 */
class PersistenceWritePrimitiveTest {

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static void exec(Connection c, String... sqls) throws Exception {
        try (Statement s = c.createStatement()) {
            for (String sql : sqls) s.execute(sql);
        }
    }

    private static List<String> rows(Connection c) throws Exception {
        List<String> out = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, v FROM w ORDER BY id")) {
            while (rs.next()) out.add(rs.getInt(1) + "|" + rs.getString(2));
        }
        return out;
    }

    private static Method writeFully() throws Exception {
        Method m = Persistence.class.getDeclaredMethod("writeFully",
                java.nio.channels.WritableByteChannel.class, ByteBuffer.class);
        m.setAccessible(true);
        return m;
    }

    @Test
    void shortWritesAreRetriedUntilEveryByteIsOnDisk(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("out.bin");
        byte[] payload = new byte[4096];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
        try (FileChannel real = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
             LimitedChannel limited = new LimitedChannel(real, 1, Integer.MAX_VALUE)) {
            writeFully().invoke(null, limited, ByteBuffer.wrap(payload));
        }
        assertTrue(Arrays.equals(payload, Files.readAllBytes(file)));
    }

    @Test
    void zeroProgressWriteFailsLoudlyInsteadOfAcknowledgingTornData(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("out.bin");
        try (FileChannel real = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
             LimitedChannel limited = new LimitedChannel(real, 3, 3)) {
            byte[] payload = new byte[100];
            Arrays.fill(payload, (byte) 'x');
            Exception ex = assertThrows(Exception.class,
                    () -> writeFully().invoke(null, limited, ByteBuffer.wrap(payload)));
            assertTrue(ex.getCause() instanceof IOException, "unexpected cause: " + ex);
            assertTrue(ex.getCause().getMessage().contains("short write"));
        }
    }

    @Test
    void shortWalWriteDegradesToReadOnlyAndAcknowledgesOnlyDurablePrefix(@TempDir Path dir) throws Exception {
        Memgres a = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(a)) {
            exec(c, "CREATE TABLE w (id int PRIMARY KEY, v text)");
            exec(c, "INSERT INTO w VALUES (1, 'one')");
        }
        Persistence p = persistenceOf(a);
        Field chField = Persistence.class.getDeclaredField("walChannel");
        chField.setAccessible(true);
        FileChannel real = (FileChannel) chField.get(p);
        // Every write call puts at most 7 bytes on disk, then stalls forever after 21 bytes.
        LimitedChannel limited = new LimitedChannel(real, 7, 21);
        chField.set(p, limited);

        try (Connection c = connect(a)) {
            SQLException ex = assertThrows(SQLException.class,
                    () -> exec(c, "INSERT INTO w VALUES (2, 'two')"),
                    "a short WAL write must not be acknowledged as a successful commit");
            assertEquals("58030", ex.getSQLState(), "exception: " + ex);
            assertTrue(p.isFailed(), "persistence must enter the failed read-only state");
            // Read-only gate still allows reads, and rejects subsequent writes.
            assertEquals(List.of("1|one", "2|two"), rows(c),
                    "in-memory state of the failed statement stays visible until restart");
            SQLException second = assertThrows(SQLException.class,
                    () -> exec(c, "INSERT INTO w VALUES (3, 'three')"));
            assertEquals("58030", second.getSQLState());
        }
        a.close(); // must not write a checkpoint over the damaged state

        Memgres b = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(b)) {
            assertEquals(List.of("1|one"), rows(c),
                    "only the last fully durable commit survives the torn write");
            exec(c, "INSERT INTO w VALUES (3, 'three')");
            assertEquals(List.of("1|one", "3|three"), rows(c));
        }
        b.abandon();

        Memgres d = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true).build().start();
        try (Connection c = connect(d)) {
            assertEquals(List.of("1|one", "3|three"), rows(c));
        }
        d.close();
    }

    private static Persistence persistenceOf(Memgres m) throws Exception {
        Field f = Memgres.class.getDeclaredField("persistence");
        f.setAccessible(true);
        return (Persistence) f.get(m);
    }

    /** A FileChannel wrapper that deliberately performs short writes and can stall. */
    private static final class LimitedChannel extends FileChannel {
        private final FileChannel delegate;
        private final int maxPerWrite;
        private final int stallAfterBytes;
        private int written;

        LimitedChannel(FileChannel delegate, int maxPerWrite, int stallAfterBytes) {
            this.delegate = delegate;
            this.maxPerWrite = maxPerWrite;
            this.stallAfterBytes = stallAfterBytes;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (written >= stallAfterBytes || !src.hasRemaining()) return 0;
            int limit = Math.min(src.remaining(), Math.min(maxPerWrite, stallAfterBytes - written));
            ByteBuffer slice = src.slice();
            slice.limit(limit);
            int n = delegate.write(slice);
            if (n > 0) {
                src.position(src.position() + n);
                written += n;
            }
            return n;
        }

        @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public long size() throws IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws IOException { return delegate.truncate(size); }
        @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
        }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws IOException {
            return delegate.transferFrom(src, position, count);
        }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { return delegate.position(newPosition); }
        @Override public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }
        @Override public java.nio.channels.FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }
        @Override public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return delegate.map(mode, position, size);
        }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }
        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }
        @Override protected void implCloseChannel() throws IOException { delegate.close(); }
    }
}
