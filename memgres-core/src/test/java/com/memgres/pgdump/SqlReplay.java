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
 * psql SQL 脚本回放器。
 *
 * <p>把 scripts/pgdump-sql 下的 .sql 脚本解析成 JDBC 可逐条执行的语句，
 * 供 JUnit 测试在内嵌 Memgres 实例上回放。同一份 SQL 仍可被 run_roundtrip.sh
 * 用 psql 做跨库 diff，测试与脚本共用同一数据源，避免断言与脚本漂移。</p>
 *
 * <p>处理的 psql 专有语法：</p>
 * <ol>
 *   <li>{@code \set} / {@code \echo} 等反斜杠元命令 —— 跳过，{@code \echo} 文本作为分组标签；</li>
 *   <li>{@code BEGIN} / {@code COMMIT} 事务控制 —— 跳过（JDBC 逐条执行，失败即断言失败）；</li>
 *   <li>{@code $$...$$} 美元引用与单引号内的分号 —— 切分语句时正确识别，不误切函数体。</li>
 * </ol>
 */
final class SqlReplay {
    private SqlReplay() {}

    /** 一个 {@code \echo} 分组：标签 + 该组内的 SQL 语句。 */
    static final class Chunk {
        final String label;
        final List<String> statements = new ArrayList<>();

        Chunk(String label) {
            this.label = label;
        }
    }

    /** 读取整份 SQL 脚本文本（UTF-8）。 */
    static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /**
     * 解析脚本：跳过 psql 元命令，按 {@code \echo} 分组，按完整 SQL 语句切分。
     * 语句完整性由 {@link #isComplete(String)} 判定，正确处理 $$ 与单引号。
     */
    static List<Chunk> parse(String sql) {
        List<Chunk> chunks = new ArrayList<>();
        // \echo 之前的语句统一归入单一 preamble 组，保持脚本原有顺序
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
            // \set 等其它反斜杠元命令、空行、语句开始前的文件头注释直接跳过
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

    /** 把一条完整语句归入当前分组，过滤事务控制语句。 */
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
     * 判断缓冲里是否已是一条完整 SQL 语句：以分号结尾，且分号不在单引号或 $$ 美元引用内。
     * 逻辑与原 PgDumpFromMemgresTest.isStatementComplete 一致。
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
                        i++; // SQL 转义的 ''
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
                        return false; // 美元引用未闭合，语句还没结束
                    }
                    i = end + tag.length() - 1;
                }
            }
        }
        return !inSingleQuote;
    }

    /** 执行一条语句。 */
    static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /**
     * 宽松执行 SET：TimeZone / LC_NUMERIC 等只是为稳定输出的环境设置，
     * Memgres 未实现时不作为测试失败（被测功能是 SQL 语义，不是 GUC 兼容）。
     */
    static void executeLenient(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException ignored) {
            // 环境设置类语句，忽略
        }
    }

    /** 执行查询，每行各列以 | 拼接为字符串返回。 */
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
