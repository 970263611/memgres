package com.memgres.pgwire;

import org.junit.jupiter.api.Test;
import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;
import com.memgres.core.Memgres;

import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端验证 COPY FROM STDIN 输入上限：超限回 54000 拒绝、调大后放行。
 *
 * <p><b>为什么需要：</b>这个上限此前是硬编码 64MB，40 万行 BINARY 81MB 的表会被静默拒掉整表
 * COPY。改成可配之后必须证明两件事：配置确实改变了服务端的判定阈值；超限的连接在报错后仍可
 * 继续处理后续 COPY（copyLimitExceeded 不跨 COPY 泄漏）。用 1KB 级上限把 80MB 的场景压缩到
 * 测试可承受的规模，判定逻辑一致。</p>
 */
class CopyBufferLimitTest {

    private static final int LIMIT_BYTES = 1024;

    private static Memgres start(long limitBytes) {
        return Memgres.builder().port(0).copyBufferLimitBytes(limitBytes).build().start();
    }

    private static Connection connect(Memgres m) throws SQLException {
        Connection c = DriverManager.getConnection(m.getJdbcUrl(), m.getUser(), "");
        c.setAutoCommit(true);
        return c;
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long rowCount(Connection c, String table) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static String payload(int rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= rows; i++) {
            sb.append(i).append('\t').append("row-").append(i).append('\n');
        }
        return sb.toString();
    }

    @Test
    void overLimitCopyIsRejectedAndConnectionStaysUsable() throws Exception {
        Memgres m = start(LIMIT_BYTES);
        try (Connection c = connect(m)) {
            exec(c, "CREATE TABLE t_over (id int, name text)");
            CopyManager cm = new CopyManager(c.unwrap(BaseConnection.class));
            String huge = payload(500); // 远超 1KB 上限

            SQLException e = assertThrows(SQLException.class,
                    () -> cm.copyIn("COPY t_over FROM STDIN", new StringReader(huge)));
            assertTrue(e.getMessage().contains("exceeds the " + LIMIT_BYTES + " byte buffer limit"),
                    "报错应点名实际阈值，实际: " + e.getMessage());
            assertEquals(0, rowCount(c, "t_over"), "被拒的 COPY 不得留下半截数据");
            // 关键回归：上一次超限后，同连接再发小 COPY 必须正常入库。
            long rows = cm.copyIn("COPY t_over FROM STDIN", new StringReader(payload(3)));
            assertEquals(3, rows, "超限状态不得泄漏到下一次 COPY");
            assertEquals(3, rowCount(c, "t_over"));
        } finally {
            m.close();
        }
    }

    @Test
    void raisedLimitAdmitsLargerTable() throws Exception {
        long raised = 100L * 1024;
        Memgres m = start(raised);
        try (Connection c = connect(m)) {
            exec(c, "CREATE TABLE t_big (id int, name text)");
            CopyManager cm = new CopyManager(c.unwrap(BaseConnection.class));
            String data = payload(500); // 约 6KB，在默认 1KB 下会被拒，在 100KB 下应放行

            long rows = cm.copyIn("COPY t_big FROM STDIN", new StringReader(data));
            assertEquals(500, rows, "调大阈值后整表应成功入库");
            assertEquals(500, rowCount(c, "t_big"));
        } finally {
            m.close();
        }
    }
}
