#!/usr/bin/env bash
# pg_dump 往返一致性检查驱动脚本
# 把 70 条跳过测试里的 69 条 pgdump 集成场景转成可执行 SQL 流程：
#   建源库数据 -> pg_dump 导出 -> 还原到目标库 -> 两份 SQL 指纹对比 + 行为断言对比
#
# 用法：
#   ./run_roundtrip.sh <源库连接串> <目标库连接串> [pg_dump路径] [pg_restore路径]
#
# 连接串示例：
#   "host=localhost port=5432 user=memgres dbname=memgres"
#   "postgresql://memgres:memgres@localhost:5432/memgres_target"
#
# 环境变量：
#   PGPASSWORD      密码（若连接串未含密码）
#   WORK_DIR        中间产物目录，默认 ./pgdump-sql-out
#   SKIP_SETUP=1    跳过源库 setup（源库已造好数据时使用）

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_URL="${1:?用法: run_roundtrip.sh <源库连接串> <目标库连接串> [pg_dump路径] [pg_restore路径]}"
TGT_URL="${2:?用法: run_roundtrip.sh <源库连接串> <目标库连接串> [pg_dump路径] [pg_restore路径]}"
PG_DUMP="${3:-$(command -v pg_dump || true)}"
PG_RESTORE="${4:-$(command -v pg_restore || true)}"
WORK_DIR="${WORK_DIR:-$SCRIPT_DIR/../pgdump-sql-out}"
mkdir -p "$WORK_DIR"

log() { printf '[roundtrip] %s\n' "$*"; }
die() { printf '[roundtrip] 错误: %s\n' "$*" >&2; exit 1; }

# ---------- 1. 工具检查 ----------
command -v psql >/dev/null 2>&1 || die "未找到 psql，请先安装 PostgreSQL 客户端"
[ -n "$PG_DUMP" ] && [ -x "$PG_DUMP" ] || die "未找到 pg_dump，可用第三个参数指定绝对路径"
[ -n "$PG_RESTORE" ] || log "提示: pg_restore 未提供（plain 格式还原不需要它）"

DUMP_MAJOR="$("$PG_DUMP" --version | grep -oE '[0-9]+' | head -1)"
log "pg_dump 主版本: $DUMP_MAJOR（原测试要求 >= 18）"

# ---------- 2. 源库构造数据 ----------
if [ "${SKIP_SETUP:-0}" != "1" ]; then
  log "在源库构造参考 schema 与数据 ..."
  psql "$SRC_URL" -X -v ON_ERROR_STOP=1 -f "$SCRIPT_DIR/01_setup_reference.sql" >"$WORK_DIR/src_setup.log" 2>&1
  log "源库 setup 完成"
else
  log "跳过源库 setup（SKIP_SETUP=1）"
fi

# ---------- 3. 导出 ----------
log "pg_dump 导出源库 ..."
"$PG_DUMP" "$SRC_URL" --format=plain --no-owner --no-privileges \
  >"$WORK_DIR/dump.sql" 2>"$WORK_DIR/dump.err" || die "pg_dump 失败，见 $WORK_DIR/dump.err"
[ -s "$WORK_DIR/dump.sql" ] || die "pg_dump 输出为空"
log "导出完成: $(wc -l <"$WORK_DIR/dump.sql") 行"

# ---------- 4. 清空目标库并还原 ----------
log "清空目标库 ..."
psql "$TGT_URL" -X -v ON_ERROR_STOP=1 >"$WORK_DIR/tgt_clean.log" 2>&1 <<'SQL'
DROP SCHEMA IF EXISTS reporting CASCADE;
DROP SCHEMA IF EXISTS public CASCADE;
CREATE SCHEMA public;
SQL

log "还原到目标库 ..."
psql "$TGT_URL" -X -v ON_ERROR_STOP=1 -f "$WORK_DIR/dump.sql" >"$WORK_DIR/tgt_restore.log" 2>&1 \
  || die "还原失败，见 $WORK_DIR/tgt_restore.log"

# ---------- 5. 采集指纹与行为断言 ----------
ENV_ARGS=(-X -A -t -F '|' -v ON_ERROR_STOP=1)
log "采集源库指纹 ..."
psql "$SRC_URL" "${ENV_ARGS[@]}" -f "$SCRIPT_DIR/02_fingerprint.sql" >"$WORK_DIR/src_fingerprint.txt" 2>&1
psql "$SRC_URL" "${ENV_ARGS[@]}" -f "$SCRIPT_DIR/03_behavior_check.sql" >"$WORK_DIR/src_behavior.txt" 2>&1

log "采集目标库指纹 ..."
psql "$TGT_URL" "${ENV_ARGS[@]}" -f "$SCRIPT_DIR/02_fingerprint.sql" >"$WORK_DIR/tgt_fingerprint.txt" 2>&1
# 行为检查会写数据，目标库已在指纹之后、行为之前，两边独立执行
psql "$TGT_URL" "${ENV_ARGS[@]}" -f "$SCRIPT_DIR/03_behavior_check.sql" >"$WORK_DIR/tgt_behavior.txt" 2>&1

# ---------- 6. 对比 ----------
FAILED=0
if diff -u "$WORK_DIR/src_fingerprint.txt" "$WORK_DIR/tgt_fingerprint.txt" >"$WORK_DIR/fingerprint.diff"; then
  log "结构/数据指纹: 一致（39 组）"
else
  printf '[roundtrip] 结构/数据指纹: 不一致，差异见 %s\n' "$WORK_DIR/fingerprint.diff" >&2
  FAILED=1
fi

if diff -u "$WORK_DIR/src_behavior.txt" "$WORK_DIR/tgt_behavior.txt" >"$WORK_DIR/behavior.diff"; then
  log "行为断言: 一致（19 项）"
else
  printf '[roundtrip] 行为断言: 不一致，差异见 %s\n' "$WORK_DIR/behavior.diff" >&2
  FAILED=1
fi

if grep -q '|FAIL|' "$WORK_DIR/src_behavior.txt" "$WORK_DIR/tgt_behavior.txt" 2>/dev/null; then
  printf '[roundtrip] 存在 FAIL 断言:\n' >&2
  grep '|FAIL|' "$WORK_DIR/src_behavior.txt" "$WORK_DIR/tgt_behavior.txt" >&2
  FAILED=1
fi

if [ "$FAILED" -eq 0 ]; then
  log "结果: PASS —— pg_dump 往返完整，69 条集成场景的 SQL 等价验证全部通过"
else
  log "结果: FAIL —— 详见 $WORK_DIR 下的 diff 文件"
fi

printf '\n中间产物目录: %s\n' "$WORK_DIR"
exit "$FAILED"
