#!/usr/bin/env bash
# §11.21.4 未做项 ③「命令的读哪儿与丢什么合成一次查询」QA 行为验证：编译 + 运行（离线）。
#
# 只编四个零 Android 的源文件：Effects、ShellCommandRules（拆段 + 读边界）、
# CommandEffects（后果）、CommandReview（合并查询）。往这几个里塞 Context 或
# 工具注册表，这里立刻编译失败，也算一道闸。
#
# 为什么必须有判据：合并展示写歪了不报错——只读相册的卡片不说为什么问、混合命令
# 只说删目录、写目标被说成读取，三种都只是让用户读到半句假话。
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

OUT=/tmp/qa-verify-commandreview
DEPS=$STDLIB
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling command-review harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -classpath "$DEPS" \
  -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/Effects.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ShellCommandRules.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/CommandEffects.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/effects/CommandReview.kt" \
  "$ROOT/scripts/qa/CommandReviewVerification.kt"

echo "[2/2] running ..."
cd "$ROOT"
java -cp "$OUT:$DEPS" CommandReviewVerificationKt
