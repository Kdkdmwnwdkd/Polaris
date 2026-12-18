package com.beichen.polaris.core.pit

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坑图位置键（[PitSite]）。
 *
 * 这些断言都在守同一件事：**用户眼里的「这里」只有一处，键就只能有一个。**
 * 键一旦跟着坐标或订单号漂，`PitBook.WARN_HITS = 3` 就永远够不到，坑图看着能用、
 * 实际一条都不会响——而这种坏法不报错、不崩溃，只是安静地什么都不做。
 */
class PitSiteTest {

    private fun args(vararg kv: Pair<String, Any>): JsonObject = buildJsonObject {
        kv.forEach { (k, v) -> when (v) {
            is Int -> put(k, v)
            else -> put(k, v.toString())
        } }
    }

    @Test
    fun `文案优先：同一按钮不同坐标是同一个位置`() {
        val a = PitSite.of("ui_tap", args("text" to "确认", "x" to 540, "y" to 1200))
        val b = PitSite.of("ui_tap", args("text" to "确认", "x" to 541, "y" to 1201))
        assertEquals("ui_tap#确认", a)
        assertEquals(a, b)
    }

    @Test
    fun `坐标点击带 label：位置键按文案算，不再落进坐标网格`() {
        val a = PitSite.of("ui_tap", args("x" to 540, "y" to 1200, "label" to "确认"))
        val b = PitSite.of("ui_tap", args("x" to 547, "y" to 1209, "label" to "确认"))
        assertEquals("ui_tap#确认", a)
        assertEquals("同一个按钮换几个像素仍是同一个位置", a, b)
    }

    @Test
    fun `label 是空白或不给时退回坐标网格`() {
        assertEquals("ui_tap#@500,1200", PitSite.of("ui_tap", args("x" to 540, "y" to 1200, "label" to "  ")))
        assertEquals("ui_tap#@500,1200", PitSite.of("ui_tap", args("x" to 540, "y" to 1200)))
    }

    @Test
    fun `label 里的订单号照样抹成变量`() {
        assertEquals(
            "ui_tap#订单 #",
            PitSite.of("ui_tap", args("x" to 540, "y" to 1200, "label" to "订单 20261127001"))
        )
    }

    @Test
    fun `订单号是变量：换了单号仍是同一个位置`() {
        val a = PitSite.of("ui_tap", args("text" to "订单 20261127001"))
        val b = PitSite.of("ui_tap", args("text" to "订单 20261127002"))
        assertEquals("ui_tap#订单 #", a)
        assertEquals(a, b)
    }

    @Test
    fun `验证码是变量：六位数字也抹（4 位门槛而不是 9 位）`() {
        // 阈值定在 4 位是有原因的：验证码 6 位、手机号 11 位、短单号 8 位都在这一侧；
        // 而定到 9 位就会把「验证码 123456」留成六个数字，同一个输入框每次都算新坑。
        assertEquals("验证码 #", PitSite.scrub("验证码 123456"))
    }

    @Test
    fun `整串金额整个抹掉`() {
        assertEquals("#", PitSite.scrub("￥89.00"))
        assertEquals("#", PitSite.scrub("$1,299"))
        assertEquals("#", PitSite.scrub("89 元"))
        // 键里不该留下任何金额痕迹：`￥#.#` 看着还像个金额，等于白抹。
        assertEquals("ui_tap#", PitSite.of("ui_tap", args("text" to "￥89.00")))
    }

    @Test
    fun `日期与时刻整个抹掉`() {
        assertEquals("#", PitSite.scrub("2026-12-09"))
        assertEquals("#", PitSite.scrub("2026年12月9日"))
        assertEquals("#", PitSite.scrub("09:30"))
    }

    @Test
    fun `短数字保留——它本身有辨识意义`() {
        assertEquals("确认 3 项", PitSite.scrub("确认 3 项"))
    }

    @Test
    fun `无文案时用资源 id`() {
        assertEquals("ui_tap#@btn_ok", PitSite.of("ui_tap", args("resource_id" to "btn_ok")))
    }

