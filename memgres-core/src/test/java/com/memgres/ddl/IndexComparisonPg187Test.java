package com.memgres.ddl;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.*;

import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 索引能力回归：答案全部对照真实 PostgreSQL 18.7。
 *
 * <p>覆盖基础索引、部分/表达式索引、GIN/GiST、EXCLUDE 约束、操作符类、目录自省、数值边界
 * 与并发建索引。整类不需要外部 PostgreSQL，也不需要事先手工起一个 memgres：引擎在
 * {@link #setUp()} 里由本类自己启动并关闭。</p>
 *
 * <p><b>期望值来源。</b>{@link #PG187} 是 2026-12-10 在
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres}（{@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}，
 * 角色 {@code postgres}）上把本类同一批 SQL 逐条真实执行后采集的结果，键是断言的上下文，
 * 值是该断言在 PG 上的答案，三种类型前缀：</p>
 * <ul>
 *   <li>{@code Q} —— 单值查询结果；</li>
 *   <li>{@code C} —— 单列结果集，按值排序后用 {@code \n} 连接；</li>
 *   <li>{@code E} —— 语句在 PG 上的成败，{@code ERR} 表示 PG 拒绝执行。</li>
 * </ul>
 *
 * <p><b>为什么写死而不是每次都连库比。</b>连库比的用例在没有 pg 的机器上只能 skip，skip 等于
 * 没有断言；把 18.7 的答案固化在类里，任何机器上都能跑出同一个结论，且"引擎与 18.7 的差距"
 * 直接变成一条可复现的失败信息。采集时 PG 侧已确认全部通过，所以这里每个期望值同时也是
 * 18.7 的真实行为。</p>
 *
 * <p><b>换 PG 版本时：</b>用新版本重跑同类 SQL，替换 {@link #PG187} 的值并同步改类名后缀与
 * {@link #PG_VERSION}。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IndexComparisonPg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    /** PG 18.7 的真实答案，键为「类型前缀 + 断言上下文」。 */
    private static final Map<String, String> PG187 = snapshot("""
Q	1600 row count	3
E	1600 unique violation	ERR
Q	1600 non-unique dup count	3
Q	1610 partial unique allows soft-deleted dup	2
E	1610 partial unique violation	ERR
Q	1610 multiple deleted duplicates allowed	3
Q	1620 expression index row count	2
Q	1620 expression index query	2
Q	1620 jsonb expression index query	1
E	1630 volatile function rejected	ERR
E	1630 stable function rejected	ERR
E	1640 numeric precision unique violation	ERR
Q	1640 null distinctness	3
Q	1640 NaN retrieval	NaN
Q	1640 Infinity retrieval	Infinity
Q	1650 jsonb @> query	1
Q	1650 array overlap query	1
Q	1650 tsvector match query	1
E	1660 exclude constraint violation	ERR
Q	1660 different room allowed	2
Q	1660 non-overlapping allowed	3
C	1670 LIKE with pattern_ops	abc\\nabcd
Q	1670 exact match with pattern_ops index	xyz
C	1680 pg_indexes introspection	idx_i
C	1680 recreated index in catalog	idx_i2
Q	1690 mixed type index row count	3
Q	1690 multi-column query	2
Q	1690 null in multi-column index	1
E	1700 duplicate index name rejected	ERR
E	1700 nonexistent column rejected	ERR
E	1700 nonexistent table rejected	ERR
E	1700 unique after update	ERR
E	1700 unique after delete+reinsert	ERR
Q	1710 btree range query	2
Q	1710 hash equality query	1
Q	1710 gin jsonb containment	1
Q	1710 gist range overlap query	1
Q	1710 brin index creation and query	2
Q	1720 concurrent index usable	1
E	1720 concurrent unique index enforced	ERR
Q	1720 reindex table	2
Q	1720 reindex index	1
""");

    static Memgres cache;
    static Connection mgConn;

    @BeforeAll
    static void setUp() throws Exception {
        // cache 引擎在本类内部启动，端口交给系统分配：不依赖任何手工启动的进程。
        cache = Memgres.builder().port(0).build().start();
        mgConn = DriverManager.getConnection(cache.getJdbcUrl(), cache.getUser(), "");
        mgConn.setAutoCommit(true);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (mgConn != null) mgConn.close();
        if (cache != null) cache.close();
    }

    // === 快照 ================================================================

    /** 把「类型 \t 上下文 \t 值」三列的表解析成 Map，键为「类型:上下文」。 */
    private static Map<String, String> snapshot(String table) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : table.split("\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\t", 3);
            assertTrue(parts.length == 3, "快照行必须是三列: " + line);
            values.put(parts[0] + ":" + parts[1], parts[2]);
        }
        return Collections.unmodifiableMap(values);
    }

    private static String expected(String kind, String context) {
        String v = PG187.get(kind + ":" + context);
        if (v == null) {
            throw new AssertionError("PG18.7 快照里没有这个断言的期望值: " + kind + " / " + context);
        }
        return v;
    }

    // === 引擎侧执行 ==========================================================

    static void exec(String sql) throws SQLException {
        try (Statement s = mgConn.createStatement()) { s.execute(sql); }
    }

    static String queryOne(String sql) throws SQLException {
        try (Statement s = mgConn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static List<String> queryColumn(String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement s = mgConn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) result.add(rs.getString(1));
        }
        return result;
    }

    // === 与 PG 18.7 比对 ======================================================

    /** 单值查询：与 PG 18.7 的答案比对。 */
    void assertQuerySame(String sql, String context) throws SQLException {
        assertEquals(expected("Q", context), queryOne(sql), context + " 与 PG 18.7 不一致: " + sql);
    }

    /** 单列查询：排序后与 PG 18.7 的答案比对。 */
    void assertColumnSame(String sql, String context) throws SQLException {
        List<String> actual = queryColumn(sql);
        List<String> expect = new ArrayList<>(Arrays.asList(
                expected("C", context).replace("\\n", "\n").split("\n", -1)));
        Collections.sort(expect);
        Collections.sort(actual);
        assertEquals(expect, actual, context + " 与 PG 18.7 不一致: " + sql);
    }

    /** 语句必须报错，且 PG 18.7 也报错。 */
    void assertErrorBoth(String sql, String context) {
        assertEquals("ERR", expected("E", context), context + "：PG 18.7 并不拒绝这条语句");
        assertThrows(SQLException.class, () -> exec(sql), context + "：引擎未报错 " + sql);
    }

    /** 语句必须成功，且 PG 18.7 也成功。 */
    void assertSuccessBoth(String sql, String context) {
        assertEquals("OK", expected("E", context), context + "：PG 18.7 拒绝这条语句");
        assertDoesNotThrow(() -> exec(sql), context + "：引擎报错 " + sql);
    }


    // ═══════════════════════════════════════════════════════════════════════
    // 1600: Index Basics and Uniqueness
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(1)
    void t1600_basicIndexCreation() throws SQLException {
        exec("CREATE TABLE t_basic (id int, val int, extra text)");
        exec("INSERT INTO t_basic VALUES (1,10,'a'),(2,10,'b'),(3,NULL,'c')");
        exec("CREATE UNIQUE INDEX idx_basic_unique ON t_basic(id)");
        exec("CREATE INDEX idx_basic_val ON t_basic(val)");
        exec("CREATE INDEX idx_basic_include ON t_basic(val) INCLUDE (extra)");
        assertQuerySame("SELECT COUNT(*) FROM t_basic", "1600 row count");
    }

    @Test @Order(2)
    void t1600_uniqueIndexEnforced() throws SQLException {
        // Inserting duplicate id=1 should fail due to unique index
        assertErrorBoth("INSERT INTO t_basic VALUES (1, 99, 'dup')", "1600 unique violation");
    }

    @Test @Order(3)
    void t1600_nonUniqueIndexAllowsDuplicates() throws SQLException {
        // val=10 already exists twice, inserting another should succeed
        exec("INSERT INTO t_basic VALUES (4, 10, 'd')");
        assertQuerySame("SELECT COUNT(*) FROM t_basic WHERE val = 10", "1600 non-unique dup count");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1610: Partial Indexes and Partial Uniqueness
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(10)
    void t1610_partialUniqueIndex() throws SQLException {
        exec("CREATE TABLE users (id int, email text, deleted_at timestamp)");
        exec("CREATE UNIQUE INDEX idx_users_email_active ON users(lower(email)) WHERE deleted_at IS NULL");
        // Two rows with same email: one active, one soft-deleted. Both should be allowed
        exec("INSERT INTO users VALUES (1,'a@test.com',NULL)");
        exec("INSERT INTO users VALUES (2,'a@test.com','2024-01-01')");
        assertQuerySame("SELECT COUNT(*) FROM users", "1610 partial unique allows soft-deleted dup");
    }

    @Test @Order(11)
    void t1610_partialUniqueViolation() throws SQLException {
        // Another active row with same lower(email) should fail
        assertErrorBoth("INSERT INTO users VALUES (3,'A@TEST.COM',NULL)", "1610 partial unique violation");
    }

    @Test @Order(12)
    void t1610_partialUniqueAllowsMultipleDeleted() throws SQLException {
        // Multiple soft-deleted duplicates are fine
        exec("INSERT INTO users VALUES (4,'a@test.com','2024-02-01')");
        assertQuerySame("SELECT COUNT(*) FROM users", "1610 multiple deleted duplicates allowed");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1620: Expression and Function Indexes
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(20)
    void t1620_expressionIndexCreation() throws SQLException {
        exec("CREATE TABLE expr_test (email text, payload jsonb)");
        exec("CREATE INDEX idx_lower_email ON expr_test(lower(email))");
        exec("CREATE INDEX idx_json_sku ON expr_test((payload->>'sku'))");
        exec("INSERT INTO expr_test VALUES ('Alice@test.com','{\"sku\":\"A1\"}')");
        exec("INSERT INTO expr_test VALUES ('alice@test.com','{\"sku\":\"A2\"}')");
        assertQuerySame("SELECT COUNT(*) FROM expr_test", "1620 expression index row count");
    }

    @Test @Order(21)
    void t1620_expressionIndexQueryable() throws SQLException {
        // Should be able to query using the indexed expression
        assertQuerySame(
                "SELECT COUNT(*) FROM expr_test WHERE lower(email) = 'alice@test.com'",
                "1620 expression index query");
    }

    @Test @Order(22)
    void t1620_jsonbExpressionIndexQueryable() throws SQLException {
        assertQuerySame(
                "SELECT COUNT(*) FROM expr_test WHERE payload->>'sku' = 'A1'",
                "1620 jsonb expression index query");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1630: Invalid Index Definitions and Mutability
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(30)
    void t1630_volatileFunctionRejected() throws SQLException {
        exec("CREATE TABLE bad_idx (id int, created_at timestamp)");
        assertErrorBoth("CREATE INDEX idx_bad ON bad_idx((random()))", "1630 volatile function rejected");
    }

    @Test @Order(31)
    void t1630_stableFunctionAccepted() throws SQLException {
        // now() is stable, should be accepted as expression index
        // Actually in PG, now() is stable and index expressions require immutable.
        // So this should also be rejected.
        assertErrorBoth("CREATE INDEX idx_now ON bad_idx((now()))", "1630 stable function rejected");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1640: Numeric, NULL, NaN, Infinity Edge Cases
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(40)
    void t1640_numericPrecisionUniqueness() throws SQLException {
        exec("CREATE TABLE num_test (val numeric, fval double precision)");
        exec("CREATE UNIQUE INDEX idx_num_unique ON num_test(val)");
        exec("INSERT INTO num_test VALUES (2.00, 1.0)");
        // 2.0 == 2.00 in numeric, should violate unique
        assertErrorBoth("INSERT INTO num_test VALUES (2.0, 2.0)", "1640 numeric precision unique violation");
    }

    @Test @Order(41)
    void t1640_nullsAreDistinctInUnique() throws SQLException {
        // Multiple NULLs should be allowed in unique index
        exec("INSERT INTO num_test VALUES (NULL, 'NaN')");
        exec("INSERT INTO num_test VALUES (NULL, 'Infinity')");
        assertQuerySame("SELECT COUNT(*) FROM num_test", "1640 null distinctness");
    }

    @Test @Order(42)
    void t1640_nanAndInfinityStorage() throws SQLException {
        assertQuerySame(
                "SELECT fval FROM num_test WHERE fval = 'NaN' ORDER BY fval",
                "1640 NaN retrieval");
        assertQuerySame(
                "SELECT fval FROM num_test WHERE fval = 'Infinity' ORDER BY fval",
                "1640 Infinity retrieval");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1650: JSONB, Array, and FTS Indexes (GIN)
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(50)
    void t1650_ginIndexCreation() throws SQLException {
        exec("CREATE TABLE docs (id int, payload jsonb, tags text[], doc tsvector)");
        exec("CREATE INDEX idx_json ON docs USING gin(payload)");
        exec("CREATE INDEX idx_tags ON docs USING gin(tags)");
        exec("CREATE INDEX idx_doc ON docs USING gin(doc)");
        exec("INSERT INTO docs VALUES (1,'{\"a\":1}',ARRAY['x','y'],to_tsvector('hello world'))");
        exec("INSERT INTO docs VALUES (2,'{\"b\":2}',ARRAY['y'],to_tsvector('world test'))");
    }

    @Test @Order(51)
    void t1650_jsonbContainmentQuery() throws SQLException {
        assertQuerySame("SELECT id FROM docs WHERE payload @> '{\"a\":1}'", "1650 jsonb @> query");
    }

    @Test @Order(52)
    void t1650_arrayOverlapQuery() throws SQLException {
        assertQuerySame(
                "SELECT COUNT(*) FROM docs WHERE tags && ARRAY['x']",
                "1650 array overlap query");
    }

    @Test @Order(53)
    void t1650_tsvectorMatchQuery() throws SQLException {
        assertQuerySame(
                "SELECT COUNT(*) FROM docs WHERE doc @@ to_tsquery('hello')",
                "1650 tsvector match query");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1660: Range, GiST, and Exclusion Index Patterns
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(60)
    void t1660_excludeConstraintCreation() throws SQLException {
        exec("CREATE TABLE bookings (room int, period tsrange)");
        exec("CREATE EXTENSION IF NOT EXISTS btree_gist");
        exec("ALTER TABLE bookings ADD CONSTRAINT no_overlap EXCLUDE USING gist (room WITH =, period WITH &&)");
        exec("INSERT INTO bookings VALUES (1, tsrange('2024-01-01','2024-01-02'))");
    }

    @Test @Order(61)
    void t1660_excludeConstraintViolation() throws SQLException {
        // Overlapping range for same room should fail
        assertErrorBoth(
                "INSERT INTO bookings VALUES (1, tsrange('2024-01-01 12:00','2024-01-03'))",
                "1660 exclude constraint violation");
    }

    @Test @Order(62)
    void t1660_excludeAllowsDifferentRoom() throws SQLException {
        // Different room, overlapping time; should succeed
        exec("INSERT INTO bookings VALUES (2, tsrange('2024-01-01','2024-01-03'))");
        assertQuerySame("SELECT COUNT(*) FROM bookings", "1660 different room allowed");
    }

    @Test @Order(63)
    void t1660_excludeAllowsNonOverlapping() throws SQLException {
        // Same room, non-overlapping time; should succeed
        exec("INSERT INTO bookings VALUES (1, tsrange('2024-01-05','2024-01-06'))");
        assertQuerySame("SELECT COUNT(*) FROM bookings", "1660 non-overlapping allowed");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1670: Index Operator Classes and Pattern Ops
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(70)
    void t1670_patternOpsIndex() throws SQLException {
        exec("CREATE TABLE texts (t text)");
        exec("CREATE INDEX idx_text_pattern ON texts(t text_pattern_ops)");
        exec("INSERT INTO texts VALUES ('abc'),('abcd'),('xyz')");
    }

    @Test @Order(71)
    void t1670_likeQueryWithPatternOps() throws SQLException {
        assertColumnSame(
                "SELECT t FROM texts WHERE t LIKE 'abc%' ORDER BY t",
                "1670 LIKE with pattern_ops");
    }

    @Test @Order(72)
    void t1670_exactMatchStillWorks() throws SQLException {
        assertQuerySame(
                "SELECT t FROM texts WHERE t = 'xyz'",
                "1670 exact match with pattern_ops index");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1680: Index Catalog Introspection and Lifecycle
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(80)
    void t1680_pgIndexesIntrospection() throws SQLException {
        exec("CREATE TABLE introspect (id int)");
        exec("CREATE INDEX idx_i ON introspect(id)");
        assertColumnSame(
                "SELECT indexname FROM pg_indexes WHERE tablename='introspect'",
                "1680 pg_indexes introspection");
    }

    @Test @Order(81)
    void t1680_dropAndRecreateIndex() throws SQLException {
        exec("DROP INDEX idx_i");
        String mg = queryOne("SELECT COUNT(*) FROM pg_indexes WHERE tablename='introspect'");
        assertEquals("0", mg, "1680 index dropped from catalog");
        exec("CREATE INDEX idx_i2 ON introspect(id)");
        assertColumnSame(
                "SELECT indexname FROM pg_indexes WHERE tablename='introspect'",
                "1680 recreated index in catalog");
    }

    @Test @Order(82)
    void t1680_pgGetIndexdef() throws SQLException {
        // pg_get_indexdef should return the index definition
        String mgDef = queryOne(
                "SELECT pg_get_indexdef(c.oid) FROM pg_class c " +
                "JOIN pg_namespace n ON c.relnamespace = n.oid " +
                "WHERE c.relname = 'idx_i2' AND n.nspname = 'public'");
        assertNotNull(mgDef, "1680 pg_get_indexdef returns non-null");
        assertTrue(mgDef.toLowerCase().contains("introspect"), "1680 pg_get_indexdef references table");
        assertTrue(mgDef.toLowerCase().contains("id"), "1680 pg_get_indexdef references column");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1690: Index Stress and Mixed Value Cases
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(90)
    void t1690_multiColumnMixedTypeIndex() throws SQLException {
        exec("CREATE TABLE mix_idx (a int, b text, c numeric)");
        exec("CREATE INDEX idx_mix ON mix_idx(a,b,c)");
        exec("INSERT INTO mix_idx VALUES (1,'x',1.0),(1,'x',1.00),(2,NULL,NULL)");
        assertQuerySame("SELECT COUNT(*) FROM mix_idx", "1690 mixed type index row count");
    }

    @Test @Order(91)
    void t1690_queryByMultipleColumns() throws SQLException {
        assertQuerySame(
                "SELECT COUNT(*) FROM mix_idx WHERE a = 1 AND b = 'x'",
                "1690 multi-column query");
    }

    @Test @Order(92)
    void t1690_nullsInMultiColumnIndex() throws SQLException {
        assertQuerySame(
                "SELECT COUNT(*) FROM mix_idx WHERE b IS NULL",
                "1690 null in multi-column index");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1700 (from MD): Index Test Strategy, Correctness & Valid DDL
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(100)
    void t1700_ifNotExistsIdempotent() throws SQLException {
        // CREATE INDEX IF NOT EXISTS should not error on existing index
        exec("CREATE INDEX IF NOT EXISTS idx_mix ON mix_idx(a,b,c)");
    }

    @Test @Order(101)
    void t1700_dropIfExistsIdempotent() throws SQLException {
        exec("DROP INDEX IF EXISTS nonexistent_index_xyz");
    }

    @Test @Order(102)
    void t1700_duplicateIndexNameRejected() throws SQLException {
        // Creating an index with the same name but different definition should error
        assertErrorBoth("CREATE INDEX idx_mix ON mix_idx(a)", "1700 duplicate index name rejected");
    }

    @Test @Order(103)
    void t1700_indexOnNonexistentColumnRejected() throws SQLException {
        assertErrorBoth(
                "CREATE INDEX idx_bad_col ON mix_idx(nonexistent_col)",
                "1700 nonexistent column rejected");
    }

    @Test @Order(104)
    void t1700_indexOnNonexistentTableRejected() throws SQLException {
        assertErrorBoth(
                "CREATE INDEX idx_bad_tbl ON nonexistent_table(id)",
                "1700 nonexistent table rejected");
    }

    @Test @Order(105)
    void t1700_uniqueIndexCorrectnessAfterUpdates() throws SQLException {
        // After UPDATE, unique constraint should still be enforced correctly
        exec("UPDATE t_basic SET id = 99 WHERE id = 4");
        assertErrorBoth("INSERT INTO t_basic VALUES (99, 1, 'dup')", "1700 unique after update");
        exec("UPDATE t_basic SET id = 4 WHERE id = 99"); // restore
    }

    @Test @Order(106)
    void t1700_uniqueIndexCorrectnessAfterDelete() throws SQLException {
        exec("DELETE FROM t_basic WHERE id = 3");
        // id=3 is now free, should succeed
        exec("INSERT INTO t_basic VALUES (3, 30, 'reinserted')");
        // id=3 taken again, should fail
        assertErrorBoth("INSERT INTO t_basic VALUES (3, 31, 'dup')", "1700 unique after delete+reinsert");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1710 (from MD): Index Capability Matrix: Btree, GIN, GiST, BRIN
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(110)
    void t1710_btreeIndexDefault() throws SQLException {
        exec("CREATE TABLE idx_cap_btree (id int, val text)");
        // Default is btree
        exec("CREATE INDEX idx_btree_default ON idx_cap_btree(id)");
        exec("CREATE INDEX idx_btree_explicit ON idx_cap_btree USING btree(val)");
        exec("INSERT INTO idx_cap_btree VALUES (1,'a'),(2,'b'),(3,'c')");
        assertQuerySame("SELECT COUNT(*) FROM idx_cap_btree WHERE id > 1", "1710 btree range query");
    }

    @Test @Order(111)
    void t1710_hashIndex() throws SQLException {
        exec("CREATE TABLE idx_cap_hash (id int, name text)");
        exec("CREATE INDEX idx_hash ON idx_cap_hash USING hash(name)");
        exec("INSERT INTO idx_cap_hash VALUES (1,'alice'),(2,'bob')");
        assertQuerySame("SELECT id FROM idx_cap_hash WHERE name = 'alice'", "1710 hash equality query");
    }

    @Test @Order(112)
    void t1710_ginIndexOnJsonb() throws SQLException {
        exec("CREATE TABLE idx_cap_gin (id int, data jsonb)");
        exec("CREATE INDEX idx_gin_data ON idx_cap_gin USING gin(data)");
        exec("INSERT INTO idx_cap_gin VALUES (1,'{\"key\":\"val\"}'),(2,'{\"other\":1}')");
        assertQuerySame(
                "SELECT id FROM idx_cap_gin WHERE data @> '{\"key\":\"val\"}'",
                "1710 gin jsonb containment");
    }

    @Test @Order(113)
    void t1710_gistIndex() throws SQLException {
        exec("CREATE TABLE idx_cap_gist (id int, r tsrange)");
        exec("CREATE INDEX idx_gist_r ON idx_cap_gist USING gist(r)");
        exec("INSERT INTO idx_cap_gist VALUES (1, tsrange('2024-01-01','2024-01-05'))");
        exec("INSERT INTO idx_cap_gist VALUES (2, tsrange('2024-02-01','2024-02-05'))");
        assertQuerySame(
                "SELECT id FROM idx_cap_gist WHERE r && tsrange('2024-01-03','2024-01-10') ORDER BY id",
                "1710 gist range overlap query");
    }

    @Test @Order(114)
    void t1710_brinIndex() throws SQLException {
        // BRIN indexes are accepted as DDL (metadata-only in Memgres, functional in PG)
        exec("CREATE TABLE idx_cap_brin (id int, ts timestamp)");
        exec("CREATE INDEX idx_brin_ts ON idx_cap_brin USING brin(ts)");
        exec("INSERT INTO idx_cap_brin VALUES (1, '2024-01-01'),(2, '2024-06-01')");
        assertQuerySame("SELECT COUNT(*) FROM idx_cap_brin", "1710 brin index creation and query");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // 1720 (from MD): Index Concurrency and Online Build Scenarios
    // ═══════════════════════════════════════════════════════════════════════

    @Test @Order(120)
    void t1720_createIndexConcurrently() throws SQLException {
        exec("CREATE TABLE conc_test (id int, val text)");
        exec("INSERT INTO conc_test VALUES (1,'a'),(2,'b'),(3,'c')");
        exec("CREATE INDEX CONCURRENTLY idx_conc ON conc_test(id)");
        assertQuerySame("SELECT COUNT(*) FROM conc_test WHERE id = 2", "1720 concurrent index usable");
    }

    @Test @Order(121)
    void t1720_createUniqueIndexConcurrently() throws SQLException {
        exec("CREATE UNIQUE INDEX CONCURRENTLY idx_conc_unique ON conc_test(val)");
        assertErrorBoth(
                "INSERT INTO conc_test VALUES (4,'a')",
                "1720 concurrent unique index enforced");
    }

    @Test @Order(122)
    void t1720_reindexTable() throws SQLException {
        exec("CREATE TABLE reindex_test (id int PRIMARY KEY, val text)");
        exec("INSERT INTO reindex_test VALUES (1,'a'),(2,'b')");
        exec("REINDEX TABLE reindex_test");
        // Table should still work after reindex
        assertQuerySame("SELECT COUNT(*) FROM reindex_test", "1720 reindex table");
    }

    @Test @Order(123)
    void t1720_reindexIndex() throws SQLException {
        exec("REINDEX INDEX reindex_test_pkey");
        assertQuerySame("SELECT id FROM reindex_test WHERE id = 1", "1720 reindex index");
    }

    @Test @Order(124)
    void t1720_dropIndexConcurrently() throws SQLException {
        exec("DROP INDEX CONCURRENTLY idx_conc");
        String mg = queryOne("SELECT COUNT(*) FROM pg_indexes WHERE indexname = 'idx_conc'");
        assertEquals("0", mg, "1720 concurrent drop removed index");
    }
}
