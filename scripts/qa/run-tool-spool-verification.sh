#!/usr/bin/env bash
# 2026-12-22 harness：工具结果「截断即丢」→ 全文落工作区隐藏目录（ToolOutputSpool / ToolLimits / ToolResultSpill 接线）。
#
# 编译闭包：ToolLimits.kt + ToolOutputSpool.kt（纯 JDK，零 Android、零序列化）+ 本 harness。
# 接线由读源码断言钉（ToolAssembler 装配点 / 两处截断调用 / WorkspaceStore 跳过隐藏项 / 检查点走 listTree）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-tool-spool

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
if [ ! -f "$STDLIB" ]; then echo "FATAL: 缺少依赖 $STDLIB" >&2; exit 1; fi

CP="$STDLIB"
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling tool-spool harness ..."
"$KOTLINC_BIN" -classpath "$CP" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolLimits.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolOutputSpool.kt" \
  "$ROOT/scripts/qa/ToolSpoolVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$CP" ToolSpoolVerificationKt
