#!/usr/bin/env bash
# §11.19.3 意图回声第二格 harness：意图账本（IntentLedger + echo_intent + 过程流回声 + loop 接线）。
#
# 编译闭包：IntentLedger（纯规则）+ IntentEcho（需要 kotlinx-serialization-json，读参数 JSON）+
# 目录/角色四件（PermissionRole / ApprovalTier / ApprovalGrouping / ToolCatalog）——都是零 Android 纯函数，
# 谁往里引 Context，这个 runner 会先编译失败，也算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-intent-ledger

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="$QA_GRADLE_CACHE"
STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar" || true)
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar" || true)
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar" || true)
# 回落：本机 kotlinc 发行版 lib / CI shim 复原的 /tmp/w7-jars（CI runner 的 /tmp/kotlinc/lib 只有 stdlib）
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
[ -n "${SER_JSON:-}" ] || SER_JSON=$(ls /tmp/w7-jars/kotlinx-serialization-json-jvm-*.jar 2>/dev/null | head -1 || true)
[ -n "${SER_CORE:-}" ] || SER_CORE=$(ls /tmp/w7-jars/kotlinx-serialization-core-jvm-*.jar 2>/dev/null | head -1 || true)
[ -n "${SER_JSON:-}" ] || SER_JSON="$KC_HOME/lib/kotlinx-serialization-json-jvm.jar"
[ -n "${SER_CORE:-}" ] || SER_CORE="$KC_HOME/lib/kotlinx-serialization-core-jvm.jar"

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for j in "$STDLIB" "$SER_JSON" "$SER_CORE"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$SER_JSON:$SER_CORE

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling intent-ledger harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/IntentLedger.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/PermissionRole.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/scripts/qa/IntentLedgerVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" IntentLedgerVerificationKt
