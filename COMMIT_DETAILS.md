代码提交逐条说明（2026-11-23）

本提交对齐 PostgreSQL 18 官方回归套件与 https://memgres.com 声明能力。每一条给出：问题、根因、涉及类与方法、反例 SQL 的三种返回（真实 PG / 改动前源码 / 改动后源码）。

一、money 精度与比较

[1] money 整数除法用 BigDecimal 的 HALF_UP，与 PG 的 int64 分整数除法截断不一致。
根因：PgMoney 以 BigDecimal 美元保存，除法经 double 与 HALF_UP；PG 以 int64 分保存，整数除数走整数除法。
涉及：PgMoney.java（改为 long cents 存储，CENTS_PER_DOLLAR/CENTS_SCALE 常量）；BinaryOpEvaluator.java（moneyAdd/moneySubtract/moneyMultiply/moneyDivide 按操作数类型分派）；TypeCoercion.java、ExprEvaluator.java（numericOp 分派）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT '878.08'::money / 11::int   → $79.82 / $79.83 / $79.82
  SELECT '878.08'::money / 11::float8 → $79.83 / $79.83 / $79.83（浮点路径本就正确，保留）
  官方依据：postgresql-18.0/src/test/regress/expected/money.out 第 405、393 行。
  官方 money 测试 diff 159 → 0（PASS）。

[2] money 与未标注类型的字符串字面量比较返回 f。
根因：money 被转成 BigDecimal 后与字符串比较，未走 money 输入解析。
涉及：TypeCoercion.java（compare 增加 money ↔ CharSequence 分支，用 PgMoney.parse 解析字面量）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT '$123.00'::money <= '$123.00' → t / f / t

[3] cash_words、cashlarger、cashsmaller 缺失。
根因：函数未注册也未实现。
涉及：BuiltinFunctionNames.java、BuiltinFunctionSignatures.java（注册）；CatalogMetadataFunctions.java（cashWords/appendNumWord 移植 PG18 cash.c 算法，cashLarger/cashSmaller）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT cash_words(123.45::money) → One hundred twenty three dollars and forty five cents / 42883 function does not exist / 同上
  SELECT cashlarger('$1.00'::money,'$2.00'::money) → $2.00 / 42883 / $2.00
  SELECT cashsmaller('$1.00'::money,'$2.00'::money) → $1.00 / 42883 / $1.00

二、数值特殊值与崩溃

[4] Infinity/NaN 参与算术抛 XX000。
根因：ExprEvaluator.numericOp 对 Double 承载的 Infinity/NaN 直接 new BigDecimal("Infinity") 抛 NumberFormatException。
涉及：ExprEvaluator.java（numericOp 在 BigDecimal 分派前用 NumericLimits.isSpecial 拦截，转 doubleOp）；NumericLimits.java（isNaN/isSpecial 统一入口）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT 'Infinity'::float8 + 100.0 → Infinity / ERROR XX000 (Character I is neither a decimal digit...) / Infinity
  SELECT 'Infinity'::float8 - 'Infinity'::float8 → NaN / XX000 / NaN
  SELECT 'Infinity'::numeric - 5 → Infinity / XX000 / Infinity

[5] numeric NaN 在 gcd/lcm、generate_series 边界上行为错误。
根因：特殊值被当普通数值走整数转换或参与上下界比较。
涉及：FromFunctionResolver.java（numeric series 特殊值走 NumericLimits.rejectSeriesBound）；MathFunctions.java（gcd/lcm 复用 special()/specialNumericOrNull，不再重复判定）；NumericLimits.java（新增 isIntegral、rejectSeriesBound，统一 BigInteger 判定）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT gcd('NaN'::numeric, 5) → NaN（导航键返回 NaN）/ 5 / NaN
  SELECT lcm('Infinity'::numeric, 5) → NaN / 22003 bigint out of range / NaN

[6] 数组超大下标赋值 int 溢出后尝试扩容 21 亿元素导致 OOM。
根因：下标差值用 int 计算，未在扩容前检查 PG MaxArraySize。
涉及：SubscriptAssign.java（MAX_ARRAY_ELEMENTS=134217727L；writeElement/assignSlice 下标与偏移改 long 并前置校验）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  UPDATE t SET f1[2147483647] = 42 → 54000 array size exceeds the maximum allowed (134217727) / 53200 或 OOM / 54000 同文
  UPDATE t SET f1[-2147483648] = 42 → 54000 / 53200 或 OOM / 54000

三、文本搜索与 Unicode

[7] is_normalized(text,text) 函数形式缺失。
根因：只注册了谓词形式。
涉及：BuiltinFunctionNames.java、BuiltinFunctionSignatures.java；StringFunctions.java。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT is_normalized('résumé','NFC') → t / 42883 function is_normalized(unknown, unknown) does not exist / t
  官方 unicode 测试 diff 5 → 0（PASS）。

