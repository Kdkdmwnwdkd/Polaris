package com.beichen.polaris.core.agent

import com.beichen.polaris.core.effects.DependencyRule
import com.beichen.polaris.core.effects.DependencyRules
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批处理审批摘要（2026-11-21）。
 *
 * ## 为什么这个纯函数值得有测试
 *
 * `ui_batch` 把 5 个动作合成一次调用，随之把「5 次审批」变成「1 次审批」。
 * 这次审批能不能起作用，全看卡片上写的是不是人话：
 *
 * - 写人话 → 用户看懂「点搜索框 → 输入天气 → 按回车」，一眼判断该不该批；
 * - 写 JSON → 用户看不懂，直接点「允许」，**这次审批等于没有**。
 *
 * 所以这里钉两件事：摘要必须是可读的，且**非批处理的工具一个字都不许变**。
 */
class ApprovalPreviewTest {

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    @Test
    fun `批处理摘要把三个动作翻成人话`() {
        val args = obj(
            """{"steps":[
                 {"action":"tap","x":540,"y":320},
                 {"action":"input","text":"天气"},
                 {"action":"key","key":"enter"}
               ]}"""
        )
        val text = ApprovalPreview.of("ui_batch", args)
        assertTrue("应说明动作数量", text.contains("3 个界面动作"))
        assertTrue("点坐标要能读出来", text.contains("点 (540, 320)"))
        assertTrue("输入内容要能读出来", text.contains("输入「天气」"))
        assertTrue("按键要能读出来", text.contains("按 enter 键"))
    }

    @Test
    fun `长文本会被截短，不把卡片撑爆`() {
        val long = "很".repeat(200)
        val args = obj("""{"steps":[{"action":"input","text":"$long"}]}""")
        val text = ApprovalPreview.of("ui_batch", args)
        assertTrue("输入内容截到 60 字以内", text.length < 200)
    }

    @Test
    fun `不是 steps 结构时返回 null，回退原始 JSON`() {
        assertNull(ApprovalPreview.batchSummary(obj("""{"command":"ls"}""")))
        assertNull(ApprovalPreview.batchSummary(obj("""{"steps":[]}""")))
    }

    @Test
    fun `未知动作原样显示，不编造描述`() {
        val args = obj("""{"steps":[{"action":"teleport"}]}""")
        val text = ApprovalPreview.of("ui_batch", args)
        assertTrue(text.contains("teleport"))
    }

    @Test
    fun `没有专门摘要的工具走原路径，逐字节不变`() {
        val args = obj("""{"path":"/sdcard/a.txt"}""")
        // read_file 没有专门摘要：预览应等于参数 JSON 原文
        assertEquals(args.toString(), ApprovalPreview.of("read_file", args))
    }

    @Test
    fun `读屏的空参数不显示成花括号`() {
        // 真机 2026-12-02：第 2 档弹出的卡片正文只有一个「{}」，参数本来就是空的。
        // 用户除了工具名什么都看不到，只能盲点允许——那种弹窗不是审批，是噪音。
        val text = ApprovalPreview.of("ui_tree", JsonObject(emptyMap()))
        assertTrue("应写清这是只读操作，实际：$text", text.contains("只读"))
        assertTrue("不该把空对象原样丢给用户，实际：$text", !text.contains("{}"))
    }

    @Test
    fun `点击坐标翻成人话`() {
        val args = obj("""{"x":933,"y":1931}""")
        assertEquals("点击屏幕上的 (933, 1931)", ApprovalPreview.of("ui_tap", args))
    }

    @Test
    fun `带文案的点击要说清点的是哪个按钮`() {
        // 正文只有一对坐标时，「还会顺带：运费险用掉」就成了没头没尾的一句——
        // 用户看到的是「点 (540,1200)」，不知道那是退款按钮。
        val args = obj("""{"text":"确认退款","x":540,"y":1200}""")
        assertEquals("点击「确认退款」(540, 1200)", ApprovalPreview.of("ui_tap", args).lines().first())
    }

    // ---- 后果预演（§11.21.4）：审批是「点之前」最后一处能说话的地方 -------------

    @Test
    fun `批准退款之前要先看到它还会带走什么`() {
        val args = obj("""{"text":"确认退款","x":540,"y":1200}""")
        val text = ApprovalPreview.of("ui_tap", args)
        assertTrue("要点出运费险，实际：$text", text.contains("运费险用掉"))
        assertTrue("要点出优惠券，实际：$text", text.contains("优惠券不退"))
    }

    @Test
    fun `后果写在正文后面，正文不被挤掉`() {
        val args = obj("""{"text":"确认退款","x":540,"y":1200}""")
        val text = ApprovalPreview.of("ui_tap", args)
        assertTrue("正文要先说，实际：$text", text.startsWith("点击「确认退款」"))
        assertTrue("后果另起一行，实际：$text", text.contains("\n还会顺带："))
    }

    @Test
    fun `审批卡按当前 App 选后果规则——微信卸载会提聊天记录`() {
        val args = obj("""{"text":"卸载微信","x":540,"y":1200}""")
        val wechat = ApprovalPreview.of("ui_tap", args, pkg = "com.tencent.mm")
        assertTrue("微信要提聊天记录，实际：$wechat", wechat.contains("本机聊天记录一并删除"))
        val other = ApprovalPreview.of("ui_tap", args, pkg = "com.taobao.taobao")
        assertTrue("别的 App 不该提聊天记录，实际：$other", !other.contains("聊天记录"))
        val unknown = ApprovalPreview.of("ui_tap", args)
        assertTrue("没包名退回通用，实际：$unknown", !unknown.contains("聊天记录"))
    }

