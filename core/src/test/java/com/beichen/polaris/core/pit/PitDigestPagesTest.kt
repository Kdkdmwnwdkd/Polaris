package com.beichen.polaris.core.pit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坑图按页面分小节（§11.21.2 未做项：坑图页按页面筛选）。
 *
 * 页面特征落地后，同一个应用的首页与支付页各自有坑。平铺在一张卡片里，
 * 用户看到五行「点了「确认」」，只能靠行首那半句前缀猜自己在看哪一页；
 * 而前缀本身是展示层拼的字符串（`"「Pay」页 · " + action`），让 UI 去解析它
 * 等于把「显示用的文字」当成数据读回来——这次能跑，改一次措辞就崩。
 *
 * 所以这一层给出结构化的 [PitDigest.PageSection]，并钉两条排序口径：
 * 应用整体固定最后（它比「Pay 页」粗一级）、页内按次数降序。
 *
 * 这些坏法都不崩：分错组只是让用户点错地方，应用中段变成空白卡片。
 */
class PitDigestPagesTest {

    private val now = 1_800_000_000_000L

    private fun line(action: String, page: String, hits: Int, lastAt: Long = now) =
        PitDigest.PitLine(
            title = if (page.isEmpty()) action else "「$page」页 · $action",
            action = action,
            page = page,
            reason = "没找到那个按钮",
            hits = hits,
            lastAt = lastAt,
            age = "刚刚",
            warns = hits >= PitBook.WARN_HITS
        )

    @Test
    fun `同一应用的两页各成一节，次数各自相加`() {
        val secs = PitDigest.pages(
            listOf(
                line("点了「确认」", "Pay", 5),
                line("点了「提交」", "Pay", 2),
                line("点了「确认」", "Home", 4)
            )
        )
        assertEquals("两页 = 两节", 2, secs.size)
        assertEquals("次数多的页在前", "Pay", secs[0].page)
        assertEquals(7, secs[0].hits)
        assertEquals("页内按次数降序", listOf(5, 2), secs[0].lines.map { it.hits })
        assertEquals(4, secs[1].hits)
    }

    @Test
    fun `应用整体永远最后一节，哪怕它次数最多`() {
        val secs = PitDigest.pages(
            listOf(
                line("跑了条命令", "", 99),
                line("点了「确认」", "Pay", 1)
            )
        )
        assertEquals("应用整体不能顶到第一屏", "Pay", secs.first().page)
        assertEquals("", secs.last().page)
        assertEquals(PitDigest.APP_WIDE_LABEL, secs.last().label)
    }

    @Test
    fun `小节标题：有页面说页名，没页面说应用整体`() {
        assertEquals("「Pay」页", PitDigest.pageLabel("Pay"))
        assertEquals(PitDigest.APP_WIDE_LABEL, PitDigest.pageLabel(""))
        // 大小写是页面名的一部分（PitPage 刻意保留原始大小写），不能在这里被压平
        assertEquals("「PayActivity」页", PitDigest.pageLabel("PayActivity"))
    }

    @Test
    fun `纯动作不带页面前缀，标题带——两者各管一处展示`() {
        val l = line("点了「确认」", "Pay", 3)
        assertEquals("小节标题已说页面，行里再说一遍是噪音", "点了「确认」", l.action)
        assertEquals("平铺时靠前缀区分同名动作", "「Pay」页 · 点了「确认」", l.title)
    }

    @Test
    fun `只有一个页面时只有一节——界面据此不显示筛选`() {
        val secs = PitDigest.pages(
            listOf(line("点了「确认」", "", 3), line("改文件", "", 1))
        )
        assertEquals("全是应用整体", 1, secs.size)
        assertEquals("", secs.single().page)
    }

    @Test
    fun `没有坑时是空列表，不造一个空小节`() {
        assertTrue(
            "空小节会在卡片里留一条有标题没内容的「这个应用整体」",
            PitDigest.pages(emptyList()).isEmpty()
        )
    }

    @Test
    fun `同次数按最近时间排，排序不依赖调用方先排好`() {
        val secs = PitDigest.pages(
            listOf(
                line("点了「确认」", "Pay", 3, lastAt = now - 60_000),
                line("点了「提交」", "Pay", 3, lastAt = now)
            )
        )
        assertEquals("最近发生的在前", "点了「提交」", secs.single().lines.first().action)
    }

    @Test
    fun `组内行序与页面小节不冲突：group 先按次数排，pages 仍按自己的口径重排`() {
        val group = PitDigest.group(
            listOf(
                Pit(key = "com.x/a:Pay/ui_tap#确认", tool = "ui_tap", code = "click_not_found", sample = "", hits = 2, lastAt = now),
                Pit(key = "com.x/ui_tap#确认", tool = "ui_tap", code = "click_not_found", sample = "", hits = 9, lastAt = now),
                Pit(key = "com.x/a:Pay/ui_tap#提交", tool = "ui_tap", code = "click_not_found", sample = "", hits = 4, lastAt = now)
            ),
            now
        ) { null }
        val secs = PitDigest.pages(group.single().lines)
        assertEquals("Pay 页在前", "Pay", secs.first().page)
        assertEquals(6, secs.first().hits)
        assertEquals("应用整体在后", "", secs.last().page)
        assertEquals(9, secs.last().hits)
    }

    @Test
    fun `group 填的纯动作不带页面前缀`() {
        // 必须走 group 再看 action：直接构造 PitLine 只能证明「两个字段可以不一样」，
        // 证明不了「group 真的把纯动作填进去了」——那正是分小节后最要紧的一步。
        val group = PitDigest.group(
            listOf(
                Pit(key = "com.x/a:Pay/ui_tap#确认", tool = "ui_tap", code = "click_not_found", sample = "", hits = 2, lastAt = now)
            ),
            now
        ) { null }
        val line = PitDigest.pages(group.single().lines).single().lines.single()
        assertEquals("点了「确认」", line.action)
        assertEquals("平铺时仍带前缀", "「Pay」页 · 点了「确认」", line.title)
    }

    @Test
    fun `筛选值失效时回退到全部，不显示空白`() {
        val secs = PitDigest.pages(listOf(line("点了「确认」", "Pay", 3)))
        assertNull("没选就是不筛", PitDigest.resolvePick(secs, null))
        assertEquals("选中的页面还在，保留", "Pay", PitDigest.resolvePick(secs, "Pay"))
        assertNull(
            "页面没了还按旧值筛，会得到空列表——卡片空白，用户以为这个应用没有坑",
            PitDigest.resolvePick(secs, "Gone")
        )
    }
}
