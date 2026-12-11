package com.beichen.polaris.core.llm

import com.beichen.polaris.core.ConfigSanitizer
import com.beichen.polaris.core.LlmHttpException
import com.beichen.polaris.core.LogRedaction
import com.beichen.polaris.core.llm.local.LocalInferenceException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull

/**
 * 把底层异常翻译成能直接上屏的中文提示（W-47 前后逐步长出来的规则，2026-12-06 收成一处）。
 *
 * ## 为什么值得独立
 * 这段代码决定**用户看到的每一个错误气泡**：401 里有没有能定位问题的端点与指纹、
 * 本地推理失败会不会被误诊成「网络问题」、服务端返回的整段 JSON 会不会铺半屏。
 * 它原先嵌在 `ChatViewModel.friendlyMessage` 里，纯逻辑却只能靠读代码确认，
 * 一条断言都没有。搬出来后 12 条 JVM 判据把分支顺序与文案口径都钉住。
 *
 * ## 分支顺序是行为，不是风格
 * - [LocalInferenceException] 必须先于 `IOException`：本地模型根本不出网，
 *   判成「检查网络连接」只会把人往错方向带。
 * - [LlmHttpException] 也是 `IOException`，必须先于网络分支。
 * 两条顺序都有对应判据守着（见 `ErrorTextTest`）。
 *
 * ## 不回显敏感信息
 * 服务端原文只取 `message` + `code`（整段 JSON 半屏且不可读），再经 [LogRedaction] 抹一遍；
 * Key 只给长度与首尾（`len=35 head=sk-a tail=d38d`）。
 */
object ErrorText {

    /**
     * 401/403 气泡里的端点展示：在 `/` 后插零宽空格。
     *
     * 不插的话，窄气泡会把 `chat/completions` 硬折成两半，看起来像两个词。
     */
    private const val BREAKABLE_SLASH = "/\u200B"

    /** 服务端 message 的截断长度：超过就不像「一句话」了。 */
    private const val SERVER_MESSAGE_MAX = 120

    /**
     * 翻译异常。
     *
     * @param e 抛出来的异常
     * @param baseUrl 当前配置的 Base URL（401 气泡里给用户核对端点用）
     * @param apiKey 当前配置的 Key（只生成指纹，绝不回显原文）
     */
    fun of(e: Throwable, baseUrl: String, apiKey: String): String {
        (e as? LocalInferenceException)?.let {
            return "🧠 ${it.message ?: "本地模型没有返回内容"}"
        }

        val http = e as? LlmHttpException
        if (http != null) {
            return when {
                http.code == 401 || http.code == 403 -> authMessage(http, baseUrl, apiKey)
                http.code == 429 -> "⏳ 请求过于频繁（429）：请稍后再试"
                http.code >= 500 -> "🔧 模型服务暂时不可用（服务端错误 ${http.code}）：请稍后重试"
                http.code in 400..499 -> "⚠️ 请求被拒绝（${http.code}）：请检查 Base URL 与模型名是否填写正确"
                else -> "⚠️ 请求失败（${http.code}）：${LogRedaction.sanitize(e.message ?: "未知错误")}"
            }
        }

        if (e is java.net.UnknownHostException ||
            e is java.net.SocketTimeoutException ||
            e is java.net.ConnectException ||
            e is java.io.IOException
        ) {
            return "📶 网络不可用或超时：请检查网络连接"
        }

        val raw = e.message?.let { LogRedaction.sanitize(it) }?.trim().orEmpty()
        return if (raw.isBlank()) "⚠️ 出错了：未知错误" else "⚠️ 出错了：$raw"
    }

    /**
     * 401/403：附上能直接定位的信息——实际请求端点、Key 指纹、服务端原因。
     * 让用户凭气泡就能判断是「Key 粘贴不全」还是「端点错了」，而不是再去翻日志。
     */
    private fun authMessage(e: LlmHttpException, baseUrl: String, apiKey: String): String {
        val endpoint = "${ConfigSanitizer.normalizeBaseUrl(baseUrl)}/chat/completions"
        val breakableEndpoint = endpoint.replace("/", BREAKABLE_SLASH)
        val finger = keyFingerprint(apiKey)
        val server = serverMessage(e.serverBody)
        return buildString {
            append("🔑 API Key 无效或已过期（${e.code}）：请到「模型」页检查 Key 是否正确、是否还有额度")
            append("\n\n端点：$breakableEndpoint")
            append("\nKey 指纹：$finger")
            if (server.isNotBlank()) append("\n服务端：$server")
        }
    }

    /**
     * 从服务端错误体里只提取「人话」部分：`message`（+ `code`）。
     *
     * 真机实测 401 卡片里那串
     * `{"error":{"message":"Incorrect API key provided","type":"invalid_request_error",
     * "code":"invalid_api_key"}}` 占了大半屏，而 429/500 都只有一句话——同一类错误三种风格，
     * 且 JSON 对普通用户完全不可读。
     *
     * 解析失败（上游返回 HTML、空体、非 JSON）时返回空串：宁可不显示，也不把脏数据铺给用户。
     */
    fun serverMessage(body: String): String {
        if (body.isBlank()) return ""
        val obj = runCatching { Json.parseToJsonElement(body).objOrNull() }.getOrNull() ?: return ""
        val err = obj["error"]?.objOrNull()
        val msg = err?.get("message")?.primOrNull()?.contentOrNull
            ?: obj["message"]?.primOrNull()?.contentOrNull
        if (msg.isNullOrBlank()) return ""
        val code = err?.get("code")?.primOrNull()?.contentOrNull
        val clean = LogRedaction.sanitize(msg).take(SERVER_MESSAGE_MAX)
        return if (code.isNullOrBlank()) clean else "$clean（$code）"
    }

    /**
     * 由 Key 生成「len=35 head=sk-a tail=d38d」指纹，供 401 气泡与测试卡片共用。
     *
     * 口径必须只有一处：同一次失败在两个位置显示两种长度，用户会以为是两个 Key。
     */
    fun keyFingerprint(apiKey: String): String {
        val insp = ConfigSanitizer.inspectKey(apiKey)
        return "len=${insp.length} head=${insp.head} tail=${insp.tail}"
    }
}
