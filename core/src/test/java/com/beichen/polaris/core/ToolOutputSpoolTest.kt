package com.beichen.polaris.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 工具结果「完整全文落盘」的门槛（[ToolOutputSpool] / [truncateToolResult] / [ToolResultSpill]）。
 *
 * 每条对着一种「不报错、只是截掉的中段永远找不回或把盘写爆」的坏法：
 *  - 落盘了但提示没给路径 / 读回不是原文 / 短结果也落盘；
 *  - 同一毫秒互相覆盖 / 超 24 小时不删 / 超份数或总字节不裁；
 *  - 超大结果硬写 / 删到外来文件 / 目录被占就崩；
 *  - 进程级存档点装了不生效、reset 断不开。
 */
class ToolOutputSpoolTest {

    private lateinit var ws: File
    private var now = 1_000_000L
    private lateinit var spool: ToolOutputSpool

    @Before
    fun setUp() {
        ToolResultSpill.reset()
        ws = Files.createTempDirectory("spool-ws").toFile()
        now = 1_000_000L
        spool = ToolOutputSpool(File(ws, ToolOutputSpool.DIR_NAME), clock = { now })
    }

    @After
    fun tearDown() {
        ToolResultSpill.reset()
        ws.deleteRecursively()
    }

    @Test
    fun `落盘：超长才存全文、提示带路径、按路径读回逐字节相同`() {
        val text = "a".repeat(300) + "中段内容" + "b".repeat(300)
        val out = truncateToolResult(text, maxChars = 200, spool = spool)

        assertTrue("截断后不超上限", out.length <= 200)
        assertTrue("头部保留", out.startsWith("aaa"))
        assertTrue("尾部保留", out.endsWith("bbb"))
        val f = File(ws, ToolOutputSpool.DIR_NAME).listFiles()!!.single { it.name.endsWith(".txt") }
        val rel = "${ToolOutputSpool.DIR_NAME}/${f.name}"
        assertTrue("提示里写明相对工作区的路径：$out", rel in out)
        assertTrue("提示里点名 read_file", "read_file" in out)
        assertTrue("提示里点名 offset", "offset" in out)
        assertFalse("旧提示被替换", "改用分页参数" in out)
        assertEquals("按相对路径读回原文", text, File(ws, rel).readText())

        // 未超长的结果不落盘：文件数仍为 1
        assertEquals("short", truncateToolResult("short", maxChars = 200, spool = spool))
        assertEquals("短结果不写档", 1, spool.count())
    }

    @Test
    fun `没装存档点：不写盘，省略提示保持旧文案`() {
        val text = "x".repeat(500)
        val out = truncateToolResult(text, maxChars = 200)
        assertTrue("旧文案仍含分页提示", "改用分页参数" in out)
        assertFalse("不出现存档路径", ".tool-output" in out)
        assertEquals("不落盘", 0, spool.count())
    }

    @Test
    fun `未超长不触发落盘`() {
        val text = "y".repeat(200)
        val out = truncateToolResult(text, maxChars = 200, spool = spool)
        assertEquals("恰好等于上限原样返回", text, out)
        assertFalse("目录都没建", File(ws, ToolOutputSpool.DIR_NAME).exists())
    }

    @Test
    fun `同一毫秒多次落盘：序号递增、互不覆盖`() {
        val a = spool.keep("第一份")
        val b = spool.keep("第二份")
        assertNotNull(a)
        assertNotNull(b)
        assertTrue("路径不同：$a / $b", a != b)
        assertEquals("第一份仍在", "第一份", File(ws, a!!).readText())
        assertEquals("第二份在", "第二份", File(ws, b!!).readText())
        assertEquals("两份都计入", 2, spool.count())
    }

    @Test
    fun `超过 24 小时删旧档：边界正好 24 小时仍留`() {
        val t0 = now
        val old = spool.keep("old")!!
        now = t0 + ToolOutputSpool.TTL_MS
        spool.keep("newAtBoundary")
        assertTrue("正好 24 小时不清", File(ws, old).isFile)
        assertEquals("两份都在", 2, spool.count())

        now = t0 + ToolOutputSpool.TTL_MS + 1
        val newer = spool.keep("newer")
        assertNotNull(newer)
        assertFalse("超过 24 小时被删", File(ws, old).exists())
        assertEquals("边界新增的那份还留着", 2, spool.count())
    }

