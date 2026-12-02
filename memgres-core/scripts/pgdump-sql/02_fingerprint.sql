-- 结构/数据指纹脚本
-- 来源：PgDumpFullRoundTripTest 的 54 条对比断言（assertSameResult / assertSameColumn / assertSameRows）
-- 用途：在两个库上各执行一次，diff 两份输出即可判定 pg_dump 往返是否完整
-- 用法：psql -X -A -t -F '|' -h <host> -p <port> -U <user> -d <db> -f 02_fingerprint.sql > snap.txt
-- 注意：\echo 输出标记行，因此不要用 -q；两库须使用相同 LC_ALL 与 TimeZone

\set ON_ERROR_STOP on
SET client_min_messages = WARNING;
SET TimeZone = 'UTC';
SET LC_NUMERIC = 'C';

\echo 【01_public_tables】
SELECT tablename FROM pg_catalog.pg_tables WHERE schemaname = 'public' ORDER BY tablename;

\echo 【02_all_tables_public】
SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename;

\echo 【03_all_tables_reporting】
SELECT tablename FROM pg_tables WHERE schemaname = 'reporting' ORDER BY tablename;

\echo 【04_row_counts】
SELECT 'customers', count(*) FROM customers
UNION ALL SELECT 'orders', count(*) FROM orders
UNION ALL SELECT 'order_items', count(*) FROM order_items
UNION ALL SELECT 'products', count(*) FROM products
UNION ALL SELECT 'employees', count(*) FROM employees
UNION ALL SELECT 'reporting.monthly_stats', count(*) FROM reporting.monthly_stats
UNION ALL SELECT 'tenant_users', count(*) FROM tenant_users
UNION ALL SELECT 'tenant_sessions', count(*) FROM tenant_sessions
UNION ALL SELECT 'invoices', count(*) FROM invoices
UNION ALL SELECT 'settings', count(*) FROM settings
UNION ALL SELECT 'contacts', count(*) FROM contacts
UNION ALL SELECT 'audit_trail', count(*) FROM audit_trail
ORDER BY 1;

\echo 【05_customers_data】
SELECT id, name, email, active, score, uid FROM customers ORDER BY id;

\echo 【06_orders_data】
SELECT id, customer_id, status, total, notes FROM orders ORDER BY id;

\echo 【07_order_items_data】
SELECT id, order_id, product_name, quantity, unit_price FROM order_items ORDER BY id;

\echo 【08_column_types】
SELECT c.relname, a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod)
FROM pg_catalog.pg_attribute a
JOIN pg_catalog.pg_class c ON a.attrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public'
  AND c.relname IN ('customers','orders','order_items','products','employees','invoices','settings','contacts','tenant_users','tenant_sessions','audit_trail','order_items')
  AND a.attnum > 0 AND NOT a.attisdropped
ORDER BY c.relname, a.attnum;

\echo 【09_not_null】
SELECT c.relname, a.attname, a.attnotnull
FROM pg_catalog.pg_attribute a
JOIN pg_catalog.pg_class c ON a.attrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public' AND c.relname IN ('customers','orders','order_items')
  AND a.attnum > 0 AND NOT a.attisdropped
ORDER BY c.relname, a.attnum;

\echo 【10_column_defaults】
SELECT c.relname, a.attname, pg_catalog.pg_get_expr(d.adbin, d.adrelid)
FROM pg_catalog.pg_attribute a
JOIN pg_catalog.pg_class c ON a.attrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
LEFT JOIN pg_catalog.pg_attrdef d ON (a.attrelid = d.adrelid AND a.attnum = d.adnum)
WHERE n.nspname = 'public' AND c.relname IN ('customers','orders','order_items')
  AND a.attnum > 0 AND NOT a.attisdropped AND d.adbin IS NOT NULL
ORDER BY c.relname, a.attnum;

\echo 【11_constraints】
SELECT con.conname, con.contype::text, pg_catalog.pg_get_constraintdef(con.oid, true)
FROM pg_catalog.pg_constraint con
JOIN pg_catalog.pg_class c ON con.conrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public'
ORDER BY c.relname, con.conname;

\echo 【12_indexes】
SELECT c2.relname, pg_catalog.pg_get_indexdef(i.indexrelid, 0, true)
FROM pg_catalog.pg_index i
JOIN pg_catalog.pg_class c ON i.indrelid = c.oid
JOIN pg_catalog.pg_class c2 ON c2.oid = i.indexrelid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public'
ORDER BY c2.relname;

\echo 【13_advanced_indexes】
SELECT c2.relname, pg_catalog.pg_get_indexdef(i.indexrelid, 0, true)
FROM pg_catalog.pg_index i
JOIN pg_catalog.pg_class c ON i.indrelid = c.oid
JOIN pg_catalog.pg_class c2 ON c2.oid = i.indexrelid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public'
  AND c2.relname IN ('idx_customers_lower_name','idx_orders_active','idx_order_items_uniq')
ORDER BY c2.relname;

\echo 【14_views】
SELECT c.relname FROM pg_catalog.pg_class c
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public' AND c.relkind = 'v'
ORDER BY c.relname;

\echo 【15_customer_summary_data】
SELECT * FROM customer_summary ORDER BY id;

