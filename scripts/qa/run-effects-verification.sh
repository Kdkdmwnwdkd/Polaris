#!/usr/bin/env bash
# §11.21.4「后果预演」QA 行为验证：编译 + 运行（离线）。
#
# 只编一个源文件 Effects.kt——它零 Android、零序列化依赖，故意保持这么薄：
# 一旦有人往里塞 Context 或工具注册表，这里立刻编译失败，也算一道闸。
#
# 为什么这一段必须有判据：规则词写偏一个字，整条规则永远匹配不上。不报错、
# 不崩溃，只是用户再也看不到「这一步还会顺带弄坏什么」。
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

OUT=/tmp/qa-verify-effects
DEPS=$STDLIB
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling effects harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -classpath "$DEPS" \
  -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/Effects.kt" \
  "$ROOT/scripts/qa/EffectsVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" EffectsVerificationKt
