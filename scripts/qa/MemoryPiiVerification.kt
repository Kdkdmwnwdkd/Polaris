/**
 * §11.21.12 第 4 条 harness：记忆导出 / 写入前过 `PiiMask`。
 *
 * 单测（`MemoryPiiTest`）钉规则细节；这里钉**端到端与接线**：
 *  - 行为：导出遮卡号 / 身份证 / 标签、不误伤普通数字、写入（新增 / 编辑 / 截断边界 /
 *    旧库读入 / 备份恢复 / 自动抽取）都在入库前打码、磁盘与导出文件不含原文；
 *  - 接线（读源码）：MemoryStore 与 MemoryExport 都真调到 `PiiMask.mask`、
 *    MemoryScreen 导出结果给出「已遮」提示、三个文件零 Android 依赖。
 */
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.memory.AddOutcome
import com.beichen.polaris.memory.MemoryAutoCapture
import com.beichen.polaris.memory.MemoryExport
import com.beichen.polaris.memory.MemoryItem
import com.beichen.polaris.memory.MemoryStore
import java.io.File
import java.time.ZoneId

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun read(path: String): String {
    val f = File(path)
    if (!f.isFile) throw AssertionError("找不到 $path —— 文件改名了？本 harness 失效")
    return f.readText()
}

private fun countOf(src: String, needle: String): Int {
    var n = 0
    var from = 0
    while (true) {
        val at = src.indexOf(needle, from)
        if (at < 0) return n
        n++
        from = at + needle.length
    }
}

private const val CARD16 = "4111111111111111"
private const val CARD19 = "6222021234567890128"
private const val ID18 = "110105199003071234"
private const val ID_X = "11010519900307123X"

private fun exported(items: List<MemoryItem>): String =
    MemoryExport.toMarkdown(items, nowMs = 1_700_000_000_000, zone = ZoneId.of("Asia/Shanghai"))

private fun item(id: String, content: String, tags: List<String> = emptyList()) = MemoryItem(
    id = id,
    kind = "fact",
    content = content,
    tags = tags,
    createdAt = 1_700_000_000_000,
    updatedAt = 1_700_000_000_000,
)

