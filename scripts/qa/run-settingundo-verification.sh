#!/usr/bin/env bash
# 设置类改动回滚 harness：编译 + 运行（纯 JVM，不加载 Android）。
# 总表 §11.21.3 未做项 ②。
#
# 只编四个核心文件：ApprovalTier（档位宽严次序）、ToolCatalog/ApprovalGrouping
# （ApprovalTier 的依赖）、SettingUndo（判定 + 窗口）。
# 接线部分（SettingsFacade / SettingsScreen / ChatViewModel）依赖 Android，
# 编译不了，用读源码断言钉（见 harness 里的「接线」段）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-settingundo

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling settingundo harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTier.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/settings/SettingUndo.kt" \
  "$ROOT/scripts/qa/SettingUndoVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" SettingUndoVerificationKt
