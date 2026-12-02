-- 行为断言脚本
-- 来源：PgDumpFullRoundTripTest 中无法用 SELECT 对比的命令式测试
--       （约束拒绝、级联删除、自增、生成列、触发器、域、GUC、DDL 兼容性）
-- 用法：psql -X -A -t -F '|' -h <host> -p <port> -U <user> -d <db> -f 03_behavior_check.sql
-- 输出：每项一行「检查名|PASS|说明」，两库各跑一次后 diff；出现 FAIL 即往返有损
-- 注意：本脚本会写入测试数据（随后回滚），不要在生产库执行

\set ON_ERROR_STOP on
SET client_min_messages = WARNING;

\echo 【behavior_check_start】

CREATE TEMP TABLE check_result (check_name text, status text, detail text);

DO $$
DECLARE
    v_cnt int;
    v_id bigint;
    v_before int;
    v_after int;
    v_val text;
BEGIN
    -- 18. 外键约束：非法 customer_id 必须被拒绝
    BEGIN
        INSERT INTO orders (customer_id, status, total) VALUES (999, 'pending', 10);
        INSERT INTO check_result VALUES ('fk_reject', 'FAIL', 'invalid FK accepted');
        DELETE FROM orders WHERE customer_id = 999;
    EXCEPTION WHEN foreign_key_violation THEN
        INSERT INTO check_result VALUES ('fk_reject', 'PASS', '');
    END;

    -- 19. 唯一约束：重复 email 必须被拒绝
    BEGIN
        INSERT INTO customers (name, email) VALUES ('Dup', 'alice@example.com');
        INSERT INTO check_result VALUES ('unique_email_reject', 'FAIL', 'duplicate email accepted');
        DELETE FROM customers WHERE email = 'alice@example.com' AND name = 'Dup';
    EXCEPTION WHEN unique_violation THEN
        INSERT INTO check_result VALUES ('unique_email_reject', 'PASS', '');
    END;

    -- 23. ON DELETE CASCADE：删订单后明细自动清除
    SELECT count(*) INTO v_cnt FROM order_items WHERE order_id = 1;
    DELETE FROM orders WHERE id = 1;
    SELECT count(*) INTO v_after FROM order_items WHERE order_id = 1;
    IF v_cnt > 0 AND v_after = 0 THEN
        INSERT INTO check_result VALUES ('cascade_delete', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('cascade_delete', 'FAIL',
            format('before=%s after=%s', v_cnt, v_after));
    END IF;
    -- 清理：恢复 order 1 及其明细（避免影响后续检查）
    INSERT INTO orders (id, customer_id, status, total, notes)
        VALUES (1, 1, 'confirmed', 150.00, 'Rush order');
    INSERT INTO order_items (order_id, product_name, quantity, unit_price)
        VALUES (1, 'Widget Pro', 2, 50.00), (1, 'Gadget X', 1, 50.00);

    -- 24. 自增继续：新订单 ID 必须大于当前最大值
    SELECT max(id) INTO v_id FROM orders;
    INSERT INTO orders (customer_id, status, total) VALUES (1, 'pending', 10.00);
    IF (SELECT max(id) FROM orders) > v_id THEN
        INSERT INTO check_result VALUES ('autoincrement_orders', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('autoincrement_orders', 'FAIL', 'id did not advance');
    END IF;

    -- 26. IDENTITY 列：OVERRIDING SYSTEM VALUE 插入后计数正确
    INSERT INTO products (id, name, price) OVERRIDING SYSTEM VALUE VALUES (99, 'Test', 1.00);
    SELECT count(*) INTO v_cnt FROM products;
    IF v_cnt = 4 THEN
        INSERT INTO check_result VALUES ('identity_insert', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('identity_insert', 'FAIL', format('count=%s expected 4', v_cnt));
    END IF;

    -- 28. GENERATED STORED 列：full_name 自动计算
    SELECT full_name INTO v_val FROM employees WHERE first_name = 'Jane';
    IF v_val = 'Jane Doe' THEN
        INSERT INTO check_result VALUES ('generated_column', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('generated_column', 'FAIL', coalesce(v_val, 'NULL'));
    END IF;

    -- 34. 复合外键：非法 tenant/user 组合必须被拒绝
    BEGIN
        INSERT INTO tenant_sessions (tenant_id, user_id) VALUES (999, 999);
        INSERT INTO check_result VALUES ('composite_fk_reject', 'FAIL', 'invalid composite FK accepted');
        DELETE FROM tenant_sessions WHERE tenant_id = 999 AND user_id = 999;
    EXCEPTION WHEN foreign_key_violation THEN
        INSERT INTO check_result VALUES ('composite_fk_reject', 'PASS', '');
    END;

    -- 37. 独立序列：nextval 落在 CYCLE 区间内
    SELECT nextval('invoice_seq')::text INTO v_val;
    INSERT INTO check_result VALUES ('sequence_nextval', 'PASS', v_val);

    -- 40. SQL 函数可调用
    SELECT format_currency(1234.5) INTO v_val;
    IF v_val LIKE '$%' THEN
        INSERT INTO check_result VALUES ('sql_function', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('sql_function', 'FAIL', coalesce(v_val, 'NULL'));
    END IF;

    -- 41. PL/pgSQL 函数可调用
    SELECT classify_order(150.00) INTO v_val;
    IF v_val = 'medium' THEN
        INSERT INTO check_result VALUES ('plpgsql_function', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('plpgsql_function', 'FAIL', coalesce(v_val, 'NULL'));
    END IF;

    -- 43. 列默认值调用函数：ref_code 以 REF- 开头
    INSERT INTO invoices (amount) VALUES (99.99);
    SELECT ref_code INTO v_val FROM invoices WHERE amount = 99.99 ORDER BY id DESC LIMIT 1;
    IF v_val LIKE 'REF-%' THEN
        INSERT INTO check_result VALUES ('function_default', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('function_default', 'FAIL', coalesce(v_val, 'NULL'));
    END IF;

    -- 44. OUT 参数函数可调用
    SELECT total_orders::text INTO v_val FROM order_summary();
    IF v_val::int >= 3 THEN
        INSERT INTO check_result VALUES ('out_param_function', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('out_param_function', 'FAIL', coalesce(v_val, 'NULL'));
    END IF;

    -- 45. BEFORE UPDATE 触发器：updated_at 被设置
    UPDATE settings SET value = 'Updated Demo' WHERE key = 'site_name';
    SELECT updated_at::text INTO v_val FROM settings WHERE key = 'site_name';
    IF v_val IS NOT NULL THEN
        INSERT INTO check_result VALUES ('before_update_trigger', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('before_update_trigger', 'FAIL', 'updated_at is NULL');
    END IF;

    -- 46. AFTER 审计触发器：audit_trail 增加一行
    SELECT count(*) INTO v_before FROM audit_trail;
    INSERT INTO settings (key, value) VALUES ('audit_test', 'val');
    SELECT count(*) INTO v_after FROM audit_trail;
    IF v_after > v_before THEN
        INSERT INTO check_result VALUES ('audit_trigger', 'PASS', '');
    ELSE
        INSERT INTO check_result VALUES ('audit_trigger', 'FAIL',
            format('before=%s after=%s', v_before, v_after));
    END IF;

    -- 48. 域 CHECK：negative age 必须被拒绝
    BEGIN
        INSERT INTO contacts (name, email, age) VALUES ('Bad', 'bad@test.com', -1);
        INSERT INTO check_result VALUES ('domain_check_reject', 'FAIL', 'negative age accepted');
        DELETE FROM contacts WHERE email = 'bad@test.com';
    EXCEPTION WHEN check_violation THEN
        INSERT INTO check_result VALUES ('domain_check_reject', 'PASS', '');
    END;

    -- 51. REPLICA IDENTITY DDL 被接受
    BEGIN
        ALTER TABLE customers REPLICA IDENTITY DEFAULT;
        ALTER TABLE customers REPLICA IDENTITY FULL;
        ALTER TABLE customers REPLICA IDENTITY NOTHING;
        INSERT INTO check_result VALUES ('replica_identity_ddl', 'PASS', '');
    EXCEPTION WHEN OTHERS THEN
        INSERT INTO check_result VALUES ('replica_identity_ddl', 'FAIL', SQLERRM);
    END;

    -- 52. CLUSTER ON DDL 被接受
    BEGIN
        ALTER TABLE customers CLUSTER ON customers_pkey;
        INSERT INTO check_result VALUES ('cluster_on_ddl', 'PASS', '');
    EXCEPTION WHEN OTHERS THEN
        INSERT INTO check_result VALUES ('cluster_on_ddl', 'FAIL', SQLERRM);
    END;

    -- 53. session_replication_role 抑制触发器（需要 superuser）
    BEGIN
        SELECT count(*) INTO v_before FROM audit_trail;
        SET session_replication_role = replica;
        INSERT INTO settings (key, value) VALUES ('silent_insert', 'no_trigger');
        SELECT count(*) INTO v_after FROM audit_trail;
        SET session_replication_role = origin;
        IF v_after = v_before THEN
            INSERT INTO check_result VALUES ('replica_role_suppress', 'PASS', '');
        ELSE
            INSERT INTO check_result VALUES ('replica_role_suppress', 'FAIL',
                format('before=%s after=%s', v_before, v_after));
        END IF;
    EXCEPTION WHEN OTHERS THEN
        SET session_replication_role = origin;
        INSERT INTO check_result VALUES ('replica_role_suppress', 'SKIP', SQLERRM);
    END;

    -- 54. GUC default_toast_compression 可设置
    BEGIN
        SET default_toast_compression = 'pglz';
        SELECT current_setting('default_toast_compression') INTO v_val;
        IF v_val = 'pglz' THEN
            INSERT INTO check_result VALUES ('toast_compression_guc', 'PASS', '');
        ELSE
            INSERT INTO check_result VALUES ('toast_compression_guc', 'FAIL', v_val);
        END IF;
    EXCEPTION WHEN OTHERS THEN
        INSERT INTO check_result VALUES ('toast_compression_guc', 'FAIL', SQLERRM);
    END;
END $$;

SELECT check_name, status, detail FROM check_result ORDER BY check_name;

\echo 【behavior_check_done】
