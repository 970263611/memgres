package com.memgres.client;

import org.junit.jupiter.api.Test;
import com.memgres.core.Memgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 范围谓词回归：十二类范围查询的答案对照真实 PostgreSQL 18.7。
 *
 * <p>覆盖面是刻意挑的：索引路径与顺序扫描路径都要出现——BETWEEN、开区间与闭区间比较、IN、
 * 有索引列上的范围配无索引列的过滤、带重复值和 NULL 的非唯一索引、故意只走扫描的文本列、
 * uuid 范围、答案为空的范围、下界高于上界的倒挂范围。任何"范围优化"只要改变了其中一条答案
 * 就是错的优化，所以比对对象是 PostgreSQL 的真实回答，而不是记忆里的期望。</p>
 *
 * <p><b>不需要外部 PostgreSQL。</b>答案已按 {@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}
 * 的真实执行结果固化在 {@link #EXPECTED} 里：{@code Q01..Q12} 与 {@link #QUERIES} 顺序一一对应，
 * 值是该查询返回的 id 序列，连续段压缩成 {@code 起-止}，段间用逗号分隔，空行表示零行。
 * 快照采集于 2026-12-10，库为 {@code jdbc:postgresql://127.0.0.1:5432/postgres}，角色
 * {@code postgres}。引擎由本类自己启动，端口交给系统分配。</p>
 *
 * <p>注意 {@code Q04}/{@code Q10} 的顺序不是数值序：{@code SELECT id::text ... ORDER BY id}
 * 里 {@code ORDER BY id} 命中的是输出列（text），PostgreSQL 因此按字符序排。快照保留了这个
 * 真实顺序，而不是"看起来更合理"的数值序。</p>
 */
class RangeQueryParityPg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    private static final int ROWS = 20_000;

    /** 每条查询只投影文本，两台引擎交回同样的字符。 */
    private static final String[] QUERIES = {
            "SELECT id::text FROM rv_t WHERE id BETWEEN 10000 AND 10099 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id > 19900 AND id < 19950 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id >= 5000 AND id <= 5010 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id IN (1, 777, 15000, 19999) ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE id >= 3000 AND id < 3100 AND v = 7 ORDER BY id;",
            "SELECT count(*)::text FROM rv_t WHERE ts BETWEEN '2025-01-05' AND '2025-01-07';",
            "SELECT id::text FROM rv_t WHERE id BETWEEN 999999 AND 1000000;",
            "SELECT id::text FROM rv_t WHERE id BETWEEN 500 AND 100;",
            "SELECT id::text FROM rv_t WHERE id > 19000 ORDER BY id DESC LIMIT 5;",
            "SELECT id::text FROM rv_t WHERE v2 BETWEEN 40 AND 42 ORDER BY id;",
            "SELECT id::text FROM rv_t WHERE name BETWEEN 'n-01000' AND 'n-01050' ORDER BY id;",
            "SELECT count(*)::text FROM rv_t WHERE u >= '00000000-0000-0000-0000-000000000000'"
                    + " AND u < '00000000-0000-0000-0000-000000000100';"
    };

    /**
     * PG 18.7 对 {@link #QUERIES} 的逐条答案，行序即真实返回序。
     *
     * <p>连续 id 压缩成 {@code 起-止}，段间逗号分隔；右侧为空表示该查询返回零行。</p>
     */
    private static final Map<String, String> EXPECTED = expected("""
Q01	10000-10099
Q02	19901-19949
Q03	5000-5010
Q04	1,15000,19999,777
Q05	3007
Q06	2695
Q07	
Q08	
Q09	20000,19999,19998,19997,19996
Q10	10040-10042,10140-10142,10240-10242,10340-10342,1040-1042,10440-10442,10540-10542,10640-10642,10740-10742,10840-10842,10940-10942,11040-11042,11140-11142,11240-11242,11340-11342,1140-1142,11440-11442,11540-11542,11640-11642,11740-11742,11840-11842,11940-11942,12040-12042,12140-12142,12240-12242,12340-12342,1240-1242,12440-12442,12540-12542,12640-12642,12740-12742,12840-12842,12940-12942,13040-13042,13140-13142,13240-13242,13340-13342,1340-1342,13440-13442,13540-13542,13640-13642,13740-13742,13840-13842,13940-13942,140,14040-14042,141,14140-14142,142,14240-14242,14340-14342,1440-1442,14440-14442,14540-14542,14640-14642,14740-14742,14840-14842,14940-14942,15040-15042,15140-15142,15240-15242,15340-15342,1540-1542,15440-15442,15540-15542,15640-15642,15740-15742,15840-15842,15940-15942,16040-16042,16140-16142,16240-16242,16340-16342,1640-1642,16440-16442,16540-16542,16640-16642,16740-16742,16840-16842,16940-16942,17040-17042,17140-17142,17240-17242,17340-17342,1740-1742,17440-17442,17540-17542,17640-17642,17740-17742,17840-17842,17940-17942,18040-18042,18140-18142,18240-18242,18340-18342,1840-1842,18440-18442,18540-18542,18640-18642,18740-18742,18840-18842,18940-18942,19040-19042,19140-19142,19240-19242,19340-19342,1940-1942,19440-19442,19540-19542,19640-19642,19740-19742,19840-19842,19940-19942,2040-2042,2140-2142,2240-2242,2340-2342,240-242,2440-2442,2540-2542,2640-2642,2740-2742,2840-2842,2940-2942,3040-3042,3140-3142,3240-3242,3340-3342,340-342,3440-3442,3540-3542,3640-3642,3740-3742,3840-3842,3940-3942,40,4040-4042,41,4140-4142,42,4240-4242,4340-4342,440-442,4440-4442,4540-4542,4640-4642,4740-4742,4840-4842,4940-4942,5040-5042,5140-5142,5240-5242,5340-5342,540-542,5440-5442,5540-5542,5640-5642,5740-5742,5840-5842,5940-5942,6040-6042,6140-6142,6240-6242,6340-6342,640-642,6440-6442,6540-6542,6640-6642,6740-6742,6840-6842,6940-6942,7040-7042,7140-7142,7240-7242,7340-7342,740-742,7440-7442,7540-7542,7640-7642,7740-7742,7840-7842,7940-7942,8040-8042,8140-8142,8240-8242,8340-8342,840-842,8440-8442,8540-8542,8640-8642,8740-8742,8840-8842,8940-8942,9040-9042,9140-9142,9240-9242,9340-9342,940-942,9440-9442,9540-9542,9640-9642,9740-9742,9840-9842,9940-9942
Q11	1000-1050
Q12	255
""");

    @Test
    void everyRangeQueryAnswersLikePostgres() throws Exception {
        try (Memgres engine = Memgres.builder().port(0).build().start();
             Connection memgres = DriverManager.getConnection(
                     engine.getJdbcUrl() + "?preferQueryMode=simple", engine.getUser(), "")) {

            load(memgres);

            List<String> mismatches = new ArrayList<>();
            for (int i = 0; i < QUERIES.length; i++) {
                String sql = QUERIES[i];
                List<List<String>> actual = read(memgres, sql);
                List<List<String>> expected = rows(i + 1);
                if (!expected.equals(actual)) {
                    mismatches.add(summarize(sql) + "\n    PostgreSQL 18.7: " + head(expected)
                            + "\n    引擎            : " + head(actual));
                }
            }
            assertEquals(List.of(), mismatches,
                    mismatches.size() + " / " + QUERIES.length
                            + " 条范围查询与 PostgreSQL 18.7 不一致:\n" + String.join("\n", mismatches));
        }
    }

    // === 快照解析 ============================================================

    /** 把「Qnn \t 区间串」的表解析成上下文到区间串的映射。 */
    private static Map<String, String> expected(String table) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : table.split("\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\t", 2);
            values.put(parts[0], parts.length == 2 ? parts[1] : "");
        }
        return values;
    }

    /** 第 n 条查询在 PG 18.7 上的结果，区间串还原成单列行。 */
    private static List<List<String>> rows(int n) {
        String encoded = EXPECTED.get("Q%02d".formatted(n));
        if (encoded == null) {
            throw new AssertionError("PG18.7 快照里没有第 " + n + " 条查询的期望值");
        }
        List<List<String>> rows = new ArrayList<>();
        if (encoded.isBlank()) {
            return rows;
        }
        for (String token : encoded.split(",")) {
            int dash = token.indexOf('-');
            if (dash < 0) {
                rows.add(List.of(token));
            } else {
                int from = Integer.parseInt(token.substring(0, dash));
                int to = Integer.parseInt(token.substring(dash + 1));
                for (int id = from; id <= to; id++) {
                    rows.add(List.of(String.valueOf(id)));
                }
            }
        }
        return rows;
    }

    // === 夹具 ================================================================

    /** 建夹具：一个带索引的主键、一个可空且有索引的列、一个只走扫描的列。 */
    private static void load(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS rv_t CASCADE");
            s.execute("""
                    CREATE TABLE rv_t (
                      id   bigint PRIMARY KEY,
                      v    bigint NOT NULL,
                      v2   bigint,
                      name varchar(32),
                      ts   timestamp,
                      u    uuid
                    )""");
            s.execute("CREATE INDEX rv_t_v2_idx ON rv_t (v2)");
        }
        LocalDateTime base = LocalDateTime.of(2025, 1, 1, 0, 0, 0);
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO rv_t (id, v, v2, name, ts, u) VALUES (?, ?, ?, ?, ?, ?)")) {
            for (int i = 1; i <= ROWS; i++) {
                ps.setLong(1, i);
                ps.setLong(2, i % 100);
                if (i % 50 == 0) {
                    ps.setNull(3, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(3, i % 100);
                }
                ps.setString(4, String.format("n-%05d", i));
                ps.setObject(5, base.plusHours(i % 365));
                ps.setObject(6, new UUID(0, i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        c.commit();
        c.setAutoCommit(true);

        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM rv_t")) {
            rs.next();
            assertEquals(ROWS, rs.getInt(1), "夹具必须有 " + ROWS + " 行");
        }
    }

    /** 把结果集读成字符串：上面每条查询都只投影文本，所以不会有格式化差异。 */
    private static List<List<String>> read(Connection c, String sql) throws Exception {
        List<List<String>> rows = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>(columns);
                for (int i = 1; i <= columns; i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    private static String head(List<List<String>> rows) {
        return rows.size() <= 3 ? rows.toString() : rows.subList(0, 3) + " … 共 " + rows.size() + " 行";
    }

    private static String summarize(String sql) {
        String s = sql.replaceAll("\\s+", " ").trim();
        return s.length() > 110 ? s.substring(0, 110) + "..." : s;
    }
}