    @Test
    fun `只有坐标时按一百像素网格`() {
        assertEquals("ui_tap#@500,1200", PitSite.of("ui_tap", args("x" to 540, "y" to 1240)))
        // 同一格里的抖动必须合并
        assertEquals(
            PitSite.of("ui_tap", args("x" to 540, "y" to 1240)),
            PitSite.of("ui_tap", args("x" to 599, "y" to 1299))
        )
        // 跨格必须分开：这是「网格」而不是「全合并」
        assertNotEquals(
            PitSite.of("ui_tap", args("x" to 540, "y" to 1240)),
            PitSite.of("ui_tap", args("x" to 640, "y" to 1240))
        )
    }

    @Test
    fun `无参工具的位置就是工具本身`() {
        assertEquals("ui_tree#", PitSite.of("ui_tree", JsonObject(emptyMap())))
    }

    @Test
    fun `空白文案不算锚点，退回 id`() {
        assertEquals("ui_tap#@btn_ok", PitSite.of("ui_tap", args("text" to "   ", "id" to "btn_ok")))
    }

    @Test
    fun `超长文案截断到上限`() {
        val long = "很长的一段按钮说明文字".repeat(6)
        val key = PitSite.of("ui_tap", args("text" to long))
        assertEquals("ui_tap#".length + PitSite.MAX_ANCHOR, key.length)
    }

    @Test
    fun `不同工具即便文案相同也分开`() {
        assertNotEquals(
            PitSite.of("ui_tap", args("text" to "确认")),
            PitSite.of("ui_long_press", args("text" to "确认"))
        )
    }

    @Test
    fun `抹数字这件事是可查的——判据不靠肉眼`() {
        assertTrue(PitSite.hasVariableDigits("订单 20261127001"))
        assertFalse(PitSite.hasVariableDigits("确认 3 项"))
    }

    /* ------------------------- 包名（2026-12-11） ------------------------- */

    @Test
    fun `碰屏工具带上包名：两个 App 里同名的确认是两个坑`() {
        val wechat = args("text" to "确认")
        assertEquals("com.tencent.mm/ui_tap#确认", PitSite.of("ui_tap", wechat, "com.tencent.mm"))
        assertEquals("com.taobao.taobao/ui_tap#确认", PitSite.of("ui_tap", wechat, "com.taobao.taobao"))
        assertNotEquals(
            PitSite.of("ui_tap", wechat, "com.tencent.mm"),
            PitSite.of("ui_tap", wechat, "com.taobao.taobao")
        )
    }

    @Test
    fun `没有页面证据时，同一个 App 里的坐标抖动仍是同一个坑`() {
        val a = PitSite.of("ui_tap", args("text" to "确认", "x" to 540, "y" to 1200), "com.tencent.mm")
        val b = PitSite.of("ui_tap", args("text" to "确认", "x" to 541, "y" to 1201), "com.tencent.mm")
        assertEquals(a, b)
    }

    @Test
    fun `文件类工具不拼包名：同一路径不该因为切了 App 变成两个坑`() {
        val args = args("path" to "/sdcard/a.txt")
        assertEquals(PitSite.of("write_file", args), PitSite.of("write_file", args, "com.tencent.mm"))
        assertFalse(PitSite.usesScreen("write_file"))
        assertFalse("启动失败时前台还是旧 App，拼上去等于记到别人家", PitSite.usesScreen("app_launch"))
    }

    @Test
    fun `不传包名时与改造前逐字一致（存量调用点零改动）`() {
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", args("text" to "确认")))
        assertEquals("ui_tree#", PitSite.of("ui_tree", JsonObject(emptyMap())))
    }

