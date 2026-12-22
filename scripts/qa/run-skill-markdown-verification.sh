#!/usr/bin/env bash
# §11.21.12 第 3 条 harness：Agent Skills 标准 SKILL.md 导入 / 导出（只导提示型）。
#
# 编译闭包：SkillMarkdown.kt（纯函数：YAML 子集解析 / 导出 / zip 取文档与打包，零 Android）+ 本 harness。
# 接线由读源码断言钉（ImportedSkillRepository.installSkillMarkdown / SkillController 三条入口与导出 /
# ChatViewModel 行数 / SkillsScreen 对话框与导出按钮 / AppGraph 仍 56）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-skill-markdown

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="${QA_GRADLE_CACHE:-}"
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar" || true)
[ -n "${SER_JSON:-}" ] || SER_JSON=$(find /tmp/kc/lib -name "kotlinx-serialization-json-jvm*.jar" 2>/dev/null | head -1 || true)
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar" || true)
[ -n "${SER_CORE:-}" ] || SER_CORE=$(find /tmp/kc/lib -name "kotlinx-serialization-core-jvm*.jar" 2>/dev/null | head -1 || true)

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for f in "$STDLIB" "$SER_JSON" "$SER_CORE"; do
  if [ ! -f "${f:-}" ]; then echo "FATAL: 缺少依赖 ${f:-<空>}" >&2; exit 1; fi
done

CP="$STDLIB:$SER_JSON:$SER_CORE"
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling skill-markdown harness ..."
"$KOTLINC_BIN" -classpath "$CP" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/skill/SkillMarkdown.kt" \
  "$ROOT/scripts/qa/SkillMarkdownVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$CP" SkillMarkdownVerificationKt
