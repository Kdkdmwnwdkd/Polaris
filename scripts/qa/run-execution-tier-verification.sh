#!/usr/bin/env bash
# 执行取向两档 harness（总表 §11.21.5 ①）：档位与计划模式同一个真源；
# 报价只报能算的输入侧估算，未知说未知，绝不编时间。纯 JVM，不需要模拟器。
#
# 与其它 runner 一致的两级构件解析：优先 Gradle 缓存，缺失时回落本机 kotlinc 发行版。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
source scripts/qa/lib/deps.sh
OUT=/tmp/qa-verify-execution-tier

: "${QA_GRADLE_CACHE:=${AGENTKIT_GRADLE_CACHE:-${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1}}"
CACHE="$QA_GRADLE_CACHE"
KOTLINC_JAR=$(find "$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable" -name "kotlin-compiler-embeddable-*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
STDLIB=$(find "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" -name "kotlin-stdlib-1.9*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
SERIALIZATION=$(find "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" -name "*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
SER_CORE=$(find "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" -name "*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
SER_PLUGIN=$(find "$CACHE/org.jetbrains.kotlin/kotlin-serialization-compiler-plugin-embeddable" -name "*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
TROVE=$(find "$CACHE/org.jetbrains.intellij.deps/trove4j" -name "trove4j-*.jar" 2>/dev/null | sort -V | tail -1) || true
COROUTINES=$(find "$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" -name "*.jar" 2>/dev/null | grep -v sources | sort -V | tail -1) || true
JB_ANNOTATIONS=$(find "$CACHE/org.jetbrains/annotations" -name "annotations-*.jar" 2>/dev/null | sort -V | tail -1) || true

# SER_PLUGIN 也要进条件：缓存里命中编译器/序列化库但**没有插件**时，
# 原来会跳过整个回落块，-Xplugin 拿到空串，编译器报
# 「plugin classpath entry points to a non-existent location:」——看着像路径笔误。
if [ -z "${KOTLINC_JAR:-}" ] || [ -z "${STDLIB:-}" ] || [ -z "${SERIALIZATION:-}" ] || [ -z "${SER_PLUGIN:-}" ]; then
  KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
  if [ -x "$KC_HOME/bin/kotlinc" ]; then
    KOTLINC_BIN="$KC_HOME/bin/kotlinc"
    STDLIB=${STDLIB:-$KC_HOME/lib/kotlin-stdlib.jar}
    SER_PLUGIN=${SER_PLUGIN:-$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar}
    SERIALIZATION=${SERIALIZATION:-$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm/1.6.3" "*.jar")}
    # 历史遗留路径：只有缓存完全没有时才用（沙箱里手工放的一次性产物）
    [ -n "${SERIALIZATION:-}" ] || SERIALIZATION=/tmp/w7-jars/kotlinx-serialization-json-jvm-1.6.3.jar
    SER_CORE=${SER_CORE:-$(qa_find_jar "$QA_GRADLE_CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm/1.6.3" "*.jar")}
    # 历史遗留路径：只有缓存完全没有时才用（沙箱里手工放的一次性产物）
    [ -n "${SER_CORE:-}" ] || SER_CORE=/tmp/w7-jars/kotlinx-serialization-core-jvm-1.6.3.jar
  fi
fi

if [ -z "${KOTLINC_BIN:-}" ] && [ -z "${KOTLINC_JAR:-}" ]; then
  echo "FATAL: 找不到 kotlinc（Gradle 缓存与本机发行版均缺失）" >&2
  exit 1
fi
for j in "$STDLIB" "$SERIALIZATION" "$SER_CORE"; do
  [ -f "${j:-}" ] || { echo "FATAL: 缺少依赖 $j" >&2; exit 1; }
done

DEPS="$STDLIB:$SERIALIZATION:$SER_CORE"
[ -n "${COROUTINES:-}" ] && [ -f "${COROUTINES:-}" ] && DEPS="$DEPS:$COROUTINES"
[ -n "${JB_ANNOTATIONS:-}" ] && [ -f "${JB_ANNOTATIONS:-}" ] && DEPS="$DEPS:$JB_ANNOTATIONS"


SRC_CORE="$ROOT/core/src/main/java/com/beichen/polaris"
CS="$ROOT/app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt"
BAR="$ROOT/app/src/main/java/com/beichen/polaris/ui/ExecutionTierBar.kt"
CONTRACT="$ROOT/app/src/main/java/com/beichen/polaris/ui/contract/ChatContracts.kt"
SETTINGS="$ROOT/app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt"
TIER="$SRC_CORE/core/agent/ExecutionTier.kt"

SRCS=(
  "$SRC_CORE/core/llm/ModelPricing.kt"
  "$SRC_CORE/core/agent/RunReceipt.kt"
  "$SRC_CORE/core/agent/ExecutionTier.kt"
  "$ROOT/scripts/qa/ExecutionTierVerification.kt"
)

PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }
g() { grep -qF -- "$2" "$1" 2>/dev/null; }

echo "== 静态：两档与设置页同一个真源，报价只用能算的 =="
if g "$CS" "ExecutionTierBar(" && g "$CS" "onToggle = { vm.setPlanMode(it) }"; then
  pass "输入区两档切换写回 setPlanMode（与设置页同一个开关）"
else
  fail "输入区没接 ExecutionTierBar 或没写回 vm.setPlanMode"
fi
if g "$CS" "val planMode by vm.planMode.collectAsStateWithLifecycle()"; then
  pass "输入区读的是 vm.planMode 这个真源（不另存一份）"
else
  fail "ChatScreen 没有收集 vm.planMode"
fi
if g "$CONTRACT" "val planMode: StateFlow<Boolean>" && g "$CONTRACT" "fun setPlanMode(enabled: Boolean)"; then
  pass "对话契约把 planMode/setPlanMode 暴露给输入区"
else
  fail "ChatContracts 缺 planMode / setPlanMode"
fi
if g "$SETTINGS" "vm.setPlanMode(it)"; then
  pass "设置页仍走同一个 setPlanMode（两处显示不会打架）"
else
  fail "设置页的 setPlanMode 接线被改掉了"
fi
if g "$CS" "ModelPricing.priceFor(config.model)" && g "$CS" "usage?.promptTokens"; then
  pass "报价用同一张牌价表 + 最近一条回答实测的输入 tokens"
else
  fail "ChatScreen 没接 ModelPricing.priceFor 或没有从 usage 取 promptTokens"
fi
if g "$BAR" "ExecutionTier.labelOf(false)" && g "$BAR" "ExecutionTier.labelOf(true)" \
   && g "$BAR" "ExecutionTier.summaryOf(true)" && g "$BAR" "ExecutionTier.extraRoundQuote(promptTokens, price)"; then
  pass "输入区的标签 / 说明 / 报价全部来自 ExecutionTier（界面不自己拼文案）"
else
  fail "ExecutionTierBar 没有全部走 ExecutionTier 的文案与报价"
fi
if g "$TIER" "RunReceipt.USD_TO_CNY" && ! g "$TIER" "7.2"; then
  pass "汇率只用 RunReceipt.USD_TO_CNY 一份（不另写第二个 7.2）"
else
  fail "ExecutionTier 没有用 RunReceipt.USD_TO_CNY 或另写了汇率数字"
fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling execution-tier harness ..."
if [ -n "${KOTLINC_BIN:-}" ]; then
  "$KOTLINC_BIN" -classpath "$DEPS" -Xplugin="${SER_PLUGIN:-}" -d "$OUT" "${SRCS[@]}"
else
  KCP="$KOTLINC_JAR:$STDLIB"
  [ -n "${TROVE:-}" ] && [ -f "${TROVE:-}" ] && KCP="$KCP:$TROVE"
  [ -n "${JB_ANNOTATIONS:-}" ] && [ -f "${JB_ANNOTATIONS:-}" ] && KCP="$KCP:$JB_ANNOTATIONS"
  java -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -Xplugin="${SER_PLUGIN:-}" -classpath "$DEPS" -d "$OUT" "${SRCS[@]}"
fi

echo "[2/2] running ..."
if java -cp "$OUT:$DEPS" ExecutionTierVerificationKt; then
  pass "行为断言（T-1…T-8）全过"
else
  fail "行为断言有红"
fi

echo
echo "TOTAL: PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ] || exit 1
