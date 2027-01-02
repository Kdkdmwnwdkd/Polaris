package com.beichen.polaris.core.mcp.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-1 MCP 对外「一键接入」（2027-01-02）：
 * 三个客户端的配置片段一个引号/括号错就整份失效，二维码超容量会静默出半张码，
 * 非法端口会拼出 `127.0.0.1:-1` 的坏地址——都在这里逐条钉住。
 */
class McpClientSnippetTest {

    private val token = "abcDEF123_-xyz"

    @Test
    fun `MC1 合法端口出回环端点，非法端口给 null`() {
        assertEquals("http://127.0.0.1:39001/mcp", McpClientSnippet.endpoint(39001))
        assertEquals("http://127.0.0.1:1/mcp", McpClientSnippet.endpoint(1))
        assertNull(McpClientSnippet.endpoint(0))
        assertNull(McpClientSnippet.endpoint(-1))
        assertNull(McpClientSnippet.endpoint(65536))
    }

    @Test
    fun `MC2 Claude Code 片段是一条可直接执行的 claude mcp add`() {
        val s = McpClientSnippet.snippet(McpClientSnippet.Client.CLAUDE_CODE, 39001, token)!!
        assertTrue(s.startsWith("claude mcp add --transport http polaris "))
        assertTrue(s.contains("http://127.0.0.1:39001/mcp"))
        assertTrue(s.contains("--header \"Authorization: Bearer $token\""))
        assertFalse("片段不应换行，终端粘贴才不漏参", s.contains("\n"))
    }

    @Test
    fun `MC3 Codex 片段是合法的 config tomllib 段`() {
        val s = McpClientSnippet.snippet(McpClientSnippet.Client.CODEX, 39001, token)!!
        assertTrue(s.contains("[mcp_servers.polaris]"))
        assertTrue(s.contains("url = \"http://127.0.0.1:39001/mcp\""))
        assertTrue(s.contains("http_headers = { Authorization = \"Bearer $token\" }"))
        // 段名、键名、值必须各在其位：只出现一次，且以 url 开头
        assertEquals(1, Regex("\\[mcp_servers\\.polaris]").findAll(s).count())
        assertTrue(s.indexOf("url =") < s.indexOf("http_headers ="))
    }

    @Test
    fun `MC4 Cursor 片段是带 mcpServers 的 JSON，token 只在 headers 里`() {
        val s = McpClientSnippet.snippet(McpClientSnippet.Client.CURSOR, 39001, token)!!
        assertTrue(s.contains("\"mcpServers\""))
        assertTrue(s.contains("\"polaris\""))
        assertTrue(s.contains("\"url\": \"http://127.0.0.1:39001/mcp\""))
        assertTrue(s.contains("\"headers\": { \"Authorization\": \"Bearer $token\" }"))
        // 括号成对（拼错一个逗号/括号是这里最常见的坏法）
        assertEquals(s.count { it == '{' }, s.count { it == '}' })
        assertEquals(1, Regex("\"Authorization\"").findAll(s).count())
    }

    @Test
    fun `MC5 空令牌或令牌带引号空白反斜杠时宁可不给片段`() {
        for (bad in listOf("", "   ", "a b", "a\"b", "a'b", "a\\b", "a\nb")) {
            for (c in McpClientSnippet.Client.values()) {
                assertNull("令牌 [$bad] 不该出 ${c.label} 片段", McpClientSnippet.snippet(c, 39001, bad))
            }
        }
        assertNull(McpClientSnippet.snippet(McpClientSnippet.Client.CURSOR, -1, token))
        assertNull(McpClientSnippet.snippet(McpClientSnippet.Client.CLAUDE_CODE, 0, token))
    }

    @Test
    fun `MC6 adb reverse 只给合法端口`() {
        assertEquals("adb reverse tcp:39001 tcp:39001", McpClientSnippet.adbReverse(39001))
        assertNull(McpClientSnippet.adbReverse(0))
        assertNull(McpClientSnippet.adbReverse(-1))
    }

    @Test
    fun `MC7 二维码内容带端口与令牌，能原样解回，且装得进码`() {
        val payload = McpClientSnippet.qrPayload(39001, token)!!
        assertEquals("polaris-mcp://connect?port=39001&token=$token", payload)
        assertEquals(39001 to token, McpClientSnippet.parseQr(payload))
        // QrCode 最高档（level 0）byte 模式容量 425 字节；真实 43 字令牌也只有 ~90 字节
        assertTrue("二维码内容超出容量：${payload.toByteArray().size}", payload.toByteArray().size <= 425)

        // 真实长度的令牌（32 字节 base64url = 43 字符）也必须装得下
        val real = "Zk3Qx9vLm2Rt7Yb4Nc8Wp1Hs6Jd0Fg5Ae3Ku9Xy2Qr8".take(43)
        assertEquals(43, real.length)
        val realPayload = McpClientSnippet.qrPayload(39001, real)!!
        assertEquals(39001 to real, McpClientSnippet.parseQr(realPayload))
        assertTrue(realPayload.toByteArray().size <= 425)
    }

    @Test
    fun `MC8 扫码内容格式不对或端口不对一律 null，不猜`() {
        assertNull(McpClientSnippet.parseQr(""))
        assertNull(McpClientSnippet.parseQr("http://127.0.0.1:39001/mcp"))
        assertNull(McpClientSnippet.parseQr("polaris-mcp://connect?port=0&token=$token"))
        assertNull(McpClientSnippet.parseQr("polaris-mcp://connect?port=39001"))
        assertNull(McpClientSnippet.parseQr("polaris-mcp://connect?port=39001&token="))
        assertNull(McpClientSnippet.parseQr("polaris-mcp://connect?port=abc&token=$token"))
    }

    @Test
    fun `MC9 手机测试模式那句直接点名只读档两个工具，且说明不做写操作`() {
        assertTrue(McpClientSnippet.SMOKE_PROMPT.contains("app_list"))
        assertTrue(McpClientSnippet.SMOKE_PROMPT.contains("ui_tree"))
        assertTrue(McpClientSnippet.SMOKE_PROMPT.contains("只读"))
        assertTrue(McpClientSnippet.SMOKE_PROMPT.contains("不要做任何写操作"))
        assertNotNull(McpClientSnippet.TOKEN_WARNING)
        assertTrue(McpClientSnippet.TOKEN_WARNING.contains("不可再查看"))
    }
}
