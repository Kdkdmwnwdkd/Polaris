#!/usr/bin/env bash
# §11.19.1 Action IR harness（纯 JVM，不加载 Android）。
#
# 编译闭包：core/ir/ActionIr.kt（语义动作 + 一屏解析 + 三层解析器 + 四态验证）。
# 它零 Android、只依赖 kotlinx-serialization-json；一旦谁往里塞 Context，
# 这个 runner 会先编译失败，也算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-ir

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

echo "[1/2] compiling ir harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ir/ActionIr.kt" \
  "$ROOT/scripts/qa/IrVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" IrVerificationKt