\echo 【16_order_details_data】
SELECT id, customer_id, formatted_total, size_category FROM order_details ORDER BY id;

\echo 【17_enum_labels】
SELECT e.enumlabel
FROM pg_catalog.pg_enum e
JOIN pg_catalog.pg_type t ON e.enumtypid = t.oid
WHERE t.typname = 'order_status'
ORDER BY e.enumsortorder;

\echo 【18_sequence_params】
SELECT c.relname, s.seqstart, s.seqincrement, s.seqcache, s.seqcycle
FROM pg_catalog.pg_sequence s
JOIN pg_catalog.pg_class c ON s.seqrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public'
ORDER BY c.relname;

\echo 【19_invoice_seq_params】
SELECT c.relname, s.seqstart, s.seqincrement, s.seqcache, s.seqcycle
FROM pg_catalog.pg_sequence s
JOIN pg_catalog.pg_class c ON s.seqrelid = c.oid
WHERE c.relname = 'invoice_seq';

\echo 【20_table_comments】
SELECT c.relname, d.description
FROM pg_catalog.pg_description d
JOIN pg_catalog.pg_class c ON d.objoid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE n.nspname = 'public' AND d.objsubid = 0
ORDER BY c.relname;

\echo 【21_column_comments】
SELECT c.relname, a.attname, d.description
FROM pg_catalog.pg_description d
JOIN pg_catalog.pg_class c ON d.objoid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
JOIN pg_catalog.pg_attribute a ON (a.attrelid = c.oid AND a.attnum = d.objsubid)
WHERE n.nspname = 'public' AND d.objsubid > 0
ORDER BY c.relname, a.attname;

\echo 【22_index_comments】
SELECT c.relname, d.description
FROM pg_catalog.pg_description d
JOIN pg_catalog.pg_class c ON d.objoid = c.oid
WHERE c.relkind = 'i' AND d.objsubid = 0 AND c.relname NOT LIKE 'pg_%'
ORDER BY c.relname;

\echo 【23_schema_comments】
SELECT n.nspname, d.description
FROM pg_catalog.pg_description d
JOIN pg_catalog.pg_namespace n ON d.objoid = n.oid
WHERE d.objsubid = 0 AND n.nspname = 'reporting'
ORDER BY n.nspname;

\echo 【24_reporting_schema_exists】
SELECT nspname FROM pg_namespace WHERE nspname = 'reporting';

\echo 【25_reporting_data】
SELECT month, total_orders, total_revenue FROM reporting.monthly_stats ORDER BY month;

\echo 【26_jsonb_data】
SELECT id, metadata FROM customers WHERE metadata IS NOT NULL ORDER BY id;

\echo 【27_array_data】
SELECT id, tags FROM customers WHERE tags IS NOT NULL ORDER BY id;

\echo 【28_null_patterns】
SELECT id,
       CASE WHEN score IS NULL THEN 'null' ELSE 'present' END,
       CASE WHEN uid IS NULL THEN 'null' ELSE 'present' END,
       CASE WHEN tags IS NULL THEN 'null' ELSE 'present' END,
       CASE WHEN metadata IS NULL THEN 'null' ELSE 'present' END
FROM customers ORDER BY id;

\echo 【29_products_data】
SELECT id, name, price, weight_kg FROM products ORDER BY id;

\echo 【30_employees_data】
SELECT id, first_name, last_name, full_name, hire_date, start_time FROM employees ORDER BY id;

\echo 【31_employees_bytea】
SELECT id, photo FROM employees WHERE photo IS NOT NULL ORDER BY id;

\echo 【32_tenant_users_data】
SELECT tenant_id, user_id, username FROM tenant_users ORDER BY tenant_id, user_id;

\echo 【33_tenant_sessions_data】
SELECT id, tenant_id, user_id FROM tenant_sessions ORDER BY id;

\echo 【34_domain_types】
SELECT t.typname, t.typtype, bt.typname
FROM pg_catalog.pg_type t
JOIN pg_catalog.pg_namespace n ON t.typnamespace = n.oid
LEFT JOIN pg_catalog.pg_type bt ON t.typbasetype = bt.oid
WHERE t.typtype = 'd' AND n.nspname = 'public'
ORDER BY t.typname;

\echo 【35_contacts_data】
SELECT name, email, age FROM contacts WHERE name IN ('Dave','Eve') ORDER BY name;

\echo 【36_functions_enumerated】
SELECT p.proname
FROM pg_catalog.pg_proc p
JOIN pg_catalog.pg_namespace n ON p.pronamespace = n.oid
WHERE n.nspname = 'public'
  AND p.proname IN ('format_currency','classify_order','generate_ref_code','order_summary','set_updated_at','audit_changes')
ORDER BY p.proname;

\echo 【37_function_results】
SELECT 'format_currency', format_currency(1234.5)
UNION ALL SELECT 'classify_order', classify_order(150.00)
UNION ALL SELECT 'order_summary_count', (SELECT total_orders FROM order_summary())::text
ORDER BY 1;

\echo 【38_triggers】
SELECT tgname FROM pg_trigger WHERE tgname IN ('trg_settings_updated','trg_settings_audit') ORDER BY tgname;

\echo 【39_invoice_seq_nextval】
SELECT nextval('invoice_seq');

\echo 【FINGERPRINT_DONE】
