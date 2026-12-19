#!/usr/bin/env bash
# §11.19.5 时间资源第三格 harness：动作时间窗（ActionWindow + set_action_window 工具 + 执行器接线）。
#
# 编译闭包：ActionWindow（纯规则）+ 目录/角色三件（PermissionRole / ApprovalTier /
# ApprovalGrouping / ToolCatalog）——全是零 Android 纯函数，谁往里塞 Context 这个 runner
# 会先编译失败。本 harness 只依赖 stdlib（ActionWindow 刻意不引 kotlinx）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-action-window

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="${QA_GRADLE_CACHE:-}"
STDLIB=""
[ -n "$CACHE" ] && STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar" || true)
[ -n "${STDLIB:-}" ] || STDLIB=$(qa_stdlib || true)
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
if [ ! -f "$STDLIB" ]; then echo "FATAL: 缺少依赖 $STDLIB" >&2; exit 1; fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling action-window harness ..."
"$KOTLINC_BIN" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ActionWindow.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/PermissionRole.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/scripts/qa/ActionWindowVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" ActionWindowVerificationKt
