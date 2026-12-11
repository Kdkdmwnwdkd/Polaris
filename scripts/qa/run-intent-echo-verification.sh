#!/usr/bin/env bash
# 意图回声验证：工具调用被翻成了人话，而不是工具名 + 一个裸参数。
#
# 为什么值得单独一个 harness：
# 这东西**不拦任何调用**，失效时没有任何报错——用户看到的只是一行
# `ui_tap / 933`，看起来一切正常。所以判据必须钉住三件容易悄悄退化的事：
#   ① 该说的说到（坐标、路径、命令首行）；
#   ② 不该说的不说（文件正文、URL 里的 token）；
#   ③ 不认识的不装死（`边界外：`），坏输入不崩（null 而不是抛）。
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

ECHO="core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt"
FLOW="app/src/main/java/com/beichen/polaris/ui/TraceFlow.kt"

PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }
has() {
    local name="$1" file="$2" needle="$3"
    if grep -qF -- "$needle" "$file" 2>/dev/null; then pass "$name"; else fail "$name（缺：$needle）"; fi
}

echo "== 静态：接线（只有这两条只能看源码，理由见下） =="
# 为什么只剩两条静态断言：
#  - 「规则存在 / 不依赖 Android」——行为段要编译它，缺了、引了 android 都编不过；
#  - 「三类返回值的语义」——行为段逐条调用验证，比 grep 字面量硬。
# 剩下这两条测的是**主界面有没有真的用上它**：IntentEcho 本身可以完全正确，
# 但 TraceFlow 不接，用户看到的还是 `ui_tap / 933`——功能等于没做，且没有任何报错。
# 这属于「只能在调用点上看源码」的那一类，已在 assertion-baseline.txt 登记。
has "过程流摘要优先用回声" "$FLOW" "IntentEcho.lineOf(t.call.name"
# 回落必须留着：回声返回 null（看一眼的工具 / 坏 JSON）时，摘要不能空白。
has "回声为空时回落到参数取值" "$FLOW" "?: summarizeCall(t.call)"

echo "== 行为：真编真跑（有 kotlinc + 序列化构件才跑，CI 里由 gradle 真编） =="

ROOT="$(pwd)"
source "$ROOT/scripts/qa/lib/deps.sh" 2>/dev/null || true
CACHE="${QA_GRADLE_CACHE:-}"
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "*.jar")
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "*.jar")

if command -v kotlinc >/dev/null 2>&1 && [ -n "${SER_JSON:-}" ] && [ -n "${SER_CORE:-}" ]; then
    TMP="$(mktemp -d)"
    cat > "$TMP/check.kt" <<'EOF'
import com.beichen.polaris.core.agent.IntentEcho

var pass = 0; var fail = 0
fun ok(c: Boolean, n: String, got: String = "") {
    if (c) { pass++; println("  PASS  $n") } else { fail++; println("  FAIL  $n → $got") }
}

fun main() {
    val tap = IntentEcho.lineOf("ui_tap", """{"x":933,"y":1931}""")
    ok(tap == "点击 (933, 1931)", "点击说清坐标", "$tap")

    val write = IntentEcho.lineOf("write_file", """{"path":"a.md","content":"银行卡 6222"}""")
    ok(write != null && write.contains("a.md"), "写文件含路径", "$write")
    ok(write != null && !write.contains("6222"), "写文件不含正文", "$write")

    val cmd = IntentEcho.lineOf("shell_run", """{"command":"ls -la\nrm -rf /tmp/x"}""")
    ok(cmd != null && cmd.startsWith("执行：ls -la") && cmd.contains("共 2 行"), "长命令只取首行", "$cmd")

    ok(IntentEcho.lineOf("ui_tree", "{}") == null, "ui_tree 不回声")
    ok(IntentEcho.lineOf("mcp:foo_bar", "{}") == "边界外：mcp:foo_bar", "名单外点明边界")
    ok(IntentEcho.lineOf("ui_tap", "{}") == "点击屏幕", "认识但缺字段给兜底")
    ok(IntentEcho.lineOf("ui_tap", "{") == null, "坏 JSON 返回 null 不抛")
    ok(IntentEcho.lineOf("ui_tap", "[1,2]") == null, "非对象返回 null 不抛")

    val url = IntentEcho.lineOf("http_request", """{"url":"https://a.com/x?token=abc"}""")
    ok(url != null && !url.contains("abc"), "URL 不带会话参数", "$url")

    println("RESULT: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
EOF
    OUT="$TMP/check.jar"
    if kotlinc "$ECHO" "$TMP/check.kt" -cp "$SER_JSON:$SER_CORE" -include-runtime -d "$OUT" >/tmp/_echo_build.log 2>&1; then
        RES=$(java -cp "$OUT:$SER_JSON:$SER_CORE" CheckKt 2>/dev/null)
        echo "$RES"
        grep -q "FAIL=0" <<<"$RES" && pass "行为断言全过" || fail "行为断言有红"
    else
        echo "  （编译输出见 /tmp/_echo_build.log）"
        tail -3 /tmp/_echo_build.log
        fail "行为断言编译失败"
    fi
    rm -rf "$TMP"
else
    echo "  SKIP  本机缺 kotlinc 或 kotlinx-serialization 构件，行为断言交 CI（静态断言已全跑）"
fi

echo
echo "INTENT-ECHO: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -gt 0 ]; then exit 1; fi
