-- 参考数据集构造脚本
-- 来源：PgDumpFromMemgresTest.populateReferenceSchema()
-- 用途：在空库中重建 70 条跳过测试所使用的完整 schema 与数据
-- 用法：psql -h <host> -p <port> -U <user> -d <database> -f 01_setup_reference.sql
-- 要求：PostgreSQL 12+（GENERATED ALWAYS AS IDENTITY / STORED 列需 12+，域类型需 11+）

\set ON_ERROR_STOP on

BEGIN;

-- ========== 基础类型 ==========
CREATE TYPE order_status AS ENUM ('pending', 'confirmed', 'shipped', 'delivered', 'cancelled');

-- ========== 核心三表 ==========
CREATE TABLE customers (
    id serial PRIMARY KEY,
    name text NOT NULL,
    email varchar(255) NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    metadata jsonb DEFAULT '{}',
    tags text[],
    active boolean DEFAULT true,
    score numeric(5,2),
    uid uuid
);
COMMENT ON TABLE customers IS 'Core customer records';
COMMENT ON COLUMN customers.metadata IS 'Arbitrary JSON metadata for extensibility';

CREATE TABLE orders (
    id bigserial PRIMARY KEY,
    customer_id integer NOT NULL REFERENCES customers(id) ON DELETE RESTRICT,
    status order_status NOT NULL DEFAULT 'pending',
    total numeric(10,2) NOT NULL,
    notes text,
    placed_at timestamptz NOT NULL DEFAULT now(),
    shipped_at timestamptz
);
COMMENT ON TABLE orders IS 'Customer orders with status tracking';

CREATE TABLE order_items (
    id serial PRIMARY KEY,
    order_id bigint NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    product_name text NOT NULL,
    quantity integer NOT NULL DEFAULT 1,
    unit_price numeric(10,2) NOT NULL
);

CREATE INDEX idx_customers_email ON customers (email);
CREATE INDEX idx_orders_customer_id ON orders (customer_id);
CREATE INDEX idx_orders_status ON orders (status);
COMMENT ON INDEX idx_customers_email IS 'Fast email lookups';

CREATE VIEW customer_summary AS
SELECT c.id, c.name, c.email,
       count(o.id) AS order_count,
       COALESCE(sum(o.total), 0) AS total_spent
FROM customers c
LEFT JOIN orders o ON o.customer_id = c.id
GROUP BY c.id, c.name, c.email;

