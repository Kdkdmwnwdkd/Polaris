package com.beichen.polaris.core.llm

import com.beichen.polaris.core.LlmHttpException
import com.beichen.polaris.core.LogRedaction
import com.beichen.polaris.core.llm.local.LocalInferenceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错误气泡文案的行为断言（2026-12-06）。
 *
 * ## 为什么这批断言现在才出现
 *
 * 这段逻辑原来叫 `ChatViewModel.friendlyMessage`，决定**每一个错误气泡长什么样**，
 * 却是整个仓库里判据最薄的地方之一：没有一条断言，只有 UI 里一句注释
 * 「依据是 friendlyMessage 的固定前缀（🔑/⏳/🔧/⚠️/📶）」。也就是说，
 * 前缀一改、分支一挪，界面上的分类图标会静默错位，而所有检查全绿。
 *
 * 搬进 [ErrorText] 之后，这里守三类东西：
 *
 * 1. **分支顺序**。`LocalInferenceException` 与 `LlmHttpException` 都是 `IOException`，
 *    谁先判断决定了用户被指向「检查网络」还是「换 Key」。这两条顺序错了不会编译失败，
 *    只会让排查方向整个跑偏。
 * 2. **401 里给什么**。端点、Key 指纹、服务端原因三者缺一，用户就只能去翻日志；
 *    而多给一样（完整 Key）就是泄露。断言两头都卡。
 * 3. **服务端脏数据不上屏**。上游返回 HTML、整段 JSON、空体时，
 *    这里必须返回短句或空串，而不是把原样铺进气泡。
 */
class ErrorTextTest {

    private val baseUrl = "https://api.example.com/v1"
    private val key = "sk-1234567890abcdef"

    private fun of(e: Throwable, url: String = baseUrl, apiKey: String = key) =
        ErrorText.of(e, url, apiKey)

    // —— 鉴权类：401/403 ——

    @Test
    fun `401 同时给端点、指纹与服务端原因`() {
        val msg = of(LlmHttpException(401, "Unauthorized", """{"error":{"message":"Incorrect API key provided","code":"invalid_api_key"}}"""))
        assertTrue("缺分类前缀", msg.startsWith("🔑"))
        // 端点里每个斜杠后都插了零宽空格（下一條专门验它），比对前先摘掉
        assertTrue("缺端点", msg.replace("\u200B", "").contains("https://api.example.com/v1/chat/completions"))
        assertTrue("缺 Key 指纹", msg.contains("len=19") && msg.contains("head=sk-") && msg.contains("tail=cdef"))
        assertTrue("缺服务端原因", msg.contains("Incorrect API key provided"))
        assertTrue("缺服务端 code", msg.contains("invalid_api_key"))
    }

    @Test
    fun `401 不回显完整 Key`() {
        val msg = of(LlmHttpException(401, "Unauthorized"))
        assertFalse("完整 Key 出现在气泡里", msg.contains(key))
    }

    @Test
    fun `401 端点插入零宽空格，窄气泡不把路径折成两半`() {
        val msg = of(LlmHttpException(401, "Unauthorized"))
        assertTrue("斜杠后可断行", msg.contains("chat/\u200Bcompletions"))
    }

    @Test
    fun `403 与 401 同一口径`() {
        val msg = of(LlmHttpException(403, "Forbidden", """{"error":{"message":"permission denied"}}"""))
        assertTrue(msg.startsWith("🔑"))
        assertTrue(msg.contains("403"))
        assertTrue(msg.contains("permission denied"))
    }

    // —— 其余 HTTP 状态 ——

    @Test
    fun `429 提示稍后再试`() {
        val msg = of(LlmHttpException(429, "Too Many Requests"))
        assertTrue(msg.startsWith("⏳"))
        assertTrue(msg.contains("429"))
    }

    @Test
    fun `5xx 归为服务端暂时不可用`() {
        for (code in listOf(500, 502, 503)) {
            val msg = of(LlmHttpException(code, "boom"))
            assertTrue("$code 前缀不对：$msg", msg.startsWith("🔧"))
            assertTrue("$code 未回显状态码：$msg", msg.contains("$code"))
        }
    }

    @Test
    fun `4xx（非 401 403 429）提示检查 URL 与模型名`() {
        val msg = of(LlmHttpException(404, "Not Found"))
        assertTrue(msg.startsWith("⚠️"))
        assertTrue(msg.contains("404"))
        assertTrue("没有给出可操作建议", msg.contains("Base URL"))
    }

    // —— 分支顺序：本地 / 网络 ——

    @Test
    fun `本地推理失败不被误诊成网络问题`() {
        val msg = of(LocalInferenceException("模型加载失败：文件损坏"))
        assertTrue("分类前缀丢了：$msg", msg.startsWith("🧠"))
        assertTrue("原始原因丢了", msg.contains("文件损坏"))
        assertFalse("本地模型不出网，不该提示网络", msg.contains("网络"))
    }

    @Test
    fun `网络类异常统一提示检查连接`() {
        for (e in listOf(
            java.net.UnknownHostException("api.example.com"),
            java.net.SocketTimeoutException("timeout"),
            java.net.ConnectException("refused")
        )) {
            val msg = of(e)
            assertTrue("${e.javaClass.simpleName} 没走网络分支：$msg", msg.startsWith("📶"))
        }
    }

    // —— 兜底 ——

    @Test
    fun `兜底回显原文但先脱敏`() {
        val msg = of(RuntimeException("请求失败，key=$key"))
        assertTrue(msg.startsWith("⚠️ 出错了："))
        assertFalse("Key 原文上了屏", msg.contains(key))
        assertTrue("脱敏掩码丢了", msg.contains(LogRedaction.MASK))
    }

    @Test
    fun `异常没有 message 时给固定文案`() {
        assertEquals("⚠️ 出错了：未知错误", of(RuntimeException()))
    }

    // —— 服务端错误体解析 ——

    @Test
    fun `错误体不是 JSON 时返回空串`() {
        assertEquals("", ErrorText.serverMessage("<html><body>502 Bad Gateway</body></html>"))
        assertEquals("", ErrorText.serverMessage("""{"error":"oops"}"""))
        assertEquals("", ErrorText.serverMessage(""))
    }

    @Test
    fun `只取 message 与 code，不铺 type 等字段`() {
        val body = """{"error":{"message":"quota exceeded","type":"invalid_request_error","code":"insufficient_quota"}}"""
        val out = ErrorText.serverMessage(body)
        assertEquals("quota exceeded（insufficient_quota）", out)
        assertFalse("type 字段漏上了屏", out.contains("invalid_request_error"))
    }

    @Test
    fun `服务端 message 截断到 120 字`() {
        val long = "x".repeat(300)
        val out = ErrorText.serverMessage("""{"error":{"message":"$long"}}""")
        assertEquals(120, out.length)
    }

    @Test
    fun `兼容顶层 message（部分中转不套 error 对象）`() {
        assertEquals("bad request", ErrorText.serverMessage("""{"message":"bad request"}"""))
    }
}
