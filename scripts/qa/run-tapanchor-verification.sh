#!/usr/bin/env bash
# §11.19.1 Action IR 第二格 harness（纯 JVM，不加载 Android）。
#
# 编译闭包：core/pit/PitSite.kt（+ PitPage / PitStamp）+ core/agent/IntentEcho.kt。
# 都是零 Android 的纯函数——谁往里引 Context，这个 runner 会先编译失败，也算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-tapanchor

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar
SER_JSON=$KC_HOME/lib/kotlinx-serialization-json-jvm.jar
SER_CORE=$KC_HOME/lib/kotlinx-serialization-core-jvm.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for j in "$STDLIB" "$SER_JSON" "$SER_CORE"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$SER_JSON:$SER_CORE

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling tap-anchor harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitSite.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPage.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitStamp.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt" \
  "$ROOT/scripts/qa/TapAnchorVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" TapAnchorVerificationKt
