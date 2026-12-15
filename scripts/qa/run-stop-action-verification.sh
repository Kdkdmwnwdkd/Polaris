#!/usr/bin/env bash
# §11.21.7 最后一格「停止气泡能承载动作」harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 行为测 StopNotice.notice 的动作判定；其余读源码钉字段落盘 / 接线 / 只指路不自动撤。
# 把 Context 或 Compose 塞进这条链，这个 runner 会先编译失败，算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-stop-action

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
SER_PLUGIN=$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar
SERIALIZATION=$(ls /tmp/w7-jars/kotlinx-serialization-json-jvm-*.jar 2>/dev/null | head -1)
SER_CORE=$(ls /tmp/w7-jars/kotlinx-serialization-core-jvm-*.jar 2>/dev/null | head -1)
for j in "$SER_PLUGIN" "$SERIALIZATION" "$SER_CORE"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$SERIALIZATION:$SER_CORE

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling stop-action harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/UiItem.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/UiAction.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/llm/JsonSafe.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ShellCommandRules.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SafePoint.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/StopSummary.kt" \
  "$ROOT/app/src/main/java/com/beichen/polaris/ui/StopNotice.kt" \
  "$ROOT/scripts/qa/StopActionVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" StopActionVerificationKt
