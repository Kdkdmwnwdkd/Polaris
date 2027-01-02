package com.beichen.polaris.core.mcp.server

/**
 * P2-1 MCP 对外「一键接入」：把「电脑上的 Agent 怎么连上这台手机」写成纯函数。
 *
 * ## 为什么是纯函数而不是直接拼在界面里
 *
 * 三个客户端的配置格式（CLI 命令 / TOML / JSON）各有一处「引号、括号、逗号」，
 * 拼错一个字符客户端就报「配置文件无効」而用户看不出哪里错。这里集中在一处，
 * 由单测逐字钉住；界面只负责选客户端与复制。
 *
 * ## 为什么配置片段里带明文 token
 *
 * 令牌只在配对弹窗显示这一次（磁盘上只有摘要），错过就要重新生成。配置片段
 * 与二维码都只在这个弹窗里出现、都不落盘；文案会提醒「含访问令牌，别外发」。
 *
 * 不做公网转发：端点永远是 `127.0.0.1`，手机与电脑分开时靠 `adb reverse`
 * （见 [adbReverse]）把端口转过去。先不引入任何出站通道。
 */
object McpClientSnippet {

    /** 客户端配置里的服务名（key）。三份片段、二维码、文档共用这一处。 */
    const val SERVER_NAME: String = "polaris"

    /** 电脑侧常见客户端。`where` 是「这段放哪」的一句话，界面直接显示。 */
    enum class Client(val label: String, val where: String) {
        CLAUDE_CODE("Claude Code", "终端执行，或写入项目 .mcp.json"),
        CODEX("Codex", "写入 ~/.codex/config.toml"),
        CURSOR("Cursor", "写入 ~/.cursor/mcp.json"),
    }

    /**
     * 手机回环上的 MCP 端点。端口非法（≤0 / >65535）返回 `null`——
     * 宿主端口是系统分配的，服务没起来时是 -1，不能拼出 `:‑1` 这种坏 URL。
     */
    fun endpoint(port: Int): String? =
        if (port in 1..65535) "http://127.0.0.1:$port/mcp" else null

    /** 手机用 USB 连着电脑时，在电脑上执行的端口映射命令。 */
    fun adbReverse(port: Int): String? =
        if (port in 1..65535) "adb reverse tcp:$port tcp:$port" else null

    /**
     * 生成某客户端可直接粘贴的配置片段。
     *
     * 端口非法、令牌为空、或令牌里带空白/引号（会把命令与 TOML/JSON 拼坏，
     * 也可能被当成注入）→ `null`，宁可不给也不给一份坏配置。
     */
    fun snippet(client: Client, port: Int, token: String): String? {
        val url = endpoint(port) ?: return null
        val t = token.trim()
        if (t.isEmpty()) return null
        if (t.any { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) return null
        val bearer = "Bearer $t"
        return when (client) {
            Client.CLAUDE_CODE ->
                "claude mcp add --transport http $SERVER_NAME $url --header \"Authorization: $bearer\""
            Client.CODEX ->
                "# ~/.codex/config.toml\n" +
                    "[mcp_servers.$SERVER_NAME]\n" +
                    "url = \"$url\"\n" +
                    "http_headers = { Authorization = \"$bearer\" }\n"
            Client.CURSOR ->
                "{\n" +
                    "  \"mcpServers\": {\n" +
                    "    \"$SERVER_NAME\": {\n" +
                    "      \"url\": \"$url\",\n" +
                    "      \"headers\": { \"Authorization\": \"$bearer\" }\n" +
                    "    }\n" +
                    "  }\n" +
                    "}\n"
        }
    }

    /**
     * 配对二维码的内容。
     *
     * 二维码容量（[com.beichen.polaris.core.qr.QrCode] 最高 425 字节）装得下
     * 「端口 + 43 字符令牌」；格式自解释，扫码后是明文可读的一行：
     * `polaris-mcp://connect?port=39001&token=…`。解码见 [parseQr]。
     */
    fun qrPayload(port: Int, token: String): String? {
        if (port !in 1..65535) return null
        val t = token.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() || it == '&' || it == '#' }) return null
        return "polaris-mcp://connect?port=$port&token=$t"
    }

    /** 扫码结果 → 端口与令牌；格式不对返回 `null`（不抛异常、不猜）。 */
    fun parseQr(text: String): Pair<Int, String>? {
        val prefix = "polaris-mcp://connect?"
        if (!text.startsWith(prefix)) return null
        val parts = text.removePrefix(prefix).split('&')
        val map = parts.mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else kv.substring(0, i) to kv.substring(i + 1)
        }.toMap()
        val port = map["port"]?.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val token = map["token"]?.takeIf { it.isNotBlank() } ?: return null
        return port to token
    }

    /**
     * 「手机测试模式」：配好之后复制给电脑上的 Agent 的一句话冒烟指令。
     * 只列只读档里一定可见的两个工具（app_list / ui_tree），并说明只读。
     */
    const val SMOKE_PROMPT: String =
        "你已通过 MCP 连上手机（polaris，只读档）。请先调用 app_list 看看装了哪些应用，" +
            "再调用 ui_tree 读一次当前屏幕；能拿到结果就算接通了，不要做任何写操作。"

    /** 给界面的安全提醒：片段与二维码都含访问令牌。 */
    const val TOKEN_WARNING: String =
        "配置片段和二维码都含访问令牌，只发给自己的电脑；用完关掉弹窗，令牌关闭后不可再查看。"
}
