package com.beichen.polaris.core.pit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 坑图人话层的判据（§11.21.2 后半）。
 *
 * 这一层的坏法都是「不报错、只是读着别扭或读不懂」：把 `click_not_found` 印在界面上、
 * 把「3 天前」显示成「72 小时前」、把两个应用的坑并在一个标题下。
 * 没有一条会让编译失败或崩溃，所以只能靠这里钉住。
 */
class PitDigestTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun pit(key: String, hits: Int, code: String = "click_not_found", lastAt: Long = now) =
        Pit(key = key, tool = PitDigest.site(key).tool, code = code, sample = "", hits = hits, lastAt = lastAt)

    @Test
    fun `位置键拆三段：带包名、不带包名、没有井号`() {
        assertEquals(
            PitDigest.Site("com.tencent.mm", "ui_tap", "确认"),
            PitDigest.site("com.tencent.mm/ui_tap#确认")
        )
        assertEquals(
            "升级前的老键没有包名，归通用组",
            PitDigest.Site("", "ui_tap", "确认"),
            PitDigest.site("ui_tap#确认")
        )
        assertEquals(
            "键坏了也不能让整页打不开：把剩下的部分当工具名",
            PitDigest.Site("", "ui_tap", ""),
            PitDigest.site("ui_tap")
        )
    }

    @Test
    fun `文案锚点说的是用户看得见的那几个字`() {
        assertEquals("点了「确认」", PitDigest.action("ui_tap", "确认"))
        assertEquals("在「搜索框」里输入文字", PitDigest.action("ui_input", "搜索框"))
        assertEquals("按了「back」键", PitDigest.action("ui_key", "back"))
    }

    @Test
    fun `没有文案的锚点不许把资源 id 或坐标原样念给用户听`() {
        // 资源 id 用户看不见，但要说成「一个没名字的按钮」而不是「@btn_ok」
        assertEquals("点了一个没名字的按钮", PitDigest.action("ui_tap", "@btn_ok"))
        // 坐标更彻底：连「按钮」都不敢保证，只能说位置
        assertEquals("点了屏幕上的某个位置", PitDigest.action("ui_tap", "@500,1200"))
        // 连坐标都没有
        assertEquals("点了一下", PitDigest.action("ui_tap", ""))
    }

    @Test
    fun `常见操作都有中文说法，未知工具退回工具名`() {
        assertEquals("改文件", PitDigest.action("write_file", ""))
        assertEquals("跑了条命令", PitDigest.action("shell_run", ""))
        assertEquals("打开应用", PitDigest.action("app_launch", ""))
        assertEquals(
            "没见过的工具原样显示：编一个「进行操作」反而让人以为知道是什么",
            "frobnicate",
            PitDigest.action("frobnicate", "")
        )
    }

    @Test
    fun `结果码翻成人话，未知码原样保留`() {
        assertEquals("没找到那个按钮", PitDigest.reason("click_not_found"))
        assertEquals("等太久没反应", PitDigest.reason("timeout"))
        assertEquals("你拒绝了这次操作", PitDigest.reason("approval_denied"))
        assertEquals(
            "未知码不许统一成「出错了」——那样所有原因看起来都一样",
            "weird_failure",
            PitDigest.reason("weird_failure")
        )
        // 空码是数据坏了，得有个说法，不能显示空白
        assertEquals("原因不明", PitDigest.reason(""))
    }

    @Test
    fun `多久以前：分钟、小时、天、月、很久`() {
        assertEquals("刚刚", PitDigest.age(now, now))
        assertEquals("5 分钟前", PitDigest.age(now, now - 5 * 60_000))
        assertEquals("3 小时前", PitDigest.age(now, now - 3 * 3_600_000))
        assertEquals("3 天前", PitDigest.age(now, now - 3 * day))
        assertEquals("2 个月前", PitDigest.age(now, now - 61 * day))
        assertEquals("很久以前", PitDigest.age(now, now - 400 * day))
    }

    @Test
    fun `时钟回拨说刚刚，不说负数天`() {
        assertEquals("刚刚", PitDigest.age(now, now + 5 * day))
    }

    @Test
    fun `分组按应用聚，组内次数多的在前`() {
        val groups = PitDigest.group(
            listOf(
                pit("com.tencent.mm/ui_tap#确认", 2),
                pit("com.tencent.mm/ui_tap#发送", 9),
                pit("com.taobao.taobao/ui_tap#结算", 1)
            ),
            now
        ) { if (it == "com.tencent.mm") "微信" else "淘宝" }

        assertEquals(2, groups.size)
        assertEquals("微信", groups[0].appLabel)
        assertEquals("点的是错得最多的那个先出现", "点了「发送」", groups[0].lines[0].title)
        assertEquals(11, groups[0].hits)
        assertEquals("淘宝", groups[1].appLabel)
    }

    @Test
    fun `键坏了也得有标题，不能给一句没有主语的句子`() {
        // 磁盘上的坑来自老版本，格式可能与现在不同；解析失败时 site.tool 为空。
        // 空标题会让整行只剩「没找到那个按钮」，用户不知道在哪儿。
        val broken = Pit(key = "坏键", tool = "", code = "click_not_found", sample = "", hits = 1, lastAt = now)
        val groups = PitDigest.group(listOf(broken), now) { null }
        assertTrue("标题不能为空", groups[0].lines[0].title.isNotBlank())
    }

    @Test
    fun `查不到应用名就显示包名，不写「未知应用」`() {
        val groups = PitDigest.group(listOf(pit("com.gone.app/ui_tap#确认", 1)), now) { null }
        assertEquals(
            "「未知应用」会让三组看起来一样；包名至少能让人对上号",
            "com.gone.app",
            groups[0].appLabel
        )
    }

    @Test
    fun `通用组永远排最后，哪怕它次数最多`() {
        val groups = PitDigest.group(
            listOf(
                pit("write_file#", 99),
                pit("com.tencent.mm/ui_tap#确认", 1)
            ),
            now
        ) { "微信" }

        assertEquals("微信", groups[0].appLabel)
        assertEquals(PitDigest.GENERIC_LABEL, groups[1].appLabel)
        assertEquals(99, groups[1].hits)
    }

    @Test
    fun `到 3 次才标「会提醒」，与预警门槛同一口径`() {
        val groups = PitDigest.group(
            listOf(pit("com.a.b/ui_tap#确认", 2), pit("com.a.b/ui_tap#取消", 3)),
            now
        ) { "A" }
        val byTitle = groups[0].lines.associateBy { it.title }
        assertFalse("2 次还不会提醒", byTitle.getValue("点了「确认」").warns)
        assertTrue("3 次起会提醒", byTitle.getValue("点了「取消」").warns)
    }

    @Test
    fun `带页面段的键拆四段：页面段不能被当成工具名`() {
        // 只按第一个 `/` 切的话，工具名会变成 `a:Pay/ui_tap`——不报错，
        // 只是界面上每一行的动作都读不懂。
        assertEquals(
            PitDigest.Site("com.tencent.mm", "ui_tap", "确认", "Pay"),
            PitDigest.site("com.tencent.mm/a:Pay/ui_tap#确认")
        )
        assertEquals(
            "没有页面证据的老键，page 为空",
            PitDigest.Site("com.tencent.mm", "ui_tap", "确认", ""),
            PitDigest.site("com.tencent.mm/ui_tap#确认")
        )
    }

    @Test
    fun `包名后面的斜杠若来自锚点，不当作页面段`() {
        val s = PitDigest.site("com.tencent.mm/ui_tap#转账/收款")
        assertEquals("com.tencent.mm", s.pkg)
        assertEquals("ui_tap", s.tool)
        assertEquals("转账/收款", s.anchor)
        assertEquals("", s.page)
    }

    @Test
    fun `同一 App 的两页在界面上看得出区别`() {
        val pits = listOf(
            pit("com.tencent.mm/a:LauncherUI/ui_tap#确认", 3),
            pit("com.tencent.mm/a:Pay/ui_tap#确认", 4)
        )
        val lines = PitDigest.group(pits, now) { "微信" }.single().lines
        assertEquals("两行都必须带页面，否则看起来像重复", 2, lines.count { "页 · " in it.title })
        assertTrue("首页那行", lines.any { "「LauncherUI」页" in it.title })
        assertTrue("支付页那行", lines.any { "「Pay」页" in it.title })
    }

    @Test
    fun `带指纹段的键拆出指纹，工具与锚点不被污染`() {
        assertEquals(
            PitDigest.Site("com.x", "ui_tap", "确认", "Pay", "1a2b3c4d"),
            PitDigest.site("com.x/a:Pay/s:1a2b3c4d/ui_tap#确认")
        )
        assertEquals(
            "只有指纹时 page 为空、stamp 仍在",
            PitDigest.Site("com.x", "ui_tap", "确认", "", "1a2b3c4d"),
            PitDigest.site("com.x/s:1a2b3c4d/ui_tap#确认")
        )
    }

    @Test
    fun `结构指纹不出现在界面文案里`() {
        val lines = PitDigest.group(
            listOf(pit("com.x/s:1a2b3c4d/ui_tap#确认", 4)),
            now
        ) { "X" }.single().lines
        val all = lines.joinToString(" ") { "${it.title} ${it.action} ${it.reason}" }
        assertFalse("指纹是内部编码，不能印给用户：$all", "s:" in all)
        assertFalse("指纹十六进制不能漏出来：$all", "1a2b3c4d" in all)
        assertEquals("点了「确认」", lines.single().title)
    }

    @Test
    fun `同一页同一动作同一原因的多屏记录合并展示，次数相加`() {
        val pits = listOf(
            pit("com.x/s:11111111/ui_tap#确认", 1, lastAt = now - 60_000),
            pit("com.x/s:22222222/ui_tap#确认", 2, lastAt = now)
        )
        val lines = PitDigest.group(pits, now) { "X" }.single().lines
        assertEquals("不能显示两行一模一样的动作", 1, lines.size)
        assertEquals("次数是各屏之和", 3, lines.single().hits)
        assertTrue("相加后到 3 次就该标会提醒", lines.single().warns)
        assertEquals("时间取最近一次", now, lines.single().lastAt)
    }

    @Test
    fun `合并按页面加动作加原因分组，不同原因不合并`() {
        val pits = listOf(
            pit("com.x/a:Pay/s:11111111/ui_tap#确认", 1, code = "click_not_found"),
            pit("com.x/a:Pay/s:22222222/ui_tap#确认", 1, code = "timeout"),
            pit("com.x/a:Home/s:33333333/ui_tap#确认", 1, code = "click_not_found")
        )
        val lines = PitDigest.group(pits, now) { "X" }.single().lines
        assertEquals("不同页面、不同原因各占一行", 3, lines.size)
    }
}
