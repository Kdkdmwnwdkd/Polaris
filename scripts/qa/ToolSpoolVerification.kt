/**
 * 2026-12-22 harness：工具结果「截断即丢」→ 完整全文落工作区隐藏目录、提示给路径、
 * 用现成 read_file 按 offset/limit 读回（[ToolOutputSpool] / [truncateToolResult] / [ToolResultSpill]）。
 *
 * 行为钉逐条判定；接线读源码钉「代码在、装配不在」：
 *  - 行为：超长落盘且提示带相对路径、按路径读回原文逐字节一致、头尾与 24k 上限仍守住；
 *    未超长不落盘、未装存档点省略提示退回旧文案；同毫秒序号递增不覆盖；
 *    24 小时 / 40 份 / 总字节三道上限生效；超大单条与目录被占不写爆盘不崩、退回旧提示；
 *    只删自己命名的文件；进程级存档点 installForWorkspace 生效、reset 断开。
 *  - 接线：ToolAssembler 装配时按 deps.workspace 装存档点；两处截断调用（ToolRegistry.execute /
 *    RegistryToolExecutor）走默认参数自动落盘；目录放工作区隐藏子目录（listTree 跳过 `.` 开头，
 *    检查点与文件树看不见）；存档实现零 Android、只用 JDK IO 且 fsync 后 rename。
 */
import com.beichen.polaris.core.ToolOutputSpool
import com.beichen.polaris.core.ToolResultSpill
import com.beichen.polaris.core.MAX_TOOL_RESULT_CHARS
import com.beichen.polaris.core.truncateToolResult
import java.io.File
import java.nio.file.Files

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

