package com.memgres.client;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端连上库后第一批目录查询：答案对照真实 PostgreSQL 18.7。
 *
 * <p>20 条全局查询（{@code version()}、{@code current_database}/{@code current_schemas}、
 * {@code pg_database}/{@code pg_roles}/{@code pg_namespace}/{@code pg_cast}/{@code pg_am}/
 * {@code pg_language} 等）加 18 条按 {@code public} 模式 OID 过滤的查询（表、列、索引、约束、
 * 序列、触发器、规则、视图、类型、排序规则、操作符类、例程、聚合、策略、外部表），
 * 走 simple 协议、参数内联。</p>
 *
 * <p><b>期望值来源。</b>{@link #PG187} 是 2026-12-10 在
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres}（{@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}，
 * 角色 {@code postgres}）上真实执行同一批 SQL 采集的结果：{@code ## 查询名} 起块，块内第一行
 * 是列名（{@code |} 分隔），其后是数据行；{@code ((empty))} 零行、{@code ((nocols:N))} N 行
 * 但所有列都属于"不比较"的列、{@code ((error))} PG 报错。值里 {@code \|}、{@code \\}、
 * {@code \n} 是转义，{@code \N} 是 SQL NULL；OID/{@code xmin} 一类不稳定列采集时已剔除。</p>
 *
 * <p><b>为什么不再连库。</b>原先是 {@code main()} 驱动的对比打印，没有 pg 就只能人工读输出；
 * 现在期望值固化在类里，任何机器都能跑，{@link #KNOWN_GAPS} 记录采集时确认过、目前仍与 18.7
 * 不同的查询。这个集合只能缩短：出现新差异、或已知差距被修好，测试都会失败并要求更新清单。</p>
 *
 * <p>引擎由本类自己启动，端口交给系统分配，不需要事先手工起 memgres 或 PostgreSQL。</p>
 */
public class ClientPgComparePg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    /** PG 18.7 的真实结果，按 {@code ## 查询名} 分块。 */
    private static final String PG187 = """
## version
version
PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5) on aarch64-unknown-linux-gnu, compiled by gcc (Debian 14.2.0-19) 14.2.0, 64-bit
## current_db
a|b
postgres|{public}
## current_all
current_database|current_schema|current_user
postgres|public|postgres
## show_datestyle
DateStyle
ISO, MDY
## show_txn_iso
transaction_isolation
read committed
## pg_database
name|description|is_template|allow_connections|owner
postgres|default administrative connection database|f|t|postgres
template1|default template for new databases|t|t|postgres
template0|unmodifiable empty database|t|f|postgres
proxy-db|\\N|f|t|postgres
tflhigh_capture|\\N|f|t|postgres
## pg_roles
role_name|is_super|is_inherit|can_createrole|can_createdb|can_login|is_replication|conn_limit|valid_until|bypass_rls|config|description
pg_database_owner|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_data|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_write_all_data|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_monitor|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_settings|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_all_stats|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_stat_scan_tables|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_read_server_files|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_write_server_files|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_execute_server_program|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_signal_backend|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_checkpoint|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_maintain|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_use_reserved_connections|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_create_subscription|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
pg_signal_autovacuum_worker|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
postgres|t|t|t|t|t|t|-1|\\N|t|\\N|\\N
ii_r3|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_m1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_p1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_p2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_c1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_c3|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_cl|f|t|f|f|t|f|5|\\N|f|\\N|\\N
r14_auth_ni|f|f|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_rep|f|t|f|f|f|t|-1|\\N|f|\\N|\\N
r14_auth_a1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_a2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_go1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_dp|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_hr1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_auth_hr2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_u1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_u2|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r14_rls_bp|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r14_rls_bp2|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r15_sa_r1|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_reset|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_none|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_r_cr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r15_rtg_r|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_grantor|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_grantee|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_lo_user|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_fs_u|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_set_u|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_adp_owner|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_adp_grantee|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_rc_a|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_rc_b|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r16_lolu|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rv|f|t|f|f|f|f|-1|2099-01-01 08:00:00+08|f|\\N|\\N
r18_rc|f|t|f|f|f|f|5|\\N|f|\\N|\\N
r18_rf|f|t|f|f|f|f|-1|\\N|f|{work_mem=42MB}|\\N
r18_rb|f|t|f|f|f|f|-1|\\N|t|\\N|\\N
r18_nsrole|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_nsag|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rlsu|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_hasr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
r18_rlsow|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
ig_dr|f|t|f|f|f|f|-1|\\N|f|\\N|\\N
memgres|t|t|f|f|t|f|-1|\\N|f|\\N|\\N
## pg_auth_members
admin_option
f
f
f
f
f
f
f
t
f
## pg_tablespace
name|owner|location|options|comment
pg_default|postgres||\\N|\\N
pg_global|postgres||\\N|\\N
regress_tblspace|postgres|pg_tblspc/57493|\\N|\\N
## pg_namespace
name|description|owner
public|standard public schema|pg_database_owner
pg_catalog|system catalog schema|postgres
pg_toast|reserved schema for TOAST tables|postgres
information_schema|\\N|postgres
pg_temp_29|\\N|postgres
pg_toast_temp_29|\\N|postgres
## pg_usesuper
usesuper
t
## pg_am
access_method_name|handler_name|access_method_type
heap|pg_catalog.heap_tableam_handler|t
btree|pg_catalog.bthandler|i
hash|pg_catalog.hashhandler|i
gist|pg_catalog.gisthandler|i
gin|pg_catalog.ginhandler|i
spgist|pg_catalog.spghandler|i
brin|pg_catalog.brinhandler|i
## pg_event_trigger
((empty))
## pg_fdw
((empty))
## pg_foreign_server
((empty))
## pg_user_mapping
((empty))
## pg_language
name|trusted|handler|handlerschema|inline|inlineschema|validator|validatorschema
c|f|\\N|\\N|\\N|\\N|fmgr_c_validator|pg_catalog
internal|f|\\N|\\N|\\N|\\N|fmgr_internal_validator|pg_catalog
plpgsql|t|plpgsql_call_handler|pg_catalog|plpgsql_inline_handler|pg_catalog|plpgsql_validator|pg_catalog
sql|t|\\N|\\N|\\N|\\N|fmgr_sql_validator|pg_catalog
## pg_cast
castsource_name|casttarget_name|castfunc_name|castcontext|castmethod
pg_catalog.bool|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.bool|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.bool|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.bool|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.bytea|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog.bytea|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.bytea|pg_catalog.int2|pg_catalog.int2|e|f
pg_catalog."char"|pg_catalog.bpchar|pg_catalog.bpchar|a|f
pg_catalog."char"|pg_catalog.text|pg_catalog.text|i|f
pg_catalog."char"|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog."char"|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.name|pg_catalog.text|pg_catalog.text|i|f
pg_catalog.name|pg_catalog.bpchar|pg_catalog.bpchar|a|f
pg_catalog.name|pg_catalog."varchar"|pg_catalog."varchar"|a|f
pg_catalog.int8|pg_catalog.regcollation|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.int8|pg_catalog.regrole|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int8|pg_catalog.regnamespace|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regdictionary|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regconfig|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regtype|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regclass|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regproc|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regoperator|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regoper|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog.regprocedure|pg_catalog.oid|i|f
pg_catalog.int8|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int8|pg_catalog."bit"|pg_catalog."bit"|e|f
pg_catalog.int8|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.int8|pg_catalog.money|pg_catalog.money|a|f
pg_catalog.int8|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int8|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int8|pg_catalog.oid|pg_catalog.oid|i|f
pg_catalog.int2|pg_catalog.regclass|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regtype|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.oid|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regcollation|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regconfig|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regdictionary|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int2|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int2|pg_catalog.regnamespace|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regrole|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.int4|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int2|pg_catalog.regprocedure|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int2|pg_catalog.regproc|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regoper|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.regoperator|pg_catalog.int4|i|f
pg_catalog.int2|pg_catalog.int8|pg_catalog.int8|i|f
pg_catalog.int4|pg_catalog.bool|pg_catalog.bool|e|f
pg_catalog.int4|pg_catalog.bytea|pg_catalog.bytea|e|f
pg_catalog.int4|pg_catalog."char"|pg_catalog."char"|e|f
pg_catalog.int4|pg_catalog.int8|pg_catalog.int8|i|f
pg_catalog.int4|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.int4|pg_catalog.regproc|\\N|i|b
pg_catalog.int4|pg_catalog.oid|\\N|i|b
pg_catalog.int4|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog.int4|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.int4|pg_catalog.money|pg_catalog.money|a|f
pg_catalog.int4|pg_catalog."bit"|pg_catalog."bit"|e|f
pg_catalog.int4|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog.int4|pg_catalog.regprocedure|\\N|i|b
pg_catalog.int4|pg_catalog.regoper|\\N|i|b
pg_catalog.int4|pg_catalog.regoperator|\\N|i|b
pg_catalog.int4|pg_catalog.regclass|\\N|i|b
pg_catalog.int4|pg_catalog.regtype|\\N|i|b
pg_catalog.int4|pg_catalog.regconfig|\\N|i|b
pg_catalog.int4|pg_catalog.regdictionary|\\N|i|b
pg_catalog.int4|pg_catalog.regnamespace|\\N|i|b
pg_catalog.int4|pg_catalog.regrole|\\N|i|b
pg_catalog.int4|pg_catalog.regcollation|\\N|i|b
pg_catalog.regproc|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regproc|pg_catalog.regprocedure|\\N|i|b
pg_catalog.regproc|pg_catalog.oid|\\N|i|b
pg_catalog.regproc|pg_catalog.int4|\\N|a|b
pg_catalog.text|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog.text|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog.text|pg_catalog.regclass|pg_catalog.regclass|i|f
pg_catalog.text|pg_catalog.bpchar|\\N|i|b
pg_catalog.text|pg_catalog."varchar"|\\N|i|b
pg_catalog.text|pg_catalog.name|pg_catalog.name|i|f
pg_catalog.oid|pg_catalog.regtype|\\N|i|b
pg_catalog.oid|pg_catalog.regprocedure|\\N|i|b
pg_catalog.oid|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.oid|pg_catalog.regproc|\\N|i|b
pg_catalog.oid|pg_catalog.int4|\\N|a|b
pg_catalog.oid|pg_catalog.regoper|\\N|i|b
pg_catalog.oid|pg_catalog.regoperator|\\N|i|b
pg_catalog.oid|pg_catalog.regdictionary|\\N|i|b
pg_catalog.oid|pg_catalog.regnamespace|\\N|i|b
pg_catalog.oid|pg_catalog.regconfig|\\N|i|b
pg_catalog.oid|pg_catalog.regrole|\\N|i|b
pg_catalog.oid|pg_catalog.regcollation|\\N|i|b
pg_catalog.oid|pg_catalog.regclass|\\N|i|b
pg_catalog."json"|pg_catalog.jsonb|\\N|a|i
pg_catalog.xml|pg_catalog."varchar"|\\N|a|b
pg_catalog.xml|pg_catalog.bpchar|\\N|a|b
pg_catalog.xml|pg_catalog.text|\\N|a|b
pg_catalog.pg_node_tree|pg_catalog.text|\\N|i|b
pg_catalog.point|pg_catalog.box|pg_catalog.box|a|f
pg_catalog.lseg|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.path|pg_catalog.polygon|pg_catalog.polygon|a|f
pg_catalog.box|pg_catalog.circle|pg_catalog.circle|e|f
pg_catalog.box|pg_catalog.lseg|pg_catalog.lseg|e|f
pg_catalog.box|pg_catalog.polygon|pg_catalog.polygon|a|f
pg_catalog.box|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.polygon|pg_catalog.box|pg_catalog.box|e|f
pg_catalog.polygon|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.polygon|pg_catalog.path|pg_catalog.path|a|f
pg_catalog.polygon|pg_catalog.circle|pg_catalog.circle|e|f
pg_catalog.cidr|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.cidr|pg_catalog.inet|\\N|i|b
pg_catalog.cidr|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.cidr|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.float4|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.float4|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.float4|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.float4|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.float4|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.float8|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.float8|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.float8|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog.float8|pg_catalog.float4|pg_catalog.float4|a|f
pg_catalog.float8|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog.circle|pg_catalog.point|pg_catalog.point|e|f
pg_catalog.circle|pg_catalog.polygon|pg_catalog.polygon|e|f
pg_catalog.circle|pg_catalog.box|pg_catalog.box|e|f
pg_catalog.macaddr8|pg_catalog.macaddr|pg_catalog.macaddr|i|f
pg_catalog.money|pg_catalog."numeric"|pg_catalog."numeric"|a|f
pg_catalog.macaddr|pg_catalog.macaddr8|pg_catalog.macaddr8|i|f
pg_catalog.inet|pg_catalog.cidr|pg_catalog.cidr|a|f
pg_catalog.inet|pg_catalog.text|pg_catalog.text|a|f
pg_catalog.inet|pg_catalog."varchar"|pg_catalog.text|a|f
pg_catalog.inet|pg_catalog.bpchar|pg_catalog.text|a|f
pg_catalog.bpchar|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog.bpchar|pg_catalog.text|pg_catalog.text|i|f
pg_catalog.bpchar|pg_catalog."varchar"|pg_catalog.text|i|f
pg_catalog.bpchar|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog.bpchar|pg_catalog.bpchar|pg_catalog.bpchar|i|f
pg_catalog.bpchar|pg_catalog.name|pg_catalog.name|i|f
pg_catalog."varchar"|pg_catalog.name|pg_catalog.name|i|f
pg_catalog."varchar"|pg_catalog."char"|pg_catalog."char"|a|f
pg_catalog."varchar"|pg_catalog.xml|pg_catalog.xml|e|f
pg_catalog."varchar"|pg_catalog.regclass|pg_catalog.regclass|i|f
pg_catalog."varchar"|pg_catalog.bpchar|\\N|i|b
pg_catalog."varchar"|pg_catalog.text|\\N|i|b
pg_catalog."varchar"|pg_catalog."varchar"|pg_catalog."varchar"|i|f
pg_catalog.date|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.date|pg_catalog."timestamp"|pg_catalog."timestamp"|i|f
pg_catalog."time"|pg_catalog.timetz|pg_catalog.timetz|i|f
pg_catalog."time"|pg_catalog."interval"|pg_catalog."interval"|i|f
pg_catalog."time"|pg_catalog."time"|pg_catalog."time"|i|f
pg_catalog."timestamp"|pg_catalog."timestamp"|pg_catalog."timestamp"|i|f
pg_catalog."timestamp"|pg_catalog.date|pg_catalog.date|a|f
pg_catalog."timestamp"|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."timestamp"|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.timestamptz|pg_catalog."timestamp"|pg_catalog."timestamp"|a|f
pg_catalog.timestamptz|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog.timestamptz|pg_catalog.date|pg_catalog.date|a|f
pg_catalog.timestamptz|pg_catalog.timestamptz|pg_catalog.timestamptz|i|f
pg_catalog.timestamptz|pg_catalog.timetz|pg_catalog.timetz|a|f
pg_catalog."interval"|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."interval"|pg_catalog."interval"|pg_catalog."interval"|i|f
pg_catalog.timetz|pg_catalog.timetz|pg_catalog.timetz|i|f
pg_catalog.timetz|pg_catalog."time"|pg_catalog."time"|a|f
pg_catalog."bit"|pg_catalog.varbit|\\N|i|b
pg_catalog."bit"|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog."bit"|pg_catalog."bit"|pg_catalog."bit"|i|f
pg_catalog."bit"|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.varbit|pg_catalog."bit"|\\N|i|b
pg_catalog.varbit|pg_catalog.varbit|pg_catalog.varbit|i|f
pg_catalog."numeric"|pg_catalog.float4|pg_catalog.float4|i|f
pg_catalog."numeric"|pg_catalog."numeric"|pg_catalog."numeric"|i|f
pg_catalog."numeric"|pg_catalog.int4|pg_catalog.int4|a|f
pg_catalog."numeric"|pg_catalog.int2|pg_catalog.int2|a|f
pg_catalog."numeric"|pg_catalog.money|pg_catalog.money|a|f
pg_catalog."numeric"|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog."numeric"|pg_catalog.float8|pg_catalog.float8|i|f
pg_catalog.regprocedure|pg_catalog.oid|\\N|i|b
pg_catalog.regprocedure|pg_catalog.int4|\\N|a|b
pg_catalog.regprocedure|pg_catalog.regproc|\\N|i|b
pg_catalog.regprocedure|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoper|pg_catalog.regoperator|\\N|i|b
pg_catalog.regoper|pg_catalog.int4|\\N|a|b
pg_catalog.regoper|pg_catalog.oid|\\N|i|b
pg_catalog.regoper|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoperator|pg_catalog.regoper|\\N|i|b
pg_catalog.regoperator|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regoperator|pg_catalog.int4|\\N|a|b
pg_catalog.regoperator|pg_catalog.oid|\\N|i|b
pg_catalog.regclass|pg_catalog.oid|\\N|i|b
pg_catalog.regclass|pg_catalog.int4|\\N|a|b
pg_catalog.regclass|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regtype|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regtype|pg_catalog.int4|\\N|a|b
pg_catalog.regtype|pg_catalog.oid|\\N|i|b
pg_catalog.pg_ndistinct|pg_catalog.text|\\N|i|i
pg_catalog.pg_ndistinct|pg_catalog.bytea|\\N|i|b
pg_catalog.pg_dependencies|pg_catalog.text|\\N|i|i
pg_catalog.pg_dependencies|pg_catalog.bytea|\\N|i|b
pg_catalog.regconfig|pg_catalog.oid|\\N|i|b
pg_catalog.regconfig|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regconfig|pg_catalog.int4|\\N|a|b
pg_catalog.regdictionary|pg_catalog.int4|\\N|a|b
pg_catalog.regdictionary|pg_catalog.oid|\\N|i|b
pg_catalog.regdictionary|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.jsonb|pg_catalog."json"|\\N|a|i
pg_catalog.jsonb|pg_catalog.int8|pg_catalog.int8|e|f
pg_catalog.jsonb|pg_catalog.float8|pg_catalog.float8|e|f
pg_catalog.jsonb|pg_catalog.int4|pg_catalog.int4|e|f
pg_catalog.jsonb|pg_catalog.bool|pg_catalog.bool|e|f
pg_catalog.jsonb|pg_catalog.float4|pg_catalog.float4|e|f
pg_catalog.jsonb|pg_catalog."numeric"|pg_catalog."numeric"|e|f
pg_catalog.jsonb|pg_catalog.int2|pg_catalog.int2|e|f
pg_catalog.int4range|pg_catalog.int4multirange|pg_catalog.int4multirange|e|f
pg_catalog.numrange|pg_catalog.nummultirange|pg_catalog.nummultirange|e|f
pg_catalog.tsrange|pg_catalog.tsmultirange|pg_catalog.tsmultirange|e|f
pg_catalog.tstzrange|pg_catalog.tstzmultirange|pg_catalog.tstzmultirange|e|f
pg_catalog.daterange|pg_catalog.datemultirange|pg_catalog.datemultirange|e|f
pg_catalog.int8range|pg_catalog.int8multirange|pg_catalog.int8multirange|e|f
pg_catalog.regnamespace|pg_catalog.int4|\\N|a|b
pg_catalog.regnamespace|pg_catalog.oid|\\N|i|b
pg_catalog.regnamespace|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regrole|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regrole|pg_catalog.oid|\\N|i|b
pg_catalog.regrole|pg_catalog.int4|\\N|a|b
pg_catalog.regcollation|pg_catalog.oid|\\N|i|b
pg_catalog.regcollation|pg_catalog.int8|pg_catalog.int8|a|f
pg_catalog.regcollation|pg_catalog.int4|\\N|a|b
pg_catalog.pg_mcv_list|pg_catalog.text|\\N|i|i
pg_catalog.pg_mcv_list|pg_catalog.bytea|\\N|i|b
pg_catalog.xid8|pg_catalog.xid|pg_catalog.xid|e|f
## acl_global
acl
\\N
\\N
\\N
\\N
\\N
{postgres=UC/postgres,=U/postgres}
{pg_database_owner=UC/pg_database_owner,=U/pg_database_owner}
{postgres=UC/postgres,=U/postgres}
\\N
\\N
## desc_global
kind|description
A|heap table access method
A|b-tree index access method
A|hash index access method
A|GiST index access method
A|GIN index access method
A|SP-GiST index access method
A|block range index (BRIN) access method
L|built-in functions
L|dynamically-loaded C functions
L|SQL-language functions
E|PL/pgSQL procedural language
L|PL/pgSQL procedural language
## table_listing
table_kind|table_name|options|persistence|is_partition|owner
r|proxy_complex_crud_test|\\N|p|f|postgres
r|order_by_check|\\N|p|f|postgres
r|rv_t|\\N|p|f|postgres
r|users|\\N|p|f|postgres
## column_listing
table_name|column_position|column_name|type_mod|dimensions_number|type_spec|mandatory|column_default_expression|column_is_inherited|options|column_is_dropped|identity_kind|generated
proxy_complex_crud_test|1|id|-1|0|integer|t|\\N|f|\\N|f||
proxy_complex_crud_test|2|name|-1|0|text|f|\\N|f|\\N|f||
proxy_complex_crud_test|3|price|786438|0|numeric(12,2)|f|\\N|f|\\N|f||
proxy_complex_crud_test|4|ratio|-1|0|double precision|f|\\N|f|\\N|f||
proxy_complex_crud_test|5|qty|-1|0|smallint|f|\\N|f|\\N|f||
proxy_complex_crud_test|6|total|-1|0|bigint|f|\\N|f|\\N|f||
proxy_complex_crud_test|7|flag|-1|0|boolean|f|\\N|f|\\N|f||
proxy_complex_crud_test|8|created_at|-1|0|timestamp with time zone|f|\\N|f|\\N|f||
proxy_complex_crud_test|9|uid|-1|0|uuid|f|\\N|f|\\N|f||
proxy_complex_crud_test|10|tags|-1|1|text[]|f|\\N|f|\\N|f||
proxy_complex_crud_test|11|payload|-1|0|jsonb|f|\\N|f|\\N|f||
proxy_complex_crud_test|12|blob|-1|0|bytea|f|\\N|f|\\N|f||
order_by_check|1|id|-1|0|integer|t|\\N|f|\\N|f||
order_by_check|2|name|-1|0|text|f|\\N|f|\\N|f||
order_by_check|3|price|786438|0|numeric(12,2)|f|\\N|f|\\N|f||
order_by_check|4|ratio|-1|0|double precision|f|\\N|f|\\N|f||
order_by_check|5|qty|-1|0|smallint|f|\\N|f|\\N|f||
order_by_check|6|total|-1|0|bigint|f|\\N|f|\\N|f||
order_by_check|7|flag|-1|0|boolean|f|\\N|f|\\N|f||
order_by_check|8|created_at|-1|0|timestamp with time zone|f|\\N|f|\\N|f||
order_by_check|9|uid|-1|0|uuid|f|\\N|f|\\N|f||
order_by_check|10|tags|-1|1|text[]|f|\\N|f|\\N|f||
order_by_check|11|payload|-1|0|jsonb|f|\\N|f|\\N|f||
order_by_check|12|blob|-1|0|bytea|f|\\N|f|\\N|f||
rv_t|1|id|-1|0|bigint|t|\\N|f|\\N|f||
rv_t|2|v|-1|0|bigint|t|\\N|f|\\N|f||
rv_t|3|v2|-1|0|bigint|f|\\N|f|\\N|f||
rv_t|4|name|36|0|character varying(32)|f|\\N|f|\\N|f||
rv_t|5|ts|-1|0|timestamp without time zone|f|\\N|f|\\N|f||
rv_t|6|u|-1|0|uuid|f|\\N|f|\\N|f||
users|1|user_id|-1|0|integer|t|nextval('users_user_id_seq'::regclass)|f|\\N|f||
users|2|username|-1|0|text|f|\\N|f|\\N|f||
## index_listing
table_kind|index_name|is_unique|is_primary|condition
r|order_by_check_pkey|t|t|\\N
r|proxy_complex_crud_test_pkey|t|t|\\N
r|rv_t_pkey|t|t|\\N
r|rv_t_v2_idx|f|f|\\N
r|users_pkey|t|t|\\N
## constraint_listing
table_kind|con_name|con_kind|con_columns|is_deferrable|is_init_deferred|on_update|on_delete|no_inherit|con_expression|ref_columns
r|users_pkey|p|{1}|f|f| | |t|\\N|\\N
r|order_by_check_pkey|p|{1}|f|f| | |t|\\N|\\N
r|rv_t_pkey|p|{1}|f|f| | |t|\\N|\\N
r|proxy_complex_crud_test_pkey|p|{1}|f|f| | |t|\\N|\\N
## sequence_listing
sequence_name|data_type|start_value|inc_value|min_value|max_value|cache_size|cycle_option|owner
users_user_id_seq|integer|1|1|1|2147483647|1|f|postgres
## depend_seq
((nocols:1))
## trigger_listing
((empty))
## rule_listing
((empty))
## view_listing
((empty))
## type_listing
type_name|type_sub_kind|type_category|type_def|dimensions_number|default_expression|mandatory|owner
sync_color|e|E|\\N|0|\\N|f|postgres
sync_pct|d|N|integer|0|0|f|postgres
## collation_listing
((empty))
## opclass_listing
((empty))
## opfamily_listing
((empty))
## routine_listing
((empty))
## aggregate_listing
((empty))
## policy_listing
((empty))
## foreign_table
((empty))
## big_union_names
schemaid|kind|name
2200|r|rv_t
2200|r|proxy_complex_crud_test
2200|S|users_user_id_seq
2200|r|users
2200|r|order_by_check
2200|T|sync_pct
2200|T|sync_color
""";

    /** 与 PG 18.7 仍有差距的查询（采集时逐条确认），只能删除不能新增。 */
    private static final Set<String> KNOWN_GAPS = new TreeSet<>(List.of(
            "version",
            "current_db",
            "current_all",
            "pg_database",
            "pg_roles",
            "pg_auth_members",
            "pg_tablespace",
            "pg_namespace",
            "pg_cast",
            "acl_global",
            "desc_global",
            "table_listing",
            "column_listing",
            "index_listing",
            "constraint_listing",
            "sequence_listing",
            "type_listing",
            "big_union_names"
));

    /** 解析后的快照：查询名 → 期望结果。 */
    private static final Map<String, Expected> SNAPSHOT = parse(PG187);

    /** 本次运行中与 PG 18.7 有差异的查询。 */
    private static final List<String> differing = new ArrayList<>();

    /** 一条查询在 PG 18.7 上的期望：列名、数据行，或 empty / nocols / error 三种标记。 */
    record Expected(List<String> columns, List<List<String>> rows, String marker) {
        boolean isEmpty() { return "empty".equals(marker); }
        boolean hasNoColumns() { return "nocols".equals(marker); }
        boolean isError() { return "error".equals(marker); }
    }

    /** 引擎侧不比较的列：OID、{@code xmin}、以及各种 {@code *_id}。 */
    static boolean isSkippedColumn(String col) {
        return col.contains("oid") || col.contains("_id") || col.equals("id") || col.contains("state_number")
                || col.equals("xmin") || col.equals("handler_id") || col.equals("schemaId")
                || col.equals("family_id") || col.equals("access_method_id") || col.equals("index_id")
                || col.equals("con_id") || col.equals("sequence_id") || col.equals("class_id")
                || col.equals("base_type_id");
    }

    @Test
    void runComparison() throws Exception {
        // Start Memgres
        Memgres memgres = Memgres.builder().port(0).build().start();
        Connection memConn = DriverManager.getConnection(
                memgres.getJdbcUrl() + "?preferQueryMode=simple", memgres.getUser(), "");
        memConn.setAutoCommit(true);

        // Setup: create same table on both
        exec(memConn, "CREATE TABLE users (user_id serial PRIMARY KEY, username text)");

        // Get namespace OIDs
        int memNsOid = getOid(memConn, "SELECT oid FROM pg_namespace WHERE nspname = 'public'");
        System.out.println("=== 客户端目录查询：对照 PG 18.7 快照 ===\n");

        // Non-parameterized queries (global scope)
        String[][] globalQueries = {
            {"version", "select version()"},
            {"current_db", "select current_database() as a, current_schemas(false) as b"},
            {"current_all", "select current_database(), current_schema(), current_user"},
            {"show_datestyle", "show DateStyle"},
            {"show_txn_iso", "SHOW TRANSACTION ISOLATION LEVEL"},
            {"pg_database", "select N.oid::bigint as id, datname as name, D.description, datistemplate as is_template, datallowconn as allow_connections, pg_catalog.pg_get_userbyid(N.datdba) as \"owner\" from pg_catalog.pg_database N left join pg_catalog.pg_shdescription D on N.oid = D.objoid order by case when datname = pg_catalog.current_database() then -1::bigint else N.oid::bigint end"},
            {"pg_roles", "select R.oid::bigint as role_id, rolname as role_name, rolsuper is_super, rolinherit is_inherit, rolcreaterole can_createrole, rolcreatedb can_createdb, rolcanlogin can_login, rolreplication is_replication, rolconnlimit conn_limit, rolvaliduntil valid_until, rolbypassrls bypass_rls, rolconfig config, D.description from pg_catalog.pg_roles R left join pg_catalog.pg_shdescription D on D.objoid = R.oid"},
            {"pg_auth_members", "select member id, roleid role_id, admin_option from pg_catalog.pg_auth_members order by id, roleid::text"},
            {"pg_tablespace", "select T.oid::bigint as id, T.spcname as name, T.xmin as state_number, pg_catalog.pg_get_userbyid(T.spcowner) as owner, pg_catalog.pg_tablespace_location(T.oid) as location, T.spcoptions as options, D.description as comment from pg_catalog.pg_tablespace T left join pg_catalog.pg_shdescription D on D.objoid = T.oid"},
            {"pg_namespace", "select N.oid::bigint as id, N.xmin as state_number, nspname as name, D.description, pg_catalog.pg_get_userbyid(N.nspowner) as \"owner\" from pg_catalog.pg_namespace N left join pg_catalog.pg_description D on N.oid = D.objoid order by case when nspname = pg_catalog.current_schema() then -1::bigint else N.oid::bigint end"},
            {"pg_usesuper", "select usesuper from pg_user where usename = current_user"},
            {"pg_am", "select A.oid as access_method_id, A.xmin as state_number, A.amname as access_method_name, A.amhandler::oid as handler_id, pg_catalog.quote_ident(N.nspname) || '.' || pg_catalog.quote_ident(P.proname) as handler_name, A.amtype as access_method_type from pg_am A join pg_proc P on A.amhandler::oid = P.oid join pg_namespace N on P.pronamespace = N.oid"},
            {"pg_event_trigger", "select t.oid as id, t.xmin as state_number, t.evtname as name, t.evtevent as event, t.evtfoid as routine_id, pg_catalog.pg_get_userbyid(t.evtowner) as owner, t.evttags as tags, case when t.evtenabled = 'D' then 1 else 0 end as is_disabled from pg_catalog.pg_event_trigger t"},
            {"pg_fdw", "select fdw.oid as id, fdw.xmin as state_number, fdw.fdwname as name, pr.proname as handler, nspc.nspname as handler_schema, pr2.proname as validator, nspc2.nspname as validator_schema, fdw.fdwoptions as options, pg_catalog.pg_get_userbyid(fdw.fdwowner) as \"owner\" from pg_catalog.pg_foreign_data_wrapper fdw left outer join pg_catalog.pg_proc pr on fdw.fdwhandler = pr.oid left outer join pg_catalog.pg_namespace nspc on pr.pronamespace = nspc.oid left outer join pg_catalog.pg_proc pr2 on fdw.fdwvalidator = pr2.oid left outer join pg_catalog.pg_namespace nspc2 on pr2.pronamespace = nspc2.oid"},
            {"pg_foreign_server", "select srv.oid as id, srv.srvfdw as fdw_id, srv.xmin as state_number, srv.srvname as name, srv.srvtype as type, srv.srvversion as version, srv.srvoptions as options, pg_catalog.pg_get_userbyid(srv.srvowner) as \"owner\" from pg_catalog.pg_foreign_server srv"},
            {"pg_user_mapping", "select oid as id, umserver as server_id, case when umuser = 0 then null else pg_catalog.pg_get_userbyid(umuser) end as \"user\", umoptions as options from pg_catalog.pg_user_mapping order by server_id"},
            {"pg_language", "select l.oid as id, l.xmin state_number, lanname as name, lanpltrusted as trusted, h.proname as handler, hs.nspname as handlerSchema, i.proname as inline, isc.nspname as inlineSchema, v.proname as validator, vs.nspname as validatorSchema from pg_catalog.pg_language l left join pg_catalog.pg_proc h on h.oid = lanplcallfoid left join pg_catalog.pg_namespace hs on hs.oid = h.pronamespace left join pg_catalog.pg_proc i on i.oid = laninline left join pg_catalog.pg_namespace isc on isc.oid = i.pronamespace left join pg_catalog.pg_proc v on v.oid = lanvalidator left join pg_catalog.pg_namespace vs on vs.oid = v.pronamespace order by lanname"},
            {"pg_cast", "select C.oid, C.xmin as state_number, C.castsource as castsource_id, pg_catalog.quote_ident(SN.nspname) || '.' || pg_catalog.quote_ident(S.typname) as castsource_name, C.casttarget as casttarget_id, pg_catalog.quote_ident(TN.nspname) || '.' || pg_catalog.quote_ident(T.typname) as casttarget_name, C.castfunc as castfunc_id, pg_catalog.quote_ident(FN.nspname) || '.' || pg_catalog.quote_ident(F.proname) as castfunc_name, C.castcontext, C.castmethod from pg_cast C left outer join pg_proc F on C.castfunc::oid = F.oid left outer join pg_namespace FN on F.pronamespace = FN.oid join pg_type S on C.castsource::oid = S.oid join pg_namespace SN on S.typnamespace = SN.oid join pg_type T on C.casttarget::oid = T.oid join pg_namespace TN on T.typnamespace = TN.oid"},
            {"acl_global", "select T.oid as object_id, T.fdwacl as acl from pg_catalog.pg_foreign_data_wrapper T union all select T.oid as object_id, T.lanacl as acl from pg_catalog.pg_language T union all select T.oid as object_id, T.nspacl as acl from pg_catalog.pg_namespace T union all select T.oid as object_id, T.srvacl as acl from pg_catalog.pg_foreign_server T"},
            {"desc_global", "select D.objoid id, case when 'pg_catalog.pg_event_trigger'::regclass = classoid then 'T' when 'pg_catalog.pg_am'::regclass = classoid then 'A' when 'pg_catalog.pg_cast'::regclass = classoid then 'C' when 'pg_catalog.pg_foreign_data_wrapper'::regclass = classoid then 'W' when 'pg_catalog.pg_foreign_server'::regclass = classoid then 'S' when 'pg_catalog.pg_language'::regclass = classoid then 'L' when 'pg_catalog.pg_extension'::regclass = classoid then 'E' end as kind, D.objsubid sub_id, D.description from pg_catalog.pg_description D where classoid in ( 'pg_catalog.pg_event_trigger'::regclass, 'pg_catalog.pg_am'::regclass, 'pg_catalog.pg_cast'::regclass, 'pg_catalog.pg_foreign_data_wrapper'::regclass, 'pg_catalog.pg_foreign_server'::regclass, 'pg_catalog.pg_language'::regclass, 'pg_catalog.pg_extension'::regclass )"},
        };

        for (String[] q : globalQueries) {
            compareQuery(q[0], q[1], memConn);
        }

        // Parameterized queries (schema-scoped): substitute $N with actual nsOid
        String[][] schemaQueries = {
            {"table_listing", "select T.relkind as table_kind, T.relname as table_name, T.oid as table_id, T.xmin as table_state_number, false as table_with_oids, T.reltablespace as tablespace_id, T.reloptions as options, T.relpersistence as persistence, T.relispartition as is_partition, T.relam am_id, pg_catalog.pg_get_userbyid(T.relowner) as \"owner\" from pg_catalog.pg_class T where relnamespace = %d and relkind in ('r', 'm', 'v', 'f', 'p') order by table_kind, table_id"},
            {"column_listing", "with T as ( select distinct T.oid as table_id, T.relname as table_name from pg_catalog.pg_class T, pg_catalog.pg_attribute A where T.relnamespace = %d and T.relkind in ('r', 'm', 'v', 'f', 'p') and A.attrelid = T.oid ) select T.table_id, T.table_name, C.attnum as column_position, C.attname as column_name, C.atttypmod as type_mod, C.attndims as dimensions_number, pg_catalog.format_type(C.atttypid, C.atttypmod) as type_spec, C.atttypid as type_id, C.attnotnull as mandatory, pg_catalog.pg_get_expr(D.adbin, T.table_id) as column_default_expression, not C.attislocal as column_is_inherited, C.attfdwoptions as options, C.attisdropped as column_is_dropped, C.attidentity as identity_kind, C.attgenerated as generated from T join pg_catalog.pg_attribute C on T.table_id = C.attrelid left join pg_catalog.pg_attrdef D on (C.attrelid, C.attnum) = (D.adrelid, D.adnum) where attnum > 0 order by table_id, attnum"},
            {"index_listing", "select tab.oid table_id, tab.relkind table_kind, ind_stor.relname index_name, ind_head.indexrelid index_id, ind_stor.xmin state_number, ind_head.indisunique is_unique, ind_head.indisprimary is_primary, pg_catalog.pg_get_expr(ind_head.indpred, ind_head.indrelid) as condition, ind_stor.reltablespace tablespace_id, opcmethod as access_method_id from pg_catalog.pg_class tab join pg_catalog.pg_index ind_head on ind_head.indrelid = tab.oid join pg_catalog.pg_class ind_stor on tab.relnamespace = ind_stor.relnamespace and ind_stor.oid = ind_head.indexrelid left join pg_catalog.pg_opclass on pg_opclass.oid = ANY(indclass) where tab.relnamespace = %d and tab.relkind in ('r', 'm', 'v', 'p') and ind_stor.relkind in ('i', 'I')"},
            {"constraint_listing", "select T.oid table_id, relkind table_kind, C.oid::bigint con_id, conname con_name, contype con_kind, conkey con_columns, conindid index_id, confrelid ref_table_id, condeferrable is_deferrable, condeferred is_init_deferred, confupdtype on_update, confdeltype on_delete, connoinherit no_inherit, pg_catalog.pg_get_expr(conbin, T.oid) con_expression, confkey ref_columns from pg_catalog.pg_constraint C join pg_catalog.pg_class T on C.conrelid = T.oid where relkind in ('r', 'v', 'f', 'p') and relnamespace = %d and contype in ('p', 'u', 'f', 'c', 'x') and connamespace = %1$d"},
            {"sequence_listing", "select cls.relname as sequence_name, sq.seqrelid as sequence_id, pg_catalog.format_type(sq.seqtypid, null) as data_type, sq.seqstart as start_value, sq.seqincrement as inc_value, sq.seqmin as min_value, sq.seqmax as max_value, sq.seqcache as cache_size, sq.seqcycle as cycle_option, pg_catalog.pg_get_userbyid(cls.relowner) as \"owner\" from pg_catalog.pg_sequence sq join pg_class cls on sq.seqrelid = cls.oid where cls.relnamespace = %d"},
            {"depend_seq", "select D.objid as dependent_id, D.refobjid as owner_id, D.refobjsubid as owner_subobject_id from pg_depend D join pg_class C_SEQ on D.objid = C_SEQ.oid and D.classid = 'pg_class'::regclass::oid join pg_class C_TAB on D.refobjid = C_TAB.oid and D.refclassid = 'pg_class'::regclass::oid where C_SEQ.relkind = 'S' and C_TAB.relkind = 'r' and D.refobjsubid <> 0 and (D.deptype = 'a' or D.deptype = 'i') and C_TAB.relnamespace = %d order by owner_id"},
            {"trigger_listing", "select T.tgrelid as table_id, T.oid as trigger_id, T.tgname as trigger_name, T.tgfoid as function_id, T.tgtype as bits, T.tgdeferrable as is_deferrable, T.tginitdeferred as is_init_deferred, T.tgenabled as trigger_fire_mode, T.tgattr as columns, T.tgconstraint != 0 as is_constraint, not T.tgisinternal as is_user from pg_catalog.pg_trigger T join pg_catalog.pg_class TAB on TAB.oid = T.tgrelid and TAB.relnamespace = %d where not T.tgisinternal"},
            {"rule_listing", "select R.ev_class as table_id, R.oid as rule_id, R.rulename as rule_name, pg_catalog.translate(ev_type,'1234','SUID') as rule_event_code, R.ev_enabled as rule_fire_mode, R.is_instead as rule_is_instead from pg_catalog.pg_rewrite R where R.ev_class in ( select oid from pg_catalog.pg_class where relnamespace = %d ) and R.rulename != '_RETURN'::name order by R.ev_class::bigint, ev_type"},
            {"view_listing", "select T.relkind as view_kind, T.oid as view_id, pg_catalog.pg_get_viewdef(T.oid, true) as source_text from pg_catalog.pg_class T join pg_catalog.pg_namespace N on T.relnamespace = N.oid where N.oid = %d and T.relkind in ('m','v')"},
            {"type_listing", "select T.oid as type_id, T.typname as type_name, T.typtype as type_sub_kind, T.typcategory as type_category, T.typrelid as class_id, T.typbasetype as base_type_id, case when T.typtype in ('c','e') then null else pg_catalog.format_type(T.typbasetype, T.typtypmod) end as type_def, T.typndims as dimensions_number, T.typdefault as default_expression, T.typnotnull as mandatory, pg_catalog.pg_get_userbyid(T.typowner) as \"owner\" from pg_catalog.pg_type T left outer join pg_catalog.pg_class C on T.typrelid = C.oid where T.typnamespace = %d and (T.typtype in ('d','e') or C.relkind = 'c'::\"char\" or (T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or T.typtype = 'p' and not T.typisdefined) order by 1"},
            {"collation_listing", "select oid as id, collname as name, collcollate as lc_collate, collctype as lc_ctype, pg_catalog.pg_get_userbyid(collowner) as \"owner\" from pg_catalog.pg_collation where collnamespace = %d"},
            {"opclass_listing", "select O.oid as id, opcname as name, opcintype::regtype::varchar as in_type, case when opckeytype = 0 then null else opckeytype::regtype::varchar end as key_type, opcdefault as is_default, opcfamily as family_id, opfname as family, opcmethod as access_method_id, pg_catalog.pg_get_userbyid(O.opcowner) as \"owner\" from pg_catalog.pg_opclass O join pg_catalog.pg_opfamily F on F.oid = opcfamily where opcnamespace = %d"},
            {"opfamily_listing", "select O.oid as id, opfname as name, opfmethod as access_method_id, pg_catalog.pg_get_userbyid(O.opfowner) as \"owner\" from pg_catalog.pg_opfamily O where opfnamespace = %d"},
            {"routine_listing", "with languages as (select oid as lang_oid, lanname as lang from pg_catalog.pg_language), routines as (select proname as r_name, prolang as lang_oid, oid as r_id, proargnames as arg_names, proargmodes as arg_modes, proargtypes::int[] as in_arg_types, proallargtypes::int[] as all_arg_types, provariadic as arg_variadic_id, prorettype as ret_type_id, proretset as ret_set, prokind as kind, provolatile as volatile_kind, proisstrict as is_strict, prosecdef as is_security_definer, proconfig as configuration_parameters, procost as cost, pg_catalog.pg_get_userbyid(proowner) as \"owner\", prorows as rows, proleakproof as is_leakproof, proparallel as concurrency_kind from pg_catalog.pg_proc where pronamespace = %d and not (prokind = 'a')) select * from routines natural join languages"},
            {"aggregate_listing", "select P.oid as aggregate_id, P.proname as aggregate_name from pg_catalog.pg_aggregate A join pg_catalog.pg_proc P on A.aggfnoid = P.oid where P.pronamespace = %d order by P.oid"},
            {"policy_listing", "select P.oid from pg_catalog.pg_policy P join pg_catalog.pg_class C on polrelid = C.oid where relnamespace = %d"},
            {"foreign_table", "select ft.ftrelid as table_id, srv.srvname as table_server, ft.ftoptions as table_options from pg_catalog.pg_foreign_table ft left outer join pg_catalog.pg_foreign_server srv on ft.ftserver = srv.oid join pg_catalog.pg_class cls on ft.ftrelid = cls.oid where cls.relnamespace = %d"},
            {"big_union_names", "select T.oid as oid, relnamespace as schemaId, pg_catalog.translate(relkind, 'rmvpfS', 'rmvrfS') as kind, relname as name from pg_catalog.pg_class T where relnamespace in ( %1$d ) and relkind in ('r', 'm', 'v', 'p', 'f', 'S') union all select T.oid, T.typnamespace, 'T', T.typname from pg_catalog.pg_type T left outer join pg_catalog.pg_class C on T.typrelid = C.oid where T.typnamespace in ( %1$d ) and ( T.typtype in ('d','e') or C.relkind = 'c'::\"char\" or (T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or T.typtype = 'p' and not T.typisdefined ) union all select oid, collnamespace, 'C', collname from pg_catalog.pg_collation where collnamespace in ( %1$d ) union all select oid, oprnamespace, 'O', oprname from pg_catalog.pg_operator where oprnamespace in ( %1$d ) union all select oid, opcnamespace, 'c', opcname from pg_catalog.pg_opclass where opcnamespace in ( %1$d ) union all select oid, opfnamespace, 'F', opfname from pg_catalog.pg_opfamily where opfnamespace in ( %1$d ) union all select oid, pronamespace, case when prokind != 'a' then 'R' else 'a' end, proname from pg_catalog.pg_proc where pronamespace in ( %1$d )"},
        };

        for (String[] q : schemaQueries) {
            compareQuery(q[0], String.format(q[1], memNsOid), memConn);
        }

        assertAgainstKnownGaps();

        memConn.close();
        memgres.close();
    }


    // =========================================================================
    // 快照解析与比对
    // =========================================================================

    private static Map<String, Expected> parse(String table) {
        Map<String, Expected> snapshot = new LinkedHashMap<>();
        String name = null;
        List<String> lines = new ArrayList<>();
        for (String line : table.lines().toList()) {
            if (line.startsWith("## ")) {
                if (name != null) snapshot.put(name, toExpected(lines));
                name = line.substring(3);
                lines = new ArrayList<>();
            } else if (name != null && !line.isEmpty()) {
                lines.add(line);
            }
        }
        if (name != null) snapshot.put(name, toExpected(lines));
        return snapshot;
    }

    private static Expected toExpected(List<String> lines) {
        if (lines.isEmpty()) return new Expected(List.of(), List.of(), "empty");
        String first = lines.get(0);
        if (first.startsWith("((empty")) return new Expected(List.of(), List.of(), "empty");
        if (first.startsWith("((nocols")) return new Expected(List.of(), emptyRows(first), "nocols");
        if (first.startsWith("((error")) return new Expected(List.of(), List.of(), "error");
        List<String> columns = splitRow(first);
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) rows.add(splitRow(line));
        return new Expected(columns, rows, null);
    }

    /** {@code ((nocols:N))} 表示 N 行、但没有任何可比较的列。 */
    private static List<List<String>> emptyRows(String first) {
        int colon = first.indexOf(':');
        int close = first.indexOf(')', colon);
        int n = Integer.parseInt(first.substring(colon + 1, close));
        List<List<String>> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) rows.add(List.of());
        return rows;
    }

    /** 按未转义的 {@code |} 切一行；裸 {@code \N} 是 SQL NULL。 */
    private static List<String> splitRow(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                raw.append(c).append(line.charAt(++i));
            } else if (c == '|') {
                cells.add(decode(raw.toString()));
                raw.setLength(0);
            } else {
                raw.append(c);
            }
        }
        cells.add(decode(raw.toString()));
        return cells;
    }

    /** 还原 {@code \|}、{@code \n}、{@code \\}；裸 {@code \N} 是 NULL。 */
    private static String decode(String raw) {
        if (raw.equals("\\N")) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                out.append(next == 'n' ? '\n' : next);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 差异描述；null 表示一致。 */
    private static String difference(Expected expected, List<Map<String, String>> memRows) {
        if (memRows == null) return "引擎执行报错";
        if (expected.isEmpty()) {
            return memRows.isEmpty() ? null : "PG 零行，引擎 " + memRows.size() + " 行";
        }
        if (expected.hasNoColumns()) {
            return memRows.size() == expected.rows().size() ? null
                    : "行数不同: PG=" + expected.rows().size() + " 引擎=" + memRows.size();
        }
        if (memRows.size() != expected.rows().size()) {
            return "行数不同: PG=" + expected.rows().size() + " 引擎=" + memRows.size();
        }
        List<String> memColumns = new ArrayList<>(memRows.isEmpty() ? List.<String>of()
                : projected(memRows.get(0)).keySet());
        if (!expected.columns().equals(memColumns)) {
            return "列不同: PG=" + expected.columns() + " 引擎=" + memColumns;
        }
        for (int r = 0; r < expected.rows().size(); r++) {
            List<String> expRow = expected.rows().get(r);
            Map<String, String> memRow = projected(memRows.get(r));
            for (int c = 0; c < expRow.size(); c++) {
                String column = expected.columns().get(c);
                String actualValue = memRow.get(column);
                if (!Objects.equals(expRow.get(c), actualValue)) {
                    return "第 " + (r + 1) + " 行 " + column + ": PG=" + trunc(expRow.get(c))
                            + " 引擎=" + trunc(actualValue);
                }
            }
        }
        return null;
    }

    /** 去掉不比较的列（OID、xmin 等），保持列顺序。 */
    private static Map<String, String> projected(Map<String, String> row) {
        Map<String, String> kept = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : row.entrySet()) {
            if (!isSkippedColumn(e.getKey())) kept.put(e.getKey(), e.getValue());
        }
        return kept;
    }

    /** 跑一条查询并与 PG 18.7 的快照比对。 */
    void compareQuery(String name, String sql, Connection memConn) {
        System.out.println("--- " + name + " ---");
        Expected expected = SNAPSHOT.get(name);
        if (expected == null) throw new AssertionError("PG18.7 快照里没有这条查询: " + name);

        List<Map<String, String>> memRows = runQuery(memConn, sql, "MEM");
        String difference = difference(expected, memRows);
        if (difference == null) {
            System.out.println("  OK (" + (memRows == null ? 0 : memRows.size()) + " rows)");
        } else {
            differing.add(name);
            System.out.println("  *** " + difference);
        }
        System.out.println();
    }

    /** 与 KNOWN_GAPS 比对：只能缩短，不能变长。 */
    void assertAgainstKnownGaps() {
        Set<String> observed = new TreeSet<>(differing);
        System.out.println("与 PG 18.7 有差异的查询 (" + observed.size() + "): " + observed);

        Set<String> unexpected = new TreeSet<>(observed);
        unexpected.removeAll(KNOWN_GAPS);
        Set<String> healed = new TreeSet<>(KNOWN_GAPS);
        healed.removeAll(observed);

        assertTrue(unexpected.isEmpty(),
                unexpected.size() + " 条查询与 PG 18.7 的差异不在已知清单里（新增差异）: " + unexpected);
        assertTrue(healed.isEmpty(),
                healed.size() + " 条已知差距已经不再复现，请从 KNOWN_GAPS 里删除: " + healed);
    }

    static List<Map<String, String>> runQuery(Connection conn, String sql, String label) {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int colCount = md.getColumnCount();
            List<Map<String, String>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, String> row = new LinkedHashMap<>();
                for (int c = 1; c <= colCount; c++) {
                    row.put(md.getColumnLabel(c), rs.getString(c));
                }
                rows.add(row);
            }
            return rows;
        } catch (SQLException e) {
            System.out.println("  " + label + " ERROR: " + e.getMessage().replaceAll("\\n", " ").substring(0, Math.min(200, e.getMessage().length())));
            return null;
        }
    }

    static void exec(Connection conn, String sql) throws SQLException {
        try (Statement s = conn.createStatement()) { s.execute(sql); }
    }

    static int getOid(Connection conn, String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static String trunc(String s) {
        if (s == null) return "null";
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
    }
}
