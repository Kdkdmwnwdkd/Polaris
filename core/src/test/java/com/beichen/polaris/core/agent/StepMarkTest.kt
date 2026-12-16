package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「标注入库」（§11.19.2 ③）。
 *
 * 守四件事：
 * 1. **键同源**：复用坑图位置键口径（抹数字变量、坐标按网格），无锚点的工具用 path/command 补；
 *    坏 JSON / 空工具名不记。
 * 2. **文案不越权**：提醒里必须写「这次仍由你决定」——不是禁令；记忆里那句能直接给模型看。
 * 3. **账本**：累加次数、保留 90 天、上限 200 淘汰、坏文件回退 `.bak`、时钟回拨不改旧。
 * 4. **只写不判**：这是本模块的纪律，由 harness 的源码断言守（core 里没有审批入口）。
 */
class StepMarkTest {

    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun tmpFile(): File {
        val dir = Files.createTempDirectory("stepmark-test").toFile()
        dir.deleteOnExit()
        return File(dir, "marks.json")
    }

    // ---- 键 ----

    @Test
    fun `按键文案生成位置键，数字变量被抹掉`() {
        assertEquals("ui_tap#确认", StepMark.keyOf("ui_tap", """{"text":"确认"}"""))
        assertEquals("ui_tap#订单 #", StepMark.keyOf("ui_tap", """{"text":"订单 20261127001"}"""))
        assertEquals("ui_tap#@500,1200", StepMark.keyOf("ui_tap", """{"x":540,"y":1200}"""))
    }

    @Test
    fun `坏 JSON 或空工具名返回 null，不记`() {
        assertNull(StepMark.keyOf("ui_tap", "{这不是 JSON"))
        assertNull(StepMark.keyOf("ui_tap", "[1,2]"))
        assertNull(StepMark.keyOf("  ", """{"text":"确认"}"""))
    }

    @Test
    fun `无锚点工具用路径或命令补锚点，不同文件不并成一步`() {
        val a = StepMark.keyOf("write_file", """{"path":"/sdcard/a.md","content":"x"}""")
        val b = StepMark.keyOf("write_file", """{"path":"/sdcard/b.md","content":"x"}""")
        assertNotNull(a)
        assertNotNull(b)
        assertTrue("应带路径锚点：$a", a!!.startsWith("write_file#/sdcard/a.md"))
        assertFalse("不同文件不能并成同一步", a == b)
        val cmd = StepMark.keyOf("shell_run", """{"command":"rm -rf /sdcard/x"}""")
        assertTrue("应带命令锚点：$cmd", cmd!!.startsWith("shell_run#rm"))
    }

    @Test
    fun `键里的应用与页面不影响标注匹配（按工具加锚点）`() {
        val a = StepMark.keyOf("ui_tap", """{"text":"确认"}""")
        val b = StepMark.keyOf("ui_click", """{"text":"确认"}""")
        assertTrue("不同工具是不同的步骤", a != b)
        val keyed = StepMark.keyOf("ui_tap", """{"text":"确认","resource_id":"btn_ok"}""")
        assertEquals("文案优先于资源 id（与坑图同一条）", "ui_tap#确认", keyed)
    }

    // ---- 文案 ----

    @Test
    fun `提醒说明上次标过并声明这次仍由用户决定`() {
        val now = 10 * day
        val note = StepMarkNote(key = "ui_tap#确认", tool = "ui_tap", hits = 1, lastAt = now - hour)
        val hint = StepMark.hintOf(note, now)
        assertTrue("应带时间：$hint", "上次（1 小时前）" in hint)
        assertTrue("应说标过什么：$hint", StepMark.NOTE in hint)
        assertTrue("不能替用户决定：$hint", "这次仍由你决定" in hint)
        assertFalse("只一次不应说累计：$hint", "累计" in hint)
    }

    @Test
    fun `多次标注补上累计次数`() {
        val now = 10 * day
        val note = StepMarkNote(key = "ui_tap#确认", hits = 3, lastAt = now)
        assertTrue("次数应出现", "累计 3 次" in StepMark.hintOf(note, now))
    }

    @Test
    fun `记忆里的负知识是人话，带动作与工具`() {
        val note = StepMarkNote(key = "ui_tap#确认", tool = "ui_tap", hits = 1, lastAt = 1L)
        val text = StepMark.memoryContent(note)
        assertEquals("用户标注过不该这么做：点了「确认」（ui_tap）", text)
    }

    @Test
    fun `列表一行写清次数与时间`() {
        val now = 10 * day
        val note = StepMarkNote(key = "ui_tap#确认", hits = 2, lastAt = now - hour)
        val line = StepMark.describe(note, now)
        assertTrue("应说不该这么点：$line", "不该这么点" in line)
        assertTrue("应有次数：$line", "共 2 次" in line)
        assertTrue("应有时间：$line", "1 小时前" in line)
    }