fun main() {
    println("=== 记忆导出 / 写入前过 PiiMask（§11.21.12 第 4 条）===")
    val root = File(System.getProperty("java.io.tmpdir"), "mem-pii-qa-${System.nanoTime()}")

    check("MP-01 导出正文：卡号（含分组）与身份证都换成占位符，周围文字保留") {
        val md = exported(
            listOf(
                item("a", "我的卡号是 $CARD16，别外传"),
                item("b", "分组卡号 6222 0212 3456 7894"),
                item("c", "身份证 $ID18"),
                item("d", "身份证 X 尾 $ID_X"),
                item("e", "大额卡 $CARD19"),
            )
        )
        assertTrue("16 位卡号不能导出原文", CARD16 !in md)
        assertTrue("分组卡号不能导出原文", "6222 0212 3456 7894" !in md && "6222 0212" !in md)
        assertTrue("身份证不能导出原文", ID18 !in md)
        assertTrue("X 尾身份证不能导出原文", ID_X !in md)
        assertTrue("19 位卡号不能导出原文", CARD19 !in md)
        assertTrue("卡号换成占位符", PiiMask.CARD_MASK in md)
        assertTrue("身份证换成占位符", PiiMask.ID_MASK in md)
        assertTrue("遮了号，别的话还在", "我的卡号是" in md && "别外传" in md)
    }

    check("MP-02 导出标签行里的卡号 / 身份证也遮") {
        val md = exported(listOf(item("a", "正文没号", tags = listOf("常用", "卡$CARD16", "证$ID18"))))
        assertTrue("标签里的卡号不能漏", CARD16 !in md)
        assertTrue("标签里的身份证不能漏", ID18 !in md)
        assertTrue("普通标签保留", "常用" in md)
        assertTrue("标签卡号换成占位符", "卡${PiiMask.CARD_MASK}" in md)
    }

    check("MP-03 导出不误伤普通订单号 / Luhn 不过的数字 / 非法日期") {
        val badLuhn = "4111111111111112"
        val badDate = "110105199013071234"
        val md = exported(
            listOf(
                item("a", "订单号 20261203000001"),
                item("b", "单号 $badLuhn"),
                item("c", "单号 $badDate"),
            )
        )
        assertTrue("14 位订单号保留", "20261203000001" in md)
        assertTrue("Luhn 不过的 16 位不遮", badLuhn in md)
        assertTrue("非法出生日期的 18 位不遮", badDate in md)
        assertTrue("不该出现遮罩", PiiMask.CARD_MASK !in md && PiiMask.ID_MASK !in md)
    }

    check("MP-04 写入即打码：卡号 / 身份证 / 标签都不进内存与磁盘") {
        val dir = File(root, "write")
        val s = MemoryStore(dir)
        val a = s.add("我的卡号是 $CARD16", kind = "fact", tags = listOf("卡$CARD19"))
        val b = s.add("身份证号 $ID18", kind = "fact")
        assertTrue("正文卡号被遮", CARD16 !in a.content && PiiMask.CARD_MASK in a.content)
        assertTrue("标签卡号被遮", a.tags.none { CARD19 in it } && a.tags.any { PiiMask.CARD_MASK in it })
        assertTrue("身份证被遮", ID18 !in b.content && PiiMask.ID_MASK in b.content)
        val disk = File(dir, "memory.json").readText()
        assertTrue("磁盘无卡号", CARD16 !in disk && CARD19 !in disk)
        assertTrue("磁盘无身份证", ID18 !in disk)
    }

    check("MP-05 写入不误伤普通数字") {
        val s = MemoryStore(File(root, "plain"))
        val a = s.add("订单 4111111111111112 已发货", kind = "note")
        val b = s.add("单号 20261203000001", kind = "fact")
        assertTrue("Luhn 不过的 16 位原样保留", "4111111111111112" in a.content)
        assertTrue("14 位数字原样保留", "20261203000001" in b.content)
    }

    check("MP-06 同一张卡号不同分组写法打码后归一化判重，不重复入库") {
        val s = MemoryStore(File(root, "dup"))
        val first = s.add("我的卡号 6222 0212 3456 7894", kind = "fact")
        assertTrue("示例卡号应被遮", "7894" !in first.content)
        val outcome = s.addDetailed("我的卡号 6222-0212-3456-7894", kind = "fact")
        assertTrue("应判为重复，实际 $outcome", outcome is AddOutcome.Duplicated)
        assertEquals("只留一条", 1, s.totalSize())
    }

    check("MP-07 编辑（update）同样打码并落盘") {
        val dir = File(root, "update")
        val s = MemoryStore(dir)
        val a = s.add("喜欢喝美式", kind = "preference")
        assertTrue("update 应成功", s.update(a.id, "卡号 $CARD16 保密", 8, listOf("证$ID18")))
        val u = s.snapshot().first { it.id == a.id }
        assertTrue("正文卡号被遮", CARD16 !in u.content && PiiMask.CARD_MASK in u.content)
        assertTrue("标签身份证被遮", u.tags.none { ID18 in it } && u.tags.any { PiiMask.ID_MASK in it })
        val disk = File(dir, "memory.json").readText()
        assertTrue("落盘无原文", CARD16 !in disk && ID18 !in disk)
    }

    check("MP-08 截断边界：先打码后截断，不留半截卡号") {
        val s = MemoryStore(File(root, "truncate"))
        val content = s.add("记".repeat(1990) + CARD16 + "尾", kind = "fact").content
        assertTrue("长度不超过上限", content.length <= MemoryStore.MAX_CONTENT_CHARS)
        assertTrue("占位符完整出现", PiiMask.CARD_MASK in content)
        assertTrue("不能留下截断后的半截数字", "4111111111" !in content)
    }

    check("MP-09 旧库文件读入即净化，只读不改磁盘") {
        val dir = File(root, "legacy")
        dir.mkdirs()
        val legacy =
            """[{"id":"old","kind":"fact","content":"我的卡号 $CARD16","tags":["证$ID18"],"createdAt":1,"updatedAt":1}]"""
        File(dir, "memory.json").writeText(legacy)
        val s = MemoryStore(dir)
        val loaded = s.list().first()
        assertTrue("内存里旧卡号被遮", CARD16 !in loaded.content && PiiMask.CARD_MASK in loaded.content)
        assertTrue("旧标签身份证被遮", loaded.tags.none { ID18 in it } && loaded.tags.any { PiiMask.ID_MASK in it })
        assertTrue("只读不写：磁盘原样", CARD16 in File(dir, "memory.json").readText())
    }

    check("MP-10 恢复备份（restoreAll）净化并回写打码版") {
        val dir = File(root, "restore")
        val s = MemoryStore(dir)
        s.restoreAll(listOf(item("old", "备份里的卡号 $CARD16", tags = listOf("证$ID18"))))
        val r = s.snapshot().first()
        assertTrue("恢复后正文被遮", CARD16 !in r.content && PiiMask.CARD_MASK in r.content)
        assertTrue("恢复后标签被遮", r.tags.none { ID18 in it } && r.tags.any { PiiMask.ID_MASK in it })
        assertTrue("恢复落盘无原文", CARD16 !in File(dir, "memory.json").readText())
    }

    check("MP-11 自动抽取候选先打码，判重键与库内一致") {
        val captured = MemoryAutoCapture.extract("记住我的卡号是 $CARD16")
        assertTrue("应抽到一条", captured.isNotEmpty())
        val c = captured.first().content
        assertTrue("抽取结果不带原卡号", CARD16 !in c && PiiMask.CARD_MASK in c)
        val s = MemoryStore(File(root, "autocapture"))
        s.add(c, kind = captured.first().kind)
        assertTrue("再抽一次应判重", MemoryAutoCapture.isDuplicate(c, s.activeContents()))
    }

    check("MP-12 接线：写入与导出都真调到 PiiMask.mask，且三个纯文件不依赖 Android") {
        val store = read("app/src/main/java/com/beichen/polaris/memory/MemoryStore.kt")
        val export = read("app/src/main/java/com/beichen/polaris/memory/MemoryExport.kt")
        val capture = read("app/src/main/java/com/beichen/polaris/memory/MemoryAutoCapture.kt")
        val screen = read("app/src/main/java/com/beichen/polaris/ui/MemoryScreen.kt")
        val importLine = "import com.beichen.polaris.core.agent.PiiMask"
        assertTrue("MemoryStore 引 PiiMask", importLine in store)
        assertTrue("MemoryExport 引 PiiMask", importLine in export)
        assertTrue("MemoryAutoCapture 引 PiiMask", importLine in capture)
        assertTrue("MemoryStore 三处写入都调 mask（新增/编辑/读入：2+2+2）", countOf(store, "PiiMask.mask(") >= 6)
        assertTrue("MemoryExport 正文与标签都调 mask", countOf(export, "PiiMask.mask(") >= 2)
        assertTrue("MemoryAutoCapture 抽取调 mask", countOf(capture, "PiiMask.mask(") >= 1)
        assertTrue("导出提示已遮卡号与身份证", "导出内容已遮住卡号与身份证号" in screen)
        assertTrue("导出仍走 MemoryExport", "MemoryExport.toMarkdown(memories)" in screen)
        assertTrue("MemoryStore 零 Android", "import android." !in store)
        assertTrue("MemoryExport 零 Android", "import android." !in export)
        assertTrue("MemoryAutoCapture 零 Android", "import android." !in capture)
    }

    println("PASS=$pass FAIL=$fail")
    root.deleteRecursively()
    if (fail > 0) kotlin.system.exitProcess(1)
}
