#!/usr/bin/env bash
# 成本小票 harness（总表 §11.21.5）：一句话里有没有把未知说成免费、
# 把 3 厘钱说成 0.00 元、把 0 秒说成瞬间完成。纯 JVM，不需要模拟器。
#
# 与其它 runner 一致的两级构件解析：优先 Gradle 缓存，缺失时回落本机 kotlinc 发行版。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
source scripts/qa/lib/deps.sh
OUT=/tmp/qa-verify-receipt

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

SRC="$ROOT/app/src/main/java/com/beichen/polaris"
# 3.5 拆模块：core/skill/terminal 已移到 :core 模块
SRC_CORE="$ROOT/core/src/main/java/com/beichen/polaris"
VM="$ROOT/app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
FACADE="$ROOT/app/src/main/java/com/beichen/polaris/ui/ReceiptFacade.kt"

# 回滚只碰两件事：备份仓本身 + 它依赖的原子写与文本 diff。
# 闭包刻意压到最小——这一组要能在任何机器上两秒跑完，才有人愿意每次都跑。
SRCS=(
  "$SRC_CORE/core/llm/ModelPricing.kt"
  "$SRC_CORE/core/agent/RunReceipt.kt"
  "$SRC_CORE/core/agent/TurnGauge.kt"
  "$SRC_CORE/core/AgentContract.kt"
  "$SRC_CORE/core/ToolResult.kt"
  "$ROOT/scripts/qa/ReceiptVerification.kt"
)

# ── 接线（文本断言）：小票的计算是纯函数，但「哪几条路在收尾」在 Android 层，
#    编不进 kotlinc。这里只钉三件靠行为测不出来的事：两条收尾路径各一次、
#    regenerate 的那次在 reload 之前、流量按本回合 id 过滤。
PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }
has() { if grep -qF -- "$3" "$2" 2>/dev/null; then pass "$1"; else fail "$1（缺：$3）"; fi; }

echo "== 静态：每一条收尾路径都要记账 =="

n=$(grep -c 'receipt\.finish(' "$VM" 2>/dev/null || true)
if [ "$n" -eq 2 ]; then pass "send 与 regenerate 各一次小票收尾（共 2 处）"; else fail "receipt.finish 出现 ${n:-0} 次（应为 2：send / regenerate）"; fi

# regenerate 分支在 reload 之前收尾：reload 之后就只剩选中变体，本轮工具卡已不在 tail 里，
# 那时再算流量永远是 0（不报错，只是那句「2.1 MB」再也不出现）。
REGEN=$(awk '/override fun regenerate\(\)/{f=1} f{print} f&&/override fun switchVariant/{exit}' "$VM")
fin=$(printf '%s\n' "$REGEN" | grep -n 'receipt\.finish(' | head -1 | cut -d: -f1)
rel=$(printf '%s\n' "$REGEN" | grep -n 'reloadActiveMessages()' | head -1 | cut -d: -f1)
if [ -n "${fin:-}" ] && [ -n "${rel:-}" ] && [ "$fin" -lt "$rel" ]; then
  pass "重来在 reload 之前收尾（否则 tail 已清空，流量恒为 0）"
else
  fail "重来分支的 receipt.finish 缺失或在 reload 之后（fin=${fin:-无} rel=${rel:-无}）"
fi

has "开窗在公共入口：send 与 regenerate 都走 onStarted" "$VM" "receipt.begin().also { chatUndo.beginTurn() }"
has "重来只取本轮：tail 从最后一条用户气泡之后开始" "$VM" "messages.value.takeLastWhile { it !is UiItem.User }, modelCtl.currentModel())"
has "流量按本回合工具 id 过滤" "$FACADE" "history.filterIsInstance<ToolMessage>().mapTo(HashSet()) { it.id }"
has "过滤规则在 RunReceipt（纯函数可测）" "$FACADE" "RunReceipt.traffic("
has "人已切走时整段 tail 不算（别人的卡与这一回合无关）" "$FACADE" "if (ownerActive()) {"
# 2026-12-14：§11.21.8 ① 给 ReceiptFacade 加了第二个入口（rememberDone），
# 构造从尾随 lambda 改成了具名参数。断言跟着改成「具名传 ownerActive」——
# 它要钉的是「人切走时整段 tail 不算」，而不是构造写法长什么样。
has "切走判定接到真实运行态（不是写死的 true）" "$VM" "ownerActive = { isOwnerActive() }"

# 2026-12-14：§11.21.5 未做项——失败/被停止的回合也要有成本小票。
# 读数来自 loop 的 checkpoint 快照（TurnGauge）：若 checkpoint 没接、回合开始没 reset、
# 三条打断路径（send 停止 / send 失败 / 重来停止或失败）漏接，小票要么永远不出现，
# 要么带着上一回合的量出现，都不报错。
has "loop 的 checkpoint 必须接进 TurnGauge" "$VM" "checkpoint = { turnGauge.observe(it) }"
has "新回合开始必须清空 TurnGauge（否则上一轮的量留到下一轮）" "$VM" ".also { turnGauge.reset() }"
has "TurnGauge 读数要装进 ReceiptFacade" "$VM" "gauge = { turnGauge.reading() }"
has "ReceiptFacade 打断入口用 ofInterrupted" "$FACADE" "RunReceipt.ofInterrupted("
has "打断前缀由 stopped 决定（停止/失败分开）" "$FACADE" "if (stopped) RunReceipt.End.STOPPED else RunReceipt.End.FAILED"
has "打断读数按快照的 reported 标记传下去" "$FACADE" "usageReported = r.usageReported"
n_int=$(grep -c 'receipt\.interrupted(' "$VM" 2>/dev/null || true)
if [ "$n_int" -eq 3 ]; then pass "三条打断路径都记小票（send 停止/失败 + 重来失败，共 3 处）"; else fail "receipt.interrupted 出现 ${n_int:-0} 次（应为 3：send 停止 / send 失败 / 重来）"; fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling receipt harness ..."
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
if java -cp "$OUT:$DEPS" ReceiptVerificationKt; then
  pass "行为断言（R-1…R-24）全过"
else
  fail "行为断言有红"
fi

echo
echo "TOTAL: PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ] || exit 1
