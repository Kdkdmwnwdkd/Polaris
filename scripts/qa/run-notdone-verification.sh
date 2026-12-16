#!/usr/bin/env bash
# §11.19.6「没做，为什么」harness（纯 JVM，行为验证）。
#
# 行为：真实 RegistryToolExecutor 走审批拒绝 / 没人回应 / 反复失败三条路径，
# 记账本、读提示、验单例与落盘。静态：三个写点、审批卡那一行、设置入口与路由。
# 与 run-unknown-replay 同类：需要 AGP 编译产物，不依赖网络与设备。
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

OUT=/tmp/qa-verify-notdone
DEPS=$CLASSES:$STDLIB:$COROUTINES:$SERIALIZATION:$SER_CORE:$OKHTTP:$OKIO

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling not-done harness ..."
java -cp "$KOTLINC:$STDLIB:$TROVE:$JB_ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -Xfriend-paths="${CLASSES//:/,}" \
  -classpath "$DEPS" \
  -d "$OUT" "$ROOT/scripts/qa/NotDoneVerification.kt"

echo "[2/3] running ..."
cd "$ROOT"
java -cp "$OUT:$DEPS" NotDoneVerificationKt

echo "[3/3] 接线断言（源码）..."
PASS=0; FAIL=0
pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }
g() { grep -qF -- "$2" "$1" 2>/dev/null; }

EXEC="core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt"
FG="core/src/main/java/com/beichen/polaris/core/FailureGuard.kt"
VM="app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
STORE="app/src/main/java/com/beichen/polaris/notdone/NotDoneStore.kt"
PAGE="app/src/main/java/com/beichen/polaris/ui/NotDoneScreen.kt"
SET="app/src/main/java/com/beichen/polaris/ui/SettingsScreen.kt"
SCAF="app/src/main/java/com/beichen/polaris/ui/AppScaffold.kt"
DEST="app/src/main/java/com/beichen/polaris/ui/AppDest.kt"
CORE="core/src/main/java/com/beichen/polaris/core/agent/NotDone.kt"

if g "$EXEC" "failureGuard.notDone?.refused(" && g "$EXEC" "failureGuard.notDone?.unanswered("; then
  pass "执行器：拒绝分支走 refused、超时分支走 unanswered（都经 failureGuard.notDone）"
else
  fail "执行器里拒绝/超时的记账没接上"
fi

if python3 - "$EXEC" <<'PY'
import sys
src = open(sys.argv[1], encoding="utf-8").read()
denied = src.split("is Consent.Decision.Denied", 1)
timed = src.split("is Consent.Decision.TimedOut", 1)
ok = (len(denied) == 2 and len(timed) == 2
      and ".refused(" in denied[1].split("is Consent.Decision.TimedOut", 1)[0]
      and ".unanswered(" in timed[1].split("is Consent.Decision.Failed", 1)[0]
      and ".unanswered(" not in denied[1].split("is Consent.Decision.TimedOut", 1)[0])
sys.exit(0 if ok else 1)
PY
then
  pass "两个分支各有各的出口：拒绝里没有 unanswered（超时不会被写成被拒）"
else
  fail "拒绝/超时分支的出口串了或没写到各自分支"
fi

if g "$FG" "interface NotDoneSink" && g "$FG" "STUCK_AT_FAILURES = 2" && g "$FG" "cur.failures + 1 == STUCK_AT_FAILURES" && g "$FG" "notDone?.stuck("; then
  pass "FailureGuard：写口是接口（只编守卫的 harness 不多编一个文件）；第 2 次失败记 STUCK"
else
  fail "FailureGuard 的接口写口或 STUCK 时点没接上"
fi

if g "$VM" "notDone = NotDoneStore.of(app.filesDir)" && g "$VM" "ApprovalHints.lineFor(app.filesDir, toolName, args, fgPkg)" && g "app/src/main/java/com/beichen/polaris/ui/ApprovalHints.kt" "NotDoneCard.lineFor(filesDir, toolName, args, fgPkg)"; then
  pass "对话页：把同一个单例交给循环；审批卡那一行走 NotDoneCard（经 ApprovalHints 合成）"
else
  fail "ChatViewModel 的 notDone 透传或卡片那一行没接上"
fi

CARD="app/src/main/java/com/beichen/polaris/ui/NotDoneCard.kt"
if g "$VM" "listOf(roles, holders, undoNote.orEmpty(), lastTime, preview)" && g "$CARD" "PitSite.of(" && g "$CARD" "NotDoneStore.of(filesDir).latestAt(site)"; then
  pass "审批卡正文带上 lastTime；位置键在 NotDoneCard 走 PitSite.of（与执行器/坑图同源）"
else
  fail "审批卡正文没插 lastTime 或位置键没走 PitSite.of"
fi

if python3 - "$VM" <<'PY'
import sys
src = open(sys.argv[1], encoding="utf-8").read()
ok = True
# 只提醒、不改判定：免审跳过那几行与档位判定行里不得出现 NotDone。
for marker in ["ApprovalTier.shouldSkipDialog(", "ApprovalDangerStep.detect(", "approvalTurn.shouldSkipDialog()"]:
    idx = src.find(marker)
    if idx < 0:
        ok = False
        continue
    window = src[max(0, idx - 400):idx + 400]
    if "NotDone" in window:
        ok = False
sys.exit(0 if ok else 1)
PY
then
  pass "只提醒不拦截：免审/档位/超时跳过判定里不出现 NotDone"
else
  fail "NotDone 被塞进了审批是否询问的判定"
fi

if g "$PAGE" "NotDoneStore.of(ctx.filesDir)" && g "$PAGE" "NotDone.actionOf(note)" && g "$PAGE" "NotDone.describe(note, now)" && g "$PAGE" "book.clear()"; then
  pass "「没做的事」页：走单例、人话动作与描述、可清空"
else
  fail "NotDoneScreen 没走单例或没接人话/清空"
fi

if g "$SET" "AppDest.NOT_DONE" && g "$SCAF" "AppDest.NOT_DONE -> NotDoneScreen()" && g "$DEST" 'NOT_DONE("not-done"'; then
  pass "入口与路由：设置「没做的事」→ AppDest.NOT_DONE → NotDoneScreen"
else
  fail "设置入口/路由/AppDest 有一处没接"
fi

if ! grep -q "import android" "$CORE" && ! grep -q "import androidx" "$CORE"; then
  pass "NotDone.kt 零 Android（纯 :core，JVM 可测）"
else
  fail "NotDone.kt 引入了 Android 依赖"
fi

if [ "$FAIL" -ne 0 ]; then
  echo "notdone 静态断言失败：$FAIL"
  exit 1
fi
