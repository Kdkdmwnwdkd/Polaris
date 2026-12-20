#!/usr/bin/env bash
# §11.17.8 (2) 审批待办箱 harness：ApprovalInbox（纯规则 + 超时记账）+ 路由/页面/登记接线。
#
# 编译闭包只有 ApprovalInbox + ApprovalTurn + DenyMessage（都零 Android，协程只用到 StateFlow）。
# 接线由读源码断言钉（ChatViewModel 两处记账 / AppDest / AppScaffold / SettingsScreen /
# ApprovalInboxScreen / AppGraph）。
set -euo pipefail

cd "$(dirname "$0")/../.."
ROOT=$(pwd)
OUT=/tmp/qa-verify-approval-inbox

source "$ROOT/scripts/qa/lib/deps.sh"

KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
STDLIB=$KC_HOME/lib/kotlin-stdlib.jar
CORO=${CORO:-$(qa_find_jar "${QA_GRADLE_CACHE:-}/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm" "kotlinx-coroutines-core-jvm-*.jar" 2>/dev/null || true)}
[ -n "${CORO:-}" ] || CORO=$(find /tmp/kc/lib /tmp/gcache -name "kotlinx-coroutines-core-jvm-*.jar" 2>/dev/null | head -1 || true)
[ -n "${CORO:-}" ] || { echo "FATAL: 找不到 kotlinx-coroutines-core-jvm" >&2; exit 1; }

KOTLINC_BIN="$KC_HOME/bin/kotlinc"
if [ ! -x "$KOTLINC_BIN" ]; then
  KOTLINC_BIN=$(qa_kotlinc || true)
fi
if [ -z "$KOTLINC_BIN" ] || [ ! -x "$KOTLINC_BIN" ]; then
  echo "FATAL: 找不到 kotlinc（$KC_HOME/bin/kotlinc）" >&2
  exit 1
fi
if [ ! -f "$STDLIB" ]; then echo "FATAL: 缺少依赖 $STDLIB" >&2; exit 1; fi
if [ ! -f "$CORO" ]; then echo "FATAL: 缺少依赖 $CORO" >&2; exit 1; fi

rm -rf "$OUT" && mkdir -p "$OUT"

echo "[1/2] compiling approval-inbox harness ..."
"$KOTLINC_BIN" -classpath "$STDLIB:$CORO" -d "$OUT" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalInbox.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalGrouping.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/ApprovalTurn.kt" \
  "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/DenyMessage.kt" \
  "$ROOT/scripts/qa/ApprovalInboxVerification.kt"

echo "[2/2] running ..."
java -cp "$OUT:$STDLIB:$CORO" ApprovalInboxVerificationKt
