# 把跳过的 70 条测试转成可执行 SQL

## 能转什么

70 条跳过测试分两类：

| 类别 | 条数 | 能否用 SQL 表达 |
|---|---|---|
| pgdump 集成测试 | 69 | DDL/DML 与断言可转成 SQL；`pg_dump` 导出动作本身是命令行工具，仍需 `pg_dump` 二进制 |
| 真实 PostgreSQL 客户端对比 | 1 | Java 客户端行为对比，不是 SQL 用例，不在本脚本覆盖范围 |

本目录把 69 条的**数据构造 + 全部一致性断言**转成了 4 个文件。这些 SQL 有两条执行路径，共用同一份文件：

1. **JUnit 回放**：`mvn test -Dtest=PgDumpSqlReplayTest`，用内嵌 Memgres 实例直接执行三份 SQL，无需 `pg_dump` / `psql`，原来被跳过的构造与断言现在会自动跑。
2. **psql 跨库 diff**：`run_roundtrip.sh`，在源库/目标库各跑一次并 diff，验证 `pg_dump` 往返完整性。

## 文件

- `01_setup_reference.sql` —— 源库造数据。复刻 `PgDumpFromMemgresTest.populateReferenceSchema()`：枚举、13 张表、3 个 schema 级对象、函数、视图、触发器、域类型及全部样本数据。
- `02_fingerprint.sql` —— 39 组结构/数据指纹查询，对应 `PgDumpFullRoundTripTest` 里所有 `assertSameResult` / `assertSameColumn` / `assertSameRows` 断言（表清单、列类型、非空、默认值、约束、索引、视图、枚举标签、序列参数、注释、JSONB、数组、NULL 模式、bytea、函数结果等）。
- `03_behavior_check.sql` —— 19 项行为断言，对应原测试里的命令式检查（外键/唯一/域约束拒绝、级联删除、自增、IDENTITY、生成列、复合外键、函数调用、列默认值函数、两个触发器、REPLICA IDENTITY、CLUSTER ON、session_replication_role、GUC）。每项输出 `PASS` / `FAIL` / `SKIP`。
- `run_roundtrip.sh` —— 一键驱动：源库 setup → pg_dump 导出 → 目标库清空还原 → 两边采集指纹与行为断言 → diff → 输出 PASS/FAIL。

## 方式一：JUnit 回放（无需外部工具）

```bash
cd /Users/dahua/Documents/code-project/tflhigh
mvn -pl cache/postgres-cache -Dtest=PgDumpSqlReplayTest test
```

`PgDumpSqlReplayTest`（`src/test/java/.../pgdump/`）用内嵌 Memgres 实例回放三份 SQL：
- setup 脚本建出参考 schema 与数据（断言 7 张关键表行数）；
- 指纹脚本 39 组查询全部可执行；
- 行为脚本 19 项断言无 FAIL。

测试与脚本共用 SQL 文件，断言和脚本不会漂移。此前这 69 条因缺 `pg_dump` 18 被 `@EnabledIf` 跳过，现在不再依赖外部二进制。

### Memgres vs pg18 差异对比

```bash
mvn -pl cache/postgres-cache -Dtest=PgMemgresParityTest test
```

`PgMemgresParityTest` 用同一份 SQL 在内嵌 Memgres 与 pg18（默认 `127.0.0.1:5433` / postgres / 123456，可用 `-Dparity.pg.url=` 等系统属性覆盖）上各建一份参考库，逐组对比 39 组指纹与 19 项行为断言。

对比结论：**39/39 组指纹、19/19 项行为语义一致**。曾发现一处真实兼容问题并已修复：`RuleDeparser.formatType` 对带 schema 的 enum 类型整体加引号，输出 `'cancelled'::"public.order_status"` —— 该写法在 pg18 上建索引会报 `type "public.order_status" does not exist`。修复为按 `.` 分段加引号，输出 `'cancelled'::public.order_status`，已在 pg18 上验证可执行。

剩余差异仅为 `pg_get_indexdef` 的展示格式（`12_indexes` / `13_advanced_indexes`）：Memgres 给简单二元比较加外层括号并保留 `public.` 限定，pg18 不加括号且在 `search_path` 含 public 时省略限定。两者语法与语义均等价，测试对这两组做规范化后比较，任何真实差异仍会失败。

## 方式二：psql 跨库 diff

前置条件：`psql` 与 `pg_dump` 在 PATH（原测试要求 pg_dump >= 18），两个可写的 PostgreSQL 库。

```bash
cd /Users/dahua/Documents/code-project/tflhigh/cache/postgres-cache/scripts/pgdump-sql
chmod +x run_roundtrip.sh

./run_roundtrip.sh \
  "host=localhost port=5432 user=memgres dbname=memgres_src" \
  "host=localhost port=5432 user=memgres dbname=memgres_tgt"
```

如果连接串不含密码，先导出 `PGPASSWORD`。`pg_dump` 不在 PATH 时传绝对路径作为第三个参数：

```bash
./run_roundtrip.sh "$SRC" "$TGT" /usr/lib/postgresql/18/bin/pg_dump
```

源库已经造好数据时跳过 setup：

```bash
SKIP_SETUP=1 ./run_roundtrip.sh "$SRC" "$TGT"
```

## 输出判定

脚本在 `scripts/pgdump-sql-out/` 下生成：

- `src_fingerprint.txt` / `tgt_fingerprint.txt` —— 两边指纹，`fingerprint.diff` 为空即结构数据一致。
- `src_behavior.txt` / `tgt_behavior.txt` —— 两边行为断言，`behavior.diff` 为空即行为一致。
- `dump.sql` —— 导出的 plain 格式 SQL，可直接人工检查。
- `dump.err`、`tgt_restore.log` 等日志。

任一 diff 非空或出现 `|FAIL|`，脚本以退出码 1 结束。`SKIP` 只出现在 `session_replication_role` 检查上——该检查需要 superuser，普通用户会跳过，不影响结论。

## 只想跑 SQL、不做往返

在单个库上验证构造与行为：

```bash
psql "$URL" -X -v ON_ERROR_STOP=1 -f 01_setup_reference.sql
psql "$URL" -X -A -t -F '|' -v ON_ERROR_STOP=1 -f 03_behavior_check.sql
```

`02_fingerprint.sql` 单跑没有比对意义，设计上就是给两个库各跑一次再 diff。

## 注意事项

- 两个连接的 `TimeZone`、`LC_ALL`、`client_encoding` 必须一致，否则 timestamptz / 数字格式会产生假差异。脚本里的 fingerprint 已固定 `TimeZone=UTC`、`LC_NUMERIC=C`。
- `03_behavior_check.sql` 会写入测试数据且不回滚（外键/唯一/域约束检查用异常捕获模拟失败），`run_roundtrip.sh` 只在可丢弃的两个测试库上使用。
- 目标库由脚本执行 `DROP SCHEMA public CASCADE; DROP SCHEMA reporting CASCADE;`，必须用该库的 owner 连接。
- 原测试第 48 项（域 CHECK）只验证源库，第 42/45/46/53 项只验证目标库；转成 SQL 后两边都跑，覆盖只增不减。
