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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * pgdump 回放的结构与行为指纹：全部对照真实 PostgreSQL 18.7。
 *
 * <p>参照库由 {@code 01_setup_reference.sql} 在引擎里建一遍，随后 {@code 02_fingerprint.sql}
 * 的 39 组结构与数据指纹、{@code 03_behavior_check.sql} 的 19 项行为断言在同一实例上采集，
 * 逐组对照 {@link #PG187_FINGERPRINT} / {@link #PG187_BEHAVIOR}。</p>
 *
 * <p><b>期望值来源。</b>两个快照是 2026-12-10 在
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres}（{@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}，
 * 角色 {@code postgres}）上跑同一套脚本采集的真实输出：指纹按 {@code ## 组名} 分块，块内一行
 * 一条结果行；行为断言一行一条，形如 {@code 检查名|PASS}。</p>
 *
 * <p><b>为什么不再连库。</b>原来这套对比在没有 pg18 的机器上整类 skip，等于什么都没测；现在
 * 答案写死在类里，任何机器上都能跑，差异会直接指向具体分组。引擎由本类的 {@code @BeforeAll}
 * 启动并关闭，不需要事先手工起任何服务。</p>
 *
 * <p>行为断言的 detail 列刻意没有采集：它含 nextval 之类的非确定内容，只比状态。</p>
 *
 * <p><b>换版本时：</b>用新版本重跑 {@code tools/replay/annotate.sh} 同类脚本替换两个快照，
 * 并同步改类名后缀与 {@link #PG_VERSION}。</p>
 */
class PgMemgresParityPg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    /** PG 18.7 的 39 组结构/数据指纹，{@code ## 组名} 起块，块内一行一条。 */
    private static final String PG187_FINGERPRINT = """
## 01_public_tables
audit_trail
contacts
customers
employees
invoices
order_items
orders
products
settings
tenant_sessions
tenant_users
## 02_all_tables_public
audit_trail
contacts
customers
employees
invoices
order_items
orders
products
settings
tenant_sessions
tenant_users
## 03_all_tables_reporting
monthly_stats
## 04_row_counts
audit_trail|4
contacts|2
customers|3
employees|2
invoices|3
order_items|4
orders|4
products|4
reporting.monthly_stats|2
settings|4
tenant_sessions|3
tenant_users|3
## 05_customers_data
1|Alice Johnson|alice@example.com|t|98.50|a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11
2|Bob Smith|bob@example.com|t|75.25|b1eebc99-9c0b-4ef8-bb6d-6bb9bd380a22
3|Carol White|carol@example.com|f||
## 06_orders_data
1|1|confirmed|150.00|Rush order
2|1|shipped|75.50|
3|2|pending|200.00|Gift wrap please
5|1|pending|10.00|
## 07_order_items_data
3|2|Widget Pro|1|50.00
4|3|Mega Bundle|1|200.00
5|1|Widget Pro|2|50.00
6|1|Gadget X|1|50.00
## 08_column_types
audit_trail|id|integer
audit_trail|table_name|text
audit_trail|operation|text
audit_trail|detail|text
audit_trail|ts|timestamp with time zone
contacts|id|integer
contacts|name|text
contacts|email|email_address
contacts|age|positive_int
contacts|balance|currency
customers|id|integer
customers|name|text
customers|email|character varying(255)
customers|created_at|timestamp with time zone
customers|metadata|jsonb
customers|tags|text[]
customers|active|boolean
customers|score|numeric(5,2)
customers|uid|uuid
employees|id|integer
employees|first_name|text
employees|last_name|text
employees|full_name|text
employees|hire_date|date
employees|start_time|time without time zone
employees|photo|bytea
invoices|id|integer
invoices|ref_code|text
invoices|amount|numeric(10,2)
invoices|created_at|timestamp with time zone
order_items|id|integer
order_items|order_id|bigint
order_items|product_name|text
order_items|quantity|integer
order_items|unit_price|numeric(10,2)
orders|id|bigint
orders|customer_id|integer
orders|status|order_status
orders|total|numeric(10,2)
orders|notes|text
orders|placed_at|timestamp with time zone
orders|shipped_at|timestamp with time zone
products|id|integer
products|name|text
products|price|numeric(10,2)
products|weight_kg|numeric(6,3)
settings|key|text
settings|value|text
settings|updated_at|timestamp with time zone
tenant_sessions|id|integer
tenant_sessions|tenant_id|integer
tenant_sessions|user_id|integer
tenant_sessions|started_at|timestamp with time zone
tenant_users|tenant_id|integer
tenant_users|user_id|integer
tenant_users|username|text
## 09_not_null
customers|id|t
customers|name|t
customers|email|t
customers|created_at|t
customers|metadata|f
customers|tags|f
customers|active|f
customers|score|f
customers|uid|f
order_items|id|t
order_items|order_id|t
order_items|product_name|t
order_items|quantity|t
order_items|unit_price|t
orders|id|t
orders|customer_id|t
orders|status|t
orders|total|t
orders|notes|f
orders|placed_at|t
orders|shipped_at|f
## 10_column_defaults
customers|id|nextval('customers_id_seq'::regclass)
customers|created_at|now()
customers|metadata|'{}'::jsonb
customers|active|true
order_items|id|nextval('order_items_id_seq'::regclass)
order_items|quantity|1
orders|id|nextval('orders_id_seq'::regclass)
orders|status|'pending'::order_status
orders|placed_at|now()
## 11_constraints
audit_trail_id_not_null|n|NOT NULL id
contacts_email_not_null|n|NOT NULL email
contacts_id_not_null|n|NOT NULL id
contacts_name_not_null|n|NOT NULL name
contacts_pkey|p|PRIMARY KEY (id)
customers_created_at_not_null|n|NOT NULL created_at
customers_email_key|u|UNIQUE (email)
customers_email_not_null|n|NOT NULL email
customers_id_not_null|n|NOT NULL id
customers_name_not_null|n|NOT NULL name
customers_pkey|p|PRIMARY KEY (id)
employees_first_name_not_null|n|NOT NULL first_name
employees_hire_date_not_null|n|NOT NULL hire_date
employees_id_not_null|n|NOT NULL id
employees_last_name_not_null|n|NOT NULL last_name
employees_pkey|p|PRIMARY KEY (id)
invoices_amount_not_null|n|NOT NULL amount
invoices_id_not_null|n|NOT NULL id
invoices_pkey|p|PRIMARY KEY (id)
invoices_ref_code_not_null|n|NOT NULL ref_code
order_items_id_not_null|n|NOT NULL id
order_items_order_id_fkey|f|FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE
order_items_order_id_not_null|n|NOT NULL order_id
order_items_pkey|p|PRIMARY KEY (id)
order_items_product_name_not_null|n|NOT NULL product_name
order_items_quantity_not_null|n|NOT NULL quantity
order_items_unit_price_not_null|n|NOT NULL unit_price
orders_customer_id_fkey|f|FOREIGN KEY (customer_id) REFERENCES customers(id) ON DELETE RESTRICT
orders_customer_id_not_null|n|NOT NULL customer_id
orders_id_not_null|n|NOT NULL id
orders_pkey|p|PRIMARY KEY (id)
orders_placed_at_not_null|n|NOT NULL placed_at
orders_status_not_null|n|NOT NULL status
orders_total_not_null|n|NOT NULL total
products_id_not_null|n|NOT NULL id
products_name_not_null|n|NOT NULL name
products_pkey|p|PRIMARY KEY (id)
products_price_not_null|n|NOT NULL price
settings_key_not_null|n|NOT NULL key
settings_pkey|p|PRIMARY KEY (key)
settings_value_not_null|n|NOT NULL value
tenant_sessions_id_not_null|n|NOT NULL id
tenant_sessions_pkey|p|PRIMARY KEY (id)
tenant_sessions_tenant_id_not_null|n|NOT NULL tenant_id
tenant_sessions_tenant_id_user_id_fkey|f|FOREIGN KEY (tenant_id, user_id) REFERENCES tenant_users(tenant_id, user_id) ON DELETE CASCADE
tenant_sessions_user_id_not_null|n|NOT NULL user_id
tenant_users_pkey|p|PRIMARY KEY (tenant_id, user_id)
tenant_users_tenant_id_not_null|n|NOT NULL tenant_id
tenant_users_user_id_not_null|n|NOT NULL user_id
tenant_users_username_not_null|n|NOT NULL username
## 12_indexes
contacts_pkey|CREATE UNIQUE INDEX contacts_pkey ON contacts USING btree (id)
customers_email_key|CREATE UNIQUE INDEX customers_email_key ON customers USING btree (email)
customers_pkey|CREATE UNIQUE INDEX customers_pkey ON customers USING btree (id)
employees_pkey|CREATE UNIQUE INDEX employees_pkey ON employees USING btree (id)
idx_customers_email|CREATE INDEX idx_customers_email ON customers USING btree (email)
idx_customers_lower_name|CREATE INDEX idx_customers_lower_name ON customers USING btree (lower(name))
idx_order_items_uniq|CREATE UNIQUE INDEX idx_order_items_uniq ON order_items USING btree (order_id, product_name)
idx_orders_active|CREATE INDEX idx_orders_active ON orders USING btree (placed_at) WHERE status <> 'cancelled'::order_status
idx_orders_customer_id|CREATE INDEX idx_orders_customer_id ON orders USING btree (customer_id)
idx_orders_status|CREATE INDEX idx_orders_status ON orders USING btree (status)
invoices_pkey|CREATE UNIQUE INDEX invoices_pkey ON invoices USING btree (id)
order_items_pkey|CREATE UNIQUE INDEX order_items_pkey ON order_items USING btree (id)
orders_pkey|CREATE UNIQUE INDEX orders_pkey ON orders USING btree (id)
products_pkey|CREATE UNIQUE INDEX products_pkey ON products USING btree (id)
settings_pkey|CREATE UNIQUE INDEX settings_pkey ON settings USING btree (key)
tenant_sessions_pkey|CREATE UNIQUE INDEX tenant_sessions_pkey ON tenant_sessions USING btree (id)
tenant_users_pkey|CREATE UNIQUE INDEX tenant_users_pkey ON tenant_users USING btree (tenant_id, user_id)
## 13_advanced_indexes
idx_customers_lower_name|CREATE INDEX idx_customers_lower_name ON customers USING btree (lower(name))
idx_order_items_uniq|CREATE UNIQUE INDEX idx_order_items_uniq ON order_items USING btree (order_id, product_name)
idx_orders_active|CREATE INDEX idx_orders_active ON orders USING btree (placed_at) WHERE status <> 'cancelled'::order_status
## 14_views
customer_summary
order_details
## 15_customer_summary_data
1|Alice Johnson|alice@example.com|3|235.50
2|Bob Smith|bob@example.com|1|200.00
3|Carol White|carol@example.com|0|0
## 16_order_details_data
1|1|$150.00|medium
2|1|$75.50|small
3|2|$200.00|medium
5|1|$10.00|small
## 17_enum_labels
pending
confirmed
shipped
delivered
cancelled
## 18_sequence_params
audit_trail_id_seq|1|1|1|f
contacts_id_seq|1|1|1|f
customers_id_seq|1|1|1|f
employees_id_seq|1|1|1|f
invoice_seq|1000|5|1|t
invoices_id_seq|1|1|1|f
order_items_id_seq|1|1|1|f
orders_id_seq|1|1|1|f
products_id_seq|1|1|1|f
tenant_sessions_id_seq|1|1|1|f
## 19_invoice_seq_params
invoice_seq|1000|5|1|t
## 20_table_comments
customers|Core customer records
employees|Employee directory with generated columns
idx_customers_email|Fast email lookups
orders|Customer orders with status tracking
products|Product catalog with identity column
## 21_column_comments
customers|metadata|Arbitrary JSON metadata for extensibility
## 22_index_comments
idx_customers_email|Fast email lookups
## 23_schema_comments
reporting|Aggregated reporting tables
## 24_reporting_schema_exists
reporting
## 25_reporting_data
2024-01-01|150|45000.00
2024-02-01|175|52500.00
## 26_jsonb_data
1|{"tier": "gold", "since": 2020}
2|{"tier": "silver"}
3|{}
## 27_array_data
1|{loyal,vip}
2|{new}
## 28_null_patterns
1|present|present|present|present
2|present|present|present|present
3|null|null|null|present
## 29_products_data
1|Laptop|999.99|2.100
2|Mouse|29.99|0.085
3|Keyboard|79.99|
99|Test|1.00|
## 30_employees_data
1|Jane|Doe|Jane Doe|2023-06-15|09:00:00
2|John|Smith|John Smith|2024-01-10|
## 31_employees_bytea
1|\\x48656c6c6f
## 32_tenant_users_data
1|100|alice
1|101|bob
2|200|carol
## 33_tenant_sessions_data
1|1|100
2|1|101
3|2|200
## 34_domain_types
currency|d|numeric
email_address|d|text
positive_int|d|int4
## 35_contacts_data
Dave|dave@example.com|30
Eve|eve@example.com|25
## 36_functions_enumerated
audit_changes
classify_order
format_currency
generate_ref_code
order_summary
set_updated_at
## 37_function_results
classify_order|medium
format_currency|$1,234.50
order_summary_count|4
## 38_triggers
trg_settings_audit
trg_settings_updated
## 39_invoice_seq_nextval
1050
""";

    /** PG 18.7 的 19 项行为检查，一行一条 {@code 检查名|状态}。 */
    private static final String PG187_BEHAVIOR = """
audit_trigger|PASS
autoincrement_orders|PASS
before_update_trigger|PASS
cascade_delete|PASS
cluster_on_ddl|PASS
composite_fk_reject|PASS
domain_check_reject|PASS
fk_reject|PASS
function_default|PASS
generated_column|PASS
identity_insert|PASS
out_param_function|PASS
plpgsql_function|PASS
replica_identity_ddl|PASS
replica_role_suppress|PASS
sequence_nextval|PASS
sql_function|PASS
toast_compression_guc|PASS
unique_email_reject|PASS
""";

    static Memgres cache;
    static Connection memConn;
    static Path sqlDir;

    @BeforeAll
    static void start() throws Exception {
        sqlDir = PgDumpSqlReplayTest.locateSqlDir();

        // cache 引擎在本类内部启动，端口交给系统分配：不依赖任何手工启动的进程。
        cache = Memgres.builder().port(0).build().start();
        memConn = DriverManager.getConnection(cache.getJdbcUrl(), cache.getUser(), "");
        memConn.setAutoCommit(true);

        runSetup(memConn);
    }

    @AfterAll
    static void stop() throws Exception {
        if (memConn != null) memConn.close();
        if (cache != null) cache.close();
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

    /** 按 {@code \echo} 标签收集指纹分组。 */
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
     * 按 check_name 收集行为脚本结果，值形如 {@code check_name|status}。
     *
     * <p>detail 列刻意忽略：它含 nextval 之类的非确定内容，只比行为状态。</p>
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

    // === 快照解析 ============================================================

    /** 把 {@code ## 组名} 分块的表解析成组名到结果行的映射。 */
    private static Map<String, List<String>> parseFingerprint(String table) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        String current = null;
        for (String line : table.split("\n")) {
            if (line.startsWith("## ")) {
                current = line.substring(3);
                groups.put(current, new ArrayList<>());
            } else if (current != null && !line.isEmpty()) {
                groups.get(current).add(line);
            }
        }
        return groups;
    }

    private static Map<String, String> parseBehavior(String table) {
        Map<String, String> checks = new LinkedHashMap<>();
        for (String line : table.split("\n")) {
            if (line.isBlank()) continue;
            int bar = line.indexOf('|');
            checks.put(line.substring(0, bar), line);
        }
        return checks;
    }

    /**
     * 索引谓词里纯属写法差异的部分归一：引擎会给简单二元比较套外层括号并保留 public
     * 限定符，PG 在建表后省略括号、public 在 search_path 上时也会省掉限定符。两种写法
     * 语义等价，归一后比较才聚焦在真实差异上；影响可解析性的差异（例如 {@code ::"public.type"}
     * 被整体当成类型名）不会被这条归一掩盖。
     */
    static String normalizeIndexDef(String s) {
        return s.replace("WHERE (status <> 'cancelled'::public.order_status)",
                        "WHERE status <> 'cancelled'::order_status");
    }

    @Test
    @DisplayName("引擎与 PG 18.7 在 39 组结构/数据指纹上一致")
    void fingerprintParity() throws Exception {
        Map<String, List<String>> expected = parseFingerprint(PG187_FINGERPRINT);
        Map<String, List<String>> actual = fingerprint(memConn);

        assertEquals(expected.keySet(), actual.keySet(), "指纹分组集合不一致");
        assertAll("逐组对照 PG 18.7 指纹",
                expected.keySet().stream().map(k -> () -> assertEquals(
                        expected.get(k),
                        actual.get(k).stream().map(PgMemgresParityPg187Test::normalizeIndexDef).toList(),
                        "指纹分组 " + k)));
    }

    @Test
    @DisplayName("引擎与 PG 18.7 在 19 项行为检查上一致")
    void behaviorParity() throws Exception {
        Map<String, String> expected = parseBehavior(PG187_BEHAVIOR);
        Map<String, String> actual = behavior(memConn);

        assertEquals(expected.keySet(), actual.keySet(), "行为检查的键集合不一致");
        assertAll("逐项对照 PG 18.7 行为检查",
                expected.keySet().stream().map(k -> () -> assertEquals(
                        expected.get(k), actual.get(k), "行为项 " + k)));
    }
}
