package com.memgres.sqlverify;

import com.memgres.core.Memgres;
import com.memgres.engine.util.IO;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * Live two-end comparison: runs the same SQL files against the local real PostgreSQL
 * and against in-process memgres, then diffs the structured results.
 *
 * Usage (via mvn exec:java):
 *   args[0] = suite directory name (sql-verify | sql-verify-pg18 | sql-verify-pg18-v2 | feature-comparison | function-validations)
 *   args[1] = optional single .sql file name to restrict the run
 *
 * Local PG credentials are fixed per the task: postgres/123456 on localhost:5433 by default
 * (override with -Dpg.port=...).
 * A dedicated database 'memgrestest' is created/cleaned so the default 'postgres' DB is untouched.
 */
public class LiveDiffDriver {

    // Port is configurable so the same driver can target PG15.6 on 5432 or PG18 on 5433.
    // Default 5433 now that a real PostgreSQL 18 container is the authoritative oracle.
    private static final String PG_PORT = System.getProperty("pg.port", "5433");
    private static final String PG_URL_BASE = "jdbc:postgresql://localhost:" + PG_PORT + "/";
    private static final String PG_USER = "postgres";
    private static final String PG_PASS = "123456";
    private static final String PG_DB = "memgrestest";

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: LiveDiffDriver <suiteDir> [singleFile.sql]");
            System.exit(2);
        }
        String suite = args[0];
        String onlyFile = args.length > 1 ? args[1] : null;

        System.out.println("=== Live PG vs memgres diff: suite=" + suite
                + (onlyFile != null ? " file=" + onlyFile : "") + " ===");

        ensureDatabase();
        cleanPg();

        Path dir = SqlVerifyHarness.findResourceDir(suite);
        Path outDir = dir;

        List<SqlVerifyHarness.FileResult> pgResults;
        List<SqlVerifyHarness.FileResult> memResults;

        try (Connection pg = DriverManager.getConnection(PG_URL_BASE + PG_DB, PG_USER, PG_PASS)) {
            System.out.println("PG: " + pg.getMetaData().getDatabaseProductVersion());
            pgResults = run(pg, dir, onlyFile);
        }

        Memgres m = Memgres.builder().port(0).build().start();
        try (Connection mem = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), m.getPassword())) {
            System.out.println("memgres: " + mem.getMetaData().getDatabaseProductVersion());
            memResults = run(mem, dir, onlyFile);
        } finally {
            m.close();
        }

        SqlVerifyHarness.saveResults(pgResults, outDir.resolve("live-pg.txt"));
        SqlVerifyHarness.saveResults(memResults, outDir.resolve("live-memgres.txt"));

        List<String> diffs = SqlVerifyHarness.compare(pgResults, memResults);
        StringBuilder sb = new StringBuilder();
        sb.append("Live diff suite=").append(suite)
          .append(onlyFile != null ? " file=" + onlyFile : "")
          .append(": ").append(diffs.size()).append(" differences\n");
        sb.append("======================================================================\n\n");
        for (String d : diffs) sb.append(d).append('\n');
        Path report = outDir.resolve("live-diff.txt");
        IO.writeString(report, sb.toString());

        System.out.println("\nTotal differences: " + diffs.size());
        System.out.println("Report: " + report);
        for (String d : diffs) System.out.println(d);
    }

    private static List<SqlVerifyHarness.FileResult> run(Connection conn, Path dir, String onlyFile) throws Exception {
        conn.setAutoCommit(true);
        if (onlyFile != null) {
            return Collections.singletonList(SqlVerifyHarness.runFile(conn, dir.resolve(onlyFile)));
        }
        return SqlVerifyHarness.runAll(conn, dir);
    }

    private static void ensureDatabase() throws Exception {
        try (Connection admin = DriverManager.getConnection(PG_URL_BASE + "postgres", PG_USER, PG_PASS);
             Statement s = admin.createStatement()) {
            s.execute("SELECT 1");
            try (ResultSet rs = s.executeQuery("SELECT 1 FROM pg_database WHERE datname='" + PG_DB + "'")) {
                if (!rs.next()) s.execute("CREATE DATABASE " + PG_DB);
            }
        }
    }

    private static void cleanPg() {
        String url = PG_URL_BASE + PG_DB;
        try (Connection conn = DriverManager.getConnection(url, PG_USER, PG_PASS);
             Statement s = conn.createStatement()) {
            conn.setAutoCommit(true);
            List<String> schemas = new ArrayList<>();
            try (ResultSet rs = s.executeQuery(
                    "SELECT nspname FROM pg_namespace WHERE nspname NOT IN " +
                    "('pg_catalog','information_schema','pg_toast','public') " +
                    "AND nspname NOT LIKE 'pg_temp%' AND nspname NOT LIKE 'pg_toast_temp%'")) {
                while (rs.next()) schemas.add(rs.getString(1));
            }
            for (String schema : schemas) {
                try { s.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE"); } catch (SQLException ignored) {}
            }
            dropByQuery(s, "SELECT 'DROP VIEW IF EXISTS public.' || quote_ident(viewname) || ' CASCADE' FROM pg_views WHERE schemaname = 'public'");
            dropByQuery(s, "SELECT 'DROP MATERIALIZED VIEW IF EXISTS public.' || quote_ident(matviewname) || ' CASCADE' FROM pg_matviews WHERE schemaname = 'public'");
            dropByQuery(s, "SELECT 'DROP TABLE IF EXISTS public.' || quote_ident(tablename) || ' CASCADE' FROM pg_tables WHERE schemaname = 'public'");
            dropByQuery(s, "SELECT 'DROP FUNCTION IF EXISTS ' || oid::regprocedure || ' CASCADE' FROM pg_proc WHERE pronamespace = 'public'::regnamespace");
            dropByQuery(s, "SELECT 'DROP TYPE IF EXISTS public.' || quote_ident(typname) || ' CASCADE' FROM pg_type WHERE typnamespace = 'public'::regnamespace AND typtype IN ('e','c','d') AND typname NOT LIKE '\\_%'");
            dropByQuery(s, "SELECT 'DROP SEQUENCE IF EXISTS public.' || quote_ident(sequencename) || ' CASCADE' FROM pg_sequences WHERE schemaname = 'public'");
            List<String> exts = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT extname FROM pg_extension WHERE extname != 'plpgsql'")) {
                while (rs.next()) exts.add(rs.getString(1));
            }
            for (String ext : exts) {
                try { s.execute("DROP EXTENSION IF EXISTS \"" + ext + "\" CASCADE"); } catch (SQLException ignored) {}
            }
            // Foreign servers and user mappings outlive the objects around them: a mapping
            // naming a role also keeps that role from being dropped. A fresh run therefore
            // saw CREATE FOREIGN DATA WRAPPER / CREATE ROLE fail on the PG side only.
            dropByQuery(s, "SELECT 'DROP USER MAPPING IF EXISTS FOR '"
                    + " || CASE WHEN u.umuser = 0 THEN 'PUBLIC' ELSE quote_ident(r.rolname) END"
                    + " || ' SERVER ' || quote_ident(srv.srvname)"
                    + " FROM pg_user_mapping u JOIN pg_foreign_server srv ON srv.oid = u.umserver"
                    + " LEFT JOIN pg_roles r ON r.oid = u.umuser");
            dropByQuery(s, "SELECT 'DROP SERVER IF EXISTS ' || quote_ident(srvname) || ' CASCADE'"
                    + " FROM pg_foreign_server");
            dropByQuery(s, "SELECT 'DROP FOREIGN DATA WRAPPER IF EXISTS ' || quote_ident(fdwname)"
                    + " || ' CASCADE' FROM pg_foreign_data_wrapper");
            // GRANT SET / ALTER SYSTEM ON PARAMETER leaves a pg_parameter_acl entry owned by
            // the grantee. A role holding one cannot be dropped, so a later clean run saw
            // "role already exists" on the PG side while memgres started empty.
            dropByQuery(s, "SELECT 'REVOKE ALL ON PARAMETER ' || quote_ident(p.parname)"
                    + " || ' FROM ' || quote_ident(r.rolname)"
                    + " FROM pg_parameter_acl p CROSS JOIN LATERAL aclexplode(p.paracl) x"
                    + " JOIN pg_roles r ON r.oid = x.grantee"
                    + " WHERE r.rolname <> 'postgres' AND r.rolname NOT LIKE 'pg_%'");
            // A test may have granted a role rights on public or made it own an object; those
            // dependencies outlive the test and make a plain DROP ROLE fail, which then shows
            // up as a spurious CREATE ROLE error in the next run. Clear them in this database
            // before removing the cluster-wide role.
            List<String> roles = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT rolname FROM pg_roles WHERE rolname <> 'postgres'"
                    + " AND NOT rolsuper AND rolname <> current_user AND rolname NOT LIKE 'pg_%'")) {
                while (rs.next()) roles.add(rs.getString(1));
            }
            for (String role : roles) {
                String quoted = "\"" + role.replace("\"", "\"\"") + "\"";
                try { s.execute("REASSIGN OWNED BY " + quoted + " TO postgres"); } catch (SQLException ignored) {}
                try { s.execute("DROP OWNED BY " + quoted); } catch (SQLException ignored) {}
                try { s.execute("DROP ROLE IF EXISTS " + quoted); } catch (SQLException ignored) {}
            }
            dropByQuery(s, "SELECT 'DROP POLICY IF EXISTS ' || quote_ident(polname) || ' ON ' || quote_ident(schemaname) || '.' || quote_ident(tablename) FROM pg_policies WHERE schemaname = 'public'");
            s.execute("SET search_path TO public, pg_catalog");
        } catch (Exception e) {
            System.err.println("Warning: pg cleanup failed: " + e.getMessage());
        }
    }

    private static void dropByQuery(Statement s, String query) {
        try {
            List<String> stmts = new ArrayList<>();
            try (ResultSet rs = s.executeQuery(query)) {
                while (rs.next()) stmts.add(rs.getString(1));
            }
            for (String drop : stmts) {
                try { s.execute(drop); } catch (SQLException ignored) {}
            }
        } catch (SQLException ignored) {}
    }
}
