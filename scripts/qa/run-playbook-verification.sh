#!/usr/bin/env bash
# §11.21.1「两段式执行」第二段 QA 行为验证：编译 + 运行（离线）。
#
# 只编三个源文件：Rehearsal（出界词表）、UiDangerWords（词表来源）、Playbook（守门）。
# 三个都刻意保持「零 Android」——一旦有人往它们里塞 Context，这里会立刻编译失败，
# 也算一道闸。
#
# 为什么这一段必须有判据：它错了不会崩，只会让「用户批了查订单、模型顺手付了款」
# 在代码层面完全合法——没有任何异常、没有任何日志，钱就出去了。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
source "$ROOT/scripts/qa/lib/deps.sh"

CACHE="$QA_GRADLE_CACHE"
KOTLINC=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable" "kotlin-compiler-embeddable-*.jar")
STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar")
TROVE=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.intellij.deps/trove4j" "trove4j-*.jar")
JB_ANNOTATIONS=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains/annotations" "annotations-*.jar")
# JsonObject 的构造与取值要序列化运行期（Playbook.actionOf 的参数就来自这里）。
SER_JSON=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar")
SER_CORE=$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar")

[ -n "${KOTLINC:-}" ] || KOTLINC="$KC_HOME/lib/kotlin-compiler.jar"
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
if [ ! -f "$KOTLINC" ]; then
  echo "KS_HARNESS_SKIP $(basename "$0") 找不到 Kotlin 编译器（$KOTLINC）" >&2
  exit 3
fi
for j in "$SER_JSON" "$SER_CORE"; do
  if [ ! -f "${j:-/nonexistent}" ]; then
    echo "KS_HARNESS_SKIP $(basename "$0") 缺少序列化运行期（$j）" >&2
    exit 3
  fi
done

OUT=/tmp/qa-verify-playbook
DEPS=$STDLIB:$SER_JSON:$SER_CORE
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling playbook harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -classpath "$DEPS" \
  -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/UiDangerWords.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Rehearsal.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/Playbook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DoneCriteria.kt" \
  "$ROOT/scripts/qa/PlaybookVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" PlaybookVerificationKt
