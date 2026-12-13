#!/usr/bin/env bash
# §11.21.3 未做项 ④ 撤销失败「退化成事前问」harness：编译 + 运行（纯 JVM，不加载 Android）。
#
# 编译闭包：判定（UndoAsk）+ 措辞（WriteUndo）+ 窗口（UndoWindow）。
# 不编 ChatUndoFacade——它依赖 kotlinx-coroutines 的 StateFlow；facade 的行为由
# `ChatUndoAskTest` 钉，接线由这里读源码钉。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-undoask

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar

if [ ! -x "$KC_HOME/bin/kotlinc" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
DEPS=$STDLIB

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling undoask harness ..."
"$KC_HOME/bin/kotlinc" -classpath "$DEPS" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/UndoWindow.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/WriteUndo.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/undo/UndoAsk.kt" \
  "$ROOT/scripts/qa/UndoAskVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$DEPS" UndoAskVerificationKt