private fun assertFalse(msg: String, cond: Boolean) {
    if (cond) throw AssertionError(msg)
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

/** 从省略提示里取出 `.tool-output/out-…txt` 路径（模型会照它填 read_file 的 path）。 */
private fun pathIn(marker: String): String {
    val start = marker.indexOf(".tool-output/out-")
    if (start < 0) throw AssertionError("提示里找不到存档路径：$marker")
    val end = marker.indexOf(".txt", start)
    if (end < 0) throw AssertionError("提示里的路径缺扩展名：$marker")
    return marker.substring(start, end + 4)
}

fun main() {
    ToolResultSpill.reset()
    val ws = Files.createTempDirectory("qa-tool-spool").toFile()
    var now = 1_000_000L
    val spool = ToolOutputSpool(File(ws, ToolOutputSpool.DIR_NAME), clock = { now })

    println("== A 行为：超长落盘 + 提示路径 + 读回原文 ==")

    check("E1 超长结果落盘：提示带相对路径与 read_file/offset，按路径读回原文逐字节一致") {
        val text = "HEAD" + "x".repeat(30_000) + "TAIL"
        val out = truncateToolResult(text, MAX_TOOL_RESULT_CHARS, spool)
        assertTrue("不超 24k 上限", out.length <= MAX_TOOL_RESULT_CHARS)
        assertTrue("保留头", out.startsWith("HEAD"))
        assertTrue("保留尾", out.endsWith("TAIL"))
        val rel = pathIn(out)
        assertTrue("路径在工作区隐藏目录下", rel.startsWith(".tool-output/out-"))
        assertTrue("提示点名 read_file", "read_file" in out)
        assertTrue("提示点名 offset/limit", "offset" in out && "limit" in out)
        assertFalse("旧分页话术已被替换", "改用分页参数" in out)
        assertEquals("按路径读回原文", text, File(ws, rel).readText())
        assertTrue("文件确在工作区内", File(ws, rel).canonicalPath.startsWith(ws.canonicalPath + File.separator))
    }

    check("E2 恰好上限不落盘、未装存档点退回旧文案且不写盘") {
        val exact = "a".repeat(MAX_TOOL_RESULT_CHARS)
        val before = spool.count()
        assertEquals("上限内原样返回", exact, truncateToolResult(exact, MAX_TOOL_RESULT_CHARS, spool))
        assertEquals("恰好上限没写新档", before, spool.count())
        ToolResultSpill.reset()
        val out = truncateToolResult("b".repeat(MAX_TOOL_RESULT_CHARS + 1))
        assertTrue("旧文案仍在", "改用分页参数" in out)
        assertFalse("不出现存档路径", ".tool-output" in out)
        assertTrue("仍不超上限", out.length <= MAX_TOOL_RESULT_CHARS)
    }

    check("E3 同一毫秒多份不覆盖；序号递增") {
        val s = ToolOutputSpool(File(ws, "seq"), clock = { now }, dirName = "seq")
        val a = s.keep("第一份")!!
        val b = s.keep("第二份")!!
        assertTrue("路径不同", a != b)
        assertEquals("第一份保留", "第一份", File(ws, a).readText())
        assertEquals("第二份保留", "第二份", File(ws, b).readText())
        assertEquals("共两份", 2, s.count())
    }

    check("E4 三道上限：超 24 小时删、超 40 份删最旧、超总字节从最旧删") {
        var clock = 1_000_000L
        val ttl = ToolOutputSpool(File(ws, "ttl"), clock = { clock }, dirName = "ttl")
        val old = ttl.keep("old")!!
        clock += ToolOutputSpool.TTL_MS
        ttl.keep("edge")
        assertTrue("正好 24 小时还在", File(ws, old).isFile)
        clock += 1
        ttl.keep("after")
        assertFalse("超过 24 小时被删", File(ws, old).exists())

        val many = ToolOutputSpool(File(ws, "many"), clock = { 2_000_000L }, dirName = "many")
        val first = many.keep("0")!!
        repeat(45) { many.keep("v$it") }
        assertEquals("最多 40 份", ToolOutputSpool.MAX_FILES, many.count())
        assertFalse("最旧的被删", File(ws, first).exists())

        val small = ToolOutputSpool(
            File(ws, "bytes"), clock = { 3_000_000L },
            maxFiles = 10, maxTotalBytes = 30, maxEntryChars = 100, dirName = "bytes"
        )
        val x = small.keep("x".repeat(20))!!
        val y = small.keep("y".repeat(20))!!
        assertFalse("为腾空间删最旧", File(ws, x).exists())
        assertTrue("新的留下", File(ws, y).isFile)
        assertEquals("只剩一份", 1, small.count())
    }

    check("E5 超大单条 / 目录被占：不写盘、不抛异常、退回旧提示") {
        val big = ToolOutputSpool(
            File(ws, "big"), clock = { now },
            maxFiles = 10, maxTotalBytes = 100_000, maxEntryChars = 10, dirName = "big"
        )
        assertEquals("超单条上限返回 null", null, big.keep("z".repeat(20)))
        val out = truncateToolResult("z".repeat(5000), 300, big)
        assertTrue("退回旧文案", "改用分页参数" in out)
        assertTrue("守住上限", out.length <= 300)

        val blocked = File(ws, "blocked").apply { writeText("file") }
        val bad = ToolOutputSpool(blocked, clock = { now })
        assertEquals("目录被占返回 null", null, bad.keep("x".repeat(50)))
        val out2 = truncateToolResult("x".repeat(5000), 300, bad)
        assertTrue("当时仍退回旧文案", "改用分页参数" in out2)
    }

    check("E6 只删自己命名的文件：工作区里别的 `.txt` 不动") {
        val dir = File(ws, "foreigndir")
        dir.mkdirs()
        val foreign = File(dir, "out-not-ours.txt").apply { writeText("user") }
        val s = ToolOutputSpool(dir, clock = { now }, maxFiles = 1, dirName = "foreigndir")
        s.keep("A")
        s.keep("B")
        assertTrue("外来文件还在", foreign.isFile)
        assertEquals("内容不变", "user", foreign.readText())
        assertEquals("只算自己的", 1, s.count())
    }

    check("E7 进程级存档点：installForWorkspace 后默认截断自动落盘、reset 后停") {
        val root = Files.createTempDirectory("qa-spill-ws").toFile()
        ToolResultSpill.installForWorkspace(root)
        val text = "q".repeat(5000)
        val out = truncateToolResult(text, 300)
        val rel = pathIn(out)
        assertEquals("默认截断已落盘", text, File(root, rel).readText())
        ToolResultSpill.reset()
        val out2 = truncateToolResult(text, 300)
        assertTrue("reset 后回旧文案", "改用分页参数" in out2)
        root.deleteRecursively()
    }

    println("== B 接线（读源码）==")

    check("E8 ToolAssembler 装配时按 deps.workspace 安装存档点") {
        val src = read("app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt")
        assertTrue("导入存档点", "import com.beichen.polaris.core.ToolResultSpill" in src)
        assertTrue("装配里安装", "ToolResultSpill.installForWorkspace(deps.workspace)" in src)
        val iInstall = src.indexOf("ToolResultSpill.installForWorkspace(deps.workspace)")
        val iFirstTool = src.indexOf("register(HttpRequestTool())")
        assertTrue("安装发生在工具注册前", iInstall in 1 until iFirstTool)
        assertTrue("只装一次", countOf(src, "installForWorkspace(") == 1)
    }

    check("E9 两处真实结果截断走默认存档点，调用点不用改签名也能落盘") {
        val lim = read("core/src/main/java/com/beichen/polaris/core/ToolLimits.kt")
        assertTrue("truncateToolResult 默认取进程级存档点", "spool: ToolOutputSpool? = ToolResultSpill.current()" in lim)
        assertTrue("超长才落盘（先判断长度）", lim.indexOf("if (text.length <= maxChars) return text") in 1 until lim.indexOf("spool?.keep(text)"))
        assertTrue("提示含 read_file 与路径", "read_file 的 path 填它" in lim && "完整结果已存到 \$saved" in lim)
        val reg = read("core/src/main/java/com/beichen/polaris/core/ToolRegistry.kt")
        assertTrue("ToolRegistry.execute 用默认参数截断", "truncateToolResult(formatToolResult(it))" in reg)
        val ex = read("core/src/main/java/com/beichen/polaris/core/agent/ToolExecutor.kt")
        assertTrue("RegistryToolExecutor 用默认参数截断", "truncateToolResult(formatToolResult(result), maxResultChars)" in ex)
    }

    check("E10 存档实现零 Android、原子写有 fsync、目录是工作区隐藏子目录且不进检查点") {
        val sp = read("core/src/main/java/com/beichen/polaris/core/ToolOutputSpool.kt")
        assertFalse("零 Android 依赖", "import android" in sp)
        assertTrue("原子写：先写 tmp 再 rename", "tmp.renameTo(file)" in sp)
        assertTrue("写后 fsync", "fd.sync()" in sp)
        assertTrue("隐藏目录名固定", "const val DIR_NAME: String = \".tool-output\"" in sp)
        val wsStore = read("core/src/main/java/com/beichen/polaris/core/workspace/WorkspaceStore.kt")
        assertTrue("文件树跳过 . 开头（隐藏目录不可见）", "f.name.startsWith(\".\")" in wsStore)
        val cp = read("core/src/main/java/com/beichen/polaris/core/workspace/CheckpointStore.kt")
        assertTrue("检查点走 listTree（因此不含隐藏目录）", "WorkspaceStore.listTree(context)" in cp)
    }

    ws.deleteRecursively()
    println("PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
