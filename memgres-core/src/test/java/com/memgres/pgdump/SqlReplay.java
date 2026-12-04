package com.memgres.pgdump;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * A replay utility for psql-generated SQL scripts.
 *
 * <p>This class parses the .sql scripts under scripts/pgdump-sql into individual
 * JDBC-executable statements so that JUnit tests can replay them against an embedded
 * Memgres instance. The very same scripts are also diffed cross-database by
 * run_roundtrip.sh using psql; tests and shell scripts therefore share one single
 * source of truth for the SQL, which prevents the assertions from drifting away from
 * the scripts they are supposed to verify.</p>
 *
 * <p>psql-specific syntax handled here:</p>
 * <ol>
 *   <li>backslash meta-commands such as {@code \set} / {@code \echo} — skipped, with
 *       the {@code \echo} text kept as a chunk label for grouping;</li>
 *   <li>{@code BEGIN} / {@code COMMIT} transaction-control statements — skipped,
 *       because JDBC executes statement-by-statement and any failure immediately
 *       surfaces as an assertion failure anyway;</li>
 *   <li>{@code $$...$$} dollar quoting and semicolons inside single quotes — both are
 *       recognized while splitting statements, so a function body is never cut in half
 *       by an embedded semicolon.</li>
 * </ol>
 */
final class SqlReplay {
    private SqlReplay() {}

    /** One {@code \echo} group: its label plus the SQL statements belonging to it. */
    static final class Chunk {
        final String label;
        final List<String> statements = new ArrayList<>();

        Chunk(String label) {
            this.label = label;
        }
    }

    /** Reads the whole SQL script text as a single UTF-8 string. */
    static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * Parses a script: skips psql meta-commands, groups statements by {@code \echo}
     * labels, and splits the text into complete SQL statements. Statement completeness
     * is decided by {@link #isComplete(String)}, which correctly handles $$ dollar
     * quoting and single-quoted strings.
     */
    static List<Chunk> parse(String sql) {
        List<Chunk> chunks = new ArrayList<>();
        // Statements appearing before the first \echo all go into a single "(preamble)"
        // group so the script's original order is preserved
        Chunk preamble = new Chunk("(preamble)");
        chunks.add(preamble);
        Chunk current = null;
        StringBuilder buf = new StringBuilder();

        for (String line : sql.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("\\echo")) {
                if (buf.length() > 0) {
                    addStatement(preamble, current, buf);
                    buf.setLength(0);
                }
                String label = t.substring("\\echo".length()).trim()
                        .replace("【", "").replace("】", "");
                current = new Chunk(label);
                chunks.add(current);
                continue;
            }
            // Other backslash meta-commands (\set etc.), blank lines, and file-header
            // comments preceding the first statement are skipped entirely
            if (t.startsWith("\\") || t.isEmpty()
                    || (buf.length() == 0 && t.startsWith("--"))) {
                continue;
            }
            buf.append(line).append('\n');
            if (isComplete(buf.toString())) {
                addStatement(preamble, current, buf);
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {
            addStatement(preamble, current, buf);
        }
        return chunks;
    }

    /** Files one completed statement into the current chunk, filtering out transaction control. */
    private static void addStatement(Chunk preamble, Chunk current, StringBuilder buf) {
        String stmt = buf.toString().strip();
        if (stmt.isEmpty()) {
            return;
        }
        String upper = stmt.toUpperCase();
        if (upper.equals("BEGIN") || upper.equals("BEGIN;")
                || upper.equals("COMMIT") || upper.equals("COMMIT;")) {
            return;
        }
        (current != null ? current : preamble).statements.add(stmt);
    }

    /**
     * Decides whether the buffer already holds a complete SQL statement: it must end with
     * a semicolon, and that semicolon must not sit inside a single-quoted string or a
     * $$ dollar quote. The logic mirrors the original
     * PgDumpFromMemgresTest.isStatementComplete.
     */
    static boolean isComplete(String sql) {
        String s = sql.strip();
        if (!s.endsWith(";")) {
            return false;
        }
        boolean inSingleQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inSingleQuote) {
                if (c == '\'') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                        i++; // SQL-escaped '' pair — the quote is still open, so skip both
                    } else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                continue;
            }
            if (c == '$') {
                int j = i + 1;
                while (j < s.length()
                        && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) {
                    j++;
                }
                if (j < s.length() && s.charAt(j) == '$') {
                    String tag = s.substring(i, j + 1);
                    int end = s.indexOf(tag, j + 1);
                    if (end < 0) {
                        return false; // dollar quote never closed — the statement is not finished yet
                    }
                    i = end + tag.length() - 1;
                }
            }
        }
        return !inSingleQuote;
    }

    /** Executes a single statement, letting any SQLException propagate to the caller. */
    static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /**
     * Leniently executes a SET statement: TimeZone / LC_NUMERIC and similar GUCs only
     * exist to make output deterministic. When Memgres has not implemented a particular
     * one, the failure is not treated as a test failure — the feature under test is SQL
     * semantics, not GUC compatibility.
     */
    static void executeLenient(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException ignored) {
            // Purely environmental statement — failure is intentionally ignored
        }
    }

    /** Runs a query and renders each row as its columns joined by '|', preserving row order. */
    static List<String> query(Connection c, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int cols = md.getColumnCount();
            while (rs.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) {
                        row.append('|');
                    }
                    String v = rs.getString(i);
                    row.append(v == null ? "" : v);
                }
                rows.add(row.toString());
            }
        }
        return rows;
    }
}
