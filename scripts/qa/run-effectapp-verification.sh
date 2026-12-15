#!/usr/bin/env bash
# §11.21.4 未做项 ②「后果预演规则键带包名」QA 行为验证：编译 + 运行（离线）。
#
# 只编一个零 Android 的源文件 Effects.kt——规则表与匹配逻辑都在里面，往里面塞
# Context / 工具注册表这里立刻编译失败，也算一道闸。
#
# 为什么必须有判据：规则键漏了包名或匹配串台都不报错——微信卸载不提聊天记录、
# 淘宝卸载却提聊天记录，用户读到的是一句看着正常的假话。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
source "$ROOT/scripts/qa/lib/deps.sh"

CACHE="$QA_GRADLE_CACHE"
KOTLINC=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable" "kotlin-compiler-embeddable-*.jar")
STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar")
TROVE=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.intellij.deps/trove4j" "trove4j-*.jar")
JB_ANNOTATIONS=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains/annotations" "annotations-*.jar")

[ -n "${KOTLINC:-}" ] || KOTLINC="$KC_HOME/lib/kotlin-compiler.jar"
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
if [ ! -f "$KOTLINC" ]; then
  echo "KS_HARNESS_SKIP $(basename "$0") 找不到 Kotlin 编译器（$KOTLINC）" >&2
  exit 3
fi

OUT=/tmp/qa-verify-effectapp
DEPS=$STDLIB
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling effect-app harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -classpath "$DEPS" \
  -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/Effects.kt" \
  "$ROOT/scripts/qa/EffectAppVerification.kt"

echo "[2/2] running ..."
cd "$ROOT"
java -cp "$OUT:$DEPS" EffectAppVerificationKt
