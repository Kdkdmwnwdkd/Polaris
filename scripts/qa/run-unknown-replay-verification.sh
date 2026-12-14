#!/usr/bin/env bash
# §11.17.7 第 3 条：结果不明的动作不许换通道重放（纯 JVM，行为验证）。
#
# 与 R6 同类：需要 AGP 编译产物（RegistryToolExecutor / FailureGuard / UnknownReplay
# 来自主源码），不依赖网络与设备。超时预算在用例里压到 40ms，整套秒级跑完。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
source "$ROOT/scripts/qa/lib/deps.sh"

CACHE="$QA_GRADLE_CACHE"
KOTLINC=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable" "kotlin-compiler-embeddable-*.jar")
STDLIB=$(qa_find_jar "$CACHE/org.jetbrains.kotlin/kotlin-stdlib" "kotlin-stdlib-*.jar")
COROUTINES=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" "kotlinx-coroutines-core-jvm-*.jar")
SERIALIZATION=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar")
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar")
TROVE=$(qa_find_jar "$CACHE/org.jetbrains.intellij.deps/trove4j" "trove4j-*.jar")
JB_ANNOTATIONS=$(qa_find_jar "$CACHE/org.jetbrains/annotations" "annotations-*.jar")
OKHTTP=$(qa_find_jar "$CACHE/com.squareup.okhttp3/okhttp" "okhttp-*.jar")
OKIO=$(qa_find_jar "$CACHE/com.squareup.okio/okio-jvm" "okio-jvm-*.jar")

[ -n "${KOTLINC:-}" ] || KOTLINC="$KC_HOME/lib/kotlin-compiler.jar"
[ -n "${STDLIB:-}" ] || STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
if [ ! -f "$KOTLINC" ]; then
  echo "KS_HARNESS_SKIP $(basename "$0") 找不到 Kotlin 编译器（$KOTLINC）" >&2
  exit 3
fi

CLASSES=${AGENTKIT_CLASSES:-$(qa_classpath "$ROOT")}
if [ -z "$CLASSES" ]; then
  echo "KS_HARNESS_SKIP $(basename "$0") 缺少 Gradle 编译产物：$CLASSES" >&2
  echo "  先执行 ./gradlew :app:compileDebugKotlin" >&2
  exit 3
fi

OUT=/tmp/qa-verify-unknown-replay
DEPS=$CLASSES:$STDLIB:$COROUTINES:$SERIALIZATION:$SER_CORE:$OKHTTP:$OKIO

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling unknown-replay harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -Xfriend-paths="${CLASSES//:/,}" \
  -classpath "$DEPS" \
  -d "$OUT" "$ROOT/scripts/qa/UnknownReplayVerification.kt"

echo "[2/3] running ..."
cd "$ROOT"
java -cp "$OUT:$DEPS" UnknownReplayVerificationKt

echo "[3/3] 接线断言（源码顺序）..."
python3 - <<'PY'
import sys
exec_src = open("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt", encoding="utf-8").read()
fg_src = open("core/src/main/java/com/beichen/polaris/core/FailureGuard.kt", encoding="utf-8").read()
fp_at = exec_src.find("failureGuard.check(fingerprint")
guard_at = exec_src.find("failureGuard.unknownReplay.check(")
consent_at = exec_src.find("consent.decide(")
ok = True
if fp_at < 0 or guard_at < 0 or consent_at < 0:
    print("  FAIL  找不到守卫/熔断/审批调用"); ok = False
elif not (fp_at < guard_at < consent_at):
    print(f"  FAIL  顺序不对：熔断@{fp_at} 未知守卫@{guard_at} 审批@{consent_at}"); ok = False
else:
    print("  PASS  未知守卫在熔断之后、审批之前（duplicate_in_batch 仍先报，且不会先弹允许卡）")
n = exec_src.count("failureGuard.unknownReplay.onExecuted(")
if n < 2:
    print(f"  FAIL  结果路径与超时路径应各有一次记账，实际 {n}"); ok = False
else:
    print(f"  PASS  结果路径与超时路径都记账（{n} 处 onExecuted）")
reset_body = fg_src.split("fun resetForTurn()", 1)[-1].split("}", 1)[0]
if "unknownReplay.clear()" not in reset_body:
    print("  FAIL  FailureGuard.resetForTurn 不清未知 → 跨回合继承"); ok = False
else:
    print("  PASS  resetForTurn 清未知（回合作用域，W-8 同一套）")
sys.exit(0 if ok else 1)
PY
