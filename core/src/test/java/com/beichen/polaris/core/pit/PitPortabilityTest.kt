package com.beichen.polaris.core.pit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨设备「可携带」判定与合并（§11.21.8）。
 *
 * 这一层的坏法全是**不报错**的：带了坐标过去，另一台机器照样打开坑图页、照样预警，
 * 只是提示的位置指到了别的东西；合并取了覆盖而不是相加，页面上一切正常，
 * 只是「错到 3 次会提醒」永远差一口气。所以每条判据都对着一种「静默错」。
 */
class PitPortabilityTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun pit(
        key: String,
        hits: Int = 3,
        code: String = "click_not_found",
        sample: String = "",
        firstAt: Long = now - day,
        lastAt: Long = now
    ) = Pit(key = key, tool = key.substringAfter('/').substringBefore('#'), code = code, sample = sample, hits = hits, firstAt = firstAt, lastAt = lastAt)

    @Test
    fun `坐标键不带，资源 id 与文案键要带`() {
        assertFalse("坐标换块屏幕就指到别处", PitPortability.carryable("com.tencent.mm/ui_tap#@500,1200"))
        assertTrue("资源 id 与分辨率无关", PitPortability.carryable("com.tencent.mm/ui_tap#@btn_ok"))
        assertTrue("文案是用户看得见的东西", PitPortability.carryable("com.tencent.mm/ui_tap#确认"))
        assertTrue("无参工具的位置就是工具本身", PitPortability.carryable("ui_tree#"))
    }

    @Test
    fun `导出时坐标被剔掉，并且数得出来剔了几条`() {
        val p = PitPortability.portable(
            listOf(
                pit("com.tencent.mm/ui_tap#@500,1200"),
                pit("com.tencent.mm/ui_tap#确认"),
                pit("ui_tap#@100,200")
            ),
            now
        )
        assertEquals("只带得走一条", 1, p.items.size)
        assertEquals("另外两条要数出来，不能静默丢", 2, p.dropped)
    }

    @Test
    fun `坏数据归一：次数不能是 0 或负数，时间不能在未来`() {
        val p = PitPortability.portable(
            listOf(
                pit("ui_tap#确认", hits = 0, lastAt = now + 3 * day, firstAt = 0),
                pit("ui_tap#取消", hits = -5, lastAt = 0, firstAt = 0)
            ),
            now
        )
        assertEquals("次数 0 归一为 1", 1, p.items[0].hits)
        assertEquals("未来时间夹到现在", now, p.items[0].lastAt)
        assertEquals("firstAt 未知时取 lastAt", now, p.items[0].firstAt)
        assertEquals("负数也归一为 1", 1, p.items[1].hits)
    }

    @Test
    fun `同键重复只留一条：老文件可能因并发写留下两份`() {
        val p = PitPortability.portable(
            listOf(pit("ui_tap#确认", hits = 2), pit("ui_tap#确认", hits = 2)),
            now
        )
        assertEquals(1, p.items.size)
        assertEquals("重复的一份要算作被剔掉", 1, p.dropped)
    }

    @Test
    fun `合并是次数相加：两台各错 2 次与 1 次，合起来正好到提醒门槛`() {
        val m = PitPortability.merge(
            local = listOf(pit("com.tencent.mm/ui_tap#确认", hits = 2)),
            incoming = listOf(pit("com.tencent.mm/ui_tap#确认", hits = 1)),
            now = now
        )
        assertEquals(1, m.items.size)
        assertEquals("取较大值会永远差一口气", 3, m.items[0].hits)
        assertEquals(1, m.combined)
        assertEquals(0, m.added)
    }

    @Test
    fun `导入方的坐标条目被忽略，但本机原有的坐标坑要留着`() {
        val m = PitPortability.merge(
            local = listOf(pit("com.tencent.mm/ui_tap#@500,1200", hits = 2)),
            incoming = listOf(
                pit("com.tencent.mm/ui_tap#@900,300", hits = 5),
                pit("com.tencent.mm/ui_tap#确认", hits = 1)
            ),
            now = now
        )
        assertEquals("本机的坐标坑还在，导入的多余坐标坑没进来", 2, m.items.size)
        assertTrue("本机那条要留着", m.items.any { it.key.endsWith("@500,1200") })
        assertFalse("导入的那条不许进", m.items.any { it.key.endsWith("@900,300") })
        assertEquals(1, m.added)
    }

    @Test
    fun `最近一次跟着时间更新的那一边走，不按「哪台机器的」取`() {
        val m = PitPortability.merge(
            local = listOf(pit("ui_tap#确认", code = "click_not_found", lastAt = now - day)),
            incoming = listOf(
                pit("ui_tap#确认", code = "timeout", sample = "等 30 秒", lastAt = now - 3_600_000)
            ),
            now = now
        )
        assertEquals("应取导入方那条更新的描述", "timeout", m.items[0].code)
        assertEquals("等 30 秒", m.items[0].sample)
        assertEquals("时间取更近的那个", now - 3_600_000, m.items[0].lastAt)
    }

    @Test
    fun `另一台机器时钟更快时，lastAt 不许盖掉本机更新的记录`() {
        val m = PitPortability.merge(
            local = listOf(pit("ui_tap#确认", code = "timeout", lastAt = now - 60_000)),
            incoming = listOf(pit("ui_tap#确认", code = "click_not_found", lastAt = now - day)),
            now = now
        )
        assertEquals("本机 1 分钟前比对方 1 天前更新", now - 60_000, m.items[0].lastAt)
        assertEquals("描述也要留在更新的一边", "timeout", m.items[0].code)
    }

    @Test
    fun `firstAt 取更早的那个，0 当作未知`() {
        val m = PitPortability.merge(
            local = listOf(pit("ui_tap#确认", firstAt = now - day)),
            incoming = listOf(pit("ui_tap#确认", firstAt = 0)),
            now = now
        )
        assertEquals("0 是未知，不该把「第一次」改成现在", now - day, m.items[0].firstAt)
    }

    @Test
    fun `次数相加有上限，不溢出成负数`() {
        val m = PitPortability.merge(
            local = listOf(pit("ui_tap#确认", hits = PitPortability.MAX_HITS)),
            incoming = listOf(pit("ui_tap#确认", hits = PitPortability.MAX_HITS)),
            now = now
        )
        assertEquals(PitPortability.MAX_HITS, m.items[0].hits)
        assertTrue("次数必须为正", m.items[0].hits > 0)
    }

    @Test
    fun `合并后超过容量上限要淘汰最不值的，并报出条数`() {
        val local = (0 until PitBook.MAX_PITS).map { pit("ui_tap#本机$it", hits = 5) }
        val incoming = (0 until 10).map { pit("ui_tap#新$it", hits = 1) }
        val m = PitPortability.merge(local, incoming, now)
        assertEquals(PitBook.MAX_PITS, m.items.size)
        assertEquals("淘汰的必须是新来的低次数条目", 10, m.dropped)
        assertEquals("本机原有的都留着", PitBook.MAX_PITS, m.keptLocal)
    }

    @Test
    fun `本机没被导入碰到的记录算「保留」，不是「丢失」`() {
        val m = PitPortability.merge(
            local = listOf(pit("ui_tap#甲"), pit("ui_tap#乙")),
            incoming = listOf(pit("ui_tap#甲")),
            now = now
        )
        assertEquals(0, m.added)
        assertEquals(1, m.combined)
        assertEquals(1, m.keptLocal)
        assertEquals(2, m.items.size)
    }
}
