package com.beichen.polaris.core.capability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.17.6 (3)：机型放行指引（KeepAliveGuide）的纯口径。
 *
 * 每条都对着一种「不报错、只是把人导错页」的坏法：
 *  - 子品牌没并回母品牌（Redmi / POCO / iQOO / realme / 一加）→ 落到 OTHER 拿不到私有页；
 *  - 荣耀被当成华为 / 华为被当成荣耀 → 跳到的页面不存在；
 *  - 厂商私有页排到系统通用页后面 → 只弹了电池优化弹窗，自启动没管；
 *  - 候选链末尾没垫系统两页 → 私有页改版后直接静默失败；
 *  - 请求弹窗忘了带 package 数据 → 系统不认这个弹窗；
 *  - 提示文案没说清这一家要开什么 → 用户进去面对一堆开关。
 */
class KeepAliveGuideTest {

    @Test
    fun `厂商识别：五大家与子品牌都并回母品牌`() {
        assertEquals(DeviceVendor.XIAOMI, vendorOf("Xiaomi"))
        assertEquals(DeviceVendor.XIAOMI, vendorOf("Redmi"))
        assertEquals(DeviceVendor.XIAOMI, vendorOf("POCO"))
        assertEquals(DeviceVendor.HUAWEI, vendorOf("HUAWEI"))
        assertEquals(DeviceVendor.HONOR, vendorOf("HONOR"))
        assertEquals(DeviceVendor.VIVO, vendorOf("vivo"))
        assertEquals(DeviceVendor.VIVO, vendorOf("iQOO"))
        assertEquals(DeviceVendor.OPPO, vendorOf("OPPO"))
        assertEquals(DeviceVendor.OPPO, vendorOf("realme"))
        assertEquals(DeviceVendor.OPPO, vendorOf("OnePlus"))
        // 其他品牌不硬认。
        assertEquals(DeviceVendor.OTHER, vendorOf("samsung"))
        assertEquals(DeviceVendor.OTHER, vendorOf(""))
    }

    @Test
    fun `厂商识别：brand 兜底且大小写无关`() {
        // 有的机型 manufacturer 看不出子品牌，brand 才是（或反过来）。
        assertEquals(DeviceVendor.XIAOMI, vendorOf("unknown", brand = "Redmi"))
        assertEquals(DeviceVendor.OPPO, vendorOf("", brand = "OnePlus"))
        // 大小写不能影响识别。
        assertEquals(DeviceVendor.HONOR, vendorOf("  honor "))
        assertEquals(DeviceVendor.VIVO, vendorOf("VIVO"))
        assertEquals(DeviceVendor.XIAOMI, vendorOf("XIAOMI", brand = "POCO"))
    }

    @Test
    fun `荣耀与华为不混：各跳各自的启动管理页`() {
        val honor = vendorPages(DeviceVendor.HONOR).first()
        assertTrue("荣耀首选 hihonor 包名，实际 ${honor.component}", honor.component.startsWith("com.hihonor."))
        val huawei = vendorPages(DeviceVendor.HUAWEI).first()
        assertTrue("华为首选 huawei 包名，实际 ${huawei.component}", huawei.component.startsWith("com.huawei."))
        // 荣耀的备选必须还有华为系旧包名（老荣耀机型）。
        assertTrue(
            "荣耀应保留华为系旧包名兜底",
            vendorPages(DeviceVendor.HONOR).any { it.component.startsWith("com.huawei.") }
        )
    }

    @Test
    fun `厂商私有页排在最前：各家首选直达自启动管理`() {
        val xiaomi = vendorPages(DeviceVendor.XIAOMI).first()
        assertTrue("小米应直达自启动管理，实际 ${xiaomi.component}", xiaomi.component.contains("autostart"))
        val vivo = vendorPages(DeviceVendor.VIVO).first()
        assertTrue("vivo 应直达自启动管理，实际 ${vivo.component}", vivo.component.contains("BgStartUp"))
        val oppo = vendorPages(DeviceVendor.OPPO).first()
        assertTrue("OPPO 应直达自启动管理，实际 ${oppo.component}", oppo.component.contains("StartupAppList"))
        // 其他品牌没有私有页可直达。
        assertTrue("OTHER 不应瞎猜私有页", vendorPages(DeviceVendor.OTHER).isEmpty())
    }

    @Test
    fun `候选链末尾必须垫两页系统通用入口`() {
        DeviceVendor.entries.forEach { vendor ->
            val pages = keepAlivePages(vendor)
            assertEquals(
                "${vendor.name} 的候选链 = 私有页 + 两页通用",
                vendorPages(vendor).size + 2,
                pages.size
            )
            val request = pages[pages.size - 2]
            assertTrue(
                "倒数第二页应是系统请求弹窗，实际 ${request.action}",
                request.action == ACTION_REQUEST_IGNORE_BATTERY
            )
            assertTrue("请求弹窗必须带 package 数据", request.withPackageData)
            val list = pages.last()
            assertTrue(
                "最后一页应是电池优化列表，实际 ${list.action}",
                list.action == ACTION_BATTERY_OPT_LIST
            )
            assertFalse("列表页不需要 package 数据", list.withPackageData)
        }
    }

    @Test
    fun `所有组件都是包名斜杠类名且不重复`() {
        val all = DeviceVendor.entries.flatMap { vendorPages(it) }
        assertTrue("五大家加起来的私有页不该为空", all.isNotEmpty())
        // 同一家的候选里不能来回跳同一个页面（跨家共用华为系旧页是正常的，不在此列）。
        DeviceVendor.entries.forEach { vendor ->
            val own = vendorPages(vendor).map { it.component }
            assertEquals("${vendor.name} 的候选页不应重复", own.size, own.toSet().size)
        }
        all.forEach { page ->
            val parts = page.component.split("/")
            assertEquals("组件应为 包名/类名：${page.component}", 2, parts.size)
            assertTrue("包名不能为空：${page.component}", parts[0].isNotBlank())
            assertTrue("类名不能为空：${page.component}", parts[1].isNotBlank())
            assertTrue("组件页不该同时带 action：${page.action}", page.action.isEmpty())
        }
    }

    @Test
    fun `提示文案逐厂商说清这一家要开什么`() {
        val xiaomi = keepAliveHint(DeviceVendor.XIAOMI)
        assertTrue("小米提示要提自启动：$xiaomi", "自启动" in xiaomi && "无限制" in xiaomi)
        val huawei = keepAliveHint(DeviceVendor.HUAWEI)
        assertTrue("华为提示要提应用启动管理：$huawei", "应用启动管理" in huawei)
        val honor = keepAliveHint(DeviceVendor.HONOR)
        assertTrue("荣耀提示要提手动管理：$honor", "手动管理" in honor)
        val vivo = keepAliveHint(DeviceVendor.VIVO)
        assertTrue("vivo 提示要提自启动与后台耗电：$vivo", "自启动" in vivo && "后台耗电" in vivo)
        val oppo = keepAliveHint(DeviceVendor.OPPO)
        assertTrue("OPPO 提示要提自启动与后台运行：$oppo", "自启动" in oppo && "后台运行" in oppo)
        val other = keepAliveHint(DeviceVendor.OTHER)
        assertTrue("其他品牌提示要提电池优化白名单：$other", "电池优化白名单" in other)
        // 各家提示不能是同一句（否则等于没按机型说）。
        val hints = DeviceVendor.entries.map { keepAliveHint(it) }
        assertTrue("提示应随厂商变化", hints.toSet().size == DeviceVendor.entries.size)
        hints.forEach { assertTrue("提示不能为空", it.isNotBlank()) }
    }
}
