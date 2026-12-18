package com.beichen.polaris.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 意图回声：把工具调用翻成一句人话。
 *
 * 这条东西不拦任何调用，所以「失效」不会有任何报错——用户只会看到一行
 * `ui_tap / 933`，以为一切正常。因此这里钉的是三类东西：
 *  - 该说的说到（路径、坐标、命令首行）；
 *  - 不该说的不说（文件正文、长命令整段、带 token 的 URL 参数）；
 *  - 不认识的不装死（`边界外：`），坏输入不崩（null 而不是抛）。
 */
class IntentEchoTest {

    // —— 该说的说到 ——

    @Test
    fun `点击说清坐标`() {
        assertEquals("点击 (933, 1931)", IntentEcho.lineOf("ui_tap", """{"x":933,"y":1931}"""))
        assertEquals("长按 (10, 20)", IntentEcho.lineOf("ui_long_press", """{"x":10,"y":20}"""))
    }

    @Test
    fun `坐标点击带 label 时说「对什么做什么」`() {
        assertEquals(
            "点击「确认」",
            IntentEcho.lineOf("ui_tap", """{"x":540,"y":1200,"label":"确认"}""")
        )
        assertEquals(
            "长按「删除会话」",
            IntentEcho.lineOf("ui_long_press", """{"x":10,"y":20,"label":"删除会话"}""")
        )
    }

    @Test
    fun `label 是空白时退回坐标回声（不留一对空引号）`() {
        assertEquals(
            "点击 (540, 1200)",
            IntentEcho.lineOf("ui_tap", """{"x":540,"y":1200,"label":"   "}""")
        )
        assertEquals(
            "点击 (540, 1200)",
            IntentEcho.lineOf("ui_tap", """{"x":540,"y":1200,"label":""}""")
        )
    }

    @Test
    fun `滑动用起止点`() {
        assertEquals(
            "从 (100, 800) 滑到 (100, 200)",
            IntentEcho.lineOf("ui_swipe", """{"start_x":100,"start_y":800,"end_x":100,"end_y":200}""")
        )
    }

    @Test
    fun `写文件说清路径与字数`() {
        val line = IntentEcho.lineOf("write_file", """{"path":"notes/a.md","content":"你好"}""")
        assertEquals("写入 notes/a.md（2 字）", line)
    }

    /** 正文里有什么都不该进过程流：那一行是给用户扫的，不是预览器。 */
    @Test
    fun `写文件不泄露正文`() {
        val secret = "银行卡号 6222 0000 1111 2222"
        val line = IntentEcho.lineOf("write_file", """{"path":"a.txt","content":"$secret"}""")
        assertTrue("回声不能带正文：$line", line?.contains("6222") == false)
    }

    @Test
    fun `长命令只取首行且截断`() {
        val cmd = "ls -la /sdcard\nrm -rf /tmp/x\nfor i in 1 2 3; do echo \$i; done"
        val line = IntentEcho.lineOf("shell_run", """{"command":"$cmd"}""")!!
        assertTrue("只取首行：$line", line.startsWith("执行：ls -la /sdcard"))
        assertTrue("要标出还有几行：$line", line.contains("共 3 行"))
        assertTrue("单行超长要截断", line.length <= 80)
    }

    @Test
    fun `超长单行命令被截到 60 字以内`() {
        val long = "echo " + "a".repeat(200)
        val line = IntentEcho.lineOf("shell_run", """{"command":"$long"}""")!!
        assertTrue("一行不能撑满屏：${line.length}", line.length <= 70)
        assertTrue("截断要有省略号", line.endsWith("…"))
    }

    @Test
    fun `打开应用说应用名`() {
        assertEquals("打开「快手」", IntentEcho.lineOf("app_launch", """{"target":"快手"}"""))
    }

    @Test
    fun `输入说内容与字数`() {
        val line = IntentEcho.lineOf("ui_input", """{"text":"你好世界"}""")!!
        assertTrue(line, line.startsWith("输入「你好世界」"))
        assertTrue(line, line.contains("4 字"))
    }

    @Test
    fun `按键翻成人话`() {
        assertEquals("按键：返回", IntentEcho.lineOf("ui_key", """{"key":"back"}"""))
    }

    // —— 不该说的不说 ——

    @Test
    fun `路径过长只留尾部`() {
        val p = "/data/data/com.beichen.polaris/files/workspace/deep/nested/report.md"
        val line = IntentEcho.lineOf("read_file", """{"path":"$p"}""")!!
        assertTrue("留文件名：$line", line.endsWith("report.md"))
        assertTrue("别把整条路径铺开：${line.length}", line.length <= 46)
    }

    @Test
    fun `网址去掉会话参数`() {
        val line = IntentEcho.lineOf("http_request", """{"url":"https://api.example.com/v1/x?token=abc123"}""")!!
        assertTrue("不带 query：$line", line.contains("api.example.com/v1/x"))
        assertTrue("token 不能进界面：$line", !line.contains("abc123"))
    }

    // —— 不装死、不崩 ——

    @Test
    fun `看一眼的工具不回声`() {
        assertNull(IntentEcho.lineOf("ui_tree", "{}"))
        assertNull(IntentEcho.lineOf("app_list", "{}"))
        assertNull(IntentEcho.lineOf("memory_search", """{"query":"咖啡"}"""))
    }

    @Test
    fun `名单外的工具前缀点明`() {
        assertEquals("边界外：mcp:notion_create", IntentEcho.lineOf("mcp:notion_create", "{}"))
    }

    /** 认识但缺字段 → 兜底人话，**不是**「边界外」：否则用户以为工具名都不认识了。 */
    @Test
    fun `认识但缺字段给兜底`() {
        assertEquals("点击屏幕", IntentEcho.lineOf("ui_tap", "{}"))
        assertEquals("读取文件", IntentEcho.lineOf("read_file", "{}"))
        assertEquals("执行命令", IntentEcho.lineOf("shell_run", "{}"))
    }

    @Test
    fun `坏 JSON 返回 null 不抛`() {
        assertNull(IntentEcho.lineOf("ui_tap", "{"))
        assertNull(IntentEcho.lineOf("ui_tap", ""))
        assertNull(IntentEcho.lineOf("write_file", "not json at all"))
    }

    @Test
    fun `参数不是对象也返回 null`() {
        assertNull(IntentEcho.lineOf("ui_tap", "[1,2,3]"))
        assertNull(IntentEcho.lineOf("ui_tap", "\"x\""))
    }

    @Test
    fun `多余字段不影响`() {
        assertEquals(
            "点击 (1, 2)",
            IntentEcho.lineOf("ui_tap", """{"x":1,"y":2,"note":"whatever","extra":{"a":1}}""")
        )
    }
}