INSERT INTO customers (name, email, metadata, tags, active, score, uid) VALUES
    ('Alice Johnson', 'alice@example.com', '{"tier": "gold", "since": 2020}', '{loyal,vip}', true, 98.50, 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11');
INSERT INTO customers (name, email, metadata, tags, active, score, uid) VALUES
    ('Bob Smith', 'bob@example.com', '{"tier": "silver"}', '{new}', true, 75.25, 'b1eebc99-9c0b-4ef8-bb6d-6bb9bd380a22');
INSERT INTO customers (name, email, active) VALUES ('Carol White', 'carol@example.com', false);

INSERT INTO orders (customer_id, status, total, notes) VALUES (1, 'confirmed', 150.00, 'Rush order');
INSERT INTO orders (customer_id, status, total) VALUES (1, 'shipped', 75.50);
INSERT INTO orders (customer_id, status, total, notes) VALUES (2, 'pending', 200.00, 'Gift wrap please');

INSERT INTO order_items (order_id, product_name, quantity, unit_price) VALUES (1, 'Widget Pro', 2, 50.00);
INSERT INTO order_items (order_id, product_name, quantity, unit_price) VALUES (1, 'Gadget X', 1, 50.00);
INSERT INTO order_items (order_id, product_name, quantity, unit_price) VALUES (2, 'Widget Pro', 1, 50.00);
INSERT INTO order_items (order_id, product_name, quantity, unit_price) VALUES (3, 'Mega Bundle', 1, 200.00);

-- ========== 扩展类型：IDENTITY、生成列、非 public schema、复合主键 ==========
CREATE TABLE products (
    id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL,
    price numeric(10,2) NOT NULL,
    weight_kg numeric(6,3)
);

CREATE TABLE employees (
    id serial PRIMARY KEY,
    first_name text NOT NULL,
    last_name text NOT NULL,
    full_name text GENERATED ALWAYS AS (first_name || ' ' || last_name) STORED,
    hire_date date NOT NULL DEFAULT CURRENT_DATE,
    start_time time,
    photo bytea
);

CREATE SCHEMA reporting;
COMMENT ON SCHEMA reporting IS 'Aggregated reporting tables';
CREATE TABLE reporting.monthly_stats (
    month date NOT NULL,
    total_orders integer NOT NULL,
    total_revenue numeric(12,2) NOT NULL,
    PRIMARY KEY (month)
);

CREATE TABLE tenant_users (
    tenant_id integer NOT NULL,
    user_id integer NOT NULL,
    username text NOT NULL,
    PRIMARY KEY (tenant_id, user_id)
);
CREATE TABLE tenant_sessions (
    id serial PRIMARY KEY,
    tenant_id integer NOT NULL,
    user_id integer NOT NULL,
    started_at timestamptz DEFAULT now(),
    FOREIGN KEY (tenant_id, user_id) REFERENCES tenant_users(tenant_id, user_id) ON DELETE CASCADE
);

CREATE INDEX idx_customers_lower_name ON customers (lower(name));
CREATE INDEX idx_orders_active ON orders (placed_at) WHERE status <> 'cancelled';
CREATE UNIQUE INDEX idx_order_items_uniq ON order_items (order_id, product_name);

CREATE SEQUENCE invoice_seq START 1000 INCREMENT BY 5 MINVALUE 1000 MAXVALUE 99999 CYCLE;

COMMENT ON TABLE products IS 'Product catalog with identity column';
COMMENT ON TABLE employees IS 'Employee directory with generated columns';

INSERT INTO products (id, name, price, weight_kg) OVERRIDING SYSTEM VALUE VALUES (1, 'Laptop', 999.99, 2.100);
INSERT INTO products (id, name, price, weight_kg) OVERRIDING SYSTEM VALUE VALUES (2, 'Mouse', 29.99, 0.085);
INSERT INTO products (id, name, price) OVERRIDING SYSTEM VALUE VALUES (3, 'Keyboard', 79.99);

INSERT INTO employees (first_name, last_name, hire_date, start_time, photo) VALUES
    ('Jane', 'Doe', '2023-06-15', '09:00:00', '\x48656c6c6f');
INSERT INTO employees (first_name, last_name, hire_date) VALUES ('John', 'Smith', '2024-01-10');

INSERT INTO reporting.monthly_stats VALUES ('2024-01-01', 150, 45000.00);
INSERT INTO reporting.monthly_stats VALUES ('2024-02-01', 175, 52500.00);

INSERT INTO tenant_users VALUES (1, 100, 'alice'), (1, 101, 'bob'), (2, 200, 'carol');
INSERT INTO tenant_sessions (tenant_id, user_id) VALUES (1, 100), (1, 101), (2, 200);

SELECT setval('invoice_seq', 1025);

-- ========== 函数、视图、触发器、域 ==========
CREATE FUNCTION format_currency(amount numeric) RETURNS text AS $$
    SELECT '$' || to_char(amount, 'FM999,999,990.00')
$$ LANGUAGE sql IMMUTABLE;

CREATE FUNCTION classify_order(total numeric) RETURNS text AS $$
BEGIN
    IF total >= 500 THEN RETURN 'large';
    ELSIF total >= 100 THEN RETURN 'medium';
    ELSE RETURN 'small';
    END IF;
END;
$$ LANGUAGE plpgsql IMMUTABLE;

CREATE FUNCTION generate_ref_code() RETURNS text AS $$
BEGIN
    RETURN 'REF-' || lpad(nextval('invoice_seq')::text, 6, '0');
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION order_summary(OUT total_orders bigint, OUT total_revenue numeric) AS $$
BEGIN
    SELECT count(*), coalesce(sum(total), 0) INTO total_orders, total_revenue FROM orders;
END;
$$ LANGUAGE plpgsql;

CREATE VIEW order_details AS
SELECT o.id, o.customer_id,
       format_currency(o.total) AS formatted_total,
       classify_order(o.total) AS size_category
FROM orders o;

CREATE TABLE invoices (
    id serial PRIMARY KEY,
    ref_code text NOT NULL DEFAULT generate_ref_code(),
    amount numeric(10,2) NOT NULL,
    created_at timestamptz DEFAULT now()
);

CREATE FUNCTION set_updated_at() RETURNS trigger AS $$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TABLE settings (
    key text PRIMARY KEY,
    value text NOT NULL,
    updated_at timestamptz DEFAULT now()
);
CREATE TRIGGER trg_settings_updated BEFORE UPDATE ON settings FOR EACH ROW EXECUTE FUNCTION set_updated_at();

CREATE TABLE audit_trail (id serial, table_name text, operation text, detail text, ts timestamptz DEFAULT now());
CREATE FUNCTION audit_changes() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO audit_trail (table_name, operation, detail) VALUES (TG_TABLE_NAME, 'INSERT', NEW.key);
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO audit_trail (table_name, operation, detail) VALUES (TG_TABLE_NAME, 'UPDATE', NEW.key);
        RETURN NEW;
    ELSIF TG_OP = 'DELETE' THEN
        INSERT INTO audit_trail (table_name, operation, detail) VALUES (TG_TABLE_NAME, 'DELETE', OLD.key);
        RETURN OLD;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_settings_audit AFTER INSERT OR UPDATE OR DELETE ON settings FOR EACH ROW EXECUTE FUNCTION audit_changes();

CREATE DOMAIN email_address AS text CHECK (VALUE LIKE '%@%.%');
CREATE DOMAIN positive_int AS integer CHECK (VALUE > 0);
CREATE DOMAIN currency AS numeric(12,2) DEFAULT 0.00;

CREATE TABLE contacts (
    id serial PRIMARY KEY,
    name text NOT NULL,
    email email_address NOT NULL,
    age positive_int,
    balance currency
);

INSERT INTO invoices (amount) VALUES (500.00);
INSERT INTO invoices (amount) VALUES (1250.00);

INSERT INTO settings (key, value) VALUES ('site_name', 'Memgres Demo');
INSERT INTO settings (key, value) VALUES ('max_retries', '3');

INSERT INTO contacts (name, email, age, balance) VALUES ('Dave', 'dave@example.com', 30, 1500.00);
INSERT INTO contacts (name, email, age) VALUES ('Eve', 'eve@example.com', 25);

COMMIT;

\echo 'SETUP OK: 参考 schema 与数据已建立'
