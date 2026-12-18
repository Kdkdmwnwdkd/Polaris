#!/usr/bin/env bash
# §11.19.2 ② 人机接力 harness（纯 JVM，不加载 Android）。
#
# 编译闭包：Relay（校验与文案）+ RelayBroker（挂起与裁决）。两者都零 Android、零数据类，
# 只依赖 kotlinx-coroutines 的 StateFlow / CompletableDeferred / withTimeout。
# 一旦谁往这两个文件里塞 Context，这个 runner 会先编译失败，也算一道闸。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-relay

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="$QA_GRADLE_CACHE"
STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar")
COROUTINES=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" "kotlinx-coroutines-core-jvm-*.jar")
# 回落：本机 kotlinc 发行版 lib / CI shim 复原的 /tmp/w7-jars（CI runner 的 /tmp/kotlinc/lib 只有 stdlib）
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
[ -n "${COROUTINES:-}" ] || COROUTINES="$KC_HOME/lib/kotlinx-coroutines-core-jvm.jar"

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for j in "$STDLIB" "$COROUTINES"; do
  if [ ! -f "$j" ]; then echo "FATAL: 缺少依赖 $j" >&2; exit 1; fi
done
DEPS=$STDLIB:$COROUTINES

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling relay harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Relay.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/RelayBroker.kt" \
  "$ROOT/scripts/qa/RelayVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" RelayVerificationKt
