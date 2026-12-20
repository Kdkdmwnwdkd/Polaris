#!/usr/bin/env bash
# §11.17.6 (2) 长跑内存看门 harness：MemoryGuard（纯规则）+ 执行器 / 预算 / 看门接线。
#
# 编译闭包只有 MemoryGuard（零 Android、零依赖、零 import）——谁往里塞依赖这个 runner 会先编译失败。
# 接线由读源码断言钉（ToolExecutor / ContextBudget / RealAgentLoop / MemoryWatcher /
# LeaseRegistry / BootSequence / AppGraph）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-memory-guard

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

echo "[1/2] compiling memory-guard harness ..."
"$KOTLINC_BIN" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/MemoryGuard.kt" \
  "$ROOT/scripts/qa/MemoryGuardVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" MemoryGuardVerificationKt
