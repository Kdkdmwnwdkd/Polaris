#!/usr/bin/env bash
# §11.21.12 第 4 条 harness：记忆导出 / 写入前过 PiiMask。
#
# 编译闭包：MemoryStore / MemoryAutoCapture / MemoryExport + 其纯依赖
#   （PiiMask←AgentContract←ToolResult、AtomicJsonFile）——任一环节塞进 Android 依赖会先编译失败。
# 接线由读源码断言钉（MemoryStore 三处写入 / MemoryExport 正文与标签 / 自动抽取 / 界面提示）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-memory-pii

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="${QA_GRADLE_CACHE:-}"
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar" || true)
[ -n "${SER_JSON:-}" ] || SER_JSON=$(find /tmp/kc/lib -name "kotlinx-serialization-json-jvm*.jar" 2>/dev/null | head -1 || true)
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar" || true)
[ -n "${SER_CORE:-}" ] || SER_CORE=$(find /tmp/kc/lib -name "kotlinx-serialization-core-jvm*.jar" 2>/dev/null | head -1 || true)
SER_PLUGIN=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-serialization-compiler-plugin-embeddable" "*.jar" || true)
[ -n "${SER_PLUGIN:-}" ] || SER_PLUGIN="$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar"
# 历史遗留路径：沙箱里手工放的一次性产物（同 memory-supersede harness 的回落）
[ -n "${SER_JSON:-}" ] || SER_JSON=$(ls /tmp/w7-jars/kotlinx-serialization-json-jvm-*.jar 2>/dev/null | head -1 || true)
[ -n "${SER_CORE:-}" ] || SER_CORE=$(ls /tmp/w7-jars/kotlinx-serialization-core-jvm-*.jar 2>/dev/null | head -1 || true)

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for f in "$STDLIB" "$SER_JSON" "$SER_CORE" "$SER_PLUGIN"; do
  if [ ! -f "${f:-}" ]; then echo "FATAL: 缺少依赖 ${f:-<空>}" >&2; exit 1; fi
done

CP="$STDLIB:$SER_JSON:$SER_CORE"
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling memory-pii harness ..."
"$KOTLINC_BIN" -Xplugin="$SER_PLUGIN" -classpath "$CP" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/PiiMask.kt" \
  "$ROOT/app/src/main/java/com/beichen/polaris/memory/MemoryAutoCapture.kt" \
  "$ROOT/app/src/main/java/com/beichen/polaris/memory/MemoryStore.kt" \
  "$ROOT/app/src/main/java/com/beichen/polaris/memory/MemoryExport.kt" \
  "$ROOT/scripts/qa/MemoryPiiVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$CP" MemoryPiiVerificationKt
