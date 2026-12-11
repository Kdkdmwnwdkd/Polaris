package com.beichen.polaris.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 记忆导出的边界。导出是用户唯一能带走记忆的出口——截断、丢字、顺序漂移
 * 在界面上都看不出来，所以每条判据都直接调被测函数。
 */
class MemoryExportTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun item(
        id: String,
        content: String,
        kind: String = "偏好",
        tags: List<String> = emptyList(),
        createdAt: Long = 1_700_000_000_000,
        updatedAt: Long = createdAt,
        salience: Int = 5,
        pinned: Boolean = false,
        invalidAt: Long = 0,
    ) = MemoryItem(
        id = id,
        kind = kind,
        content = content,
        tags = tags,
        createdAt = createdAt,
        updatedAt = updatedAt,
        salience = salience,
        pinned = pinned,
        invalidAt = invalidAt,
    )

    @Test
    fun `空库导出是空清单`() {
        val md = MemoryExport.toMarkdown(emptyList(), nowMs = 1_700_000_000_000, zone = zone)
        assertTrue("要有抬头", md.contains("# 北辰 · 记忆库"))
        assertTrue("要写明 0 条", md.contains("共 0 条"))
        assertFalse("不能出现任何条目", md.contains("## "))
        assertFalse("空库不该有失效说明", md.contains("已失效」"))
    }

    @Test
    fun `正文原样写入不转义`() {
        val raw = """带 *星号* _下划线_ #井号 `反引号` <script>alert(1)</script> "引号" 与 \\反斜杠"""
        val md = MemoryExport.toMarkdown(listOf(item("a", raw)), zone = zone)
        assertTrue("特殊字符必须逐字保留", md.contains(raw))
    }

    @Test
    fun `多行正文完整保留`() {
        val raw = "第一行\n第二行\n\n第四行（前面有空行）"
        val md = MemoryExport.toMarkdown(listOf(item("a", raw)), zone = zone)
        assertTrue("多行必须原样连在一起", md.contains(raw))
    }

    @Test
    fun `置顶在前其余按更新时间倒序`() {
        // 正文用无歧义的标记：别拿「新」「旧」这种字找位置——「更新：」里就有一个「新」，
        // 第一次写这条断言时正是这么错的，红在 iFresh < iPin。
        val old = item("old", "正文AAA", updatedAt = 1_000)
        val fresh = item("fresh", "正文BBB", updatedAt = 3_000)
        val pinned = item("pin", "正文CCC", pinned = true, updatedAt = 2_000)
        val md = MemoryExport.toMarkdown(listOf(fresh, old, pinned), zone = zone)
        val iPin = md.indexOf("正文CCC")
        val iFresh = md.indexOf("正文BBB")
        val iOld = md.indexOf("正文AAA")
        assertTrue("置顶最先：$iPin < $iFresh", iPin in 0 until iFresh)
        assertTrue("其余按更新倒序：$iFresh < $iOld", iFresh < iOld)
    }

    @Test
    fun `失效条目要标注时间且计入失效数`() {
        val live = item("a", "有效内容")
        val dead = item("b", "旧事实", invalidAt = 1_700_100_000_000)
        val md = MemoryExport.toMarkdown(listOf(live, dead), nowMs = 1_700_000_000_000, zone = zone)
        assertTrue("抬头要数出 1 条失效", md.contains("有效 1 · 已失效 1"))
        assertTrue("要写失效时间", md.contains("已失效（"))
        assertTrue("旧事实本身要留着", md.contains("旧事实"))
    }

    @Test
    fun `标签用顿号连接 无标签不出现该行`() {
        val md = MemoryExport.toMarkdown(
            listOf(
                item("a", "有标签", tags = listOf("偏好", "风格")),
                item("b", "无标签"),
            ),
            zone = zone,
        )
        assertTrue(md.contains("- 标签：偏好、风格"))
        assertEquals("只有一条有标签", 1, Regex("- 标签：").findAll(md).count())
    }

    @Test
    fun `空 kind 回落为记忆`() {
        val md = MemoryExport.toMarkdown(listOf(item("a", "x", kind = "")), zone = zone)
        assertTrue(md.contains("## 1. 记忆 · 重要度"))
    }

    @Test
    fun `时区决定时间串`() {
        val at = 1_700_000_000_000 // 2023-11-14 22:13 UTC，上海 +8 即次日 06:13
        val sh = MemoryExport.toMarkdown(listOf(item("a", "x")), nowMs = at, zone = zone)
        val utc = MemoryExport.toMarkdown(listOf(item("a", "x")), nowMs = at, zone = ZoneId.of("UTC"))
        assertTrue(sh.contains("2023-11-15 06:13"))
        assertTrue(utc.contains("2023-11-14 22:13"))
    }

    @Test
    fun `文件名带日期`() {
        val name = MemoryExport.fileName(1_700_000_000_000, zone)
        assertEquals("北辰记忆-2023-11-15", name)
    }

    @Test
    fun `一万条不 OOM 且一条不丢`() {
        val many = (1..10_000).map { item("m$it", "第 $it 条记忆内容，带一点长度好让拼接真的发生") }
        val started = System.currentTimeMillis()
        val md = MemoryExport.toMarkdown(many, zone = zone)
        val cost = System.currentTimeMillis() - started
        assertEquals("条数不能丢", 10_000, Regex("^## \\d+\\. ", RegexOption.MULTILINE).findAll(md).count())
        assertTrue("一万条不该拼到超时（实际 ${cost}ms）", cost < 5_000)
        assertTrue("抬头条数要对", md.contains("共 10000 条"))
    }
}
