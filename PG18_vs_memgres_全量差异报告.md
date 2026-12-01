# PG18 vs memgres 全量功能差异报告

生成时间：2026-12-01 14:5x GMT+8  
基准库：Docker `pg18-oracle`（`postgres:18`，PostgreSQL 18.7，端口 5433，`postgres/123456`，测试库 `memgrestest`）  
被测库：工作区源码 `/Users/dahua/Documents/code-project/memgres`，启动类 `com.memgres.Main`（默认端口 5555，本轮对比使用 `port(0)` 内嵌实例）  
判定范围：只统计 [memgres.com](https://memgres.com) 官网明确宣称支持的功能；官网列明的不支持项、环境差异、测试夹具污染、标注为 `expected-divergence` 或非确定性排序的条目单独归类，不计入真实功能缺口。

## 1. 官网支持范围（纳入判定的能力）

- **查询**：JOIN、CTE（含递归）、窗口函数、GROUPING SETS / ROLLUP / CUBE、DISTINCT ON、LATERAL、子查询、集合运算
- **DML**：INSERT / ON CONFLICT / RETURNING、UPDATE FROM、DELETE USING、MERGE、COPY、TRUNCATE
- **DDL**：表、视图、物化视图、索引、序列、schema、domain、约束、分区（RANGE / LIST / HASH）
- **类型**：40+ 类型，含数值/文本/日期时间/UUID/JSON(JSONB)/数组/枚举/复合/range/几何/网络/XML/tsvector
- **函数**：200+ 内置函数，含字符串、数学、日期时间、JSON、数组、全文检索、几何、网络、range、XML、聚合
- **PL/pgSQL**：存储过程/函数、DO、控制流、异常、游标、RAISE、GET DIAGNOSTICS、IN/OUT 参数
- **事务与锁**：BEGIN/COMMIT/ROLLBACK、savepoint、3 个隔离级别、FOR UPDATE/SHARE、SKIP LOCKED、死锁检测
- **安全**：角色、GRANT/REVOKE、ALTER DEFAULT PRIVILEGES、RLS
- **系统目录**：80+ `pg_catalog` 表、13+ `information_schema` 视图
- **多数据库**：CREATE/DROP/ALTER DATABASE、WITH (FORCE)、RENAME TO、隔离
- **LISTEN/NOTIFY**、**pg_dump/pg_restore**、**EXPLAIN（ANALYZE/VERBOSE/TEXT/JSON/YAML/XML）**

官网明确排除、本轮不计入缺口：持久化、GiST/GIN/BRIN/SP-GiST/hash 索引、C 扩展（PostGIS 等）、WAL/复制、FDW/外部表、tablespace、SSL/TLS、真实统计（pg_stat_* 为 stub）、并行查询、并行 pg_dump、ICU/自定义 collation、跨库查询、DDL 事件触发器。

## 2. 执行方式

```bash
cd /Users/dahua/Documents/code-project/memgres

# 1) 启动独立 memgres 服务（Main 是启动类，默认 5555）
mvn -q -f pom.xml -pl memgres-core -DskipTests package
java -cp "memgres-core/target/classes:$(cat /tmp/memgres-cp.txt)" com.memgres.Main 5555

# 2) 编译对比驱动（LiveDiffDriver 用 JDBC 同时跑两端并结构化 diff）
mvn -q -f pom.xml -pl memgres-core -DskipTests test-compile

# 3) 单套件对比；PG 端口默认 5433，可用 -Dpg.port=5432 覆盖
mvn -q -f pom.xml -pl memgres-core \
  -Dexec.mainClass=com.memgres.sqlverify.LiveDiffDriver \
  -Dexec.args="feature-comparison" \
  -Dexec.classpathScope=test exec:java

# 4) replay 门禁（离线语料，不需要 PG）
mvn -f pom.xml -pl memgres-core -Dtest=ReplayGateTest test
```

`LiveDiffDriver` 每次会：在 PG 上建/清 `memgrestest`，用同一组 SQL 文件分别在 PG 18.7 和新建的内存 memgres 实例上执行，把每条语句的成功/失败、SQLSTATE、列名、行数据、更新计数写入 `live-pg.txt` / `live-memgres.txt`，差异写入各套件目录下的 `live-diff.txt`。

## 3. 覆盖矩阵

| 套件 | SQL 文件 | 对比语句 | 原始差异 | 官网支持范围内差异 |
|---|---:|---:|---:|---:|
| feature-comparison | 582 | 40,972 | 79 | 16 |
| function-validations | 11 | 514 | 2 | 2 |
| pg18-sql-3 | 29 | 354 | 0 | 0 |
| pg18-sql-4 | 67 | 895 | 0 | 0 |
| pg18-sql-5 | 69 | 666 | 3 | 0 |
| pg18-sql-6 | 10 | 46 | 0 | 0 |
| pgdump-fixtures | 1 | 26 | 0 | 0 |
| real-app-migration | 1 | 55 | 0 | 0 |
| sql-verify | 17 | 1,055 | 4 | 2 |
| sql-verify-pg18 | 13 | 502 | 1 | 0 |
| sql-verify-pg18-v2 | 46 | 2,076 | 14 | 3 |
| **合计** | **846** | **47,161** | **103** | **23** |

## 4. 差异分类

| 类别 | 条数 | 是否官网支持范围 | 处置 |
|---|---:|---|---|
| A. 真实功能差异 | 7 | 是 | 待修复/已知精度差异 |
| B. EXPLAIN 计划与成本低保真 | 16 | 是（EXPLAIN 能力支持，计划数值非承诺） | 预期差异，记录 |
| C. 环境 / 测试夹具差异 | 25 | 否 | 不计入口径 |
| D. 官网明确不支持 / 已知限制 / PG bug | 51 | 否 | 不计入口径 |
| E. 标注 expected-divergence / 无稳定排序 | 4 | 否 | 不计入口径 |

## 5. A 类：真实功能差异（7 条）

| # | 位置 | SQL / 场景 | PG 18.7 | memgres | 影响 |
|---|---|---|---|---|---|
| 1 | `feature-comparison/a-document-and-a-query-are-made-of-the-same-lexemes.sql` stmt 20 | `setweight` 权重为 NUL | `22023 unrecognized weight: "\000"` | `XX000 unrecognized weight: 0` | 全文检索错误 SQLSTATE/文案；PG 18.0 曾返回 XX000，18.7 已改为 22023 |
| 2 | 同上 stmt 21 | `setweight('a:1'::tsvector,'X')` | `22023 unrecognized weight: "X"` | `XX000 unrecognized weight: 88` | 同上；replay 语料记录的是 PG 18.0 行为，因此不能 unilateral 改码，否则 replay 门禁会报回归 |
| 3 | `feature-comparison/numeric-specials-and-math-domains.sql` stmt 156 | `cbrt(27)` / `||/ 27` | `3.0000000000000004` | `3` | 数学函数末位精度；glibc `cbrt` 的 1 ulp 偏差 |
| 4 | `sql-verify/03_type_coercion.sql` stmt 54 | `SELECT ||/ 27` | `3.0000000000000004` | `3` | 同上 |
| 5 | `sql-verify/07_functions_expressions.sql` stmt 63 | `SELECT CBRT(27)` | `3.0000000000000004` | `3` | 同上 |
| 6 | `function-validations/pg_forward_ref_extended_coverage.sql` stmt 62 | PL/pgSQL 函数先绑定永久表、后建同名临时表 | `permanent` | `temporary` | PG 函数体计划缓存未随临时表创建失效；memgres 每次调用重解析，按 pg_temp 隐式最前读到临时表 |
| 7 | `function-validations/pg_forward_ref_non_table_objects.sql` stmt 41 | 同上（另一种对象路径） | `permanent` | `temp` | 同上 |

其中 1–2 属于 PG 小版本间行为漂移，测试文件已标注 `expected-divergence`；3–5 是同一个 `cbrt` 实现差异的三处表现；6–7 是 PG 计划缓存时序产物——memgres 的行为符合 PG 文档（未显式命名 pg_temp 时临时表遮蔽永久表），测试文件注释也期望 `temporary`/`temp` 并在第 260–261 行声明允许引擎因计划缓存与解析时机不同而有分歧，因此不建议为对齐 PG 的缓存怪癖而给 memgres 引入函数体计划缓存。

## 6. B 类：EXPLAIN 计划与成本低保真（16 条）

| 位置 | 条数 | 表现 |
|---|---:|---|
| `feature-comparison/parenthesized-subqueries.sql` stmt 180–182 | 3 | `Seq Scan ... rows=1200 width=4` vs `rows=1 width=4` |
| `feature-comparison/prepared-statements.sql` stmt 120 | 1 | plan 输出 2 行 vs 1 行 |
| `feature-comparison/round14-explain-planner.sql` stmt 7/9/11/12/13/14/15/16/17 | 9 | ANALYZE/BUFFERS/WAL/MEMORY/SERIALIZE/GENERIC_PLAN、JSON/YAML/XML 计划的 cost、rows、行数差异；`GENERIC_PLAN` memgres 接受而 PG 报错 |
| `sql-verify-pg18-v2/19_admin_session_sql.sql` stmt 21–23 | 3 | EXPLAIN 行数与计划节点差异 |

官网只承诺“EXPLAIN 支持 ANALYZE / VERBOSE / 格式输出”，未承诺与真实 planner 的 cost 数值一致。memgres 无真实统计信息（官网列明 pg_stat_* 是 stub），因此这类差异属于预期低保真，但 `GENERIC_PLAN` 错误行为可单独改进。

## 7. C/D/E 类：不纳入官网支持口径的 80 条

- **C 环境/夹具（25）**：版本字符串 18.7 vs 18.0（2）；PG 容器缺 `US/Eastern` tzdata（2）；时区缩写行集（1）；`pg_has_role('memgres',...)` 因 PG 无该角色（2）；`inet_server_addr/client_addr` 容器网络地址（2）；`pg_locks` virtualxid 行（1）；`pg_export_snapshot()` ID（1）；`information_schema.enabled_roles` 计数（2）；oracle 未安装 `pg_trgm`，而 memgres 内置支持所以“PG 报错/memgres 成功”（2）；递归 CTE 与子查询的 `ORDER BY` 并列键顺序不定（4）；`sql-verify-pg18-v2` 在 `DROP SCHEMA compat` 后未重置 `search_path`，重复运行会在 PG 的 `pg_catalog` 留下 `f_over` 等对象，导致 42501/42723/42P01 混杂（8）。
- **D 官网排除/已知限制/PG bug（51）**：`en_US.utf8` collation（6，官网仅基础 collation）；memgres 专有“列+表达式混合 UNIQUE”扩展（7，非标准 PG，文件头已声明排除）；FULL JOIN 在子查询/CTE/视图中的 PG planner 拒绝规则（14，文件标注 expected-divergence）；`plpgsql-advanced` FOREACH SLICE 的 PG 18 解析器 bug（2）；文件系统函数（5）；`pg_stat_statements` 需 `shared_preload_libraries`（5）；复制（1）；`pg_stat_*` catalog（5）；xid/snapshot 非确定性数值（5）；`ltree` 类型（1，不在官网内置扩展清单）。
- **E 预期/非确定性（4）**：`ts_rewrite` lexeme 顺序（1）、jsonpath `@?` 的 id（1）、子查询并列键排序（2）。这些在 SQL 注释中已标记 `expected-divergence`。

## 8. 修复与验证（2026-12-01 收尾轮）

### 8.1 修复 `COUNT(*)` + 惰性 series 的超时与性能冲突

- 原始回归：`FromFunctionResolver` / `SeriesRows` 改为惰性生成后，`count(*)` 只取 `group.size()`，跳过取消轮询，1.5ms 的 `statement_timeout` 不触发（`replay/inv2/205.sql`，PG 18.7 返回 57014）。上一轮用 `group.get(i)` 全遍历修复，但每次 `get` 都调用 `SeriesRows.valueAt()` 物化行，导致 `GeneratedSeriesTest.countingASeriesDoesNotProduceIt` 的 2000 万行 count 耗时超过 2s 而失败。
- 最终修法：`memgres-core/src/main/java/com/memgres/engine/SelectAggregateEvaluator.java` 的 `count(*)` 分支改为**稀疏轮询**——对函数结果表只按行号循环调用 `StatementCancel.check()`（每 1024 行一次），不再调用 `group.get(i)`，因此不产生任何行值。既保留了取消信号的可观测性，又让 count 保持 O(1) 的算术语义。
- 定向验证：
  - `replay/inv2/205.sql`：`scripts=1 agree=21 allowed=0 open=0`，count + 1.5ms 超时仍报 57014，与 PG 记录一致。
  - `TimeoutCancellationTest` + `TimeoutCancellationV2Test` + `StatementTimeoutTest` 共 45 条，0 失败 0 错误。
  - `GeneratedSeriesTest` 11 条、2000 万行 count < 2s，0 失败。

### 8.2 修复安全修复提交遗漏的两个空密码连接

- `memgres-core/src/test/java/com/memgres/privilege/PrivilegeEnforcementTest.java` 与 `.../rls/RlsEnforcementTest.java`：以非默认角色（`m9grantor`、`rsoe_user`）连接时密码传空串，与现行 wire 认证（口令等于用户名或 `memgres`）冲突，报 `28P01`。改为用户名作口令，与同批已修复的其他测试一致。

### 8.3 全量测试结果

| 模块 | 测试数 | 失败 | 错误 | 跳过 | 结果 |
|---|---:|---:|---:|---:|---|
| memgres-core | 20,540 | 0 | 0 | 70 | BUILD SUCCESS（13:59 min） |
| memgres-junit5 | 39 | 0 | 0 | 0 | BUILD SUCCESS |
| **合计** | **20,579** | **0** | **0** | **70** | 全绿 |

- 其中包含 `ReplayGateTest` 全量门禁：`Tests run: 1, Failures: 0, Errors: 0`，耗时 759.9 s；台账见 `memgres-core/target/replay-ledger.md`。
- 逐类报告：`memgres-core/target/surefire-reports/`（`mvn test` 生成，全量 20,540 条 0 失败 0 错误 70 跳过）。

其余工作区已有的未提交改动（数学函数精度、DDL 名称解析、PL/pgSQL 复合参数、wire framing、多组测试资源修正等）本轮均参与编译与对比，未回滚。

## 9. 结论

- 846 个 SQL 文件、47,161 条语句完成双端对比，原始差异 103 条。
- 按官网支持范围过滤后，真正需要关注的功能差异为 **7 条**：`setweight` 错误报告 2 条（PG 小版本漂移）、`cbrt(27)` 精度 3 条、PL/pgSQL 临时表遮蔽 2 条（PG 计划缓存时序产物，memgres 行为更贴合 PG 文档语义，不建议改）。
- EXPLAIN 计划/cost 低保真 16 条属于官网能力已实现但不承诺数值一致的范围，单独列出。
- 其余 80 条均为官网明确不支持、环境变量、测试夹具污染、PG bug 或已标注的预期分歧，不构成 memgres 对官网承诺功能的违背。
- 修复了 `statement_timeout` + 惰性 series 的超时/性能冲突及两个遗漏的空密码测试；两个模块 20,579 条测试全绿，全量 `ReplayGateTest` 门禁通过（详见第 8 节）。

## 10. 产物与复现

一次性运行产物（双端对比日志、各套件 `live-pg.txt` / `live-memgres.txt` / `live-diff.txt`、全量测试日志）已在收尾时清理，不入库。需要时用第 2 节命令重新生成，`mvn clean` 会重建 `target/` 下的报告：

- replay 运行台账：`memgres-core/target/replay-ledger.md`（`mvn test` 生成）
- 逐类测试报告：`memgres-core/target/surefire-reports/`、`memgres-junit5/target/surefire-reports/`
- 本报告：`PG18_vs_memgres_全量差异报告.md`（唯一保留的对比结论文件）
