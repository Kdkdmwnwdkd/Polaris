package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动路线的选择（总表 §9.6 第 3 条：接口优先、UI 兜底）。
 *
 * 三种选错在真机上**都不报错**：
 *  - 有 uri 却按 Launcher 开 → 停在首页，模型以为直达了目标页；
 *  - 把应用名当 uri 发出去 → ActivityNotFoundException，报「启动异常」，实际是参数问题；
 *  - 空串当 uri → 同上，而模型传 `""` 很常见。
 */
class LaunchRouteTest {

    @Test
    fun `L1 有效 DeepLink 走直达`() {
        val r = LaunchPlanner.plan("weixin://", null, "com.tencent.mm")
        assertEquals(LaunchRoute.DeepLink("weixin://"), r)
    }

    @Test
    fun `L2 uri 与 activity 同时给时以 uri 为准`() {
        // activity 只是「哪个入口」，uri 是「到哪一页」。按 activity 启动会静默降级成首页。
        val r = LaunchPlanner.plan("alipays://platformapi/startapp?appId=1", "com.alipay.Main", "com.eg.android.AlipayGphone")
        assertTrue(r is LaunchRoute.DeepLink)
    }

    @Test
    fun `L3 空 uri 不算给`() {
        assertEquals(LaunchRoute.Component("com.x.Main"), LaunchPlanner.plan("", "com.x.Main", "com.x"))
        assertEquals(LaunchRoute.Component("com.x.Main"), LaunchPlanner.plan("   ", "com.x.Main", "com.x"))
        assertEquals(LaunchRoute.Launcher("com.x"), LaunchPlanner.plan("", "", "com.x"))
    }

    @Test
    fun `L4 应用名塞进 uri 时忽略它`() {
        // 模型常把「微信」原样填进第二个参数。照发会抛 ActivityNotFoundException。
        val r = LaunchPlanner.plan("微信", null, "com.tencent.mm")
        assertEquals(LaunchRoute.Launcher("com.tencent.mm"), r)
    }

    @Test
    fun `L5 前后空格裁剪后再判断`() {
        assertEquals(LaunchRoute.DeepLink("weixin://"), LaunchPlanner.plan("  weixin://  ", null, "com.tencent.mm"))
        assertEquals(LaunchRoute.Component("com.x.Main"), LaunchPlanner.plan(null, " com.x.Main ", "com.x"))
    }

    @Test
    fun `L6 intent 形式也算链接`() {
        val r = LaunchPlanner.plan("intent://scan/#Intent;scheme=zxing;package=com.x;end", null, "com.x")
        assertTrue(r is LaunchRoute.DeepLink)
    }

    @Test
    fun `L7 https 也算链接`() {
        assertTrue(LaunchPlanner.plan("https://example.com/a", null, "com.x") is LaunchRoute.DeepLink)
    }

    @Test
    fun `L8 大小写不影响 scheme 判断`() {
        assertTrue(LaunchRoute.DeepLink("Weixin://x") == LaunchPlanner.plan("Weixin://x", null, "com.tencent.mm"))
    }

    @Test
    fun `L9 什么都不给时退回 Launcher 而不是失败`() {
        // Launcher 是三条路里最弱的一条，但它至少能把 App 打开；
        // 在这里返回失败等于「因为没给 uri，所以连 App 都不开了」。
        assertEquals(LaunchRoute.Launcher("com.tencent.mm"), LaunchPlanner.plan(null, null, "com.tencent.mm"))
    }

    @Test
    fun `L10 看起来不像链接的字符串返回 false`() {
        assertFalse(LaunchPlanner.looksLikeUri("com.x.Main"))
        assertFalse(LaunchPlanner.looksLikeUri(""))
    }
}
