#!/usr/bin/env bash
# §11.21.4 ① 系统角色 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 只编两个源文件：SystemRole（解析与文案，零 Android）+ 本 harness。
# 查询在 app 层（SystemRoleProbe），这里只读源码钉接线——理由与
# run-settingundo-verification.sh 相同：那一层依赖 Android，编不进 kotlinc。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-systemrole

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
if [ ! -f "$STDLIB" ]; then echo "FATAL: 缺少 $STDLIB" >&2; exit 1; fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling systemrole harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/SystemRole.kt" \
  "$ROOT/scripts/qa/SystemRoleVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" SystemRoleVerificationKt
