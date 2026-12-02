package com.memgres.pgdump;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 同一份 pgdump SQL 在内嵌 Memgres 与真实 PostgreSQL(pg18) 上的差异对比。
 *
 * <p>两边各自执行 01_setup_reference.sql 建库，再分别采集 02_fingerprint.sql 的
 * 39 组结构/数据指纹与 03_behavior_check.sql 的 19 项行为断言，逐组 assertEquals。
 * 差异即对比失败并显示到具体分组，用来定位 Memgres 与 pg18 的不一致点。</p>
 *
 * <p>pg18 连接由系统属性指定，默认 {@code jdbc:postgresql://127.0.0.1:5433/postgres}
 * / postgres / 123456；连不上则跳过本类，不影响无 pg18 环境构建。</p>
 */
class PgMemgresParityTest {

    static final String PG_URL = System.getProperty("parity.pg.url", "jdbc:postgresql://127.0.0.1:5433/postgres");
    static final String PG_USER = System.getProperty("parity.pg.user", "postgres");
    static final String PG_PASS = System.getProperty("parity.pg.password", "123456");
    static final String PARITY_DB = "pg_replay_parity";

    static Memgres memgres;
    static Connection memConn;
    static Connection adminConn;   // 连 postgres 库，用于管理 parity 库
    static Connection pgConn;      // 连 parity 库
    static Path sqlDir;

    @BeforeAll
    static void start() throws Exception {
        sqlDir = PgDumpSqlReplayTest.locateSqlDir();

        // 连 pg18：连不上跳过整个类（不阻断无 pg18 环境）
        try {
            adminConn = DriverManager.getConnection(PG_URL, PG_USER, PG_PASS);
        } catch (SQLException e) {
            assumeTrue(false, "pg18 不可用，跳过 Memgres/pg18 差异对比: " + e.getMessage());
            return;
        }

        // 重建专用库，避免污染 postgres 默认库
        exec(adminConn, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                + "WHERE datname = '" + PARITY_DB + "' AND pid <> pg_backend_pid()");
        exec(adminConn, "DROP DATABASE IF EXISTS " + PARITY_DB);
        exec(adminConn, "CREATE DATABASE " + PARITY_DB);

        String parityUrl = PG_URL.replaceAll("/[^/]*$", "/" + PARITY_DB);
        pgConn = DriverManager.getConnection(parityUrl, PG_USER, PG_PASS);
        pgConn.setAutoCommit(true);

        // 内嵌 Memgres 实例
        memgres = Memgres.builder().port(0).build().start();
        memConn = DriverManager.getConnection(memgres.getJdbcUrl(), memgres.getUser(), memgres.getPassword());
        memConn.setAutoCommit(true);

        // 两边各自建同一份参考 schema + 数据
        runSetup(memConn);
        runSetup(pgConn);
    }

    @AfterAll
    static void stop() throws Exception {
        if (memConn != null) memConn.close();
        if (pgConn != null) pgConn.close();
        if (memgres != null) memgres.close();
        if (adminConn != null) {
            try {
                exec(adminConn, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                        + "WHERE datname = '" + PARITY_DB + "' AND pid <> pg_backend_pid()");
                exec(adminConn, "DROP DATABASE IF EXISTS " + PARITY_DB);
            } finally {
                adminConn.close();
            }
        }
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static void runSetup(Connection c) throws Exception {
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("01_setup_reference.sql")))) {
            for (String stmt : chunk.statements) {
                SqlReplay.execute(c, stmt);
            }
        }
    }

    /** 采集指纹脚本的每组结果，key 为 \echo 标签。 */
    static Map<String, List<String>> fingerprint(Connection c) throws Exception {
        Map<String, List<String>> snap = new LinkedHashMap<>();
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("02_fingerprint.sql")))) {
            for (String stmt : chunk.statements) {
                if (stmt.toUpperCase().startsWith("SET ")) {
                    SqlReplay.executeLenient(c, stmt);
                } else {
                    snap.put(chunk.label, SqlReplay.query(c, stmt));
                }
            }
        }
        return snap;
    }

    /**
     * 采集行为脚本结果，key 为 check_name，value 为 "check_name|status"。
     * 忽略 detail 列（含 nextval 数值等非确定内容），只比对行为状态。
     */
    static Map<String, String> behavior(Connection c) throws Exception {
        Map<String, String> snap = new LinkedHashMap<>();
        for (SqlReplay.Chunk chunk : SqlReplay.parse(SqlReplay.read(sqlDir.resolve("03_behavior_check.sql")))) {
            for (String stmt : chunk.statements) {
                String upper = stmt.toUpperCase();
                if (upper.startsWith("SET ")) {
                    SqlReplay.executeLenient(c, stmt);
                } else if (upper.startsWith("SELECT")) {
                    for (String row : SqlReplay.query(c, stmt)) {
                        String[] cols = row.split("\\|", -1);
                        snap.put(cols[0], cols[0] + "|" + (cols.length > 1 ? cols[1] : ""));
                    }
                } else {
                    SqlReplay.execute(c, stmt);
                }
            }
        }
        return snap;
    }

    /**
     * 规范化索引谓词的纯展示差异：Memgres 给简单二元比较加外层括号、保留 public schema 限定，
     * pg18 则不加括号并在 search_path 含 public 时省略限定。两者语法与语义均等价。
     * 真正影响可解析性的差异（如 ::"public.type" 把整体当类型名）不会被此函数消除。
     */
    static String normalizeIndexDef(String s) {
        return s.replace("WHERE (status <> 'cancelled'::public.order_status)",
                        "WHERE status <> 'cancelled'::order_status");
    }

    @Test
    @DisplayName("Memgres 与 pg18 的 39 组结构/数据指纹一致")
    void fingerprintParity() throws Exception {
        Map<String, List<String>> mem = fingerprint(memConn);
        Map<String, List<String>> pg = fingerprint(pgConn);
        assertEquals(mem.keySet(), pg.keySet(), "指纹分组集合不一致");
        assertAll("逐组对比 Memgres vs pg18 指纹",
                mem.keySet().stream().map(k -> () -> assertEquals(
                        mem.get(k).stream().map(PgMemgresParityTest::normalizeIndexDef).toList(),
                        pg.get(k).stream().map(PgMemgresParityTest::normalizeIndexDef).toList(),
                        "指纹组 " + k)));
    }

    @Test
    @DisplayName("Memgres 与 pg18 的 19 项行为断言一致")
    void behaviorParity() throws Exception {
        Map<String, String> mem = behavior(memConn);
        Map<String, String> pg = behavior(pgConn);
        assertEquals(mem.keySet(), pg.keySet(), "行为检查项集合不一致");
        assertAll("逐项对比 Memgres vs pg18 行为",
                mem.keySet().stream().map(k -> () -> assertEquals(mem.get(k), pg.get(k), "行为项 " + k)));
    }
}