    @Test
    fun `数量上限：写入第 4 份时最旧的被删`() {
        val s = ToolOutputSpool(File(ws, "cap"), clock = { now }, maxFiles = 3, dirName = "cap")
        val a = s.keep("A")!!
        val b = s.keep("B")!!
        val c = s.keep("C")!!
        assertEquals("三份都在", 3, s.count())
        val d = s.keep("D")!!
        assertFalse("最旧 A 被删", File(ws, a).exists())
        assertTrue("B 还在", File(ws, b).isFile)
        assertTrue("C 还在", File(ws, c).isFile)
        assertTrue("新 D 在", File(ws, d).isFile)
        assertEquals("不超上限", 3, s.count())
    }

    @Test
    fun `总字节上限：从最旧删到不超限、新档留下`() {
        val s = ToolOutputSpool(
            File(ws, "bytes"), clock = { now },
            maxFiles = 10, maxTotalBytes = 30, maxEntryChars = 100, dirName = "bytes"
        )
        val first = s.keep("a".repeat(20))!!
        val second = s.keep("b".repeat(20))!!
        assertFalse("最旧为腾空间被删", File(ws, first).exists())
        assertTrue("新的一份在", File(ws, second).isFile)
        assertEquals("只剩一份", 1, s.count())
    }

    @Test
    fun `单条超上限不落盘：退回旧提示、不写爆盘`() {
        val s = ToolOutputSpool(
            File(ws, "big"), clock = { now },
            maxFiles = 10, maxTotalBytes = 100_000, maxEntryChars = 10
        )
        assertNull("单条超限返回 null", s.keep("z".repeat(11)))
        assertEquals("一份都没写", 0, s.count())
        val out = truncateToolResult("x".repeat(500), maxChars = 200, spool = s)
        assertTrue("退回旧文案", "改用分页参数" in out)
        assertTrue("不超上限", out.length <= 200)
        assertEquals("依然没写盘", 0, s.count())
    }

    @Test
    fun `只删自己命名的文件：外来文件不动`() {
        val dir = File(ws, "foreign")
        dir.mkdirs()
        val foreign = File(dir, "notes.txt").apply { writeText("keep me") }
        val s = ToolOutputSpool(dir, clock = { now }, maxFiles = 1)
        s.keep("A")
        s.keep("B")
        assertTrue("外来文件还在", foreign.isFile)
        assertEquals("外来文件内容不变", "keep me", foreign.readText())
        assertEquals("自己的只留一份", 1, s.count())
    }

    @Test
    fun `目录被文件占住：不崩、返回 null、退回旧提示`() {
        val target = File(ws, "blocked")
        target.writeText("not a dir")
        val s = ToolOutputSpool(target, clock = { now })
        assertNull("不抛异常，返回 null", s.keep("x".repeat(100)))
        val out = truncateToolResult("x".repeat(500), maxChars = 200, spool = s)
        assertTrue("退回旧文案", "改用分页参数" in out)
        assertTrue("不超上限", out.length <= 200)
    }

    @Test
    fun `进程级存档点：installForWorkspace 后默认截断自动落盘，reset 后停`() {
        ToolResultSpill.installForWorkspace(ws)
        val text = "q".repeat(600)
        val out = truncateToolResult(text, maxChars = 200)
        val dir = File(ws, ToolOutputSpool.DIR_NAME)
        val f = dir.listFiles()!!.single { it.name.endsWith(".txt") }
        assertTrue("默认截断走存档点", ".tool-output/${f.name}" in out)
        assertEquals("读回原文", text, File(ws, ".tool-output/${f.name}").readText())

        ToolResultSpill.reset()
        assertNull("reset 后无存档点", ToolResultSpill.current())
        val out2 = truncateToolResult(text, maxChars = 200)
        assertTrue("reset 后回旧文案", "改用分页参数" in out2)
        assertEquals("文件数不变", 1, dir.listFiles()!!.count { it.name.endsWith(".txt") })
    }
}
