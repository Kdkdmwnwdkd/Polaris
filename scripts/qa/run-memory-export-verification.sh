#!/usr/bin/env bash
# 记忆导出验证：记忆库能变成一份「读回来还是原话」的 Markdown。
#
# 为什么单独一个 harness：
# 导出是用户**唯一能带走记忆**的出口，而它坏掉的样子很安静——
# 截断、转义丢字、时间错时区、置顶顺序漂移，在分享面板里都看不出来。
# 所以这里既钉接线（按钮有没有真的调到导出），也钉行为（原样、顺序、失效标注、一万条）。
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1
ROOT=$(pwd)

EXPORT="app/src/main/java/com/beichen/polaris/memory/MemoryExport.kt"
SCREEN="app/src/main/java/com/beichen/polaris/ui/MemoryScreen.kt"

# 行为段依赖（§11.21.12 第 4 条起导出要过 PiiMask）：MemoryExport → PiiMask → AgentContract，
# 需要序列化运行时 + 编译插件。缺任何一件就退回 SKIP（环境不具备不算失败，CI 另有 gradle 单测）。
source "$ROOT/scripts/qa/lib/deps.sh" 2>/dev/null || true
KC_HOME=${KOTLINC_HOME:-/tmp/kotlinc}
KOTLINC_BIN=""
if [ -x "$KC_HOME/bin/kotlinc" ]; then KOTLINC_BIN="$KC_HOME/bin/kotlinc"; fi
if [ -z "$KOTLINC_BIN" ]; then KOTLINC_BIN=$(command -v kotlinc || true); fi
STDLIB="$KC_HOME/lib/kotlin-stdlib.jar"
CACHE="${QA_GRADLE_CACHE:-}"
SER_JSON=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-json-jvm" "kotlinx-serialization-json-jvm-*.jar" 2>/dev/null || true)
if [ -z "${SER_JSON:-}" ]; then SER_JSON=$(ls /tmp/kc/lib/kotlinx-serialization-json-jvm*.jar 2>/dev/null | head -1 || true); fi
SER_CORE=$(qa_find_jar "$CACHE/org.jetbrains.kotlinx/kotlinx-serialization-core-jvm" "kotlinx-serialization-core-jvm-*.jar" 2>/dev/null || true)
if [ -z "${SER_CORE:-}" ]; then SER_CORE=$(ls /tmp/kc/lib/kotlinx-serialization-core-jvm*.jar 2>/dev/null | head -1 || true); fi
SER_PLUGIN="$KC_HOME/lib/kotlinx-serialization-compiler-plugin.jar"

PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); printf '  PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }
has() {
    local name="$1" file="$2" needle="$3"
    if grep -qF -- "$needle" "$file" 2>/dev/null; then pass "$name"; else fail "$name（缺：$needle）"; fi
}
hasnt() {
    local name="$1" file="$2" needle="$3"
    if grep -qF -- "$needle" "$file" 2>/dev/null; then fail "$name（不该出现：$needle）"; else pass "$name"; fi
}

echo "== 静态：分层与接线 =="
# 规则层零 Android：否则 JVM 上跑不了边界，只能真机点，等于没判据。
hasnt "导出规则不依赖 Android" "$EXPORT" "import android."
# 退出文案必须区分「空库」：空库导出一份空文件，用户会以为记忆丢了。
has "空库给提示而不是导空文件" "$SCREEN" "还没有记忆可以导出"
has "导出走 Markdown 真文件通道" "$SCREEN" "shareMarkdownFile("
has "内容确实来自 MemoryExport" "$SCREEN" "MemoryExport.toMarkdown(memories)"

echo "== 行为：真编真跑（有 kotlinc 才跑；CI 里另有 gradle 单测） =="
# 编译闭包用真类：MemoryItem 真定义（MemoryStore.kt）+ 真 PiiMask（导出前打码）。
# 不再用字段替身——导出现在会调 PiiMask，替身省不掉这条依赖，而真类能顺带验证
# 「打码后的导出仍保留原格式」（§11.21.12 第 4 条）。
if [ -n "${KOTLINC_BIN:-}" ] && [ -x "$KOTLINC_BIN" ] && [ -f "$STDLIB" ] \
    && [ -n "${SER_JSON:-}" ] && [ -f "$SER_JSON" ] \
    && [ -n "${SER_CORE:-}" ] && [ -f "$SER_CORE" ] \
    && [ -f "$SER_PLUGIN" ]; then
    TMP="$(mktemp -d)"
    cat > "$TMP/check.kt" <<'EOF'
import com.beichen.polaris.memory.MemoryExport
import com.beichen.polaris.memory.MemoryItem
import java.time.ZoneId

var pass = 0; var fail = 0
fun ok(c: Boolean, n: String, got: String = "") {
    if (c) { pass++; println("  PASS  $n") } else { fail++; println("  FAIL  $n → $got") }
}
fun it(
    id: String, content: String, kind: String = "偏好", tags: List<String> = emptyList(),
    createdAt: Long = 1_700_000_000_000, updatedAt: Long = createdAt, salience: Int = 5,
    pinned: Boolean = false, invalidAt: Long = 0,
) = MemoryItem(id, kind, content, tags, createdAt, updatedAt, salience, pinned, invalidAt)

