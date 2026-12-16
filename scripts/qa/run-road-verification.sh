#!/usr/bin/env bash
# §11.19.2 ① 路口预警 harness（纯 JVM，不加载 Android）。
#
# 编译闭包刻意保持「零 Android」：Road / RoadBook / RoadHook + 坑图位置键族
# （PitPage / PitStamp / PitSite / PitBook / PitPortability / PitDigest）+ DoneLibrary +
# 消息契约（AgentContract / ToolResult）+ AtomicJsonFile + app 的 RoadStore。
# 一旦谁往这些文件里塞 Context，这个 runner 会先编译失败，也算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-road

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

echo "[1/2] compiling road harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPage.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitStamp.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitSite.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitBook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPortability.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitDigest.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneLibrary.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Road.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/RoadHook.kt" \
  "$ROOT/app/src/main/java/com/beichen/polaris/road/RoadStore.kt" \
  "$ROOT/scripts/qa/RoadVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" RoadVerificationKt