[8] tsvector 输出未双写反斜杠，权重语法解析不全。
根因：TsVector.toString 原样输出反斜杠；parseLiteral 不支持连续权重字母与 '*'。
涉及：TsVector.java（转义双写、权重解析扩展）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT $$'\\as' ab\c ab\\c AB\\\c ab\\\\c$$::tsvector
    → 'AB\\c' '\\as' 'ab\\\\c' 'ab\\c' 'abc'（官方 expected/tstypes.out 第 67 行）
    / 'AB\c' '\as' 'ab\\c' 'ab\c' 'abc'
    / 与 PG 逐字节一致

[9] tsquery/tsvector 含 NULL 数组元素抛 XX000 NPE，错误消息不符。
根因：setweight/ts_delete 直接对 List 元素 toString；ts_filter 未识别字符串 NULL。
涉及：TextSearchFunctions.java（NULL 元素防护、weight array may not contain nulls）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT ts_filter('a b'::tsvector,'{a,b,NULL}') → ERROR 22023 weight array may not contain nulls / ERROR 22023 unrecognized weight: "NULL" / 与 PG 一致

四、类型名调用与解析器

[10] regoper/regoperator/regrole 等 coercion-only 类型名作为函数调用报 42883。
根因：parser 生成 FunctionCallExpr 后，evalFunction 的 arity 前置检查拒绝类型名调用；两份类型名集合（18 vs 11）漂移。
涉及：parser/ExpressionParser.java（COERCION_ONLY_CALL_NAMES → CastExpr）；FunctionEvaluator.java（arity 放行）；DataType.java（新增 public isCoercionOnlyTypeName 统一入口）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT regoper('||/') → ||/ / 42883 function regoper(unknown) does not exist / ||/
  SELECT regoperator('||/') → ||/ / 42883 / ||/

[11] to_regoper/to_regoperator/to_regcollation 缺失。
根因：未注册未实现。
涉及：BuiltinFunctionNames.java、BuiltinFunctionSignatures.java；CatalogMetadataFunctions.java。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT to_regoper('||/') → ||/ / 42883 / ||/
  SELECT to_regcollation('notacollation') → NULL / 42883 / NULL
  SELECT pg_input_is_valid('ng_catalog."POSIX"','regcollation') → f / 42883 / f

[12] ARRAY[1,2,3][2] 语法被错误守卫拒绝。
根因：ExpressionParser 对 ARRAY 构造后的下标访问加了错误的前置检查。
涉及：parser/ExpressionParser.java。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT ARRAY[1,2,3][2] → 2 / ERROR 42601 syntax error at or near "[" / 2

[13] macaddr 单字节十六进制组被拒，4 位组冒号分隔被误收。
根因：MacaddrGrouping.read 用 %2x 严格两位，4 位组分隔符未区分。
涉及：MacaddrGrouping.java（新增 shortGroups；仅 6 组形式允许 1 位并左补零；4 位组仅 ./- 分隔）；MacaddrValue.java。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT '0:00:1:00:0:00'::macaddr → 00:00:01:00:00:00 / 22P02 / 00:00:01:00:00:00
  SELECT '0800:2b01:0203'::macaddr → 22P02 / 08:00:2b:01:02:03 / 22P02
  官方 macaddr 测试 diff 18 → 0（PASS）。

五、regcollation 别名语义（遗留项及复查）

[14] regcollation 被当纯字符串保留，无法取 OID，也不能从 OID 反查名字。
根因：CastEvaluator.KEPT_AS_WRITTEN 含 regcollation，cast 直接 return val.toString()；case "oid" 无该类型分支；函数签名返回类型误写 4096(regrole)。
涉及：新增 RegcollationValue.java（oid+name，与 RegclassValue 同构）；CastEvaluator.java（移出 KEPT_AS_WRITTEN，新增 case "regcollation" 名字↔OID 双向解析/限定名/42704 校验，text 与 oid 分支取值，collationNameForOid）；CatalogTypeSystemBuilder.java（pinnedCollationName、pinnedCollationOid 合并为 PINNED_COLLATIONS 单表）；BuiltinFunctionSignatures.java（to_regcollation 返回 4191）；TypeCoercion.java（toInteger/toLong/compare 支持）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT 'C'::regcollation::oid → 950 / ERROR 22P02 invalid input syntax for type oid: "C" / 950
  SELECT 950::oid::regcollation → C / 950 / C
  SELECT 'C'::regcollation = 950 → t / f / t
  SELECT regcollation('"POSIX"') → "POSIX" / 42883 / "POSIX"
官方 regproc 测试 diff 460 → 406（regcollation 相关差异全部消除）。

