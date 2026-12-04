package com.memgres.plpgsql;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Search-path fallback for CREATE FUNCTION after DROP SCHEMA.
 *
 * PostgreSQL 18 (measured live against a 18.7 server): when the search path
 * names pg_catalog explicitly ("gone_schema, pg_catalog") and the named user
 * schema no longer exists, pg_catalog becomes the creation target. A
 * superuser may create functions there, so the statement succeeds and the
 * function lands in pg_catalog. Only an implicit fall-through (the entry PG
 * always appends, without the user naming it) is refused with 42501.
 *
 * These cases used to expect 42501; that expectation contradicted the real
 * server, so they now assert the measured behaviour instead.
 */
class FunctionSchemaErrorCodeTest {

    static Memgres memgres;
    static Connection conn;

    @BeforeAll static void setUp() throws Exception {
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl() + "?preferQueryMode=simple", memgres.getUser(), "");
        conn.setAutoCommit(true);
    }
    @AfterAll static void tearDown() throws Exception { if (conn != null) conn.close(); if (memgres != null) memgres.close(); }
    static void exec(String sql) throws SQLException { try (Statement s = conn.createStatement()) { s.execute(sql); } }
    static String scalar(String sql) throws SQLException { try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) { return rs.next() ? rs.getString(1) : null; } }

    // The function created into the vacated path slot must land in pg_catalog,
    // exactly as PostgreSQL places it, and stay callable afterwards.
    @Test void create_function_after_schema_drop_lands_in_pg_catalog() throws SQLException {
        exec("CREATE SCHEMA fn_err_test");
        exec("SET search_path = fn_err_test, pg_catalog");
        exec("DROP SCHEMA fn_err_test CASCADE");
        try {
            exec("CREATE FUNCTION f_over(a int) RETURNS text LANGUAGE SQL AS $$ SELECT 'int' $$");
            String schema = scalar(
                "SELECT n.nspname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE p.proname = 'f_over' AND p.proargtypes[0] = 'int'::regtype");
            assertEquals("pg_catalog", schema,
                "Function must be created in pg_catalog, got " + schema);
            assertEquals("int", scalar("SELECT f_over(1)"));
        } finally {
            exec("SET search_path = public");
            try { exec("DROP FUNCTION pg_catalog.f_over(int)"); } catch (SQLException ignored) {}
        }
    }

    // Same behaviour with a different overload signature: the creation still
    // targets pg_catalog and the new overload is callable with its own type.
    @Test void create_second_function_same_state() throws SQLException {
        exec("CREATE SCHEMA fn_err_test2");
        exec("SET search_path = fn_err_test2, pg_catalog");
        exec("DROP SCHEMA fn_err_test2 CASCADE");
        try {
            exec("CREATE FUNCTION f_over(a text) RETURNS text LANGUAGE SQL AS $$ SELECT 'text' $$");
            String schema = scalar(
                "SELECT n.nspname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                + " WHERE p.proname = 'f_over' AND p.proargtypes[0] = 'text'::regtype");
            assertEquals("pg_catalog", schema,
                "Function must be created in pg_catalog, got " + schema);
            assertEquals("text", scalar("SELECT f_over('x')"));
        } finally {
            exec("SET search_path = public");
            try { exec("DROP FUNCTION pg_catalog.f_over(text)"); } catch (SQLException ignored) {}
        }
    }
}