fun main() {
    val zone = ZoneId.of("Asia/Shanghai")

    val empty = MemoryExport.toMarkdown(emptyList(), nowMs = 1_700_000_000_000, zone = zone)
    ok(empty.contains("共 0 条") && !empty.contains("## "), "空库是空清单", empty)

    val raw = """带 *星号* _下划线_ #井号 `反引号` <script> "引号" 与 \\反斜杠"""
    val md = MemoryExport.toMarkdown(listOf(it("a", raw)), zone = zone)
    ok(md.contains(raw), "特殊字符原样保留")

    val multi = "第一行\n第二行\n\n第四行"
    ok(MemoryExport.toMarkdown(listOf(it("a", multi)), zone = zone).contains(multi), "多行正文完整")

    val order = MemoryExport.toMarkdown(
        listOf(
            it("old", "正文AAA", updatedAt = 1_000),
            it("fresh", "正文BBB", updatedAt = 3_000),
            it("pin", "正文CCC", pinned = true, updatedAt = 2_000),
        ),
        zone = zone,
    )
    val iPin = order.indexOf("正文CCC"); val iFresh = order.indexOf("正文BBB"); val iOld = order.indexOf("正文AAA")
    ok(iPin in 0 until iFresh && iFresh < iOld, "置顶在前·其余按更新倒序", "$iPin/$iFresh/$iOld")

    val dead = MemoryExport.toMarkdown(
        listOf(it("a", "有效"), it("b", "旧事实", invalidAt = 1_700_100_000_000)),
        nowMs = 1_700_000_000_000, zone = zone,
    )
    ok(dead.contains("有效 1 · 已失效 1") && dead.contains("已失效（") && dead.contains("旧事实"),
        "失效条目留档并标注", dead)

    val tz = MemoryExport.toMarkdown(listOf(it("a", "x")), nowMs = 1_700_000_000_000, zone = zone)
    ok(tz.contains("2023-11-15 06:13"), "时间按传入时区", tz.lines().first { "导入于" in it || "导出于" in it })

    ok(MemoryExport.fileName(1_700_000_000_000, zone) == "北辰记忆-2023-11-15", "文件名带日期")

    // §11.21.12 第 4 条：导出前遮卡号 / 身份证号（Luhn 合法的 16 位卡 + 合法出生日期 18 位证）
    val piiIn = "卡号 4111111111111111，身份证 110105199003071234，订单 20261203000001"
    val piiOut = MemoryExport.toMarkdown(listOf(it("a", piiIn, tags = listOf("卡4111111111111111"))), zone = zone)
    ok("4111111111111111" !in piiOut && "110105199003071234" !in piiOut, "导出文件不含卡号与身份证原文", piiOut)
    ok("[银行卡号已隐藏]" in piiOut && "[身份证号已隐藏]" in piiOut, "卡号与身份证换成占位符", piiOut)
    ok("20261203000001" in piiOut, "普通订单号不被误遮", piiOut)
    ok(Regex(Regex.escape("[银行卡号已隐藏]")).findAll(piiOut).count() == 2, "正文与标签里的卡号都遮", piiOut)

    val many = (1..10_000).map { it("m$it", "第 $it 条记忆内容，带一点长度好让拼接真的发生") }
    val t0 = System.currentTimeMillis()
    val big = MemoryExport.toMarkdown(many, zone = zone)
    val cost = System.currentTimeMillis() - t0
    val sections = Regex("^## \\d+\\. ", RegexOption.MULTILINE).findAll(big).count()
    ok(sections == 10_000 && cost < 5_000, "一万条不丢不卡（${cost}ms）", "$sections 条")

    println("RESULT: PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
EOF
    CP="$STDLIB:$SER_JSON:$SER_CORE"
    OUT="$TMP/classes"
    mkdir -p "$OUT"
    if "$KOTLINC_BIN" -Xplugin="$SER_PLUGIN" -classpath "$CP" -d "$OUT" \
        "$ROOT/core/src/main/java/com/beichen/polaris/core/ToolResult.kt" \
        "$ROOT/core/src/main/java/com/beichen/polaris/core/AgentContract.kt" \
        "$ROOT/core/src/main/java/com/beichen/polaris/core/io/AtomicJsonFile.kt" \
        "$ROOT/core/src/main/java/com/beichen/polaris/core/agent/PiiMask.kt" \
        "$ROOT/app/src/main/java/com/beichen/polaris/memory/MemoryAutoCapture.kt" \
        "$ROOT/app/src/main/java/com/beichen/polaris/memory/MemoryStore.kt" \
        "$ROOT/$EXPORT" \
        "$TMP/check.kt" >/tmp/_memory_export_build.log 2>&1; then
        RES=$(java -cp "$OUT:$CP" CheckKt 2>/dev/null)
        echo "$RES"
        grep -q "FAIL=0" <<<"$RES" && pass "行为断言全过" || fail "行为断言有红"
    else
        echo "  （编译输出见 /tmp/_memory_export_build.log）"
        tail -3 /tmp/_memory_export_build.log
        fail "行为断言编译失败"
    fi
    rm -rf "$TMP"
else
    echo "  SKIP  本机无 kotlinc/依赖，行为断言交 CI 的 gradle 单测（MemoryExportTest）"
fi

echo
echo "MEMORY-EXPORT: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -gt 0 ]; then exit 1; fi
