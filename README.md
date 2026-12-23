# Memgres

In-memory PostgreSQL-compatible database for Java testing. No Docker, no external processes — just add the dependency and write tests against real PostgreSQL SQL.

Memgres implements the PostgreSQL wire protocol (v3) and speaks directly to standard PostgreSQL JDBC drivers. Your tests run the same SQL that runs in production.

**Website:** [memgres.com](https://memgres.com)

## Quick Start

### Maven

```xml
<dependency>
    <groupId>com.memgres</groupId>
    <artifactId>memgres-junit5</artifactId>
    <version>0.2.4</version>
    <scope>test</scope>
</dependency>
```

### Gradle

```groovy
testImplementation 'com.memgres:memgres-junit5:0.2.4'
testImplementation 'org.postgresql:postgresql:42.7.5'
```

### JUnit 5

```java
@MemgresTest
class MyTest {

    @Test
    void insertAndQuery(Connection conn) throws SQLException {
        conn.createStatement().execute(
            "CREATE TABLE users (id SERIAL PRIMARY KEY, name TEXT NOT NULL)");
        conn.createStatement().execute(
            "INSERT INTO users (name) VALUES ('Alice'), ('Bob')");

        ResultSet rs = conn.createStatement().executeQuery(
            "SELECT name FROM users ORDER BY id");
        rs.next();
        assertEquals("Alice", rs.getString(1));
    }
}
```

That's it. `@MemgresTest` starts an in-memory database, injects a `Connection`, and tears it down after the test class.

## Features

### SQL Compatibility

Memgres targets PostgreSQL 18 compatibility with 13,000+ passing tests. Supported features include:

- **Queries**: SELECT, JOIN (all types), subqueries, CTEs (recursive), window functions, GROUPING SETS / ROLLUP / CUBE, DISTINCT ON, LATERAL, set operations (UNION / INTERSECT / EXCEPT)
- **DML**: INSERT (ON CONFLICT / RETURNING), UPDATE (FROM), DELETE (USING), MERGE, COPY (text / CSV / binary, FROM STDIN, SELECT ... TO), TRUNCATE
- **DDL**: tables, views, materialized views, indexes, sequences, schemas, domains, constraints (PK, FK, UNIQUE, CHECK, exclusion), partitioning (RANGE / LIST / HASH)
- **Types**: 40+ data types — integer, bigint, numeric, text, boolean, date, timestamp(tz), interval, UUID, JSON/JSONB, arrays, enums, composite types, range types, bytea, bit strings, geometric types, network types (inet/cidr/macaddr), money, XML, tsvector/tsquery
- **Functions**: 200+ built-in functions across string, math, date/time, JSON/JSONB, array, full-text search, geometric, network, range, XML, and more
- **PL/pgSQL**: stored procedures and functions, DO blocks, variable scoping, control flow (IF/ELSIF/ELSE, WHILE, FOR, LOOP), exception handling with SQLSTATE, RAISE NOTICE/WARNING/ERROR, cursors, RETURN QUERY, PERFORM, EXECUTE, GET DIAGNOSTICS, IN/OUT/INOUT parameters
- **Transactions**: BEGIN / COMMIT / ROLLBACK, savepoints, isolation levels (READ COMMITTED, REPEATABLE READ, SERIALIZABLE)
- **Locking**: SELECT FOR UPDATE / SHARE, SKIP LOCKED, NOWAIT, table-level LOCK, advisory locks (session and transaction scoped), deadlock detection
- **Security**: roles (CREATE / ALTER / DROP ROLE), GRANT / REVOKE, ALTER DEFAULT PRIVILEGES, row-level security policies
- **EXPLAIN**: supports ANALYZE, VERBOSE, and output formats (TEXT, JSON, YAML, XML)
- **LISTEN / NOTIFY**: channel-based notifications with transaction semantics (deferred until COMMIT, discarded on ROLLBACK)
- **Multiple databases**: CREATE / DROP / ALTER DATABASE, database isolation, DROP DATABASE WITH (FORCE), ALTER DATABASE RENAME TO, pg_database catalog, configurable default database name and auto-create behavior
- **Other**: triggers (BEFORE / AFTER / INSTEAD OF, transition tables), rules, prepared statements, cursors, full-text search (to_tsvector, to_tsquery, ts_rank, websearch_to_tsquery, @@)

### Protocol

Memgres implements the PostgreSQL wire protocol v3, including the extended query protocol (Parse / Bind / Describe / Execute / Sync) and the COPY sub-protocol. This means it works with:

- Standard PostgreSQL JDBC drivers (`org.postgresql:postgresql`)
- Any client that speaks the PostgreSQL protocol (psql, psycopg2, node-postgres, etc.)
- Connection pools (HikariCP, etc.)
- ORMs and query builders (jOOQ, MyBatis, Hibernate, etc.)
- **pg_dump / pg_restore** (see below)

### System Catalogs

Memgres implements 80+ `pg_catalog` tables and 13+ `information_schema` views, including `pg_class`, `pg_attribute`, `pg_type`, `pg_index`, `pg_constraint`, `pg_proc`, `pg_namespace`, `pg_roles`, `information_schema.tables`, `information_schema.columns`, and more. This provides compatibility with ORMs, migration tools (Flyway, Liquibase), and database introspection tools that query system catalogs.

### Test Isolation

```java
// Per-class (default) — one database per test class, tests share state
@MemgresTest(isolation = IsolationMode.PER_CLASS)

// Per-method — fresh database per test method
@MemgresTest(isolation = IsolationMode.PER_METHOD)
```

### Migrations and Init Scripts

```java
@MemgresTest(
    migrationDirs = "db/migrations",       // sorted .sql files from classpath
    initScripts = "seed.sql",              // runs after migrations
    snapshotAfterInit = true               // restore before each test
)
class MyTest { ... }
```

With `snapshotAfterInit = true`, Memgres captures the database state after initialization and restores it before each test method. Schema is preserved; only row data and sequence values are rolled back — making it fast.

### Builder API

For more control, use `MemgresExtension` directly:

```java
class MyTest {

    @RegisterExtension
    static MemgresExtension db = MemgresExtension.builder()
        .migrationDir("db/migrations")
        .initScript("seed.sql")
        .isolation(IsolationMode.PER_CLASS)
        .snapshotAfterInit(true)
        .restoreBeforeEach(true)
        .build();

    @Test
    void test(Connection conn) { ... }
}
```

### Parameter Injection

`@MemgresTest` and `MemgresExtension` support injecting:

- `java.sql.Connection` — fresh connection per test method (auto-closed)
- `javax.sql.DataSource` — for connection pooling or framework integration
- `com.memgres.core.Memgres` — the underlying database instance

### pg_dump & pg_restore

Memgres is compatible with the real `pg_dump` and `pg_restore` binaries. You can dump from Memgres and restore into Memgres (or a real PostgreSQL instance, and vice versa). Supported formats:

- **Custom format** (`-Fc`) — including compressed (`-Fc -Z9`)
- **Directory format** (`-Fd`)
- **Plain SQL** (`-Fp`)
- **Tar format** (`-Ft`)

Round-trip data integrity is verified across schemas, tables, enums, foreign keys, views, and row data.

> **Note:** Parallel dump/restore (`-j`) is not yet supported — it requires `pg_export_snapshot()`, which Memgres does not currently implement.

### Spring Boot Integration

Use `@DynamicPropertySource` to point Spring Boot at Memgres:

```java
@SpringBootTest
class MyIntegrationTest {

    @RegisterExtension
    static MemgresExtension db = MemgresExtension.builder()
        .snapshotAfterInit(true)
        .restoreBeforeEach(true)
        .build();

    @DynamicPropertySource
    static void configureDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "memgres");
        registry.add("spring.datasource.password", () -> "memgres");
    }

    @Test
    void test(@Autowired JdbcTemplate jdbc) {
        // Spring manages the DataSource, Flyway runs migrations, tests get a clean DB each time
    }
}
```

### Quarkus Integration

Use a `QuarkusTestResourceLifecycleManager` to wire Memgres into Quarkus integration tests:

```java
public class MemgresResource implements QuarkusTestResourceLifecycleManager {

    static MemgresExtension db = MemgresExtension.builder()
        .isolation(IsolationMode.GLOBAL)
        .build();

    @Override
    public Map<String, String> start() {
        db.startGlobal();
        return Map.of(
            "quarkus.datasource.jdbc.url", db.getJdbcUrl(),
            "quarkus.datasource.username", "memgres",
            "quarkus.datasource.password", "memgres",
            "quarkus.datasource.devservices.enabled", "false"
        );
    }

    @Override
    public void stop() {}
}
```

```java
@QuarkusTest
@WithTestResource(MemgresResource.class)  // or @QuarkusTestResource on Quarkus < 3.13
class MyIT {
    // Quarkus runs Flyway/Liquibase migrations on startup against Memgres
}
```

> **Note:** `devservices.enabled=false` prevents Quarkus Dev Services from starting a Testcontainers PostgreSQL alongside Memgres. See the [memgres-junit5 README](memgres-junit5/README.md) for snapshot/restore patterns.

### Standalone Usage

Memgres can also be used without JUnit, for local development or prototyping:

```java
try (Memgres db = Memgres.builder().port(5432).build().start()) {
    System.out.println("JDBC URL: " + db.getJdbcUrl());
    // Connect with any PostgreSQL client
    Thread.currentThread().join(); // keep running
}
```

## Modules

| Module | Description |
|--------|-------------|
| `memgres-core` | SQL engine, PgWire server, type system |
| `memgres-junit5` | JUnit 5 extension (`@MemgresTest`, parameter injection, isolation modes) |

## Connection Details

| Property | Value |
|----------|-------|
| JDBC URL | `jdbc:postgresql://localhost:{port}/memgres` (default; configurable via `defaultDatabaseName`) |
| Username | `memgres` |
| Password | `memgres` |
| Driver | `org.postgresql.Driver` (standard PostgreSQL JDBC) |

The port is randomly assigned by default (pass `port(0)` or omit). Use `db.getPort()` or `db.getJdbcUrl()` to retrieve it.

## Configuration

```java
Memgres db = Memgres.builder()
    .port(0)                      // 0 = random available port (default)
    .maxConnections(100)          // max concurrent connections (default: 100, 0 = unlimited)
    .bindAddress("localhost")     // listen address (default: localhost)
    .logAllStatements(false)      // log SQL at INFO level (default: false)
    .defaultDatabaseName("mydb")  // name of the default database (default: "memgres")
    .autoCreateDatabases(true)    // create databases on connect if they don't exist (default: true)
    .build()
    .start();
```

### Multiple Databases

Memgres supports multiple databases within a single server instance, just like PostgreSQL. Each database is fully isolated with its own tables, schemas, sequences, functions, views, and enums.

```java
try (Memgres db = Memgres.builder().port(0).build().start()) {
    try (Connection conn = DriverManager.getConnection(db.getJdbcUrl())) {
        conn.createStatement().execute("CREATE DATABASE analytics");
        conn.createStatement().execute("CREATE DATABASE reporting");
    }

    // Connect to a specific database
    try (Connection conn = DriverManager.getConnection(
            "jdbc:postgresql://localhost:" + db.getPort() + "/analytics")) {
        conn.createStatement().execute("CREATE TABLE events (id SERIAL, name TEXT)");
    }
}
```

By default, databases are auto-created when a client connects to a name that doesn't exist yet. To disable this and match strict PostgreSQL behavior (where the database must be created first), set `autoCreateDatabases(false)`:

```java
Memgres db = Memgres.builder()
    .autoCreateDatabases(false)   // connecting to a non-existent database returns error 3D000
    .build()
    .start();
```

Supported database management commands:

| Command | Description |
|---------|-------------|
| `CREATE DATABASE name` | Create a new database |
| `DROP DATABASE name` | Drop a database (fails if other sessions are connected) |
| `DROP DATABASE IF EXISTS name` | Drop if exists, no error if missing |
| `DROP DATABASE name WITH (FORCE)` | Terminate all sessions and drop |
| `ALTER DATABASE name RENAME TO newname` | Rename a database |
| `ALTER DATABASE name SET ...` | Accepted (no-op) |
| `ALTER DATABASE name OWNER TO ...` | Accepted (no-op) |

## Disk Persistence (磁盘持久化)

默认纯内存。是否启用持久化由显式开关 `persistenceEnabled(true)` 决定，不根据路径是否配置来猜测：

```java
try (Memgres db = Memgres.builder()
        .port(0)
        .persistenceEnabled(true)      // 默认 false = 纯内存；必须显式打开
        .dataDir("/var/lib/memgres")   // persistenceEnabled=true 时必须非空
        .clearDataOnStart(false)       // 默认 false = 恢复已有数据；true = 启动时清空全部数据
        .walSync(true)                 // 默认 true：每次提交 fsync 后才返回
        .walCheckpointBytes(32 << 20)  // WAL 超过该字节数触发检查点，默认 32MB
        .build().start()) {
    // 启动时先回放 ckpt + WAL，恢复完成后才开始监听端口
}
```

开关与路径必须一致，启动时不匹配就直接报错，不会静默退化或忽略配置：`persistenceEnabled=true` 但 `dataDir` 为空/未配置时报错；`persistenceEnabled=false`（含默认）但配置了 `dataDir` 时同样报错。这样路径拼错、开关漏开或环境变量未注入都不会伪装成「已落盘」的内存库。

`clearDataOnStart(true)` 是显式的启动清空开关（默认 `false`）：在取得持久化目录独占锁之后、恢复之前，删除目录内除 `pgcache.lock` 外的所有文件与子目录（默认库检查点/WAL 以及 `databases/` 下所有非默认库），以空库启动，LSN 从 1 重新开始；锁文件保留，持有锁期间另一个实例无法打开同一目录，因此不会误删存活实例的数据。设为 `true` 但 `persistenceEnabled=false` 时启动直接报错。需要「重启即重置为干净空库」时打开它，其余场景保持默认以保留崩溃不丢数据的语义。

落盘内容与语义：

- 默认数据库使用目录根下的 `pgcache.wal`、`pgcache.ckpt`、`pgcache.ckpt.prev`、`pgcache.lock`；运行时 `CREATE DATABASE` / 启动包自动创建的其它数据库各自拥有 `databases/d<hex 编码库名>/` 子目录，`DROP DATABASE` 删除其目录，`ALTER DATABASE ... RENAME` 随库移动目录（有未解析 prepared 事务时改名被拒绝）。`databases/` 下的目录名按严格 UTF-8 解码，不认识的条目（非法十六进制、非法 UTF-8、普通文件）被忽略，不会凭空多出数据库。
- 同一目录同时只允许一个存活实例打开，进程被 `kill -9` 后锁由操作系统自动释放。
- 每条记录包含：DDL 原文（连同执行时的 `search_path`，用 `SET search_path` / `RESET` 包裹重放）、行级变更或整表镜像、物化视图的缓存行与 `populated` 标志、序列计数器、大对象、`PREPARE TRANSACTION` 记录。
- 行变更：纯 DML 事务只写受影响行的增删（单行 `UPDATE` 不再重写整表），包含 DDL 或非行 undo 的事务才写受影响表的整表镜像；`COPY FROM` 写整表镜像。行值沿用 `COPY` 文本格式，回读走 `TypeCoercion.coerceForStorage`。
- `COMMIT`、`COMMIT PREPARED`、自动提交语句在返回客户端之前完成 `write` + `fsync`，抓取与追加在同一把锁内且发生在事务改动对其他会话可见之前，因此 WAL 顺序等于提交顺序。
- `nextval` / `setval` / `RESTART` 一改变计数器就立即落盘（不等事务结束），所以事务还没结束进程就被 kill，已发出的序列值也不会在重启后重发；`nextval` 永不回滚。
- 崩溃恢复：WAL 帧与检查点的 CRC32 均覆盖「头部 + 载荷」，帧头或检查点头部（含 LSN）被翻转会按损坏处理，不会因错误 LSN 静默跳过后续帧或重复应用。当前检查点损坏时自动退回 `pgcache.ckpt.prev` + 保留的 WAL 帧（保留范围从上一代检查点的 LSN 之后开始）；两个检查点都不可用（损坏或缺失）且 WAL 不是从 LSN 1 开始时启动报错并释放目录锁，避免从空库重新占用旧帧的 LSN 空间。WAL 中段损坏（CRC/长度不符）会跳过损坏区域、向后扫描到下一个完整帧继续重放，只有损坏的提交丢失，其后的已提交事务保留；无后续完整帧的残尾丢弃。存在检查点但 `pgcache.wal` 文件丢失时启动报错，不静默退化为只剩检查点的旧状态。
- `PREPARE TRANSACTION` 在准备时即落盘（GID、属主、库名、DDL 与行变更增量）；其整表镜像只包含该事务实际改动的表、物化视图只包含该事务语句涉及的对象，避免 `COMMIT PREPARED` 时用旧快照覆盖 PREPARE 之后其它事务的提交。崩溃重启后 `pg_prepared_xacts` 仍能看到该事务，`COMMIT PREPARED` 应用其变更并留下解析记录，`ROLLBACK PREPARED` 只留解析记录。
- 检查点由离线 `Database` 重放磁盘上的 ckpt + WAL 生成，不读取在线实例，避免并发写撕裂；写临时文件 + fsync + 原子 rename，把上一代检查点保留为 `.prev`，再按上一代检查点的 LSN 裁掉更早的 WAL 帧，中途任何时刻崩溃都能恢复。
- DDL 历史压缩：检查点保存的 DDL 历史会剔除「对象已不存在且不再被任何保留语句引用」的语句（`CREATE`/`ALTER`/`COMMENT`/`DROP` 配对），创建/删除临时对象的噪声不会无限累积；仍然存在的对象其 DDL 仍以文本重放，没有二进制 schema 快照。
- 磁盘写失败：WAL 帧、检查点与 WAL 重写均循环写满缓冲区（`writeFully`），`FileChannel.write` 的短写或零进展IOException 会直接进入失败状态，绝不把半帧当成已确认提交；失败后数据库转为只读——读语句与 `ROLLBACK` 仍可用，写语句在解析后、执行前被拒（SQLSTATE `58030`）。失败前内存中已提交但未落盘的部分不回滚，重启后以磁盘上已确认的内容为准；`close()` 在失败状态下不再写检查点。
- `ROLLBACK TO SAVEPOINT` / PL/pgSQL 异常块里回滚掉的 DDL 不会进入重放列表；`DO`、存储过程、函数、触发器内执行的 DDL 按语句文本单独记录并重放。系统目录、临时表、在线会话、MVCC 行元数据不落盘（重启后统一重置）。

## Known Limitations

Memgres is designed for testing, not production. The following PostgreSQL features are **not supported**:

| Category | Details |
|----------|---------|
| **Persistence** | In-memory by default; optional WAL + checkpoint disk persistence via explicit `persistenceEnabled(true)` + `dataDir` (see Disk Persistence). |
| **Index types** | Only btree indexes. No GiST, GIN, BRIN, SP-GiST, or hash indexes. |
| **Extensions** | `CREATE EXTENSION` enables built-in support for **uuid-ossp**, **pgcrypto**, **pg_trgm**, **fuzzystrmatch**, and **unaccent**. C-based extensions (PostGIS, etc.) are not available. |
| **COPY PROGRAM** | `COPY TO/FROM PROGRAM` (external command execution) is not supported. Use `COPY TO/FROM` with files or stdin/stdout instead. |
| **Replication** | No WAL, streaming replication, or logical replication. |
| **Foreign data wrappers** | No FDW or foreign tables. |
| **Tablespaces** | Not supported (all storage is in-memory). |
| **SSL/TLS** | Connections are unencrypted (not needed for local testing). |
| **Statistics** | `pg_stat_*` tables exist as stubs for compatibility but do not collect real statistics. |
| **Parallel queries** | No parallel query execution. Parallel pg_dump/pg_restore (`-j`) not yet supported. |
| **Large objects** | `lo_*` functions are parsed but have minimal support. |
| **Collations** | Basic collation only. No ICU or custom collation support. |
| **Cross-database queries** | Multiple databases are supported, but cross-database queries are not (same as PostgreSQL). |
| **Event triggers** | DDL event triggers are not supported. |

## Comparison to Alternatives

| | Memgres | Testcontainers (PostgreSQL) | H2 (PG compat mode) | embedded-postgres |
|---|---|---|---|---|
| **Docker required** | No | Yes | No | No |
| **Native binary** | No | No | No | Yes (downloads PG) |
| **Startup time** | Milliseconds | Seconds | Milliseconds | Seconds |
| **Wire protocol** | Real PG v3 | Real PG | H2 protocol | Real PG |
| **pg_dump compatible** | Yes | Yes | No | Yes |
| **SQL fidelity** | PG 18 subset | Full PG | Partial PG syntax | Full PG |
| **System catalogs** | 80+ tables | Full PG | Limited | Full PG |
| **PL/pgSQL** | Yes | Yes | No | Yes |
| **CI-friendly** | Yes (no deps) | Needs Docker | Yes (no deps) | Needs network |

**Choose Memgres when** you want fast, zero-dependency PostgreSQL-compatible tests that don't require Docker or native binaries, with enough SQL fidelity for most application testing.

**Choose Testcontainers when** you need 100% PostgreSQL compatibility, including extensions (PostGIS, etc.), advanced index types, or features Memgres doesn't support.

## Requirements

- Java 8+
- PostgreSQL JDBC driver (`org.postgresql:postgresql`) on the test classpath

## Building from Source

```bash
git clone https://github.com/lhgravendeel/memgres.git
cd memgres
mvn clean verify
```

## License

[Apache License 2.0](LICENSE)
