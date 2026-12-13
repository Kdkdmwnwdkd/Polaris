#!/usr/bin/env bash
# §11.21.3 未做项 ③ 跨会话撤销 harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编译闭包：记录编码/判定 + 记录簿 + 窗口 + 原子写。
# 刻意不把 ChatUndoFacade 编进来——它依赖 kotlinx-coroutines 的 StateFlow，
# 而这个 runner 想在「没有 coroutines 扩展」的裸 kotlinc 里跑；
# facade 的行为由 `ChatUndoResumeTest` 钉，接线由这里读源码钉。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-undoresume

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
DEPS=$STDLIB

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling undoresume harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/UndoWindow.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/PendingUndo.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/PendingUndoBook.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/scripts/qa/UndoResumeVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" UndoResumeVerificationKt