    @Test
    fun `点开退款详情不该报后果——它没有外部效果`() {
        val args = obj("""{"text":"退款详情","x":540,"y":1200}""")
        val text = ApprovalPreview.of("ui_tap", args)
        assertTrue("不该出现后果行，实际：$text", !text.contains("还会顺带"))
    }

    @Test
    fun `批处理只认点击的文案，搜索词不算动作`() {
        val args = obj(
            """{"steps":[
                 {"action":"click","text":"确认退款"},
                 {"action":"input","text":"退款政策"}
               ]}"""
        )
        val text = ApprovalPreview.of("ui_batch", args)
        assertTrue("click 的后果要报，实际：$text", text.contains("运费险用掉"))
    }

    @Test
    fun `批处理里只有输入退款时什么都不报`() {
        val args = obj("""{"steps":[{"action":"input","text":"退款政策"}]}""")
        val text = ApprovalPreview.of("ui_batch", args)
        assertTrue("搜索不是动作，实际：$text", !text.contains("还会顺带"))
    }

    // ---- 命令：正文是人话命令，后果走命令表（§11.21.4） -------------------

    @Test
    fun `shell 正文引用命令原文而不是 JSON`() {
        val args = obj("""{"command":"rm -rf /sdcard/DCIM"}""")
        val text = ApprovalPreview.of("shell_run", args).lines().first()
        assertEquals("运行命令：rm -rf /sdcard/DCIM", text)
    }

    @Test
    fun `shell 的后果走命令表，不说还会顺带`() {
        val args = obj("""{"command":"rm -rf /sdcard/DCIM"}""")
        val text = ApprovalPreview.of("shell_run", args)
        assertTrue("要报递归删除，实际：$text", text.contains("执行后会："))
        assertTrue("要报目录不可恢复，实际：$text", text.contains("删掉的整棵目录不可恢复"))
        assertTrue("命令的后果不是「顺带」的，实际：$text", !text.contains("还会顺带"))
    }

    @Test
    fun `只读命令不产生后果行`() {
        val args = obj("""{"command":"ls -la"}""")
        val text = ApprovalPreview.of("shell_run", args)
        assertTrue("ls 没有后果，实际：$text", !text.contains("执行后会"))
    }

    @Test
    fun `后台命令同样走命令表`() {
        val args = obj("""{"command":"git reset --hard"}""")
        val text = ApprovalPreview.of("shell_background", args)
        assertTrue("后台版也要报，实际：$text", text.contains("没提交的改动全没了"))
    }

    // ---- 读哪儿与丢什么合在一张卡上（§11.21.4 未做项 ③） ---------------------

    @Test
    fun `只读命令读相册时卡片要解释为什么问`() {
        val args = obj("""{"command":"cat /sdcard/DCIM/a.jpg"}""")
        val text = ApprovalPreview.of("shell_run", args)
        assertTrue("要说清读的是受保护目录，实际：$text", text.contains("会读取 /sdcard/DCIM 里的文件"))
        assertTrue("要说不工作区之外，实际：$text", text.contains("不在应用的工作区里"))
        assertTrue("只读命令不许说执行后会，实际：$text", !text.contains("执行后会"))
    }

    @Test
    fun `读相册又删目录时后果与读边界两句都要有`() {
        val args = obj("""{"command":"cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM"}""")
        val text = ApprovalPreview.of("shell_run", args)
        assertTrue("后果句要在：$text", text.contains("执行后会："))
        assertTrue("读边界句要在：$text", text.contains("会读取 /sdcard/DCIM"))
        assertTrue(
            "后果排在读边界之前：$text",
            text.indexOf("执行后会：") < text.indexOf("会读取 /sdcard/DCIM")
        )
    }

    @Test
    fun `重定向写文件不冒充读取`() {
        val args = obj("""{"command":"echo hi > /sdcard/notes.txt"}""")
        val text = ApprovalPreview.of("shell_run", args)
        assertTrue("覆盖要报：$text", text.contains("执行后会："))
        assertTrue("不许说会读取：$text", !text.contains("会读取"))
    }

    // ---- 用户自定义语义依赖规则（§11.21.4 未做项 ④） -------------------------

    @Test
    fun `审批卡带上用户自定义的语义依赖`() {
        val args = obj("""{"text":"卸载微信"}""")
        val extra = DependencyRules.toRules(listOf(DependencyRule("卸载微信", listOf("小程序登录态没了"))))
        val text = ApprovalPreview.of("ui_tap", args, extraRules = extra)
        assertTrue("内置提示还在：$text", text.contains("登录态失效"))
        assertTrue("自定义后果要补进来：$text", text.contains("小程序登录态没了"))
    }

    @Test
    fun `没有自定义规则时审批卡逐字不变`() {
        val args = obj("""{"text":"申请退款"}""")
        assertEquals(
            ApprovalPreview.of("ui_tap", args),
            ApprovalPreview.of("ui_tap", args, extraRules = emptyList())
        )
    }
}
