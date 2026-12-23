package com.memgres.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.memgres.core.Memgres;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-process SIGKILL at randomized points in a mixed transaction stream. A child JVM commits
 * numbered transactions (inserts, sequence consumption, updates, deletes, scratch DDL, counter
 * updates, durable DDL) while checkpoints rotate continuously. The parent forcibly kills it after
 * a random number of acknowledgements; the recovered database must equal the model state for the
 * exact prefix of acknowledged commits, with no torn transaction and no reissued sequence value.
 */
class PersistenceRandomSigkillTest {

    private static final Pattern OK = Pattern.compile("^OK (\\d+)$");
    private static final int MAX_STEPS = 120;
    private static final long CHECKPOINT_BYTES = 1536;

    private static Connection connect(Memgres m) throws Exception {
        return DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
    }

    private static void exec(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String scalar(Connection c, String sql) throws Exception {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** Deterministic replay of steps 1..confirmed, mirroring PersistenceRandomKillMain. */
    private static final class Model {
        final TreeMap<Integer, String> values = new TreeMap<>();
        final TreeMap<Integer, Integer> seqs = new TreeMap<>();
        int counter = 0;
        int seq = 0;
        final List<String> extras = new ArrayList<>();

        Model(int confirmed) {
            for (int step = 1; step <= confirmed; step++) {
                values.put(step, "v" + step);
                seqs.put(step, ++seq);
                if (step % 3 == 0 && values.containsKey(step - 1)) {
                    values.put(step - 1, "u" + step);
                }
                if (step % 5 == 0) {
                    int id = step - 4;
                    values.remove(id);
                    seqs.remove(id);
                }
                if (step % 9 == 0) counter++;
                if (step % 13 == 0) extras.add("extra_" + step);
            }
        }
    }

    @Test
    void randomRealSigkillAlwaysRecoversExactAcknowledgedPrefix(@TempDir Path temp) throws Exception {
        int[] seeds = {11, 29, 47, 83, 101, 137, 199, 251};
        for (int seed : seeds) {
            Path dir = temp.resolve("seed-" + seed);
            Files.createDirectories(dir);
            Random rng = new Random(seed);
            int target = 8 + rng.nextInt(55);
            int confirmed = killAfterTargetAcks(dir, target);
            assertTrue(confirmed >= 1, "seed " + seed + ": child died before any commit was acknowledged");
            assertTrue(confirmed <= MAX_STEPS, "seed " + seed + ": unexpected step " + confirmed);

            Model model = new Model(confirmed);
            Memgres db = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                    .walCheckpointBytes(CHECKPOINT_BYTES).build().start();
            try (Connection c = connect(db)) {
                List<String> actual = new ArrayList<>();
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT id, v, sn FROM k ORDER BY id")) {
                    while (rs.next()) actual.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getInt(3));
                }
                List<String> expected = new ArrayList<>();
                for (Map.Entry<Integer, String> e : model.values.entrySet()) {
                    expected.add(e.getKey() + "|" + e.getValue() + "|" + model.seqs.get(e.getKey()));
                }
                assertEquals(expected, actual, "seed " + seed + " confirmed=" + confirmed
                        + ": state must equal the acknowledged commit prefix");
                assertEquals(Integer.toString(model.counter), scalar(c, "SELECT c FROM cnt"),
                        "seed " + seed + " confirmed=" + confirmed + ": counter transaction atomicity");
                for (String extra : model.extras) {
                    assertEquals("1", scalar(c, "SELECT count(*) FROM information_schema.tables "
                            + "WHERE table_name = '" + extra + "'"),
                            "seed " + seed + ": durable DDL " + extra + " must survive");
                }
                assertEquals("0", scalar(c, "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_name LIKE 'scratch_%'"),
                        "seed " + seed + ": scratch DDL must not survive");
                int next = Integer.parseInt(scalar(c, "SELECT nextval('s')"));
                assertTrue(next > model.seq, "seed " + seed + ": sequence must not reissue used values");
                exec(c, "INSERT INTO k VALUES (999, 'after-kill', nextval('s')::int)");
                assertEquals("1", scalar(c, "SELECT count(*) FROM k WHERE id = 999"));
            }
            db.abandon();

            // A second crash right after recovery must not disturb the recovered state.
            Memgres again = Memgres.builder().port(0).dataDir(dir.toString()).persistenceEnabled(true)
                    .walCheckpointBytes(CHECKPOINT_BYTES).build().start();
            try (Connection c = connect(again)) {
                assertTrue(Integer.parseInt(scalar(c, "SELECT count(*) FROM k")) >= model.values.size(),
                        "seed " + seed + ": second crash must keep all acknowledged rows");
            }
            again.close();
        }
    }

    private static int killAfterTargetAcks(Path dir, int target) throws Exception {
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isEmpty()) cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", cp,
                PersistenceRandomKillMain.class.getName(),
                dir.toString(), Integer.toString(MAX_STEPS), Long.toString(CHECKPOINT_BYTES));
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        int acks = 0;
        int confirmed = 0;
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
                Matcher m = OK.matcher(line.trim());
                if (m.matches()) {
                    confirmed = Integer.parseInt(m.group(1));
                    if (++acks >= target) {
                        proc.destroyForcibly();
                        break;
                    }
                }
            }
            try {
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                    Matcher m = OK.matcher(line.trim());
                    if (m.matches()) confirmed = Integer.parseInt(m.group(1));
                }
            } catch (java.io.IOException closedByKill) {
                // destroyForcibly() can close the pipe before the buffered reader drains.
            }
        }
        proc.waitFor();
        assertTrue(confirmed > 0, "child produced no OK lines: " + out);
        return confirmed;
    }
}
