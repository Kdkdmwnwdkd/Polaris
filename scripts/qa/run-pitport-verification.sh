#!/usr/bin/env bash
# R11 跨设备可携带 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编六个源文件：PitPortability（判定与合并）、PitBook（落盘与阈值）、PitDigest（拆键）、
# AtomicJsonFile（PitBook 的写盘依赖）、BackupArchive + BackupModels（备份包往返）。
# 全部「零 Android」——如果谁把 Context 塞进这条链，这个 runner 会先编译失败，算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-pitport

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

echo "[1/2] compiling pitport harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitBook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitDigest.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitSite.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitStamp.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPage.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPortability.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/BackupModels.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/BackupArchive.kt" \
  "$ROOT/scripts/qa/PitPortabilityVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" PitPortabilityVerificationKt
