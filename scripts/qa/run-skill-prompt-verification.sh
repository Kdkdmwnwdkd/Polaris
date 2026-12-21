#!/usr/bin/env bash
# §11.17.5 第二格 harness：把收下的技能注入系统提示当「做法」用（SkillPrompt 规则 +
# 采集器使用记账 + ChatViewModel / 草稿页接线）。
#
# 编译闭包：SkillPrompt + SkillDraft / SkillDraftBox / SkillDraftCollector + 其纯依赖
# （PiiMask←AgentContract←ToolResult、TurnObserver←RunScope）——任一环节塞进 Android 依赖
# 这个 runner 会先编译失败。接线由读源码断言钉（ChatViewModel / RealAgentLoop / DefaultPrompt /
# SkillDraftCollector / SkillDraftScreen / AppScaffold / AppGraph）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-skill-prompt

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
CACHE="${QA_GRADLE_CACHE:-}"
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
CORO=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" "kotlinx-coroutines-core-jvm-*.jar" || true)
[ -n "${CORO:-}" ] || CORO=$(find /tmp/kc/lib -name "kotlinx-coroutines-core-jvm-*.jar" 2>/dev/null | head -1 || true)
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar" || true)
[ -n "${SER_JSON:-}" ] || SER_JSON=$(find /tmp/kc/lib -name "kotlinx-serialization-json-jvm*.jar" 2>/dev/null | head -1 || true)
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar" || true)
[ -n "${SER_CORE:-}" ] || SER_CORE=$(find /tmp/kc/lib -name "kotlinx-serialization-core-jvm*.jar" 2>/dev/null | head -1 || true)
SER_PLUGIN=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-serialization-compiler-plugin-embeddable" "*.jar" || true)
[ -n "${SER_PLUGIN:-}" ] || SER_PLUGIN="$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar"

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
for f in "$STDLIB" "$CORO" "$SER_JSON" "$SER_CORE" "$SER_PLUGIN"; do
  if [ ! -f "${f:-}" ]; then echo "FATAL: 缺少依赖 ${f:-<空>}" >&2; exit 1; fi
done

CP="$STDLIB:$CORO:$SER_JSON:$SER_CORE"
rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling skill-prompt harness ..."
"$KOTLINC_BIN" -Xplugin="$SER_PLUGIN" -classpath "$CP" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/PiiMask.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/journal/RunScope.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/TurnObserver.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SkillDraft.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SkillDraftBox.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SkillDraftStore.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SkillDraftCollector.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/SkillPrompt.kt" \
  "$ROOT/scripts/qa/SkillPromptVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$CP" SkillPromptVerificationKt