    @Test
    fun `包名脏值一律当没有：空串、空白、无点、超长、带分隔符`() {
        val a = args("text" to "确认")
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "   "))
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "android"))
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "com.tencent.mm\nui_tap#x"))
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "a".repeat(PitSite.MAX_PACKAGE + 1)))
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "com/tencent/mm"))
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "com. tencent.mm"))
    }

    @Test
    fun `自家包名先被抹掉：前台是北辰自己的界面时不记`() {
        // 过滤在数据源侧（app 注入前台包名时调它），位置键只认「拿到的包名」。
        assertEquals("", PitSite.withoutOwner("com.beichen.polaris", "com.beichen.polaris"))
        assertEquals("com.tencent.mm", PitSite.withoutOwner("com.tencent.mm", "com.beichen.polaris"))
        assertEquals("空包名不判", "", PitSite.withoutOwner("", ""))
        assertEquals("com.tencent.mm", PitSite.withoutOwner(" com.tencent.mm ", "com.beichen.polaris"))
    }

    @Test
    fun `包名原样保留大小写，不做归一`() {
        // 包名在 Android 上大小写敏感；擅自 lowercase 会让两个不同包撞成一个键。
        assertEquals("com.Example.App/ui_tap#确认", PitSite.of("ui_tap", args("text" to "确认"), "com.Example.App"))
    }

    @Test
    fun `页面段拼在包名之后、工具之前`() {
        val key = PitSite.of("ui_tap", args("text" to "确认"), "com.tencent.mm", "com.tencent.mm.plugin.wallet.PayActivity")
        assertEquals("com.tencent.mm/a:Pay/ui_tap#确认", key)
    }

    @Test
    fun `页面段只拼在碰屏工具上`() {
        val a = args("path" to "/sdcard/a.txt")
        assertEquals(
            "写文件与在哪一页无关",
            PitSite.of("write_file", a, "com.x"),
            PitSite.of("write_file", a, "com.x", "com.x.PayActivity")
        )
    }

    @Test
    fun `没有包名就不拼页面：同名 Activity 跨 App 不合并`() {
        val a = args("text" to "确认")
        assertEquals("ui_tap#确认", PitSite.of("ui_tap", a, "", "com.x.ui.ChatActivity"))
        assertEquals("脏包名同理", "ui_tap#确认", PitSite.of("ui_tap", a, "android", "com.x.ui.ChatActivity"))
    }

    @Test
    fun `判不出页面时不拼：通用名与脏值都退回 App 级`() {
        val a = args("text" to "确认")
        assertEquals("com.x/ui_tap#确认", PitSite.of("ui_tap", a, "com.x", "com.x.MainActivity"))
        assertEquals("com.x/ui_tap#确认", PitSite.of("ui_tap", a, "com.x", ""))
        assertEquals("com.x/ui_tap#确认", PitSite.of("ui_tap", a, "com.x", "com.x" + Char(10) + "boom"))
    }

    @Test
    fun `查询回退链：页面级到 App 级再到无 App，绝不加一个不存在的中间态`() {
        val page = "com.tencent.mm/a:Pay/ui_tap#确认"
        assertEquals(
            listOf(page, "com.tencent.mm/ui_tap#确认", "ui_tap#确认"),
            PitSite.ancestors(page)
        )
        assertEquals(
            listOf("com.tencent.mm/ui_tap#确认", "ui_tap#确认"),
            PitSite.ancestors("com.tencent.mm/ui_tap#确认")
        )
        assertEquals(listOf("ui_tap#确认"), PitSite.ancestors("ui_tap#确认"))
        assertEquals("空键不产生候选", emptyList<String>(), PitSite.ancestors(""))
    }

    @Test
    fun `锚点里的斜杠不会被当成页面段`() {
        // 「转账/收款」是文案，不是页面；全按 `/` 切会把锚点切成两段。
        val key = "com.tencent.mm/ui_tap#转账/收款"
        assertEquals(listOf(key, "ui_tap#转账/收款"), PitSite.ancestors(key))
    }

    @Test
    fun `isPackage 与 packagePrefix 同一口径：写得进去就必须查得出来`() {
        assertEquals("com.tencent.mm", PitSite.packagePrefix("ui_tap", "com.tencent.mm").removeSuffix("/"))
        assertTrue(PitSite.isPackage("com.tencent.mm"))
        assertFalse("空串", PitSite.isPackage(""))
        assertFalse("无点", PitSite.isPackage("android"))
        assertFalse("斜杠", PitSite.isPackage("com/x"))
        assertFalse("超长", PitSite.isPackage("a." + "b".repeat(PitSite.MAX_PACKAGE)))
    }

    @Test
    fun `结构指纹段拼在页面之后、工具之前`() {
        val key = PitSite.of(
            "ui_tap",
            args("text" to "确认"),
            "com.tencent.mm",
            "com.tencent.mm.plugin.wallet.PayActivity",
            "s:1a2b3c4d"
        )
        assertEquals("com.tencent.mm/a:Pay/s:1a2b3c4d/ui_tap#确认", key)
    }

    @Test
    fun `只有指纹没有页面也能拼：单 Activity App 靠这一半`() {
        assertEquals(
            "com.x/s:1a2b3c4d/ui_tap#确认",
            PitSite.of("ui_tap", args("text" to "确认"), "com.x", "", "s:1a2b3c4d")
        )
    }

    @Test
    fun `指纹段与页面段一样只拼在碰屏工具上且必须依附包名`() {
        val a = args("text" to "确认")
        assertEquals(
            "写文件与屏幕结构无关",
            PitSite.of("write_file", a, "com.x", "", "s:1a2b3c4d"),
            PitSite.of("write_file", a, "com.x")
        )
        assertEquals("没有包名就不拼指纹", "ui_tap#确认", PitSite.of("ui_tap", a, "", "", "s:1a2b3c4d"))
        assertEquals("脏指纹被忽略", "com.x/ui_tap#确认", PitSite.of("ui_tap", a, "com.x", "", "s:xyz"))
        assertEquals("空白指纹被忽略", "com.x/ui_tap#确认", PitSite.of("ui_tap", a, "com.x", "", "  "))
    }

    @Test
    fun `查询回退链带指纹：页面加指纹到页面再到指纹再到 App 再回退到无 App`() {
        val key = "com.tencent.mm/a:Pay/s:1a2b3c4d/ui_tap#确认"
        assertEquals(
            listOf(
                key,
                "com.tencent.mm/a:Pay/ui_tap#确认",
                "com.tencent.mm/s:1a2b3c4d/ui_tap#确认",
                "com.tencent.mm/ui_tap#确认",
                "ui_tap#确认"
            ),
            PitSite.ancestors(key)
        )
    }

    @Test
    fun `只有指纹的键回退到 App 级再到无 App`() {
        assertEquals(
            listOf(
                "com.x/s:1a2b3c4d/ui_tap#确认",
                "com.x/ui_tap#确认",
                "ui_tap#确认"
            ),
            PitSite.ancestors("com.x/s:1a2b3c4d/ui_tap#确认")
        )
    }

    @Test
    fun `回退链不造不存在的中间态：没有包名就没有页面或指纹级候选`() {
        val key = "ui_tap#确认"
        assertEquals(listOf(key), PitSite.ancestors(key))
        val anchorSlash = "com.x/s:1a2b3c4d/ui_tap#转账/收款"
        assertEquals(
            listOf(
                anchorSlash,
                "com.x/ui_tap#转账/收款",
                "ui_tap#转账/收款"
            ),
            PitSite.ancestors(anchorSlash)
        )
    }

    @Test
    fun `粒度说明按少哪一段说准话`() {
        val both = "com.x/a:Pay/s:1a2b3c4d/ui_tap#确认"
        val page = "com.x/a:Pay/ui_tap#确认"
        val stamp = "com.x/s:1a2b3c4d/ui_tap#确认"
        val app = "com.x/ui_tap#确认"
        val bare = "ui_tap#确认"
        assertEquals("同级不附言", "", PitSite.coarserNote(both, both))
        assertEquals("少指纹说页面记录", "这个页面的记录，不区分具体界面", PitSite.coarserNote(both, page))
        assertEquals("少页面说同界面记录", "这个应用里同一界面的记录，不区分页面", PitSite.coarserNote(both, stamp))
        assertEquals("都少说页面和具体界面", "这个应用里的记录，不区分页面和具体界面", PitSite.coarserNote(both, app))
        assertTrue("少页面（无指纹）说应用记录", "不区分页面" in PitSite.coarserNote(page, app))
        assertTrue("少指纹（无页面）说具体界面", "不区分具体界面" in PitSite.coarserNote(stamp, app))
        assertEquals("掉到无 App 说旧记录", "不区分应用的旧记录", PitSite.coarserNote(app, bare))
    }
}
