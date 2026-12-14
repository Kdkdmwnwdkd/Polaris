#!/usr/bin/env bash
# §11.21.8 ① 偏好跨设备 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编七个源文件：PreferencePortability（判决）、ApprovalTier + ApprovalGrouping + ToolCatalog
# （档位宽严的唯一真相源——判决必须复用 rankOf，不许自己写 when，所以整个闭包编进来）、
# BackupModels + BackupArchive（包往返）。
# 全部「零 Android」——谁把 Context 塞进这条链，这个 runner 会先编译失败，算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-prefport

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

echo "[1/2] compiling prefport harness ..."
"$KC_HOME/bin/kotlinc" -Xplugin="$SER_PLUGIN" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/settings/PreferencePortability.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/BackupModels.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/BackupArchive.kt" \
  "$ROOT/scripts/qa/PreferencePortabilityVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" PreferencePortabilityVerificationKt
