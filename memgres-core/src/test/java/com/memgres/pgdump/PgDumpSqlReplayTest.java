package com.memgres.pgdump;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 把 scripts/pgdump-sql 下的三份 SQL 作为 JUnit 测试直接执行。
 *
 * <p>原本这 69 条 pgdump 集成场景因缺少 pg_dump 18 被 {@code @EnabledIf} 跳过，
 * SQL 脚本只能靠 psql 手工跑。本测试用内嵌 Memgres 实例回放同一份 SQL，
 * 让 {@code mvn test} 自动执行构造 + 指纹 + 行为断言，不再依赖外部 pg_dump/psql。</p>
 *
 * <p>同一份 SQL 仍被 run_roundtrip.sh 用 psql 做源库/目标库 diff，测试与脚本共用数据源。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PgDumpSqlReplayTest {

    static Memgres memgres;
    static Connection conn;
    static Path sqlDir;
    static int setupStatements;

    @BeforeAll
    static void start() throws Exception {
        sqlDir = locateSqlDir();
        memgres = Memgres.builder().port(0).build().start();
        conn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), memgres.getPassword());
        conn.setAutoCommit(true);

        // 建参考 schema + 数据：01_setup_reference.sql 的每条 DDL/DML 都真实执行
        setupStatements = 0;
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("01_setup_reference.sql")))) {
            for (String stmt : chunk.statements) {
                SqlReplay.execute(conn, stmt);
                setupStatements++;
            }
        }
    }

    @AfterAll
    static void stop() throws Exception {
        if (conn != null) conn.close();
        if (memgres != null) memgres.close();
    }

    /** 兼容 Maven 模块根目录与仓库根目录两种工作目录。 */
    static Path locateSqlDir() {
        List<Path> candidates = Arrays.asList(
                Paths.get("scripts", "pgdump-sql"),
                Paths.get("cache", "postgres-cache", "scripts", "pgdump-sql"),
                Paths.get(System.getProperty("user.dir"), "scripts", "pgdump-sql"));
        for (Path p : candidates) {
            if (Files.isRegularFile(p.resolve("01_setup_reference.sql"))) {
                return p;
            }
        }
        throw new IllegalStateException("找不到 pgdump-sql 目录，尝试过: " + candidates);
    }

    static String q1(String sql) throws SQLException {
        try (Statement s = conn.createStatement(); var rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    @Order(1)
    @DisplayName("setup 脚本建出参考 schema 与数据")
    void referenceSchemaSetupIsValid() throws Exception {
        assertTrue(setupStatements >= 60, "setup 执行语句数过少: " + setupStatements);
        assertEquals("3", q1("SELECT count(*) FROM customers"));
        assertEquals("3", q1("SELECT count(*) FROM orders"));
        assertEquals("4", q1("SELECT count(*) FROM order_items"));
        assertEquals("3", q1("SELECT count(*) FROM products"));
        assertEquals("2", q1("SELECT count(*) FROM reporting.monthly_stats"));
        assertEquals("3", q1("SELECT count(*) FROM tenant_users"));
        assertEquals("2", q1("SELECT count(*) FROM contacts"));
    }

    @Test
    @Order(2)
    @DisplayName("指纹脚本 39 组查询全部可执行")
    void fingerprintQueriesAllExecutable() throws Exception {
        List<SqlReplay.Chunk> chunks = SqlReplay.parse(SqlReplay.read(sqlDir.resolve("02_fingerprint.sql")));
        int queryGroups = 0;
        for (SqlReplay.Chunk chunk : chunks) {
            for (String stmt : chunk.statements) {
                if (stmt.toUpperCase().startsWith("SET ")) {
                    SqlReplay.executeLenient(conn, stmt);
                } else {
                    SqlReplay.query(conn, stmt); // 执行成功即通过，指纹值由 run_roundtrip.sh 做跨库 diff
                    queryGroups++;
                }
            }
        }
        assertEquals(39, queryGroups, "指纹查询组数应为 39");
    }

    @Test
    @Order(3)
    @DisplayName("行为脚本 19 项断言无 FAIL")
    void behaviorChecksHaveNoFailures() throws Exception {
        List<SqlReplay.Chunk> chunks = SqlReplay.parse(SqlReplay.read(sqlDir.resolve("03_behavior_check.sql")));
        List<String> results = null;
        for (SqlReplay.Chunk chunk : chunks) {
            for (String stmt : chunk.statements) {
                String upper = stmt.toUpperCase();
                if (upper.startsWith("SET ")) {
                    SqlReplay.executeLenient(conn, stmt);
                } else if (upper.startsWith("SELECT")) {
                    results = SqlReplay.query(conn, stmt); // 捕获 check_result 结果集
                } else {
                    SqlReplay.execute(conn, stmt);
                }
            }
        }
        assertTrue(results != null, "行为脚本未产出 check_result 结果集");
        assertEquals(19, results.size(), "行为检查项数应为 19");
        for (String row : results) {
            String[] cols = row.split("\\|", -1);
            assertFalse("FAIL".equals(cols.length > 1 ? cols[1] : ""),
                    "行为断言失败: " + row);
        }
    }
}
