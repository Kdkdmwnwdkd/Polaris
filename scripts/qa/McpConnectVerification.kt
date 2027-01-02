#!/usr/bin/env kotlin
/**
 * P2-1 MCP 对外「一键接入」harness：片段行为 + 二维码容量 + 接线（读源码）。
 *
 * 纯 JVM：编译 McpClientSnippet.kt、QrCode.kt 与本文件；不碰 Android。
 *
 * 为什么二维码要用真的 QrCode 编一次：长度写死 ≤425 是容量上限，但默认档是 M（331），
 * 真实 43 位令牌的负载究竟装不装得下，只有真编一次才知道。
 *
 * 运行方式见 scripts/qa/run-mcp-connect-verification.sh。
 */

import com.beichen.polaris.core.mcp.server.McpClientSnippet
import com.beichen.polaris.core.qr.QrCode
import java.io.File

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("  ✅ $name")
    } catch (e: Throwable) {
        failures.add("$name —— ${e.message ?: e.javaClass.simpleName}")
        println("  ❌ $name —— ${e.message ?: e.javaClass.simpleName}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(msg: String, want: Any?, got: Any?) {
    if (want != got) throw AssertionError("$msg（期望 $want，实际 $got）")
}

private fun read(path: String): String = File(path).readText()

fun main() {
    val token = "Zk3Qx9vLm2Rt7Yb4Nc8Wp1Hs6Jd0Fg5Ae3Ku9Xy2Qr8"
    val port = 39001

    println("MCP 一键接入验证（三客户端片段 + 二维码 + 接线）")

    check("MCH1 三客户端片段都生成得出，且带端点、服务名与 Bearer 令牌") {
        for (c in McpClientSnippet.Client.values()) {
            val s = McpClientSnippet.snippet(c, port, token)
                ?: throw AssertionError("${c.label} 片段为 null")
            assertTrue("${c.label} 缺端点", "http://127.0.0.1:$port/mcp" in s)
            assertTrue("${c.label} 缺 Bearer", "Bearer $token" in s)
            assertTrue("${c.label} 缺服务名", McpClientSnippet.SERVER_NAME in s)
        }
        val claude = McpClientSnippet.snippet(McpClientSnippet.Client.CLAUDE_CODE, port, token)!!
        assertTrue("Claude Code 不是 claude mcp add", claude.startsWith("claude mcp add --transport http "))
        assertTrue("Codex 没有 config.toml 段", "[mcp_servers.polaris]" in
            McpClientSnippet.snippet(McpClientSnippet.Client.CODEX, port, token)!!)
        assertTrue("Cursor 不是 JSON", "\"mcpServers\"" in
            McpClientSnippet.snippet(McpClientSnippet.Client.CURSOR, port, token)!!)
    }

    check("MCH2 二维码内容可解回端口与令牌，且真编一次不超码容量") {
        val payload = McpClientSnippet.qrPayload(port, token)!!
        assertEquals("解不回原值", port to token, McpClientSnippet.parseQr(payload))
        val m = QrCode.encode(payload) // 默认 M 档；超容量会抛
        assertTrue("码矩阵尺寸异常", m.size > 20)
    }

    check("MCH3 非法端口 / 坏令牌一律 null，不拼坏片段也不出坏码") {
        assertEquals("端口 0 不该有端点", null, McpClientSnippet.endpoint(0))
        assertEquals("-1 端口不该出码", null, McpClientSnippet.qrPayload(-1, token))
        assertEquals("空令牌不该出片", null,
            McpClientSnippet.snippet(McpClientSnippet.Client.CURSOR, port, "  "))
        assertEquals("带引号令牌不该出片", null,
            McpClientSnippet.snippet(McpClientSnippet.Client.CLAUDE_CODE, port, "a\"b"))
        assertEquals("坏扫码返回 null", null, McpClientSnippet.parseQr("hello"))
    }

    check("MCH4 接线：宿主卡片用新弹窗；弹窗用纯函数、二维码与安全提醒") {
        val card = read("app/src/main/java/com/beichen/polaris/ui/McpHostCard.kt")
        val dialog = read("app/src/main/java/com/beichen/polaris/ui/McpConnectDialog.kt")
        assertTrue("McpHostCard 没接 McpConnectDialog", "McpConnectDialog(" in card)
        assertTrue("弹窗没用 snippet", "McpClientSnippet.snippet(client, port, token)" in dialog)
        assertTrue("弹窗没画二维码", "QrImage(matrix = qrMatrix" in dialog && "QrCode.encode" in dialog)
        assertTrue("弹窗没列三客户端", "McpClientSnippet.Client.values()" in dialog)
        assertTrue("弹窗没 adb reverse", "McpClientSnippet.adbReverse(port)" in dialog)
        assertTrue("弹窗没手机测试模式", "SMOKE_PROMPT" in dialog)
        assertTrue("弹窗没安全提醒", "TOKEN_WARNING" in dialog)
        assertTrue("弹窗没有复制到剪贴板", "setPrimaryClip" in dialog)
    }

    check("MCH5 文档：使用说明里有 MCP 接入一节，三种客户端与 adb reverse 都写到") {
        val doc = read("docs/使用说明.md")
        assertTrue("使用说明没有 MCP 对外接入章节", "MCP" in doc && "手机" in doc && "电脑" in doc)
        assertTrue("没写 claude mcp add", "claude mcp add" in doc)
        assertTrue("没写 Codex 配置路径", "~/.codex/config.toml" in doc)
        assertTrue("没写 Cursor 配置路径", "~/.cursor/mcp.json" in doc)
        assertTrue("没写 adb reverse", "adb reverse" in doc)
        assertTrue("没写手机测试模式", "手机测试模式" in doc)
    }

    check("MCH6 core 纯函数：不 import Android、不落盘、不新增工具") {
        val src = read("core/src/main/java/com/beichen/polaris/core/mcp/server/McpClientSnippet.kt")
        assertTrue("不得 import android", "import android." !in src)
        assertTrue("不得落盘", "java.io.File" !in src && "SharedPreferences" !in src)
        assertTrue("不得加工具", "ToolRegistry" !in src && "ToolCatalog" !in src)
        assertTrue("不得打开网络", "java.net" !in src && "HttpURLConnection" !in src)
    }

    println()
    if (failures.isEmpty()) {
        println("结果：$passed 条通过，0 失败")
    } else {
        println("结果：$passed 条通过，${failures.size} 失败")
        failures.forEach { println("  - $it") }
        kotlin.system.exitProcess(1)
    }
}
