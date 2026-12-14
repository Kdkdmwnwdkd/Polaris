#!/usr/bin/env bash
# §11.21.8 ① 完成判据 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编四个源文件：AgentContract（消息类型）、DoneCriteria（解析 / 判定 / 回执）、
# Playbook（判据与剧本同生命周期）、以及 harness 本身。Rehearsal 与 Effects 不编进来——
# 判据不依赖风险规则，凡是把它俩拖进来的改动都会先在这里编译失败，算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-donecriteria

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

echo "[1/2] compiling donecriteria harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Rehearsal.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/UiDangerWords.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneCriteria.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Playbook.kt" \
  "$ROOT/scripts/qa/DoneCriteriaVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" DoneCriteriaVerificationKt
