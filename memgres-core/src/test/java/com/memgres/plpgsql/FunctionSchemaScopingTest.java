package com.memgres.plpgsql;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Diffs #8-11: search-path resolution for CREATE FUNCTION.
 *
 * After DROP SCHEMA CASCADE the search path still names the dead schema, but
 * because pg_catalog is listed explicitly PostgreSQL 18 makes it the creation
 * target and a superuser may create there (measured on 18.7). Only the
 * implicit fall-through, where pg_catalog is reached solely through the entry
 * PG always appends, is refused with 42501.
 *
 * Also tests function overloading behavior.
 */
class FunctionSchemaScopingTest {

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

    // After DROP SCHEMA CASCADE the search path still names the dead schema,
    // but because pg_catalog is listed explicitly PostgreSQL 18 makes it the
    // creation target and a superuser creates there (measured on 18.7).
    @Test void create_function_after_schema_drop_lands_in_pg_catalog() throws SQLException {
        exec("CREATE SCHEMA fn_test");
        exec("SET search_path = fn_test, pg_catalog");
        exec("CREATE FUNCTION f_test(a int) RETURNS text LANGUAGE SQL AS $$ SELECT 'int' $$");
        assertEquals("int", scalar("SELECT f_test(1)"));
        exec("DROP SCHEMA fn_test CASCADE");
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

    // Functions created in a schema should be dropped with the schema
    @Test void function_dropped_with_schema() throws SQLException {
        exec("CREATE SCHEMA fn_test2");
        exec("SET search_path = fn_test2");
        exec("CREATE FUNCTION fn_schema_test() RETURNS int LANGUAGE SQL AS $$ SELECT 42 $$");
        assertEquals("42", scalar("SELECT fn_schema_test()"));
        exec("DROP SCHEMA fn_test2 CASCADE");
        exec("SET search_path = public");
        // Function should be gone
        assertThrows(SQLException.class, () -> scalar("SELECT fn_schema_test()"),
            "Function should be dropped with schema");
    }

    // Function overloading: creating same-name function with different arg type
    // PG allows this only as true overloading (different signatures)
    @Test void function_overloading_different_arg_types() throws SQLException {
        exec("CREATE FUNCTION f_ol(a int) RETURNS text LANGUAGE SQL AS $$ SELECT 'int' $$");
        try {
            exec("CREATE FUNCTION f_ol(a text) RETURNS text LANGUAGE SQL AS $$ SELECT 'text' $$");
            // If overloading works, both should be callable
            assertEquals("int", scalar("SELECT f_ol(1)"));
            assertEquals("text", scalar("SELECT f_ol('x')"));
        } finally {
            try { exec("DROP FUNCTION f_ol(int)"); } catch (SQLException ignored) {}
            try { exec("DROP FUNCTION f_ol(text)"); } catch (SQLException ignored) {}
        }
    }

    // CREATE OR REPLACE on existing function with same signature should replace
    @Test void create_or_replace_function_replaces() throws SQLException {
        exec("CREATE FUNCTION f_rep(a int) RETURNS text LANGUAGE SQL AS $$ SELECT 'v1' $$");
        try {
            assertEquals("v1", scalar("SELECT f_rep(1)"));
            exec("CREATE OR REPLACE FUNCTION f_rep(a int) RETURNS text LANGUAGE SQL AS $$ SELECT 'v2' $$");
            assertEquals("v2", scalar("SELECT f_rep(1)"));
        } finally {
            exec("DROP FUNCTION f_rep(int)");
        }
    }
}
