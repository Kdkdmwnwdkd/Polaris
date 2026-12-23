#!/usr/bin/env bash
# §11.21.12 第 5 条 harness：内置 GGUF 推荐表更新（Gemma 4 / Qwen3.5）。
#
# 纯数据也有坏法：URL 与文件名差一个字符就是 404、体积写错量级页面显示的 MB 全错、
# 同名条目让 modelFile 指向随机文件、把 Gemma 2 的 supportsSystemPrompt 误标成 true。
# 数据在 GgufCatalog.kt（零 Android），这里真编一遍跑行为断言，再读源码钉接线。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-gguf-catalog

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
if [ ! -f "$STDLIB" ]; then
  echo "FATAL: 缺少 kotlin-stdlib（$STDLIB）" >&2
  exit 1
fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling gguf-catalog harness ..."
"$KOTLINC_BIN" -classpath "$STDLIB" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/llm/local/GgufCatalog.kt" \
  "$ROOT/scripts/qa/GgufCatalogVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB" GgufCatalogVerificationKt