[15] 名字→OID 解析用小写 key 查 map，与建表时的原始大小写 key 不一致；oid() 无 key 时铸造新 OID，造成同一 collation 两个 OID，并让带连字符的 ICU 名字误报不存在。
根因：buildPgCollation 以 coll.name 原始大小写 mint；cast 以 bare.toLowerCase() 查；OidSupplier.oid(key) 未命中会 mint。
涉及：CatalogTypeSystemBuilder.java（新增 collationOid(Database, OidSupplier, String)：只读 map，先原样 key 再小写 key，不命中返回 0，绝不铸造；COLLATION_OID_PREFIX 常量替换 6 处字面量）；CastEvaluator.java、CatalogCoreBuilder.java（列 collation 解析共用该 helper）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  CREATE COLLATION "QuotedUpper" (...); SELECT '"QuotedUpper"'::regcollation::oid
    → 与 pg_collation 中该行 oid 相同 / 铸造出与表不一致的第二个 OID（实测 20806 vs 20807）/ 表 OID = cast OID（实测 16399）
  SELECT 'en-US-x-icu'::regcollation::oid → pg_collation 中该行 oid（实测 16395）/ 22P02 或误报 42704 / 16395
  SELECT 20806::oid::regcollation（原库）→ 名字 / 数字回显 / 名字

[16] reg* → bigint 缺失。
根因：toLong 原先没有任何 reg* 分支，只有 toInteger 有。
涉及：TypeCoercion.java（reg* 统一委托 toInteger(val).longValue()）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT 'pg_class'::regclass::bigint → 1259 / ERROR 22P02 invalid input syntax for type bigint: "pg_class" / 1259
  SELECT 'C'::regcollation::bigint → 950 / 22P02 / 950

六、统计信息写回、目录函数与事务

[17] pg_restore_relation_stats / pg_clear_relation_stats 返回 t 但 pg_class 全 0；pg_restore_attribute_stats / pg_clear_attribute_stats 完全缺失。
根因：只做参数校验无写回；数据库无统计存储；两个函数未注册。
涉及：Database.java（relationStats/attributeStats、statsRelKey/statsKeyPrefix、REL_STAT_SLOTS/ATTR_STAT_SLOTS、replace*）；CatalogMetadataFunctions.java（restore/clear 解析、类型校验 warning、序列视图拒绝、mcv/mcf 配对、parseStatInteger/parseStatFloat、extendedStatByOid）；CatalogCoreBuilder.java（pg_class 行 overlay，REL_PAGES/REL_TUPLES/REL_ALLVISIBLE/REL_ALLFROZEN 槽位常量）；CatalogStubBuilder.java（buildPgStats overlayRestoredAttributeStats）；BuiltinFunctionNames.java、BuiltinFunctionSignatures.java（注册）。
反例 SQL / 真实 PG / 改动前 / 改动后（造表后）：
  CREATE SCHEMA s; CREATE TABLE s.t(id int);
  SELECT pg_restore_relation_stats('schemaname','s','relname','t','relpages',55::integer,...);
  SELECT relpages FROM pg_class WHERE relname='t';
    → 55 / 42883 function does not exist / 55
  SELECT pg_restore_attribute_stats(...,'attname','id','inherited',false,'null_frac',0.2::real,...);
  SELECT null_frac,avg_width,n_distinct FROM pg_stats ...
    → 0.2 | 5 | 0.6 / 42883 / 0.2 | 5 | 0.6
  SELECT pg_clear_relation_stats('s','t'); SELECT relpages FROM pg_class WHERE relname='t';
    → 0 / 42883 / 0
  官方 stats_import diff 1225 → 653。

[18] 统计写入绕过事务 undo，ROLLBACK / SAVEPOINT 后不撤销。
根因：四个写入点直接写 Database 的 ConcurrentHashMap，未记 undo。
涉及：Database.java（replaceRelationStats/replaceAttributeStats）；Session.java（RelationStatsUndo/AttributeStatsUndo、copyStatSlots/copyStatColumns 深拷贝快照）；CatalogMetadataFunctions.java（写入前 recordUndo）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  BEGIN; SELECT pg_restore_relation_stats(...,'relpages',77); ROLLBACK;
  SELECT relpages FROM pg_class WHERE relname='t';
    → 恢复旧值 / 函数不存在，或旧实现下写后不撤销 / 恢复到旧值
  BEGIN; ...; SAVEPOINT sp; ...; ROLLBACK TO sp; → 旧值 / 不撤销 / 旧值

[19] DROP SCHEMA 回滚后表恢复但统计丢失。
根因：removeSchemaObjects 清统计发生在 DropSchemaUndo 快照之前，且 undo() 不恢复统计。
涉及：Session.java（SchemaStatsUndo）；DdlObjectExecutor.java（DROP 前 recordUndo）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  BEGIN; SELECT pg_restore_relation_stats(...,'relpages',55); DROP SCHEMA s CASCADE; ROLLBACK;
  SELECT relpages FROM pg_class WHERE relname='t';
    → 55 / 0 / 55

