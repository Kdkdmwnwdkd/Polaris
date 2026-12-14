#!/usr/bin/env bash
# §11.21.8 未做项 ③ 判据库界面 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编的是界面**背后**那条链：DoneBook（落盘）→ DoneLibrary（归属 / 过期判定）→
# DoneDigest（翻人话）。DoneCriteria / PitDigest 必须一起编进来，因为它们正是
# 「界面显示」与「判定」共用的那两处：判据翻人话走 DoneCriteria.parse，
# 「多久以前」走 PitDigest.age。谁把它们换成界面里自己写的一套，这里先编译失败。
#
# 页面本身（Compose）编不进来，靠读源码钉接线（U-10 ~ U-15）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-donelib-ui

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

echo "[1/2] compiling donelib-ui harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPage.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitSite.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitStamp.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitBook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitPortability.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/pit/PitDigest.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneCriteria.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneLibrary.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneBook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneDigest.kt" \
  "$ROOT/scripts/qa/DoneLibraryUiVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" DoneLibraryUiVerificationKt
