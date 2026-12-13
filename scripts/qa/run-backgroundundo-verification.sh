#!/usr/bin/env bash
# 背景图撤销 harness：编译 + 运行（纯 JVM，不加载 Android）。
# 总表 §11.21.3 未做项 ⑤。
#
# 只编四个核心文件（SettingUndo 的依赖链）；接线部分（SettingsFacade /
# AppearanceFacade / ChatViewModel / AppearanceScreen）依赖 Android，编不了，
# 用读源码断言钉（见 harness 的「接线」段）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-backgroundundo

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling backgroundundo harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/settings/SettingUndo.kt" \
  "$ROOT/scripts/qa/BackgroundUndoVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" BackgroundUndoVerificationKt
