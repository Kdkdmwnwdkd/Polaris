#!/usr/bin/env bash
# 记忆导出验证：记忆库能变成一份「读回来还是原话」的 Markdown。
#
# 为什么单独一个 harness：
# 导出是用户**唯一能带走记忆**的出口，而它坏掉的样子很安静——
# 截断、转义丢字、时间错时区、置顶顺序漂移，在分享面板里都看不出来。
# 所以这里既钉接线（按钮有没有真的调到导出），也钉行为（原样、顺序、失效标注、一万条）。
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

EXPORT="app/src/main/java/com/beichen/polaris/memory/MemoryExport.kt"
SCREEN="app/src/main/java/com/beichen/polaris/ui/MemoryScreen.kt"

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
# 说明：这里只编译 MemoryExport 本体（100% 真实代码），数据类用同名字段的最小替身。
# 替身不参与判定——真实 MemoryItem 的字段一旦改名，Gradle 编译会先红，不存在悄悄漂移。
if command -v kotlinc >/dev/null 2>&1; then
    TMP="$(mktemp -d)"
    cat > "$TMP/stub.kt" <<'EOF'
package com.beichen.polaris.memory

// 替身只提供 MemoryExport 读取的字段；真实类型见 app/.../memory/MemoryStore.kt
class MemoryItem(
    val id: String,
    val kind: String,
    val content: String,
    val tags: List<String> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
    val salience: Int = 5,
    val pinned: Boolean = false,
    val invalidAt: Long = 0,
) {
    val isActive: Boolean get() = invalidAt <= 0
}
EOF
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
    OUT="$TMP/check.jar"
    if kotlinc "$EXPORT" "$TMP/stub.kt" "$TMP/check.kt" -include-runtime -d "$OUT" >/tmp/_memory_export_build.log 2>&1; then
        RES=$(java -cp "$OUT" CheckKt 2>/dev/null)
        echo "$RES"
        grep -q "FAIL=0" <<<"$RES" && pass "行为断言全过" || fail "行为断言有红"
    else
        echo "  （编译输出见 /tmp/_memory_export_build.log）"
        tail -3 /tmp/_memory_export_build.log
        fail "行为断言编译失败"
    fi
    rm -rf "$TMP"
else
    echo "  SKIP  本机无 kotlinc，行为断言交 CI 的 gradle 单测（MemoryExportTest）"
fi

echo
echo "MEMORY-EXPORT: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -gt 0 ]; then exit 1; fi
