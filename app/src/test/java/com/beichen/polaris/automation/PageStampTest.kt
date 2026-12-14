package com.beichen.polaris.automation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 结构指纹缓存（§11.21.8 最后一格）。
 *
 * 这些坏法都不报错、不崩溃，只是位置键悄悄指错：
 *  - 换 App 不清 → 拿微信的屏算淘宝的键；
 *  - 自绘界面沿用上一屏指纹 → 两屏并成一个坑；
 *  - 过期指纹还拿来用 → 几分钟前的页面配上刚才的点击；
 *  - 分字段读写 → 看到「新包名 + 旧指纹」。
 */
class PageStampTest {

    private val s1 = "s:1a2b3c4d"
    private val s2 = "s:deadbeef"

    @Test
    fun `记下后同一包名能取回`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        assertEquals(s1, PageStamp.fresh("com.x", now = 1_000L))
        assertEquals("两侧空白不算换 App", s1, PageStamp.fresh(" com.x ", now = 1_000L))
    }

    @Test
    fun `换了 App 旧指纹作废`() {
        PageStamp.invalidate()
        PageStamp.remember("com.tencent.mm", s1, now = 1_000L)
        assertEquals("淘宝不能沿用微信的屏", "", PageStamp.fresh("com.taobao.taobao", now = 1_000L))
        assertEquals("空包名拿不到", "", PageStamp.fresh("", now = 1_000L))
    }

    @Test
    fun `拿不到证据要清掉旧指纹，不能沿用上一屏`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        PageStamp.remember("com.x", "", now = 2_000L)
        assertEquals("自绘界面/少地标必须退回 Activity 级", "", PageStamp.fresh("com.x", now = 2_000L))
    }

    @Test
    fun `畸形指纹存成空串，不当证据`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        PageStamp.remember("com.x", "not-a-stamp", now = 2_000L)
        assertEquals("", PageStamp.fresh("com.x", now = 2_000L))
    }

    @Test
    fun `空白包名直接清空`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        PageStamp.remember("   ", s2, now = 2_000L)
        assertEquals("", PageStamp.fresh("com.x", now = 2_000L))
    }

    @Test
    fun `超过新鲜期返回空串，边界上仍有效`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        assertEquals("正好到期还算", s1, PageStamp.fresh("com.x", maxAgeMs = 60_000L, now = 61_000L))
        assertEquals("超 1 毫秒就作废", "", PageStamp.fresh("com.x", maxAgeMs = 60_000L, now = 61_001L))
    }

    @Test
    fun `时钟回拨不给出负年龄的指纹`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 10_000L)
        assertEquals("", PageStamp.fresh("com.x", now = 9_000L))
    }

    @Test
    fun `换屏覆盖为新指纹`() {
        PageStamp.invalidate()
        PageStamp.remember("com.x", s1, now = 1_000L)
        PageStamp.remember("com.x", s2, now = 2_000L)
        assertEquals(s2, PageStamp.fresh("com.x", now = 2_000L))
    }

    @Test
    fun `invalidate 后什么都取不到`() {
        PageStamp.remember("com.x", s1, now = 1_000L)
        PageStamp.invalidate()
        assertEquals("", PageStamp.fresh("com.x", now = 1_000L))
    }
}
