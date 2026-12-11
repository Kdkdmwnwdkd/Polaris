#!/usr/bin/env bash
# §11.21.3 后半「事后撤」harness：编译 + 运行（离线）。
#
# 编四件事：撤销窗口/资格判定（零 Android）+ 它们真正落到的那个备份仓 + 断言。
# 闭包刻意保持这么薄：一旦有人把 Context 塞进 undo 包，这里立刻编译失败。
#
# 为什么必须走真实临时目录：单测能证明「take 返回 Undone」，但证明不了
# 「文件真的回去了」——中间隔着 restoreDetailed，而那一层是最爱「装成功」的地方。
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

OUT=/tmp/qa-verify-undo
DEPS=$STDLIB
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling undo harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -classpath "$DEPS" \
  -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/workspace/FileBackupStore.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/workspace/TextDiff.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/UndoWindow.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/UndoEligible.kt" \
  "$ROOT/scripts/qa/UndoVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" UndoVerificationKt
