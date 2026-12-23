package com.memgres.client;

import com.memgres.core.Memgres;
import org.junit.jupiter.api.Test;

import java.sql.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端自省查询（扩展协议，PreparedStatement + 参数绑定）对照真实 PostgreSQL 18.7。
 *
 * <p>这个集合模拟客户端连上库之后立刻要问的东西：{@code version()}、{@code current_database}、
 * {@code pg_database}/{@code pg_roles}/{@code pg_namespace} 的列表、{@code pg_cast}、
 * {@code pg_type}、索引与约束的自省列、ACL 与注释的联合查询，全部按扩展协议绑定
 * {@code ?::oid} 参数执行。</p>
 *
 * <p><b>期望值来源。</b>{@link #PG187} 是 2026-12-10 在
 * {@code jdbc:postgresql://127.0.0.1:5432/postgres}（{@code PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)}，
 * 角色 {@code postgres}）上按同一批 SQL、同一批参数真实执行后采集的结果：{@code ## 查询名} 起块，
 * 块内第一行是列名（{@code |} 分隔），其后是数据行；{@code ((empty))} 零行、
 * {@code ((nocols:N))} N 行但没有可比较的列、{@code ((error))} PG 报错。
 * 值里 {@code \|}、{@code \\}、{@code \n} 是转义，{@code \N} 是 SQL NULL；
 * OID/{@code xmin}/版本串一类不稳定列在采集时就已剔除，与比对口径一致。</p>
 *
 * <p><b>为什么不再连库。</b>原来是 {@code main()} 驱动的对比打印，没有 pg 就只能人工看输出；
 * 现在期望值固化在类里，任何机器都能跑，{@link #KNOWN_GAPS} 记录采集时确认过、目前仍与 18.7
 * 不同的查询。这个集合只能缩短：出现新差异、或已知差距被修好，测试都会失败并要求更新清单。</p>
 *
 * <p>引擎由本类自己启动，端口交给系统分配，不需要事先手工起 memgres 或 PostgreSQL。</p>
 */
public class ClientPgCompareV2Pg187Test {

    /** 采集期望值时真实 PostgreSQL 的版本；改快照必须同步改这里。 */
    static final String PG_VERSION = "PostgreSQL 18.7 (Debian 18.7-1.pgdg13+5)";

    /** PG 18.7 的真实结果，按 {@code ## 查询名} 分块。 */
    private static final String PG187 = """
## 01_version
((nocols:1))
## 02_current_db
a|b
postgres|{public}
## 03_current_all
current_database|current_schema|current_user
postgres|public|postgres
## 04_show_txn_iso
transaction_isolation
read committed
## 05_show_datestyle
DateStyle
ISO, MDY
## 06_usesuper
usesuper
t
## 07_startup_time
((nocols:1))
## 08_pg_database
name|description|is_template|allow_connections|owner
postgres|default administrative connection database|f|t|postgres
template1|default template for new databases|t|t|postgres
template0|unmodifiable empty database|t|f|postgres
proxy-db|\\N|f|t|postgres
tflhigh_capture|\\N|f|t|postgres
## 09_pg_roles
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
## 10_pg_auth_members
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
## 11_pg_tablespace
name|owner|location|options|comment
pg_default|postgres||\\N|\\N
pg_global|postgres||\\N|\\N
regress_tblspace|postgres|pg_tblspc/57493|\\N|\\N
## 12_pg_namespace
name|description|owner
public|standard public schema|pg_database_owner
pg_catalog|system catalog schema|postgres
pg_toast|reserved schema for TOAST tables|postgres
information_schema|\\N|postgres
pg_temp_29|\\N|postgres
pg_toast_temp_29|\\N|postgres
## 13_pg_event_trigger
((empty))
## 14_pg_fdw
((empty))
## 15_pg_foreign_server
((empty))
## 16_pg_user_mapping
((empty))
## 17_pg_am
access_method_name|handler_name|access_method_type
heap|pg_catalog.heap_tableam_handler|t
btree|pg_catalog.bthandler|i
hash|pg_catalog.hashhandler|i
gist|pg_catalog.gisthandler|i
gin|pg_catalog.ginhandler|i
spgist|pg_catalog.spghandler|i
brin|pg_catalog.brinhandler|i
## 18_pg_extension
name|schema_name|available_updates
plpgsql|pg_catalog|{}
## 19_pg_language
name|trusted|handler|handlerschema|inline|inlineschema|validator|validatorschema
c|f|\\N|\\N|\\N|\\N|fmgr_c_validator|pg_catalog
internal|f|\\N|\\N|\\N|\\N|fmgr_internal_validator|pg_catalog
plpgsql|t|plpgsql_call_handler|pg_catalog|plpgsql_inline_handler|pg_catalog|plpgsql_validator|pg_catalog
sql|t|\\N|\\N|\\N|\\N|fmgr_sql_validator|pg_catalog
## 20_desc_global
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
## 21_acl_global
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
## 22_pg_cast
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
## 23_extension_depend
((nocols:4))
## 24_tablespace_db_acl
acl
\\N
\\N
\\N
\\N
{=c/postgres,postgres=CTc/postgres}
{=c/postgres,postgres=CTc/postgres}
\\N
\\N
## 25_timezone
name|is_dst
Etc/GMT|f
Pacific/Easter|t
Australia/Hobart|t
UYST|t
Europe/Helsinki|f
America/Argentina/Rio_Gallegos|f
ADT|t
GFT|f
America/Argentina/Tucuman|f
Etc/GMT-6|f
Africa/Niamey|f
Asia/Seoul|f
Africa/Windhoek|f
Asia/Manila|f
Europe/London|f
Europe/Bratislava|f
EASST|t
Asia/Kashgar|f
America/Antigua|f
America/Regina|f
America/Campo_Grande|f
IST|f
BDT|f
MDT|t
Africa/Juba|f
NUT|f
America/Porto_Velho|f
America/Fort_Nelson|f
America/Curacao|f
America/Virgin|f
America/Argentina/San_Luis|f
Europe/San_Marino|f
PONT|f
Atlantic/Azores|f
GAMT|f
WET|f
Asia/Kuwait|f
Africa/Maputo|f
BRA|f
Etc/GMT+11|f
Asia/Samarkand|f
Asia/Irkutsk|f
ACWST|f
Africa/Kampala|f
WADT|t
EEST|t
MET|f
Asia/Shanghai|f
America/Yakutat|f
Asia/Jayapura|f
UCT|f
MUT|f
America/North_Dakota/New_Salem|f
TOT|f
Australia/Eucla|f
America/Creston|f
America/Glace_Bay|f
Africa/Nairobi|f
Africa/Cairo|f
Indian/Maldives|f
GMT|f
AZST|f
America/Cayenne|f
Asia/Bahrain|f
Europe/Belgrade|f
Asia/Aden|f
America/Winnipeg|f
Pacific/Auckland|t
BORT|f
Etc/GMT+0|f
America/Puerto_Rico|f
America/Grenada|f
Asia/Ashgabat|f
America/Chicago|f
BNT|f
MART|f
Pacific/Tarawa|f
AMT|f
America/Vancouver|f
America/Santiago|t
VET|f
CHUT|f
VUT|f
Antarctica/DumontDUrville|f
Pacific/Port_Moresby|f
Asia/Pontianak|f
America/Guadeloupe|f
NOVST|f
Antarctica/Casey|f
Asia/Yakutsk|f
Pacific/Nauru|f
Africa/Bujumbura|f
Europe/Warsaw|f
Asia/Dhaka|f
Pacific/Norfolk|t
Etc/GMT-14|f
GALT|f
Asia/Nicosia|f
OMSST|f
HST|f
Asia/Brunei|f
America/Paramaribo|f
Asia/Dushanbe|f
Europe/Budapest|f
Asia/Ho_Chi_Minh|f
Asia/Ulaanbaatar|f
America/Montserrat|f
Europe/Lisbon|f
Arctic/Longyearbyen|f
Asia/Magadan|f
EDT|t
America/Merida|f
MMT|f
PYST|t
Africa/Douala|f
Africa/Blantyre|f
MAWT|f
KGT|f
ARST|f
Asia/Muscat|f
Asia/Novokuznetsk|f
Pacific/Niue|f
America/Martinique|f
EAST|t
KRAST|f
America/Nassau|f
Africa/Addis_Ababa|f
Antarctica/Davis|f
America/Inuvik|f
Africa/Ouagadougou|f
Europe/Gibraltar|f
YEKT|f
MESZ|t
PWT|f
America/Sitka|f
OMST|f
Africa/Harare|f
Asia/Omsk|f
Europe/Astrakhan|f
Pacific/Rarotonga|f
Asia/Macau|f
BTT|f
Australia/Currie|t
Africa/Khartoum|f
Africa/Gaborone|f
America/Kralendijk|f
America/Moncton|f
Africa/Abidjan|f
NFT|f
Pacific/Fakaofo|f
Australia/Sydney|t
Europe/Samara|f
MEZ|f
PMST|f
America/Maceio|f
FKST|f
Etc/GMT-0|f
America/Halifax|f
TVT|f
America/Porto_Acre|f
Antarctica/Macquarie|t
Pacific/Majuro|f
MPT|f
Europe/Andorra|f
Africa/Libreville|f
EAT|f
Africa/Malabo|f
FKT|f
UZT|f
Asia/Jerusalem|f
GET|f
America/Chihuahua|f
Pacific/Johnston|f
Africa/Lome|f
Europe/Tirane|f
Asia/Phnom_Penh|f
BOT|f
Atlantic/Madeira|f
Europe/Nicosia|f
Europe/Amsterdam|f
KGST|t
America/Grand_Turk|f
PET|f
America/Manaus|f
Etc/GMT-5|f
America/Ojinaga|f
America/Indiana/Marengo|f
Pacific/Yap|f
America/Miquelon|f
Asia/Hovd|f
Asia/Kolkata|f
Africa/Nouakchott|f
Etc/GMT+12|f
XJT|f
Etc/GMT+5|f
EETDST|t
Asia/Anadyr|f
Australia/Yancowinna|t
AZOT|f
Etc/GMT-13|f
Europe/Vaduz|f
TFT|f
GYT|f
Australia/Brisbane|f
Etc/GMT+1|f
ART|f
America/Coral_Harbour|f
Pacific/Apia|f
America/Panama|f
America/St_Lucia|f
Etc/GMT-11|f
TMT|f
ICT|f
Europe/Sofia|f
America/Whitehorse|f
CXT|f
America/Santo_Domingo|f
America/Kentucky/Monticello|f
Asia/Bangkok|f
America/Yellowknife|f
America/Asuncion|f
America/Sao_Paulo|f
Europe/Malta|f
America/Indiana/Petersburg|f
Pacific/Tahiti|f
AEST|f
Asia/Srednekolymsk|f
IDT|t
Pacific/Guadalcanal|f
America/Guatemala|f
Africa/Brazzaville|f
Asia/Makassar|f
Etc/GMT+2|f
Asia/Ust-Nera|f
Europe/Ulyanovsk|f
America/Ensenada|f
Asia/Pyongyang|f
Etc/GMT-1|f
PDT|t
ANAT|f
Etc/GMT+6|f
America/Scoresbysund|f
Etc/GMT-3|f
Pacific/Tongatapu|f
America/Indiana/Indianapolis|f
Europe/Athens|f
PMDT|t
Asia/Kathmandu|f
PST|f
NPT|f
WDT|t
Asia/Dili|f
America/Thule|f
UTC|f
Asia/Bishkek|f
Pacific/Midway|f
Pacific/Funafuti|f
Indian/Cocos|f
America/Argentina/Ushuaia|f
Europe/Minsk|f
America/Atka|f
America/Cancun|f
Europe/Vatican|f
Antarctica/Syowa|f
Europe/Luxembourg|f
CET|f
Africa/Mbabane|f
America/Bahia_Banderas|f
Africa/Maseru|f
Asia/Yerevan|f
Pacific/Fiji|f
Asia/Vladivostok|f
PETT|f
ULAT|f
America/Denver|f
Etc/GMT-12|f
Europe/Ljubljana|f
Asia/Riyadh|f
Pacific/Noumea|f
Etc/GMT+9|f
ACDT|t
Etc/GMT-7|f
LHST|f
IRT|f
YAKT|f
Asia/Tashkent|f
Africa/Johannesburg|f
America/Jamaica|f
VOLT|f
DAVT|f
Asia/Amman|f
Europe/Kaliningrad|f
Africa/Asmara|f
ACT|f
LHDT|t
America/Tegucigalpa|f
America/Belem|f
NOVT|f
FJST|t
Europe/Vienna|f
Atlantic/Stanley|f
America/Lower_Princes|f
America/Dominica|f
Europe/Riga|f
America/Danmarkshavn|f
Asia/Sakhalin|f
America/Caracas|f
WETDST|t
Indian/Mahe|f
Asia/Taipei|f
America/Coyhaique|f
Africa/Porto-Novo|f
Asia/Tehran|f
JAYT|f
COT|f
Europe/Tallinn|f
Atlantic/Faroe|f
CST|f
America/Cuiaba|f
FNT|f
Indian/Mayotte|f
America/Indiana/Tell_City|f
Asia/Kuala_Lumpur|f
Atlantic/Cape_Verde|f
Africa/Ceuta|f
America/Metlakatla|f
Atlantic/Reykjavik|f
Australia/Broken_Hill|t
Asia/Kamchatka|f
Africa/Kigali|f
SADT|t
AKDT|t
Atlantic/South_Georgia|f
America/Barbados|f
Europe/Dublin|t
Factory|f
Asia/Krasnoyarsk|f
Asia/Novosibirsk|f
Asia/Aqtau|f
Antarctica/Rothera|f
MSD|t
Africa/Lubumbashi|f
Z|f
Australia/Lindeman|f
Etc/GMT+7|f
AESST|t
NST|f
Pacific/Kiritimati|f
America/Monterrey|f
Asia/Qyzylorda|f
America/Recife|f
Europe/Berlin|f
Asia/Yangon|f
America/Boa_Vista|f
CHADT|t
America/Indiana/Knox|f
America/Eirunepe|f
UYT|f
Etc/GMT-8|f
America/Noronha|f
Asia/Kuching|f
America/Juneau|f
Africa/Mogadishu|f
America/Cayman|f
AFT|f
Asia/Tokyo|f
Europe/Saratov|f
Europe/Tiraspol|f
Africa/El_Aaiun|f
CCT|f
WAT|f
Pacific/Guam|f
Asia/Baghdad|f
CLT|t
Atlantic/St_Helena|f
Indian/Antananarivo|f
BDST|t
AZT|f
America/Anguilla|f
America/Argentina/Mendoza|f
Etc/GMT-10|f
Africa/Conakry|f
America/Mazatlan|f
LINT|f
EGST|t
Etc/GMT+10|f
Europe/Zurich|f
Europe/Skopje|f
America/Cambridge_Bay|f
Asia/Istanbul|f
Antarctica/Troll|f
America/Adak|f
Pacific/Palau|f
KDT|t
Pacific/Galapagos|f
America/Havana|t
Europe/Madrid|f
Africa/Bamako|f
BST|t
AMST|f
MVT|f
America/Santa_Isabel|f
Europe/Moscow|f
Etc/GMT-4|f
Africa/Kinshasa|f
Asia/Oral|f
TKT|f
America/Managua|f
Pacific/Honolulu|f
Africa/Tripoli|f
Asia/Gaza|f
America/Santarem|f
MUST|t
METDST|t
America/Tijuana|f
Asia/Baku|f
Asia/Hebron|f
Pacific/Wake|f
Europe/Kirov|f
NDT|t
America/Argentina/Salta|f
CLST|t
Europe/Volgograd|f
Europe/Simferopol|f
America/St_Johns|f
Asia/Thimphu|f
ANAST|f
Africa/Dakar|f
CKT|f
America/Iqaluit|f
Pacific/Kosrae|f
America/North_Dakota/Center|f
Africa/Accra|f
America/Detroit|f
FJT|f
Indian/Kerguelen|f
Europe/Mariehamn|f
Africa/Lusaka|f
America/St_Barthelemy|f
America/Lima|f
America/Fortaleza|f
Africa/Ndjamena|f
America/Shiprock|f
America/Mexico_City|f
Etc/GMT+3|f
Pacific/Bougainville|f
America/New_York|f
TJT|f
CEST|t
Africa/Luanda|f
Etc/UCT|f
Asia/Damascus|f
Asia/Atyrau|f
America/Montreal|f
EGT|f
AKST|f
Europe/Busingen|f
Asia/Aqtobe|f
Europe/Prague|f
Europe/Isle_of_Man|f
Australia/Darwin|f
Atlantic/Bermuda|f
America/Aruba|f
IRKST|f
Indian/Christmas|f
Asia/Beirut|f
YAPT|f
Africa/Timbuktu|f
Asia/Vientiane|f
FET|f
America/Argentina/La_Rioja|f
AZOST|t
America/Argentina/Jujuy|f
PKST|t
Europe/Copenhagen|f
EST|f
CHAST|f
Africa/Bangui|f
America/Anchorage|f
America/Port_of_Spain|f
KST|f
Antarctica/Palmer|f
Asia/Tbilisi|f
TRUT|f
America/Nuuk|f
America/Pangnirtung|f
ACSST|t
Atlantic/Jan_Mayen|f
America/Indiana/Vevay|f
YEKST|t
VLAST|f
Europe/Belfast|f
Asia/Urumqi|f
Asia/Barnaul|f
America/Argentina/Cordoba|f
Asia/Khandyga|f
America/Resolute|f
Australia/Adelaide|t
AWST|f
Africa/Monrovia|f
Africa/Lagos|f
Europe/Oslo|f
localtime|f
Asia/Chita|f
America/Marigot|f
America/Thunder_Bay|f
Pacific/Pago_Pago|f
LKT|f
America/Bogota|f
Indian/Mauritius|f
America/Dawson_Creek|f
Antarctica/Vostok|f
America/Tortola|f
America/Guyana|f
CDT|t
LIGT|f
America/Los_Angeles|f
Australia/Lord_Howe|t
America/Ciudad_Juarez|f
America/Araguaina|f
Asia/Dubai|f
America/Dawson|f
CETDST|t
Europe/Guernsey|f
America/Nipigon|f
SGT|f
PHT|f
Etc/GMT0|f
Asia/Famagusta|f
IOT|f
SAST|f
Atlantic/Canary|f
Australia/Canberra|t
America/Bahia|f
America/Goose_Bay|f
Europe/Bucharest|f
Asia/Kabul|f
posixrules|f
Etc/Zulu|f
America/Toronto|f
BRT|f
PETST|f
FNST|t
MSK|f
Africa/Algiers|f
Asia/Almaty|f
Australia/Melbourne|t
Europe/Istanbul|f
America/Punta_Arenas|f
America/North_Dakota/Beulah|f
Etc/GMT-9|f
Pacific/Saipan|f
UT|f
AST|f
America/Rankin_Inlet|f
America/St_Vincent|f
SCT|f
America/Matamoros|f
Indian/Reunion|f
MYT|f
Asia/Yekaterinburg|f
Asia/Hong_Kong|f
America/Blanc-Sablon|f
KRAT|f
Europe/Brussels|f
Europe/Vilnius|f
Europe/Monaco|f
Pacific/Pohnpei|f
America/Argentina/Catamarca|f
Africa/Dar_es_Salaam|f
NZT|f
AEDT|t
Europe/Kyiv|f
ACST|f
Asia/Chongqing|f
Europe/Stockholm|f
America/Menominee|f
Europe/Sarajevo|f
Asia/Karachi|f
CADT|t
VLAT|f
NZDT|t
PGT|f
America/St_Kitts|f
Indian/Comoro|f
America/Edmonton|f
America/Phoenix|f
PYT|f
GEST|f
JST|f
Pacific/Samoa|f
Asia/Colombo|f
Europe/Chisinau|f
Europe/Jersey|f
Australia/Perth|f
Indian/Chagos|f
Africa/Casablanca|f
America/Guayaquil|f
TAHT|f
Pacific/Wallis|f
MHT|f
Europe/Zagreb|f
America/Kentucky/Louisville|f
America/Swift_Current|f
America/St_Thomas|f
America/Argentina/San_Juan|f
WFT|f
America/Port-au-Prince|f
CAST|f
GILT|f
Pacific/Chuuk|f
America/Hermosillo|f
AWSST|t
Africa/Banjul|f
IRKT|f
HKT|f
Africa/Freetown|f
America/Belize|f
Pacific/Kanton|f
Pacific/Chatham|t
Etc/Greenwich|f
America/Argentina/Buenos_Aires|f
RET|f
Asia/Qatar|f
Etc/GMT-2|f
Pacific/Efate|f
America/La_Paz|f
Asia/Tomsk|f
Antarctica/Mawson|f
Etc/UTC|f
Antarctica/McMurdo|t
MAGT|f
MEST|t
WAKT|f
ULAST|t
LMT|f
Etc/GMT+8|f
WGST|t
BRST|t
Africa/Bissau|f
America/Boise|f
Africa/Sao_Tome|f
Asia/Jakarta|f
America/Montevideo|f
Asia/Tel_Aviv|f
EET|f
Europe/Podgorica|f
America/Rainy_River|f
America/Indiana/Vincennes|f
Africa/Tunis|f
Asia/Harbin|f
America/El_Salvador|f
WGT|f
KOST|f
America/Rio_Branco|f
ALMT|f
ZULU|f
MST|f
America/Nome|f
Etc/GMT+4|f
Europe/Rome|f
America/Atikokan|f
WAST|f
Europe/Paris|f
Pacific/Pitcairn|f
Asia/Qostanay|f
MAGST|f
YAKST|f
Pacific/Kwajalein|f
Asia/Singapore|f
PKT|f
Africa/Djibouti|f
Pacific/Marquesas|f
DDUT|f
America/Costa_Rica|f
Etc/Universal|f
UZST|t
ALMST|t
NZST|f
America/Indiana/Winamac|f
Pacific/Gambier|f
## 26_pg_locks
((empty))
## 27_txid
((nocols:1))
## 28_big_union_oids
kind
r
S
r
r
r
T
T
## 29_big_union_names
kind|name
r|rv_t
S|users_user_id_seq
r|users
r|proxy_complex_crud_test
r|order_by_check
T|sync_pct
T|sync_color
## 30_proc_args
((empty))
## 31_column_names
kind|position|name
r|5|qty
r|12|blob
r|11|payload
r|10|tags
r|9|uid
r|8|created_at
r|7|flag
r|6|total
r|1|id
r|2|name
r|3|price
r|4|ratio
r|12|blob
r|4|ratio
r|5|qty
r|6|total
r|7|flag
r|8|created_at
r|9|uid
r|10|tags
r|11|payload
r|1|id
r|2|name
r|3|price
r|1|id
r|3|v2
r|2|v
r|6|u
r|5|ts
r|4|name
r|1|user_id
r|2|username
## 32_sequence_listing
sequence_name|data_type|start_value|inc_value|min_value|max_value|cache_size|cycle_option|owner
users_user_id_seq|integer|1|1|1|2147483647|1|f|postgres
## 33_type_listing
type_name|type_sub_kind|type_category|type_def|dimensions_number|default_expression|mandatory|owner
sync_color|e|E|\\N|0|\\N|f|postgres
sync_pct|d|N|integer|0|0|f|postgres
## 34_table_listing
table_kind|table_name|options|persistence|ancestors|successors|is_partition|partition_key|partition_expression|owner
r|proxy_complex_crud_test|\\N|p|\\N|\\N|f|\\N|\\N|postgres
r|order_by_check|\\N|p|\\N|\\N|f|\\N|\\N|postgres
r|rv_t|\\N|p|\\N|\\N|f|\\N|\\N|postgres
r|users|\\N|p|\\N|\\N|f|\\N|\\N|postgres
## 35_foreign_table
((empty))
## 36_type_resolution
((empty))
## 37_routine_listing
((empty))
## 38_aggregate_listing
((empty))
## 39_operator_listing
((empty))
## 40_collation_listing
((empty))
## 41_opclass_listing
((empty))
## 42_opfamily_listing
((empty))
## 43_amop_oids
((empty))
## 44_amop_listing
((empty))
## 45_amproc_oids
((empty))
## 46_amproc_listing
((empty))
## 47_column_listing
column_position|column_name|type_mod|dimensions_number|type_spec|mandatory|column_default_expression|column_is_inherited|options|column_is_dropped|identity_kind|generated
1|id|-1|0|integer|t|\\N|f|\\N|f||
2|name|-1|0|text|f|\\N|f|\\N|f||
3|price|786438|0|numeric(12,2)|f|\\N|f|\\N|f||
4|ratio|-1|0|double precision|f|\\N|f|\\N|f||
5|qty|-1|0|smallint|f|\\N|f|\\N|f||
6|total|-1|0|bigint|f|\\N|f|\\N|f||
7|flag|-1|0|boolean|f|\\N|f|\\N|f||
8|created_at|-1|0|timestamp with time zone|f|\\N|f|\\N|f||
9|uid|-1|0|uuid|f|\\N|f|\\N|f||
10|tags|-1|1|text[]|f|\\N|f|\\N|f||
11|payload|-1|0|jsonb|f|\\N|f|\\N|f||
12|blob|-1|0|bytea|f|\\N|f|\\N|f||
1|id|-1|0|integer|t|\\N|f|\\N|f||
2|name|-1|0|text|f|\\N|f|\\N|f||
3|price|786438|0|numeric(12,2)|f|\\N|f|\\N|f||
4|ratio|-1|0|double precision|f|\\N|f|\\N|f||
5|qty|-1|0|smallint|f|\\N|f|\\N|f||
6|total|-1|0|bigint|f|\\N|f|\\N|f||
7|flag|-1|0|boolean|f|\\N|f|\\N|f||
8|created_at|-1|0|timestamp with time zone|f|\\N|f|\\N|f||
9|uid|-1|0|uuid|f|\\N|f|\\N|f||
10|tags|-1|1|text[]|f|\\N|f|\\N|f||
11|payload|-1|0|jsonb|f|\\N|f|\\N|f||
12|blob|-1|0|bytea|f|\\N|f|\\N|f||
1|id|-1|0|bigint|t|\\N|f|\\N|f||
2|v|-1|0|bigint|t|\\N|f|\\N|f||
3|v2|-1|0|bigint|f|\\N|f|\\N|f||
4|name|36|0|character varying(32)|f|\\N|f|\\N|f||
5|ts|-1|0|timestamp without time zone|f|\\N|f|\\N|f||
6|u|-1|0|uuid|f|\\N|f|\\N|f||
1|user_id|-1|0|integer|t|nextval('users_user_id_seq'::regclass)|f|\\N|f||
2|username|-1|0|text|f|\\N|f|\\N|f||
## 48_index_oids
indexrelid
197262
197246
202342
202344
202577
## 49_index_listing
table_kind|index_name|is_unique|is_primary|nulls_not_distinct|condition|ancestors
r|order_by_check_pkey|t|t|f|\\N|\\N
r|proxy_complex_crud_test_pkey|t|t|f|\\N|\\N
r|rv_t_pkey|t|t|f|\\N|\\N
r|rv_t_v2_idx|f|f|f|\\N|\\N
r|users_pkey|t|t|f|\\N|\\N
## 50_index_columns
col_idx|in_key|column_position|column_options|collation|collation_schema|collation_str|opclass|opclass_schema|opclass_str|expression|can_order
1|t|1|0|0|\\N|\\N|1978|\\N|\\N|\\N|t
1|t|1|0|0|\\N|\\N|1978|\\N|\\N|\\N|t
1|t|1|0|0|\\N|\\N|3124|\\N|\\N|\\N|t
1|t|3|0|0|\\N|\\N|3124|\\N|\\N|\\N|t
1|t|1|0|0|\\N|\\N|1978|\\N|\\N|\\N|t
## 51_constraint_oids
((nocols:9))
## 52_constraint_listing
table_kind|con_name|con_kind|con_columns|is_deferrable|is_init_deferred|on_update|on_delete|no_inherit|con_expression|ref_columns|excl_operators|excl_operators_str
r|pg_proc_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_proc_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_proc_proname_args_nsp_index|u|{2,20,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_type_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_type_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_type_typname_nsp_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_attribute_relid_attnam_index|u|{1,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_attribute_attrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_attribute_attnum_not_null|n|{5}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_attribute_relid_attnum_index|p|{1,5}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_class_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_class_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_class_relname_nsp_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_attrdef_adrelid_adnum_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_attrdef_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_attrdef_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_constraint_conrelid_contypid_conname_index|u|{9,10,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_constraint_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_constraint_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_inherits_inhrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_inherits_inhseqno_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_inherits_relid_seqno_index|p|{1,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_index_indexrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_index_indexrelid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_operator_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_operator_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_operator_oprname_l_r_n_index|u|{2,8,9,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_opfamily_am_name_nsp_index|u|{2,3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_opfamily_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_opfamily_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_opclass_am_name_nsp_index|u|{2,3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_opclass_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_opclass_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_am_name_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_am_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_am_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_amop_fam_strat_index|u|{2,3,4,5}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_amop_opr_fam_index|u|{7,6,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_amop_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_amop_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_amproc_fam_proc_index|u|{2,3,4,5}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_amproc_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_amproc_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_language_name_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_language_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_language_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_largeobject_metadata_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_largeobject_metadata_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_largeobject_loid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_largeobject_pageno_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_largeobject_loid_pn_index|p|{1,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_aggregate_aggfnoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_aggregate_fnoid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_statistic_starelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_staattnum_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_stainherit_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_relid_att_inh_index|p|{1,2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_statistic_ext_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_ext_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_statistic_ext_name_index|u|{3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_statistic_ext_data_stxoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_ext_data_stxdinherit_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_statistic_ext_data_stxoid_inh_index|p|{1,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_rewrite_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_rewrite_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_rewrite_rel_rulename_index|u|{3,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_trigger_tgrelid_tgname_index|u|{2,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_trigger_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_trigger_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_event_trigger_evtname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_event_trigger_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_event_trigger_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_description_objoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_description_classoid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_description_objsubid_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_description_o_c_o_index|p|{1,2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_cast_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_cast_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_cast_source_target_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_enum_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_enum_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_enum_typid_label_index|u|{2,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_enum_typid_sortorder_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_namespace_nspname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_namespace_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_namespace_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_conversion_default_index|u|{3,5,6,1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_conversion_name_nsp_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_conversion_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_conversion_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_database_datname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_database_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_database_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_db_role_setting_setdatabase_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_db_role_setting_setrole_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_db_role_setting_databaseid_rol_index|p|{1,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_tablespace_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_tablespace_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_tablespace_spcname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_authid_rolname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_authid_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_authid_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_auth_members_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_auth_members_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_auth_members_role_member_index|u|{2,3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_auth_members_member_role_index|u|{3,2,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_shdescription_objoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_shdescription_classoid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_shdescription_o_c_index|p|{1,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_config_cfgname_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_config_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_config_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_config_map_mapcfg_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_config_map_maptokentype_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_config_map_mapseqno_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_config_map_index|p|{1,2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_dict_dictname_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_dict_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_dict_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_parser_prsname_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_parser_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_parser_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_template_tmplname_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_ts_template_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_ts_template_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_extension_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_extension_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_extension_name_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_foreign_data_wrapper_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_foreign_data_wrapper_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_foreign_data_wrapper_name_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_foreign_server_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_foreign_server_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_foreign_server_name_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_user_mapping_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_user_mapping_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_user_mapping_user_server_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_foreign_table_ftrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_foreign_table_relid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_policy_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_policy_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_policy_polrelid_polname_index|u|{3,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_replication_origin_roident_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_replication_origin_roiident_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_replication_origin_roname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_default_acl_role_nsp_obj_index|u|{2,3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_default_acl_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_default_acl_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_init_privs_objoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_init_privs_classoid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_init_privs_objsubid_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_init_privs_o_c_o_index|p|{1,2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_seclabel_objoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_seclabel_classoid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_seclabel_objsubid_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_seclabel_provider_not_null|n|{4}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_seclabel_object_index|p|{1,2,3,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_shseclabel_objoid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_shseclabel_classoid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_shseclabel_provider_not_null|n|{3}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_shseclabel_object_index|p|{1,2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_collation_name_enc_nsp_index|u|{2,7,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_collation_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_collation_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_parameter_acl_parname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_parameter_acl_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_parameter_acl_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_partitioned_table_partrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_partitioned_table_partrelid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_range_rngtypid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_range_rngtypid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_range_rngmultitypid_index|u|{3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_transform_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_transform_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_transform_type_lang_index|u|{2,3}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_sequence_seqrelid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_sequence_seqrelid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_publication_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_pubname_index|u|{2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_namespace_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_publication_namespace_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_namespace_pnnspid_pnpubid_index|u|{3,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_rel_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_publication_rel_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_publication_rel_prrelid_prpubid_index|u|{3,2}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_subscription_oid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_subscription_oid_index|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_subscription_subname_index|u|{2,4}|f|f| | |t|\\N|\\N|\\N|{}
r|pg_subscription_rel_srrelid_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_subscription_rel_srsubid_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|pg_subscription_rel_srrelid_srsubid_index|p|{2,1}|f|f| | |t|\\N|\\N|\\N|{}
r|order_by_check_id_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|order_by_check_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|rv_t_id_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|rv_t_v_not_null|n|{2}|f|f| | |f|\\N|\\N|\\N|{}
r|rv_t_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|proxy_complex_crud_test_id_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|proxy_complex_crud_test_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
r|users_user_id_not_null|n|{1}|f|f| | |f|\\N|\\N|\\N|{}
r|users_pkey|p|{1}|f|f| | |t|\\N|\\N|\\N|{}
## 53_pg_type_elem
((empty))
## 54_rewrite_oids
((empty))
## 55_rule_listing
((empty))
## 56_policy_oids
((empty))
## 57_policy_listing
((empty))
## 58_trigger_oids
((empty))
## 59_trigger_listing
((empty))
## 60_description_oids
((empty))
## 61_description_full
((empty))
## 62_acl_schema
acl
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
\\N
## 63_attr_acl
attr_position|acl
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
7|\\N
8|\\N
9|\\N
10|\\N
11|\\N
12|\\N
1|\\N
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
7|\\N
8|\\N
9|\\N
10|\\N
11|\\N
12|\\N
1|\\N
1|\\N
2|\\N
3|\\N
4|\\N
5|\\N
6|\\N
1|\\N
1|\\N
1|\\N
2|\\N
3|\\N
1|\\N
2|\\N
1|\\N
## 64_depend_seq
((nocols:1))
## 65_view_listing
((empty))
## 66_rule_source
((empty))
## 67_routine_source
((empty))
""";

    /** 与 PG 18.7 仍有差距的查询（采集时逐条确认），只能删除不能新增。 */
    private static final Set<String> KNOWN_GAPS = new TreeSet<>(List.of(
            "02_current_db",
            "03_current_all",
            "08_pg_database",
            "09_pg_roles",
            "10_pg_auth_members",
            "11_pg_tablespace",
            "12_pg_namespace",
            "18_pg_extension",
            "20_desc_global",
            "21_acl_global",
            "22_pg_cast",
            "24_tablespace_db_acl",
            "25_timezone",
            "28_big_union_oids",
            "29_big_union_names",
            "31_column_names",
            "32_sequence_listing",
            "33_type_listing",
            "34_table_listing",
            "47_column_listing",
            "48_index_oids",
            "49_index_listing",
            "50_index_columns",
            "51_constraint_oids",
            "52_constraint_listing",
            "62_acl_schema",
            "63_attr_acl"
));

    /** 解析后的快照：查询名 → 期望结果。 */
    private static final Map<String, Expected> SNAPSHOT = parse(PG187);

    static int totalOk = 0;
    static int totalDiff = 0;
    static int totalMemErr = 0;
    static int totalBothErr = 0;
    static final List<String> diffQueries = new ArrayList<>();

    /** 一条查询在 PG 18.7 上的期望：列名、数据行，或 empty / nocols / error 三种标记。 */
    record Expected(List<String> columns, List<List<String>> rows, String marker) {
        boolean isEmpty() { return "empty".equals(marker); }
        boolean hasNoColumns() { return "nocols".equals(marker); }
        boolean isError() { return "error".equals(marker); }
    }

    @Test
    void runComparison() throws Exception {
        // Start Memgres
        Memgres memgres = Memgres.builder().port(0).build().start();
        String memUrl = memgres.getJdbcUrl(); // No preferQueryMode=simple
        Connection memConn = DriverManager.getConnection(memUrl, memgres.getUser(), "");
        memConn.setAutoCommit(true);

        // Connect to PG 18 (no preferQueryMode=simple)
        // Setup: create same table on both
        execSafe(memConn, "CREATE TABLE users (user_id serial PRIMARY KEY, username text)");

        // Get namespace OIDs for public schema
        int memNsOid = getOid(memConn, "SELECT oid FROM pg_namespace WHERE nspname = 'public'");
        // Get namespace OIDs for pg_catalog
        int memCatOid = getOid(memConn, "SELECT oid FROM pg_namespace WHERE nspname = 'pg_catalog'");
        // Get txid from each
        String memTxid = getStr(memConn, "select case when pg_catalog.pg_is_in_recovery() then null else (pg_catalog.txid_current() % 4294967296)::varchar::bigint end as current_txid");
        System.out.println("\n=== Client Query Comparison V2: Memgres vs PG 18 (Extended Protocol) ===\n");

        // =====================================================================
        // GLOBAL QUERIES (no parameters)
        // =====================================================================

        // 1. version
        comparePs("01_version",
                "select version()",
                memConn, new Object[]{}, new Object[]{});

        // 2. current_db
        comparePs("02_current_db",
                "select current_database() as a, current_schemas(false) as b",
                memConn, new Object[]{}, new Object[]{});

        // 3. current_all
        comparePs("03_current_all",
                "select current_database(), current_schema(), current_user",
                memConn, new Object[]{}, new Object[]{});

        // 4. show_txn_iso
        comparePs("04_show_txn_iso",
                "SHOW TRANSACTION ISOLATION LEVEL",
                memConn, new Object[]{}, new Object[]{});

        // 5. show_datestyle
        comparePs("05_show_datestyle",
                "show DateStyle",
                memConn, new Object[]{}, new Object[]{});

        // 6. usesuper
        comparePs("06_usesuper",
                "select usesuper from pg_user where usename = current_user",
                memConn, new Object[]{}, new Object[]{});

        // 7. startup_time
        comparePs("07_startup_time",
                "select round(extract(epoch from pg_postmaster_start_time() at time zone 'UTC')) as startup_time",
                memConn, new Object[]{}, new Object[]{});

        // 8. pg_database
        comparePs("08_pg_database",
                "select N.oid::bigint as id, datname as name, D.description, datistemplate as is_template, " +
                "datallowconn as allow_connections, pg_catalog.pg_get_userbyid(N.datdba) as \"owner\" " +
                "from pg_catalog.pg_database N left join pg_catalog.pg_shdescription D on N.oid = D.objoid " +
                "order by case when datname = pg_catalog.current_database() then -1::bigint else N.oid::bigint end",
                memConn, new Object[]{}, new Object[]{});

        // 9. pg_roles
        comparePs("09_pg_roles",
                "select R.oid::bigint as role_id, rolname as role_name, " +
                "rolsuper is_super, rolinherit is_inherit, " +
                "rolcreaterole can_createrole, rolcreatedb can_createdb, " +
                "rolcanlogin can_login, rolreplication is_replication, " +
                "rolconnlimit conn_limit, rolvaliduntil valid_until, " +
                "rolbypassrls bypass_rls, rolconfig config, " +
                "D.description " +
                "from pg_catalog.pg_roles R left join pg_catalog.pg_shdescription D on D.objoid = R.oid",
                memConn, new Object[]{}, new Object[]{});

        // 10. pg_auth_members
        comparePs("10_pg_auth_members",
                "select member id, roleid role_id, admin_option from pg_catalog.pg_auth_members order by id, roleid::text",
                memConn, new Object[]{}, new Object[]{});

        // 11. pg_tablespace
        comparePs("11_pg_tablespace",
                "select T.oid::bigint as id, T.spcname as name, " +
                "T.xmin as state_number, pg_catalog.pg_get_userbyid(T.spcowner) as owner, " +
                "pg_catalog.pg_tablespace_location(T.oid) as location, " +
                "T.spcoptions as options, D.description as comment " +
                "from pg_catalog.pg_tablespace T left join pg_catalog.pg_shdescription D on D.objoid = T.oid",
                memConn, new Object[]{}, new Object[]{});

        // 12. pg_namespace
        comparePs("12_pg_namespace",
                "select N.oid::bigint as id, N.xmin as state_number, nspname as name, D.description, " +
                "pg_catalog.pg_get_userbyid(N.nspowner) as \"owner\" " +
                "from pg_catalog.pg_namespace N left join pg_catalog.pg_description D on N.oid = D.objoid " +
                "order by case when nspname = pg_catalog.current_schema() then -1::bigint else N.oid::bigint end",
                memConn, new Object[]{}, new Object[]{});

        // 13. pg_event_trigger
        comparePs("13_pg_event_trigger",
                "select t.oid as id, t.xmin as state_number, t.evtname as name, t.evtevent as event, " +
                "t.evtfoid as routine_id, pg_catalog.pg_get_userbyid(t.evtowner) as owner, " +
                "t.evttags as tags, case when t.evtenabled = 'D' then 1 else 0 end as is_disabled " +
                "from pg_catalog.pg_event_trigger t",
                memConn, new Object[]{}, new Object[]{});

        // 14. pg_fdw
        comparePs("14_pg_fdw",
                "select fdw.oid as id, fdw.xmin as state_number, fdw.fdwname as name, " +
                "pr.proname as handler, nspc.nspname as handler_schema, " +
                "pr2.proname as validator, nspc2.nspname as validator_schema, " +
                "fdw.fdwoptions as options, pg_catalog.pg_get_userbyid(fdw.fdwowner) as \"owner\" " +
                "from pg_catalog.pg_foreign_data_wrapper fdw " +
                "left outer join pg_catalog.pg_proc pr on fdw.fdwhandler = pr.oid " +
                "left outer join pg_catalog.pg_namespace nspc on pr.pronamespace = nspc.oid " +
                "left outer join pg_catalog.pg_proc pr2 on fdw.fdwvalidator = pr2.oid " +
                "left outer join pg_catalog.pg_namespace nspc2 on pr2.pronamespace = nspc2.oid",
                memConn, new Object[]{}, new Object[]{});

        // 15. pg_foreign_server
        comparePs("15_pg_foreign_server",
                "select srv.oid as id, srv.srvfdw as fdw_id, srv.xmin as state_number, " +
                "srv.srvname as name, srv.srvtype as type, srv.srvversion as version, " +
                "srv.srvoptions as options, pg_catalog.pg_get_userbyid(srv.srvowner) as \"owner\" " +
                "from pg_catalog.pg_foreign_server srv",
                memConn, new Object[]{}, new Object[]{});

        // 16. pg_user_mapping
        comparePs("16_pg_user_mapping",
                "select oid as id, umserver as server_id, " +
                "case when umuser = 0 then null else pg_catalog.pg_get_userbyid(umuser) end as \"user\", " +
                "umoptions as options from pg_catalog.pg_user_mapping order by server_id",
                memConn, new Object[]{}, new Object[]{});

        // 17. pg_am
        comparePs("17_pg_am",
                "select A.oid as access_method_id, A.xmin as state_number, " +
                "A.amname as access_method_name, " +
                "A.amhandler::oid as handler_id, " +
                "pg_catalog.quote_ident(N.nspname) || '.' || pg_catalog.quote_ident(P.proname) as handler_name, " +
                "A.amtype as access_method_type " +
                "from pg_am A join pg_proc P on A.amhandler::oid = P.oid " +
                "join pg_namespace N on P.pronamespace = N.oid",
                memConn, new Object[]{}, new Object[]{});

        // 18. pg_extension
        comparePs("18_pg_extension",
                "select E.oid as id, E.xmin as state_number, extname as name, " +
                "extversion as version, extnamespace as schema_id, nspname as schema_name, " +
                "array(select unnest from unnest(available_versions) where unnest > extversion) as available_updates " +
                "from pg_catalog.pg_extension E " +
                "join pg_namespace N on E.extnamespace = N.oid " +
                "left join (select name, array_agg(version) as available_versions " +
                "from pg_available_extension_versions() group by name) V on E.extname = V.name",
                memConn, new Object[]{}, new Object[]{});

        // 19. pg_language
        comparePs("19_pg_language",
                "select l.oid as id, l.xmin state_number, lanname as name, lanpltrusted as trusted, " +
                "h.proname as handler, hs.nspname as handlerSchema, " +
                "i.proname as inline, isc.nspname as inlineSchema, " +
                "v.proname as validator, vs.nspname as validatorSchema " +
                "from pg_catalog.pg_language l " +
                "left join pg_catalog.pg_proc h on h.oid = lanplcallfoid " +
                "left join pg_catalog.pg_namespace hs on hs.oid = h.pronamespace " +
                "left join pg_catalog.pg_proc i on i.oid = laninline " +
                "left join pg_catalog.pg_namespace isc on isc.oid = i.pronamespace " +
                "left join pg_catalog.pg_proc v on v.oid = lanvalidator " +
                "left join pg_catalog.pg_namespace vs on vs.oid = v.pronamespace " +
                "order by lanname",
                memConn, new Object[]{}, new Object[]{});

        // 20. desc_global
        comparePs("20_desc_global",
                "select D.objoid id, case " +
                "when 'pg_catalog.pg_event_trigger'::regclass = classoid then 'T' " +
                "when 'pg_catalog.pg_am'::regclass = classoid then 'A' " +
                "when 'pg_catalog.pg_cast'::regclass = classoid then 'C' " +
                "when 'pg_catalog.pg_foreign_data_wrapper'::regclass = classoid then 'W' " +
                "when 'pg_catalog.pg_foreign_server'::regclass = classoid then 'S' " +
                "when 'pg_catalog.pg_language'::regclass = classoid then 'L' " +
                "when 'pg_catalog.pg_extension'::regclass = classoid then 'E' " +
                "end as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D " +
                "where classoid in ( " +
                "'pg_catalog.pg_event_trigger'::regclass, " +
                "'pg_catalog.pg_am'::regclass, " +
                "'pg_catalog.pg_cast'::regclass, " +
                "'pg_catalog.pg_foreign_data_wrapper'::regclass, " +
                "'pg_catalog.pg_foreign_server'::regclass, " +
                "'pg_catalog.pg_language'::regclass, " +
                "'pg_catalog.pg_extension'::regclass )",
                memConn, new Object[]{}, new Object[]{});

        // 21. acl_global
        comparePs("21_acl_global",
                "select T.oid as object_id, T.fdwacl as acl from pg_catalog.pg_foreign_data_wrapper T " +
                "union all select T.oid as object_id, T.lanacl as acl from pg_catalog.pg_language T " +
                "union all select T.oid as object_id, T.nspacl as acl from pg_catalog.pg_namespace T " +
                "union all select T.oid as object_id, T.srvacl as acl from pg_catalog.pg_foreign_server T",
                memConn, new Object[]{}, new Object[]{});

        // 22. pg_cast
        comparePs("22_pg_cast",
                "select C.oid, C.xmin as state_number, C.castsource as castsource_id, " +
                "pg_catalog.quote_ident(SN.nspname) || '.' || pg_catalog.quote_ident(S.typname) as castsource_name, " +
                "C.casttarget as casttarget_id, " +
                "pg_catalog.quote_ident(TN.nspname) || '.' || pg_catalog.quote_ident(T.typname) as casttarget_name, " +
                "C.castfunc as castfunc_id, " +
                "pg_catalog.quote_ident(FN.nspname) || '.' || pg_catalog.quote_ident(F.proname) as castfunc_name, " +
                "C.castcontext, C.castmethod " +
                "from pg_cast C " +
                "left outer join pg_proc F on C.castfunc::oid = F.oid " +
                "left outer join pg_namespace FN on F.pronamespace = FN.oid " +
                "join pg_type S on C.castsource::oid = S.oid " +
                "join pg_namespace SN on S.typnamespace = SN.oid " +
                "join pg_type T on C.casttarget::oid = T.oid " +
                "join pg_namespace TN on T.typnamespace = TN.oid",
                memConn, new Object[]{}, new Object[]{});

        // 23. extension_depend
        comparePs("23_extension_depend",
                "select E.oid as extension_id, D.objid as member_id " +
                "from pg_extension E join pg_depend D on E.oid = D.refobjid and " +
                "D.refclassid = 'pg_extension'::regclass::oid " +
                "where D.deptype = 'e' order by extension_id",
                memConn, new Object[]{}, new Object[]{});

        // 24. tablespace_db_acl
        comparePs("24_tablespace_db_acl",
                "select T.oid as object_id, T.spcacl as acl from pg_catalog.pg_tablespace T " +
                "union all " +
                "select T.oid as object_id, T.datacl as acl from pg_catalog.pg_database T",
                memConn, new Object[]{}, new Object[]{});

        // 25. timezone
        comparePs("25_timezone",
                "select name, is_dst from pg_catalog.pg_timezone_names " +
                "union distinct " +
                "select abbrev as name, is_dst from pg_catalog.pg_timezone_abbrevs",
                memConn, new Object[]{}, new Object[]{});

        // 26. pg_locks
        comparePs("26_pg_locks",
                "select L.transactionid::varchar::bigint as transaction_id " +
                "from pg_catalog.pg_locks L " +
                "where L.transactionid is not null " +
                "order by pg_catalog.age(L.transactionid) desc limit 1",
                memConn, new Object[]{}, new Object[]{});

        // 27. txid
        comparePs("27_txid",
                "select case when pg_catalog.pg_is_in_recovery() then null " +
                "else (pg_catalog.txid_current() % 4294967296)::varchar::bigint end as current_txid",
                memConn, new Object[]{}, new Object[]{});


        // =====================================================================
        // PARAMETERIZED QUERIES (bind nsOid for public schema, "1" for xid)
        // =====================================================================

        // 28. big_union_oids: 7 params all nsOid
        comparePs("28_big_union_oids",
                "select T.oid as oid, relnamespace as schemaId, " +
                "pg_catalog.translate(relkind, 'rmvpfS', 'rmvrfS') as kind " +
                "from pg_catalog.pg_class T where relnamespace in ( ?::oid ) and relkind in ('r', 'm', 'v', 'p', 'f', 'S') " +
                "union all " +
                "select T.oid, T.typnamespace, 'T' as kind " +
                "from pg_catalog.pg_type T left outer join pg_catalog.pg_class C on T.typrelid = C.oid " +
                "where T.typnamespace in ( ?::oid ) " +
                "and ( T.typtype in ('d','e') or C.relkind = 'c'::\"char\" or " +
                "(T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or " +
                "T.typtype = 'p' and not T.typisdefined ) " +
                "union all " +
                "select oid, collnamespace, 'C' as kind from pg_catalog.pg_collation where collnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, oprnamespace, 'O' as kind from pg_catalog.pg_operator where oprnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, opcnamespace, 'c' as kind from pg_catalog.pg_opclass where opcnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, opfnamespace, 'F' as kind from pg_catalog.pg_opfamily where opfnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, pronamespace, case when prokind != 'a' then 'R' else 'a' end as kind " +
                "from pg_catalog.pg_proc where pronamespace in ( ?::oid )",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // 29. big_union_names: 7 params all nsOid
        comparePs("29_big_union_names",
                "select T.oid as oid, relnamespace as schemaId, " +
                "pg_catalog.translate(relkind, 'rmvpfS', 'rmvrfS') as kind, relname as name " +
                "from pg_catalog.pg_class T where relnamespace in ( ?::oid ) and relkind in ('r', 'm', 'v', 'p', 'f', 'S') " +
                "union all " +
                "select T.oid, T.typnamespace, 'T', T.typname " +
                "from pg_catalog.pg_type T left outer join pg_catalog.pg_class C on T.typrelid = C.oid " +
                "where T.typnamespace in ( ?::oid ) " +
                "and ( T.typtype in ('d','e') or C.relkind = 'c'::\"char\" or " +
                "(T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or " +
                "T.typtype = 'p' and not T.typisdefined ) " +
                "union all " +
                "select oid, collnamespace, 'C', collname from pg_catalog.pg_collation where collnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, oprnamespace, 'O', oprname from pg_catalog.pg_operator where oprnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, opcnamespace, 'c', opcname from pg_catalog.pg_opclass where opcnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, opfnamespace, 'F', opfname from pg_catalog.pg_opfamily where opfnamespace in ( ?::oid ) " +
                "union all " +
                "select oid, pronamespace, case when prokind != 'a' then 'R' else 'a' end, proname " +
                "from pg_catalog.pg_proc where pronamespace in ( ?::oid ) " +
                "order by schemaId",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // 30. proc_args: 1 param nsOid
        comparePs("30_proc_args",
                "select pronamespace as schemaId, oid as majorOid, proargnames as argNames, " +
                "proargmodes as argModes, array_length(proargtypes, 1) as nArgs " +
                "from pg_catalog.pg_proc where pronamespace in ( ?::oid ) order by schemaId",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 31. column_names CTE: 1 param nsOid
        comparePs("31_column_names",
                "with T as ( select T.oid as oid, T.relkind as kind, T.relnamespace as schemaId " +
                "from pg_catalog.pg_class T " +
                "where T.relnamespace in ( ?::oid ) and T.relkind in ('r', 'm', 'v', 'f', 'p') ) " +
                "select T.schemaId as schemaId, T.oid as majorOid, " +
                "pg_catalog.translate(T.kind, 'rmvpf', 'rmvrf') as kind, " +
                "C.attnum as position, C.attname as name " +
                "from T join pg_catalog.pg_attribute C on T.oid = C.attrelid " +
                "where C.attnum > 0 and not C.attisdropped " +
                "order by schemaId, majorOid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 32. sequence_listing: 2 params: nsOid, "1"
        comparePs("32_sequence_listing",
                "select cls.xmin as sequence_state_number, sq.seqrelid as sequence_id, " +
                "cls.relname as sequence_name, pg_catalog.format_type(sq.seqtypid, null) as data_type, " +
                "sq.seqstart as start_value, sq.seqincrement as inc_value, " +
                "sq.seqmin as min_value, sq.seqmax as max_value, " +
                "sq.seqcache as cache_size, sq.seqcycle as cycle_option, " +
                "pg_catalog.pg_get_userbyid(cls.relowner) as \"owner\" " +
                "from pg_catalog.pg_sequence sq join pg_class cls on sq.seqrelid = cls.oid " +
                "where cls.relnamespace = ?::oid " +
                "and pg_catalog.age(cls.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 33. type_listing: 2 params: nsOid, "1"
        comparePs("33_type_listing",
                "select T.oid as type_id, T.xmin as type_state_number, T.typname as type_name, " +
                "T.typtype as type_sub_kind, T.typcategory as type_category, T.typrelid as class_id, " +
                "T.typbasetype as base_type_id, " +
                "case when T.typtype in ('c','e') then null " +
                "else pg_catalog.format_type(T.typbasetype, T.typtypmod) end as type_def, " +
                "T.typndims as dimensions_number, T.typdefault as default_expression, " +
                "T.typnotnull as mandatory, pg_catalog.pg_get_userbyid(T.typowner) as \"owner\" " +
                "from pg_catalog.pg_type T left outer join pg_catalog.pg_class C on T.typrelid = C.oid " +
                "where T.typnamespace = ?::oid " +
                "and pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "and (T.typtype in ('d','e') or C.relkind = 'c'::\"char\" or " +
                "(T.typtype = 'b' and (T.typelem = 0 OR T.typcategory <> 'A')) or " +
                "T.typtype = 'p' and not T.typisdefined) order by 1",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 34. table_listing: 2 params: nsOid, "1"
        comparePs("34_table_listing",
                "select T.relkind as table_kind, T.relname as table_name, T.oid as table_id, " +
                "T.xmin as table_state_number, false as table_with_oids, " +
                "T.reltablespace as tablespace_id, T.reloptions as options, " +
                "T.relpersistence as persistence, " +
                "(select pg_catalog.array_agg(inhparent::bigint order by inhseqno)::varchar from pg_catalog.pg_inherits where T.oid = inhrelid) as ancestors, " +
                "(select pg_catalog.array_agg(inhrelid::bigint order by inhrelid)::varchar from pg_catalog.pg_inherits where T.oid = inhparent) as successors, " +
                "T.relispartition as is_partition, " +
                "pg_catalog.pg_get_partkeydef(T.oid) as partition_key, " +
                "pg_catalog.pg_get_expr(T.relpartbound, T.oid) as partition_expression, " +
                "T.relam am_id, pg_catalog.pg_get_userbyid(T.relowner) as \"owner\" " +
                "from pg_catalog.pg_class T " +
                "where relnamespace = ?::oid and relkind in ('r', 'm', 'v', 'f', 'p') " +
                "and pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by table_kind, table_id",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 35. foreign_table: 2 params: nsOid, "1"
        comparePs("35_foreign_table",
                "select ft.ftrelid as table_id, srv.srvname as table_server, " +
                "ft.ftoptions as table_options, pg_catalog.pg_get_userbyid(cls.relowner) as \"owner\" " +
                "from pg_catalog.pg_foreign_table ft " +
                "left outer join pg_catalog.pg_foreign_server srv on ft.ftserver = srv.oid " +
                "join pg_catalog.pg_class cls on ft.ftrelid = cls.oid " +
                "where cls.relnamespace = ?::oid " +
                "and pg_catalog.age(ft.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by table_id",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 36. type_resolution CTE: 7 params: nsOid, "1", nsOid, "1", nsOid, "1", "1"
        comparePs("36_type_resolution",
                "with schema_procs as (select prorettype, proargtypes, proallargtypes " +
                "from pg_catalog.pg_proc where pronamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) ), " +
                "schema_opers as (select oprleft, oprright, oprresult " +
                "from pg_catalog.pg_operator where oprnamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) ), " +
                "schema_aggregates as (select A.aggtranstype, A.aggmtranstype " +
                "from pg_catalog.pg_aggregate A join pg_catalog.pg_proc P on A.aggfnoid = P.oid " +
                "where P.pronamespace = ?::oid " +
                "and (pg_catalog.age(A.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) or " +
                "pg_catalog.age(P.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)) ), " +
                "schema_arg_types as ( " +
                "select prorettype as type_id from schema_procs " +
                "union select distinct unnest(proargtypes) as type_id from schema_procs " +
                "union select distinct unnest(proallargtypes) as type_id from schema_procs " +
                "union select oprleft as type_id from schema_opers where oprleft is not null " +
                "union select oprright as type_id from schema_opers where oprright is not null " +
                "union select oprresult as type_id from schema_opers where oprresult is not null " +
                "union select aggtranstype::oid as type_id from schema_aggregates " +
                "union select aggmtranstype::oid as type_id from schema_aggregates ) " +
                "select type_id, pg_catalog.format_type(type_id, null) as type_spec " +
                "from schema_arg_types where type_id <> 0",
                memConn,
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1", "1"},
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1", "1"});

        // 37. routine_listing: 2 params: nsOid, "1"
        comparePs("37_routine_listing",
                "with languages as (select oid as lang_oid, lanname as lang from pg_catalog.pg_language), " +
                "routines as (select proname as r_name, prolang as lang_oid, oid as r_id, " +
                "xmin as r_state_number, proargnames as arg_names, proargmodes as arg_modes, " +
                "proargtypes::int[] as in_arg_types, proallargtypes::int[] as all_arg_types, " +
                "pg_catalog.pg_get_expr(proargdefaults, 0) as arg_defaults, " +
                "provariadic as arg_variadic_id, prorettype as ret_type_id, proretset as ret_set, " +
                "prokind as kind, provolatile as volatile_kind, proisstrict as is_strict, " +
                "prosecdef as is_security_definer, proconfig as configuration_parameters, " +
                "procost as cost, pg_catalog.pg_get_userbyid(proowner) as \"owner\", " +
                "prorows as rows, proleakproof as is_leakproof, proparallel as concurrency_kind " +
                "from pg_catalog.pg_proc where pronamespace = ?::oid " +
                "and not (prokind = 'a') " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) ) " +
                "select * from routines natural join languages",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 38. aggregate_listing: 3 params: nsOid, "1", "1"
        comparePs("38_aggregate_listing",
                "select P.oid as aggregate_id, P.xmin as state_number, P.proname as aggregate_name, " +
                "P.proargnames as arg_names, P.proargmodes as arg_modes, " +
                "P.proargtypes::int[] as in_arg_types, P.proallargtypes::int[] as all_arg_types, " +
                "A.aggtransfn::oid as transition_function_id, " +
                "A.aggtransfn::regproc::text as transition_function_name, " +
                "A.aggtranstype as transition_type, " +
                "A.aggfinalfn::oid as final_function_id, " +
                "case when A.aggfinalfn::oid = 0 then null else A.aggfinalfn::regproc::varchar end as final_function_name, " +
                "case when A.aggfinalfn::oid = 0 then 0 else P.prorettype end as final_return_type, " +
                "A.agginitval as initial_value, A.aggsortop as sort_operator_id, " +
                "case when A.aggsortop = 0 then null else A.aggsortop::regoper::varchar end as sort_operator_name, " +
                "pg_catalog.pg_get_userbyid(P.proowner) as \"owner\", " +
                "A.aggfinalextra as final_extra, A.aggtransspace as state_size, " +
                "A.aggmtransfn::oid as moving_transition_id, " +
                "case when A.aggmtransfn::oid = 0 then null else A.aggmtransfn::regproc::varchar end as moving_transition_name, " +
                "A.aggminvtransfn::oid as inverse_transition_id, " +
                "case when A.aggminvtransfn::oid = 0 then null else A.aggminvtransfn::regproc::varchar end as inverse_transition_name, " +
                "A.aggmtranstype::oid as moving_state_type, A.aggmtransspace as moving_state_size, " +
                "A.aggmfinalfn::oid as moving_final_id, " +
                "case when A.aggmfinalfn::oid = 0 then null else A.aggmfinalfn::regproc::varchar end as moving_final_name, " +
                "A.aggmfinalextra as moving_final_extra, A.aggminitval as moving_initial_value, " +
                "A.aggkind as aggregate_kind, A.aggnumdirectargs as direct_args, " +
                "A.aggcombinefn::oid as combine_function_id, " +
                "case when A.aggcombinefn::oid = 0 then null else A.aggcombinefn::regproc::varchar end as combine_function_name, " +
                "A.aggserialfn::oid as serialization_function_id, " +
                "case when A.aggserialfn::oid = 0 then null else A.aggserialfn::regproc::varchar end as serialization_function_name, " +
                "A.aggdeserialfn::oid as deserialization_function_id, " +
                "case when A.aggdeserialfn::oid = 0 then null else A.aggdeserialfn::regproc::varchar end as deserialization_function_name, " +
                "P.proparallel as concurrency_kind " +
                "from pg_catalog.pg_aggregate A join pg_catalog.pg_proc P on A.aggfnoid = P.oid " +
                "where P.pronamespace = ?::oid " +
                "and (pg_catalog.age(A.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) or " +
                "pg_catalog.age(P.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)) " +
                "order by P.oid",
                memConn,
                new Object[]{memNsOid, "1", "1"}, new Object[]{memNsOid, "1", "1"});

        // 39. operator_listing: 2 params: nsOid, "1"
        comparePs("39_operator_listing",
                "select O.oid as op_id, O.xmin as state_number, oprname as op_name, " +
                "oprkind as op_kind, oprleft as arg_left_type_id, oprright as arg_right_type_id, " +
                "oprresult as arg_result_type_id, oprcode::oid as main_id, oprcode::varchar as main_name, " +
                "oprrest::oid as restrict_id, oprrest::varchar as restrict_name, " +
                "oprjoin::oid as join_id, oprjoin::varchar as join_name, " +
                "oprcom::oid as com_id, oprcom::regoper::varchar as com_name, " +
                "oprnegate::oid as neg_id, oprnegate::regoper::varchar as neg_name, " +
                "oprcanmerge as merges, oprcanhash as hashes, " +
                "pg_catalog.pg_get_userbyid(O.oprowner) as \"owner\" " +
                "from pg_catalog.pg_operator O where oprnamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 40. collation_listing: 2 params: nsOid, "1"
        comparePs("40_collation_listing",
                "select oid as id, xmin as state_number, collname as name, " +
                "collcollate as lc_collate, collctype as lc_ctype, " +
                "pg_catalog.pg_get_userbyid(collowner) as \"owner\" " +
                "from pg_catalog.pg_collation where collnamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 41. opclass_listing: 2 params: nsOid, "1"
        comparePs("41_opclass_listing",
                "select O.oid as id, O.xmin as state_number, opcname as name, " +
                "opcintype::regtype::varchar as in_type, " +
                "case when opckeytype = 0 then null else opckeytype::regtype::varchar end as key_type, " +
                "opcdefault as is_default, opcfamily as family_id, opfname as family, " +
                "opcmethod as access_method_id, pg_catalog.pg_get_userbyid(O.opcowner) as \"owner\" " +
                "from pg_catalog.pg_opclass O join pg_catalog.pg_opfamily F on F.oid = opcfamily " +
                "where opcnamespace = ?::oid " +
                "and pg_catalog.age(O.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 42. opfamily_listing: 2 params: nsOid, "1"
        comparePs("42_opfamily_listing",
                "select O.oid as id, O.xmin as state_number, opfname as name, " +
                "opfmethod as access_method_id, pg_catalog.pg_get_userbyid(O.opfowner) as \"owner\" " +
                "from pg_catalog.pg_opfamily O where opfnamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 43. amop_oids: 1 param: nsOid
        comparePs("43_amop_oids",
                "select pg_amop.oid from pg_catalog.pg_amop " +
                "join pg_catalog.pg_opfamily on pg_opfamily.oid = amopfamily " +
                "where opfnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 44. amop_listing: 3 params: nsOid, nsOid, "1"
        comparePs("44_amop_listing",
                "select O.oid as id, O.amopstrategy as strategy, O.amopopr as op_id, " +
                "O.amopopr::regoperator::varchar as op_sig, " +
                "O.amopsortfamily as sort_family_id, SF.opfname as sort_family, " +
                "O.amopfamily as family_id, C.oid as class_id " +
                "from pg_catalog.pg_amop O " +
                "left join pg_opfamily F on O.amopfamily = F.oid " +
                "left join pg_opfamily SF on O.amopsortfamily = SF.oid " +
                "left join pg_depend D on D.classid = 'pg_amop'::regclass and O.oid = D.objid and D.objsubid = 0 " +
                "left join pg_opclass C on D.refclassid = 'pg_opclass'::regclass and C.oid = D.refobjid and D.refobjsubid = 0 " +
                "where C.opcnamespace = ?::oid or C.opcnamespace is null and F.opfnamespace = ?::oid " +
                "and pg_catalog.age(O.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by C.oid, F.oid",
                memConn,
                new Object[]{memNsOid, memNsOid, "1"}, new Object[]{memNsOid, memNsOid, "1"});

        // 45. amproc_oids: 1 param: nsOid
        comparePs("45_amproc_oids",
                "select pg_amproc.oid from pg_catalog.pg_amproc " +
                "join pg_catalog.pg_opfamily on pg_opfamily.oid = amprocfamily " +
                "where opfnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 46. amproc_listing: 3 params: nsOid, nsOid, "1"
        comparePs("46_amproc_listing",
                "select P.oid as id, P.amprocnum as num, P.amproc::oid as proc_id, " +
                "P.amproc::regprocedure::varchar as proc_sig, " +
                "P.amproclefttype::regtype::varchar as left_type, " +
                "P.amprocrighttype::regtype::varchar as right_type, " +
                "P.amprocfamily as family_id, C.oid as class_id " +
                "from pg_catalog.pg_amproc P " +
                "left join pg_opfamily F on P.amprocfamily = F.oid " +
                "left join pg_depend D on D.classid = 'pg_amproc'::regclass and P.oid = D.objid and D.objsubid = 0 " +
                "left join pg_opclass C on D.refclassid = 'pg_opclass'::regclass and C.oid = D.refobjid and D.refobjsubid = 0 " +
                "where C.opcnamespace = ?::oid or C.opcnamespace is null and F.opfnamespace = ?::oid " +
                "and pg_catalog.age(P.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by C.oid, F.oid",
                memConn,
                new Object[]{memNsOid, memNsOid, "1"}, new Object[]{memNsOid, memNsOid, "1"});

        // 47. column_listing: 3 params: nsOid, "1", "1"
        comparePs("47_column_listing",
                "with T as ( select distinct T.oid as table_id, T.relname as table_name " +
                "from pg_catalog.pg_class T, pg_catalog.pg_attribute A " +
                "where T.relnamespace = ?::oid and T.relkind in ('r', 'm', 'v', 'f', 'p') " +
                "and (pg_catalog.age(A.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "or pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)) " +
                "and A.attrelid = T.oid ) " +
                "select T.table_id, C.attnum as column_position, C.attname as column_name, " +
                "C.xmin as column_state_number, C.atttypmod as type_mod, " +
                "C.attndims as dimensions_number, " +
                "pg_catalog.format_type(C.atttypid, C.atttypmod) as type_spec, " +
                "C.atttypid as type_id, C.attnotnull as mandatory, " +
                "pg_catalog.pg_get_expr(D.adbin, T.table_id) as column_default_expression, " +
                "not C.attislocal as column_is_inherited, C.attfdwoptions as options, " +
                "C.attisdropped as column_is_dropped, C.attidentity as identity_kind, " +
                "C.attgenerated as generated " +
                "from T join pg_catalog.pg_attribute C on T.table_id = C.attrelid " +
                "left join pg_catalog.pg_attrdef D on (C.attrelid, C.attnum) = (D.adrelid, D.adnum) " +
                "where attnum > 0 order by table_id, attnum",
                memConn,
                new Object[]{memNsOid, "1", "1"}, new Object[]{memNsOid, "1", "1"});

        // 48. index_oids: 1 param: nsOid
        comparePs("48_index_oids",
                "select IX.indexrelid from pg_catalog.pg_index IX, pg_catalog.pg_class IC " +
                "where IC.oid = IX.indrelid and IC.relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 49. index_listing: 2 params: nsOid, "1"
        comparePs("49_index_listing",
                "select tab.oid table_id, tab.relkind table_kind, ind_stor.relname index_name, " +
                "ind_head.indexrelid index_id, ind_stor.xmin state_number, " +
                "ind_head.indisunique is_unique, ind_head.indisprimary is_primary, " +
                "ind_head.indnullsnotdistinct nulls_not_distinct, " +
                "pg_catalog.pg_get_expr(ind_head.indpred, ind_head.indrelid) as condition, " +
                "(select pg_catalog.array_agg(inhparent::bigint order by inhseqno)::varchar from pg_catalog.pg_inherits where ind_stor.oid = inhrelid) as ancestors, " +
                "ind_stor.reltablespace tablespace_id, opcmethod as access_method_id " +
                "from pg_catalog.pg_class tab " +
                "join pg_catalog.pg_index ind_head on ind_head.indrelid = tab.oid " +
                "join pg_catalog.pg_class ind_stor on tab.relnamespace = ind_stor.relnamespace and ind_stor.oid = ind_head.indexrelid " +
                "left join pg_catalog.pg_opclass on pg_opclass.oid = ANY(indclass) " +
                "where tab.relnamespace = ?::oid and tab.relkind in ('r', 'm', 'v', 'p') " +
                "and ind_stor.relkind in ('i', 'I') " +
                "and pg_catalog.age(ind_stor.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 50. index_columns: 2 params: nsOid, "1"
        comparePs("50_index_columns",
                "select ind_head.indexrelid index_id, " +
                "k col_idx, k <= indnkeyatts in_key, " +
                "ind_head.indkey[k-1] column_position, " +
                "ind_head.indoption[k-1] column_options, " +
                "ind_head.indcollation[k-1] as collation, " +
                "colln.nspname as collation_schema, collname as collation_str, " +
                "ind_head.indclass[k-1] as opclass, " +
                "case when opcdefault then null else opcn.nspname end as opclass_schema, " +
                "case when opcdefault then null else opcname end as opclass_str, " +
                "case when indexprs is null then null " +
                "when ind_head.indkey[k-1] = 0 then chr(27) || pg_catalog.pg_get_indexdef(ind_head.indexrelid, k::int, true) " +
                "else pg_catalog.pg_get_indexdef(ind_head.indexrelid, k::int, true) end as expression, " +
                "amcanorder can_order " +
                "from pg_catalog.pg_index ind_head " +
                "join pg_catalog.pg_class ind_stor on ind_stor.oid = ind_head.indexrelid " +
                "cross join unnest(ind_head.indkey) with ordinality u(u, k) " +
                "left join pg_catalog.pg_collation on pg_collation.oid = ind_head.indcollation[k-1] " +
                "left join pg_catalog.pg_namespace colln on collnamespace = colln.oid " +
                "cross join pg_catalog.pg_indexam_has_property(ind_stor.relam, 'can_order') amcanorder " +
                "left join pg_catalog.pg_opclass on pg_opclass.oid = ind_head.indclass[k-1] " +
                "left join pg_catalog.pg_namespace opcn on opcnamespace = opcn.oid " +
                "where ind_stor.relnamespace = ?::oid and ind_stor.relkind in ('i', 'I') " +
                "and pg_catalog.age(ind_stor.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by index_id, k",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 51. constraint_oids: 1 param: nsOid
        comparePs("51_constraint_oids",
                "select oid from pg_catalog.pg_constraint where conrelid != 0 and connamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 52. constraint_listing: 4 params: nsOid, nsOid, "1", "1"
        comparePs("52_constraint_listing",
                "select T.oid table_id, relkind table_kind, C.oid::bigint con_id, " +
                "C.xmin::varchar::bigint con_state_id, conname con_name, contype con_kind, " +
                "conkey con_columns, conindid index_id, confrelid ref_table_id, " +
                "condeferrable is_deferrable, condeferred is_init_deferred, " +
                "confupdtype on_update, confdeltype on_delete, connoinherit no_inherit, " +
                "pg_catalog.pg_get_expr(conbin, T.oid) con_expression, " +
                "confkey ref_columns, conexclop::int[] excl_operators, " +
                "array(select unnest::regoper::varchar from unnest(conexclop)) excl_operators_str " +
                "from pg_catalog.pg_constraint C join pg_catalog.pg_class T on C.conrelid = T.oid " +
                "where relkind in ('r', 'v', 'f', 'p') and relnamespace = ?::oid " +
                "and contype in ('p', 'u', 'f', 'c', 'x') and connamespace = ?::oid " +
                "and pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "or pg_catalog.age(c.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, memNsOid, "1", "1"},
                new Object[]{memNsOid, memNsOid, "1", "1"});

        // 53. pg_type_elem: 1 param: type OID (use 23=integer)
        comparePs("53_pg_type_elem",
                "SELECT e.oid, n.nspname = ANY(current_schemas(true)), n.nspname, e.typname " +
                "FROM pg_catalog.pg_type t JOIN pg_catalog.pg_type e ON t.typelem = e.oid " +
                "JOIN pg_catalog.pg_namespace n ON t.typnamespace = n.oid WHERE t.oid = ?",
                memConn,
                new Object[]{23}, new Object[]{23});

        // 54. rewrite_oids: 1 param: nsOid
        comparePs("54_rewrite_oids",
                "select RU.oid from pg_catalog.pg_rewrite RU, pg_catalog.pg_class RC " +
                "where RC.oid = RU.ev_class and RC.relnamespace = ?::oid " +
                "and not RU.rulename = '_RETURN'",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 55. rule_listing: 2 params: nsOid, "1"
        comparePs("55_rule_listing",
                "select R.ev_class as table_id, R.oid as rule_id, R.xmin as rule_state_number, " +
                "R.rulename as rule_name, pg_catalog.translate(ev_type,'1234','SUID') as rule_event_code, " +
                "R.ev_enabled as rule_fire_mode, R.is_instead as rule_is_instead " +
                "from pg_catalog.pg_rewrite R where R.ev_class in ( select oid from pg_catalog.pg_class " +
                "where relnamespace = ?::oid ) " +
                "and pg_catalog.age(R.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "and R.rulename != '_RETURN'::name order by R.ev_class::bigint, ev_type",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 56. policy_oids: 1 param: nsOid
        comparePs("56_policy_oids",
                "select P.oid from pg_catalog.pg_policy P " +
                "join pg_catalog.pg_class C on polrelid = C.oid where relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 57. policy_listing: 2 params: nsOid, "1"
        comparePs("57_policy_listing",
                "select P.oid id, P.xmin as state_number, polname policyname, polrelid table_id, " +
                "polpermissive as permissive, polroles roles, polcmd cmd, " +
                "pg_get_expr(polqual, polrelid) qual, " +
                "pg_get_expr(polwithcheck, polrelid) with_check " +
                "from pg_catalog.pg_policy P join pg_catalog.pg_class C on polrelid = C.oid " +
                "where relnamespace = ?::oid " +
                "and pg_catalog.age(P.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "order by polrelid",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 58. trigger_oids: 1 param: nsOid
        comparePs("58_trigger_oids",
                "select TG.oid from pg_catalog.pg_trigger TG, pg_catalog.pg_class TC " +
                "where TC.oid = TG.tgrelid and TC.relnamespace = ?::oid",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 59. trigger_listing: 2 params: nsOid, "1"
        comparePs("59_trigger_listing",
                "select T.tgrelid as table_id, T.oid as trigger_id, T.xmin as trigger_state_number, " +
                "T.tgname as trigger_name, T.tgfoid as function_id, " +
                "pg_catalog.encode(T.tgargs, 'escape') as function_args, " +
                "T.tgtype as bits, T.tgdeferrable as is_deferrable, " +
                "T.tginitdeferred as is_init_deferred, T.tgenabled as trigger_fire_mode, " +
                "T.tgattr as columns, T.tgconstraint != 0 as is_constraint, " +
                "T.tgoldtable as old_table_name, T.tgnewtable as new_table_name, " +
                "pg_catalog.pg_get_triggerdef(T.oid, true) as source_code " +
                "from pg_catalog.pg_trigger T " +
                "join pg_catalog.pg_class TAB on TAB.oid = T.tgrelid and TAB.relnamespace = ?::oid " +
                "where true " +
                "and pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "and not T.tgisinternal",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 60. description_oids: 11 params: ALL nsOid
        comparePs("60_description_oids",
                "select D.objoid id, pg_catalog.array_agg(D.objsubid) sub_ids " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_class C on D.objoid = C.oid " +
                "where C.relnamespace = ?::oid and C.relkind != 'c' and D.classoid = 'pg_catalog.pg_class'::regclass " +
                "group by D.objoid " +
                "union all " +
                "select T.oid id, pg_catalog.array_agg(D.objsubid) " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_type T on T.oid = D.objoid or T.typrelid = D.objoid " +
                "left join pg_catalog.pg_class C on T.typrelid = C.oid " +
                "where T.typnamespace = ?::oid and (C.relkind = 'c' or C.relkind is null) " +
                "group by T.oid " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_constraint C on D.objoid = C.oid " +
                "where C.connamespace = ?::oid and D.classoid = 'pg_catalog.pg_constraint'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_trigger T on T.oid = D.objoid " +
                "join pg_catalog.pg_class C on C.oid = T.tgrelid " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_trigger'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_rewrite R on R.oid = D.objoid " +
                "join pg_catalog.pg_class C on C.oid = R.ev_class " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_rewrite'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_proc P on P.oid = D.objoid " +
                "where P.pronamespace = ?::oid and D.classoid = 'pg_catalog.pg_proc'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_operator O on O.oid = D.objoid " +
                "where O.oprnamespace = ?::oid and D.classoid = 'pg_catalog.pg_operator'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_opclass O on O.oid = D.objoid " +
                "where O.opcnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opclass'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_opfamily O on O.oid = D.objoid " +
                "where O.opfnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opfamily'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_collation C on C.oid = D.objoid " +
                "where C.collnamespace = ?::oid and D.classoid = 'pg_catalog.pg_collation'::regclass " +
                "union all " +
                "select D.objoid id, array[D.objsubid] " +
                "from pg_catalog.pg_description D " +
                "join pg_catalog.pg_policy P on P.oid = D.objoid " +
                "join pg_catalog.pg_class C on P.polrelid = C.oid " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_policy'::regclass",
                memConn,
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid},
                new Object[]{memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid, memNsOid});

        // 61. description_full: 22 params: alternating nsOid, "1"
        comparePs("61_description_full",
                "select D.objoid id, C.relkind::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_class C on D.objoid = C.oid " +
                "where C.relnamespace = ?::oid and C.relkind != 'c' and D.classoid = 'pg_catalog.pg_class'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select T.oid id, 'T'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_type T on T.oid = D.objoid or T.typrelid = D.objoid " +
                "left join pg_catalog.pg_class C on T.typrelid = C.oid " +
                "where T.typnamespace = ?::oid and (C.relkind = 'c' or C.relkind is null) " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, pg_catalog.translate(C.contype, 'pufc', 'kkxz')::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_constraint C on D.objoid = C.oid " +
                "where C.connamespace = ?::oid and D.classoid = 'pg_catalog.pg_constraint'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 't'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_trigger T on T.oid = D.objoid " +
                "join pg_catalog.pg_class C on C.oid = T.tgrelid " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_trigger'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'R'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_rewrite R on R.oid = D.objoid " +
                "join pg_catalog.pg_class C on C.oid = R.ev_class " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_rewrite'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'F'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_proc P on P.oid = D.objoid " +
                "where P.pronamespace = ?::oid and D.classoid = 'pg_catalog.pg_proc'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'O'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_operator O on O.oid = D.objoid " +
                "where O.oprnamespace = ?::oid and D.classoid = 'pg_catalog.pg_operator'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'f'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_opfamily O on O.oid = D.objoid " +
                "where O.opfnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opfamily'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'c'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_opclass O on O.oid = D.objoid " +
                "where O.opcnamespace = ?::oid and D.classoid = 'pg_catalog.pg_opclass'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'C'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_collation C on C.oid = D.objoid " +
                "where C.collnamespace = ?::oid and D.classoid = 'pg_catalog.pg_collation'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "union all " +
                "select D.objoid id, 'P'::char as kind, D.objsubid sub_id, D.description " +
                "from pg_catalog.pg_description D join pg_catalog.pg_policy P on P.oid = D.objoid " +
                "join pg_catalog.pg_class C on P.polrelid = C.oid " +
                "where C.relnamespace = ?::oid and D.classoid = 'pg_catalog.pg_policy'::regclass " +
                "and pg_catalog.age(D.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1"},
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1", memNsOid, "1"});

        // 62. acl_schema: 6 params: nsOid, "1", nsOid, "1", nsOid, "1"
        comparePs("62_acl_schema",
                "select T.oid as object_id, T.relacl as acl " +
                "from pg_catalog.pg_class T where relnamespace = ?::oid " +
                "and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid) " +
                "union all " +
                "select T.oid as object_id, T.proacl as acl " +
                "from pg_catalog.pg_proc T where pronamespace = ?::oid " +
                "and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid) " +
                "union all " +
                "select T.oid as object_id, T.typacl as acl " +
                "from pg_catalog.pg_type T where typnamespace = ?::oid " +
                "and pg_catalog.age(T.xmin) <= pg_catalog.age(?::varchar::xid) " +
                "order by object_id",
                memConn,
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1"},
                new Object[]{memNsOid, "1", memNsOid, "1", memNsOid, "1"});

        // 63. attr_acl: 2 params: nsOid, "1"
        comparePs("63_attr_acl",
                "select T.oid as object_id, A.attnum as attr_position, A.attacl as acl " +
                "from pg_catalog.pg_attribute A join pg_catalog.pg_class T on T.oid = A.attrelid " +
                "where relnamespace = ?::oid and attnum > 0 " +
                "and pg_catalog.age(A.xmin) <= pg_catalog.age(?::varchar::xid) " +
                "order by object_id, attr_position",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 64. depend_seq: 1 param: nsOid
        comparePs("64_depend_seq",
                "select D.objid as dependent_id, D.refobjid as owner_id, " +
                "D.refobjsubid as owner_subobject_id " +
                "from pg_depend D " +
                "join pg_class C_SEQ on D.objid = C_SEQ.oid and D.classid = 'pg_class'::regclass::oid " +
                "join pg_class C_TAB on D.refobjid = C_TAB.oid and D.refclassid = 'pg_class'::regclass::oid " +
                "where C_SEQ.relkind = 'S' and C_TAB.relkind = 'r' " +
                "and D.refobjsubid <> 0 and (D.deptype = 'a' or D.deptype = 'i') " +
                "and C_TAB.relnamespace = ?::oid order by owner_id",
                memConn,
                new Object[]{memNsOid}, new Object[]{memNsOid});

        // 65. view_listing: 3 params: nsOid, "1", "1"
        comparePs("65_view_listing",
                "select T.relkind as view_kind, T.oid as view_id, " +
                "pg_catalog.pg_get_viewdef(T.oid, true) as source_text " +
                "from pg_catalog.pg_class T join pg_catalog.pg_namespace N on T.relnamespace = N.oid " +
                "where N.oid = ?::oid and T.relkind in ('m','v') " +
                "and (pg_catalog.age(T.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "or exists(select A.attrelid from pg_catalog.pg_attribute A " +
                "where A.attrelid = T.oid and pg_catalog.age(A.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)))",
                memConn,
                new Object[]{memNsOid, "1", "1"}, new Object[]{memNsOid, "1", "1"});

        // 66. rule_source: 2 params: nsOid, "1"
        comparePs("66_rule_source",
                "with A as ( select oid as table_id, pg_catalog.upper(relkind) as table_kind " +
                "from pg_catalog.pg_class where relnamespace = ?::oid " +
                "and relkind in ('r', 'm', 'v', 'f', 'p') ) " +
                "select table_kind, table_id, R.oid as rule_id, " +
                "pg_catalog.pg_get_ruledef(R.oid, true) as source_text " +
                "from A join pg_catalog.pg_rewrite R on A.table_id = R.ev_class " +
                "where R.rulename != '_RETURN'::name " +
                "and pg_catalog.age(R.xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647)",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});

        // 67. routine_source: 2 params: nsOid, "1"
        comparePs("67_routine_source",
                "with system_languages as ( select oid as lang " +
                "from pg_catalog.pg_language where lanname in ('c','internal') ) " +
                "select oid as id, pg_catalog.pg_get_function_arguments(oid) as arguments_def, " +
                "pg_catalog.pg_get_function_result(oid) as result_def, " +
                "pg_catalog.pg_get_function_sqlbody(oid) as sqlbody_def, " +
                "prosrc as source_text " +
                "from pg_catalog.pg_proc where pronamespace = ?::oid " +
                "and pg_catalog.age(xmin) <= coalesce(nullif(greatest(pg_catalog.age(?::varchar::xid), -1), -1), 2147483647) " +
                "and not (prokind = 'a') " +
                "and prolang not in (select lang from system_languages) " +
                "and prosrc is not null",
                memConn,
                new Object[]{memNsOid, "1"}, new Object[]{memNsOid, "1"});


        // =====================================================================
        // SUMMARY
        // =====================================================================
        System.out.println("\n========================================");
        System.out.println("SUMMARY");
        System.out.println("========================================");
        System.out.println("OK:           " + totalOk);
        System.out.println("Differences:  " + totalDiff);
        System.out.println("MEM errors:   " + totalMemErr);
        System.out.println("Both errors:  " + totalBothErr);
        System.out.println("Total:        " + (totalOk + totalDiff + totalMemErr + totalBothErr));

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

    /** 去掉不比较的列（OID、xmin、版本串等），保持列顺序。 */
    private static Map<String, String> projected(Map<String, String> row) {
        Map<String, String> kept = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : row.entrySet()) {
            if (!isSkippedColumn(e.getKey())) kept.put(e.getKey(), e.getValue());
        }
        return kept;
    }

    /**
     * 扩展协议下的对照：参数只有引擎这一份，期望值在 PG 上采集时用的是同一批语义等价参数
     * （{@code public}/{@code pg_catalog} 的 nsOid、xid 快照门限），因此这里只跑引擎侧。
     */
    static void comparePs(String name, String sql, Connection memConn, Object[] memParams, Object[] ignoredPgParams) {
        System.out.println("--- " + name + " ---");
        Expected expected = SNAPSHOT.get(name);
        if (expected == null) throw new AssertionError("PG18.7 快照里没有这条查询: " + name);

        List<Map<String, String>> memRows = runPs(memConn, sql, memParams, "MEM");
        String difference = difference(expected, memRows);
        if (difference == null) {
            totalOk++;
            System.out.println("  OK");
        } else if (memRows == null) {
            totalMemErr++;
            diffQueries.add(name);
            System.out.println("  *** 引擎报错: " + difference);
        } else {
            totalDiff++;
            diffQueries.add(name);
            System.out.println("  *** " + difference);
        }
        System.out.println();
    }

    /** 与 KNOWN_GAPS 比对：只能缩短，不能变长。 */
    void assertAgainstKnownGaps() {
        Set<String> differing = new TreeSet<>(diffQueries);
        System.out.println("与 PG 18.7 有差异的查询 (" + differing.size() + "): " + differing);
        Set<String> unexpected = new TreeSet<>(differing);
        unexpected.removeAll(KNOWN_GAPS);
        Set<String> healed = new TreeSet<>(KNOWN_GAPS);
        healed.removeAll(differing);

        assertTrue(unexpected.isEmpty(),
                unexpected.size() + " 条查询与 PG 18.7 的差异不在已知清单里（新增差异）: " + unexpected);
        assertTrue(healed.isEmpty(),
                healed.size() + " 条已知差距已经不再复现，请从 KNOWN_GAPS 里删除: " + healed);
    }

    static boolean isSkippedColumn(String col) {
        String lc = col.toLowerCase();
        // Skip OID-valued columns
        if (lc.contains("oid")) return true;
        if (lc.endsWith("_id")) return true;
        if (lc.equals("id")) return true;
        if (lc.contains("state_number")) return true;
        if (lc.equals("xmin")) return true;
        if (lc.equals("schemaid")) return true;
        if (lc.equals("schemaoid")) return true;
        if (lc.equals("handler_id")) return true;
        if (lc.equals("family_id")) return true;
        if (lc.equals("access_method_id")) return true;
        // Additional columns that contain OIDs
        if (lc.equals("con_state_id")) return true;
        if (lc.equals("index_id")) return true;
        if (lc.equals("table_id")) return true;
        if (lc.equals("sequence_id")) return true;
        if (lc.equals("class_id")) return true;
        if (lc.equals("base_type_id")) return true;
        if (lc.equals("type_id")) return true;
        if (lc.equals("trigger_id")) return true;
        if (lc.equals("rule_id")) return true;
        if (lc.equals("view_id")) return true;
        if (lc.equals("schema_id")) return true;
        // xid/state columns
        if (lc.contains("state_number")) return true;
        if (lc.equals("column_state_number")) return true;
        if (lc.equals("trigger_state_number")) return true;
        if (lc.equals("rule_state_number")) return true;
        if (lc.equals("type_state_number")) return true;
        if (lc.equals("sequence_state_number")) return true;
        if (lc.equals("r_state_number")) return true;
        if (lc.equals("table_state_number")) return true;
        return false;
    }

    static List<Map<String, String>> runPs(Connection conn, String sql, Object[] params, String label) {
        try {
            PreparedStatement ps = conn.prepareStatement(sql);
            for (int i = 0; i < params.length; i++) {
                Object p = params[i];
                if (p instanceof Integer) {
                    ps.setInt(i + 1, (Integer) p);
                } else if (p instanceof String) {
                    ps.setString(i + 1, (String) p);
                } else if (p instanceof Long) {
                    ps.setLong(i + 1, (Long) p);
                } else {
                    ps.setObject(i + 1, p);
                }
            }
            ResultSet rs = ps.executeQuery();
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
            rs.close();
            ps.close();
            return rows;
        } catch (SQLException e) {
            String msg = e.getMessage() != null ? e.getMessage().replaceAll("\\n", " ") : "null";
            System.out.println("  " + label + " ERROR: " + msg.substring(0, Math.min(200, msg.length())));
            return null;
        }
    }

    static void printRowDiff(List<Map<String, String>> memRows, List<Map<String, String>> pgRows) {
        // Find a "name" column
        String nameCol = findNameColumn(memRows);
        if (nameCol == null) nameCol = findNameColumn(pgRows);

        if (nameCol != null) {
            Set<String> memNames = new TreeSet<>();
            for (Map<String, String> r : memRows) { String v = r.get(nameCol); if (v != null) memNames.add(v); }
            Set<String> pgNames = new TreeSet<>();
            for (Map<String, String> r : pgRows) { String v = r.get(nameCol); if (v != null) pgNames.add(v); }
            Set<String> onlyMem = new TreeSet<>(memNames); onlyMem.removeAll(pgNames);
            Set<String> onlyPg = new TreeSet<>(pgNames); onlyPg.removeAll(memNames);
            if (!onlyMem.isEmpty()) {
                System.out.println("  Only in MEM (" + nameCol + "): " + (onlyMem.size() > 30 ? onlyMem.size() + " items" : onlyMem));
            }
            if (!onlyPg.isEmpty()) {
                System.out.println("  Only in PG (" + nameCol + "): " + (onlyPg.size() > 30 ? onlyPg.size() + " items" : onlyPg));
            }
        } else {
            if (memRows.size() <= 5) System.out.println("  MEM rows: " + memRows);
            if (pgRows.size() <= 5) System.out.println("  PG rows: " + pgRows);
        }
    }

    static String findNameColumn(List<Map<String, String>> rows) {
        if (rows == null || rows.isEmpty()) return null;
        for (String col : rows.get(0).keySet()) {
            if (col.contains("name") && !col.contains("schema") && !col.contains("handler") && !col.contains("validator")) {
                return col;
            }
        }
        // Fallback: look for "kind" column
        for (String col : rows.get(0).keySet()) {
            if (col.equals("kind")) return col;
        }
        return null;
    }

    static void execSafe(Connection conn, String sql) {
        try (Statement s = conn.createStatement()) {
            s.execute(sql);
        } catch (SQLException e) {
            System.out.println("  EXEC ERROR: " + e.getMessage());
        }
    }

    static int getOid(Connection conn, String sql) throws SQLException {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    static String getStr(Connection conn, String sql) {
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (rs.next()) return rs.getString(1);
            return "null";
        } catch (SQLException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    static String trunc(String s) {
        if (s == null) return "null";
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
    }
}