[20] 官网声明支持但缺失的系统函数。
根因：未注册未实现。
涉及：BuiltinFunctionNames.java、BuiltinFunctionSignatures.java；CatalogMetadataFunctions.java（getdatabaseencoding 返回 UTF8）；FromResolver.java（pg_input_error_info 列解析、LATERAL LIMIT 下推 settlesRowsBeforeAbove）。
反例 SQL / 真实 PG / 改动前 / 改动后：
  SELECT getdatabaseencoding() → UTF8 / 42883 / UTF8
  SELECT pg_input_is_valid('abc','int4') → f / 42883 / f
  SELECT * FROM pg_input_error_info('abc','int4') → invalid input syntax for type integer: "abc" (22P02) / 42883 / 同文同码
  SELECT t.unique1,x.n FROM tenk1 t, LATERAL (...) x LIMIT 2 → 毫秒级返回 / >60s 挂起（LIMIT 未下推）/ 0.04s

七、风格一致性与魔法值

[21] 魔法值与重复判断。
涉及与处理：
  PgMoney.java：100→CENTS_PER_DOLLAR、2→CENTS_SCALE。
  NumericLimits.java：isNaN 复用 special；新增 isIntegral/rejectSeriesBound。
  Database.java：两个 key 方法合为 statsRelKey，前缀抽 statsKeyPrefix。
  CatalogCoreBuilder.java：槽位裸数字抽 REL_PAGES/REL_TUPLES/REL_ALLVISIBLE/REL_ALLFROZEN。
  CatalogStubBuilder.java：30 行统计 overlay 循环抽 overlayRestoredAttributeStats()，前缀与 INHERITED_SUFFIX 常量化。
  CatalogMetadataFunctions.java：isStat* 双重解析合为 parseStatInteger/parseStatFloat；扩展统计循环抽 extendedStatByOid；错误码提取抽 inputErrorSqlState；isRealArray 改按元素类型判断。
  FromResolver.java / FromFunctionResolver.java：判断与特殊值处理抽 helper。
  Session.java：三份 Undo 深拷贝抽 copyStatSlots/copyStatColumns。
  MacaddrGrouping.java / BinaryOpEvaluator.java：重复条件预计算；moneyAddSub(bool) 拆为 moneyAdd/moneySubtract；补 Javadoc。
  BuiltinFunctionNames.java / BuiltinFunctionSignatures.java：新增函数按字母序归位。
  Main.java：新增 main 入口，DEFAULT_PORT=5555 常量 + 可选参数覆盖。
  DataType.java、FunctionEvaluator.java、parser/ExpressionParser.java：coercion-only 集合单点化。

八、未修复 / 已知限制（如实记录）

[N1] 新发现：事务内写入的统计对其他连接提前可见（脏读）。
复现：连接 A `BEGIN; SELECT pg_restore_relation_stats(...,'relpages',77::integer)`；连接 B 在 A 未提交时 `SELECT relpages FROM pg_class WHERE relname='t'` → B 读到 77。真实 PG 应读不到未提交值（DDL 在 memgres 中已做到不可见：连接 B 查未提交 CREATE TABLE 返回 0 行）。改动前因函数不存在无法进入该场景；改动后可复现。根因：统计直接写 Database 共享 map，读端 restoredStat 不区分 session。需要引入会话级 pending overlay 或提交后发布，属独立修复。

[N2] 官方回归剩余差异（diff 行数，越少越好）：regproc 406、stats_import 653、tstypes 223、numeric 1993。构成：pg_locks（无真实锁管理器）、错误行位置/HINT 等协议格式、regclass 限定与 OID 显示、tsquery 比较/短语匹配/rank、numeric 溢出级联。

[N3] 4294967295::oid::regcollation 显示 -1。全部 reg* 值类 oid 字段均为 int，属既有设计限制，未做孤立改动。

[N4] 官网 Limitations 明确声明不支持的（Btree only、无复制/FDW/表空间/SSL/并行查询、WAL）不改。

[N5] 'yes'::bool = t、cidr 主机位非零报错、regexp_match 不支持 g、length(123) 报 42883、-money 报 42883 均经 PG18 源码核实为正确行为，不改。

九、验证基线

编译：mvn -pl memgres-core compile -DskipTests 通过；全部 29 个改动文件 javac 通过。
官方回归（127.0.0.1:5555）：money 0（PASS）、unicode 0（PASS）、macaddr 0（PASS）、tstypes 223、regproc 406、stats_import 653、numeric 1993，与修复后基线逐项一致，零回归。
服务：通过 com.memgres.Main.main 启动，监听 5555。