    @Test
    fun `位置键翻成人话动作`() {
        val note = StepMarkNote(key = "ui_tap#确认")
        assertEquals("点了「确认」", StepMark.actionOf(note))
    }

    // ---- 账本 ----

    @Test
    fun `同一步累加次数且保留第一次时间，时钟回拨不改旧`() {
        val f = tmpFile()
        val t = 10 * day
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#确认", at = t)
        val second = book.record("ui_tap#确认", at = t + hour)
        assertNotNull(second)
        assertEquals(2, second!!.hits)
        assertEquals("第一次时间不动", t, second.firstAt)
        assertEquals("最近时间刷新", t + hour, second.lastAt)
        // 时钟回拨：at 比 lastAt 早，不能把记录改旧
        val back = book.record("ui_tap#确认", at = t - day)
        assertEquals(t + hour, back!!.lastAt)
        val atNow = book.latestAt("ui_tap#确认", at = t + hour + 1)
        assertNotNull(atNow)
        assertEquals(3, atNow!!.hits)
    }

    @Test
    fun `空键或没有锚点符号的键不记`() {
        val book = StepMarkBook(tmpFile())
        assertNull(book.record(""))
        assertNull(book.record("ui_tap"))
        assertEquals(0, book.size())
    }

    @Test
    fun `超过 90 天没再标就过期，时钟回拨不误判`() {
        val f = tmpFile()
        val t = 100 * day
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#确认", at = t)
        assertNotNull("回拨不误判过期", book.latestAt("ui_tap#确认", at = t - day))
        assertNotNull("正好 90 天还在", book.latestAt("ui_tap#确认", at = t + 90 * day))
        assertNull("超过 90 天过期", book.latestAt("ui_tap#确认", at = t + 90 * day + 1))
        assertTrue(book.snapshot(t + 90 * day + 1).isEmpty())
    }

    @Test
    fun `上限 200 淘汰次数少且最久没出现的`() {
        val t = 10 * day
        val book = StepMarkBook(tmpFile(), now = { t })
        // k0 被标 5 次（最该留下），k1 只 1 次且最早（最该被淘汰）
        repeat(5) { book.record("ui_tap#k0", at = t + it) }
        book.record("ui_tap#k1", at = t + 10)
        for (i in 2 until StepMark.MAX_MARKS) {
            book.record("ui_tap#k$i", at = t + 20 + i)
        }
        assertEquals(StepMark.MAX_MARKS, book.size())
        book.record("ui_tap#extra", at = t + 1000)
        assertEquals(StepMark.MAX_MARKS, book.size())
        assertNull("次数最少且最旧的被淘汰", book.latestAt("ui_tap#k1", at = t + 1000))
        assertNotNull("被常标的位置要留着", book.latestAt("ui_tap#k0", at = t + 1000))
        assertNotNull("新来的留着", book.latestAt("ui_tap#extra", at = t + 1000))
    }

    @Test
    fun `落盘后换一个实例能读回`() {
        val f = tmpFile()
        val t = 10 * day
        StepMarkBook(f, now = { t }).record("ui_tap#确认", at = t)
        val reopened = StepMarkBook(f, now = { t })
        assertEquals(1, reopened.size())
        val note = reopened.latestAt("ui_tap#确认", at = t)
        assertNotNull(note)
        assertEquals("ui_tap", note!!.tool)
    }

    @Test
    fun `主文件写坏回退到 bak，两个都坏当空表`() {
        val f = tmpFile()
        val t = 10 * day
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#确认", at = t)
        // 第二次写盘才把上一版留成 .bak
        book.record("ui_tap#下一步", at = t + 1)
        val bak = File(f.path + ".bak")
        assertTrue("应有 .bak", bak.exists())
        f.writeText("{ 这不是 JSON")
        val fallback = StepMarkBook(f, now = { t })
        assertEquals("坏主文件应回退到上一版 .bak", 1, fallback.size())
        assertNotNull(fallback.latestAt("ui_tap#确认", at = t))
        // 两个都坏：当空表，不崩
        bak.writeText("也不是 JSON")
        val empty = StepMarkBook(f, now = { t })
        assertEquals(0, empty.size())
    }

    @Test
    fun `清空会落盘，重开仍然是空的`() {
        val f = tmpFile()
        val t = 10 * day
        val book = StepMarkBook(f, now = { t })
        book.record("ui_tap#确认", at = t)
        book.clear()
        assertEquals(0, book.size())
        assertEquals(0, StepMarkBook(f, now = { t }).size())
    }

    @Test
    fun `解码净化坏条目：去空键、合并重复取次数大的`() {
        val text = """
            [
              {"key": "", "hits": 1, "lastAt": 5},
              {"key": "ui_tap#确认", "hits": 1, "lastAt": 5},
              {"key": "ui_tap#确认", "hits": 3, "lastAt": 10}
            ]
        """.trimIndent()
        val notes = StepMark.decode(text)
        assertEquals(1, notes.size)
        assertEquals(3, notes.first().hits)
        assertEquals(10L, notes.first().lastAt)
    }
}
