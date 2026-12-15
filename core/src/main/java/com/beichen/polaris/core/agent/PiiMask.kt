package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 发送前打码（总表 §11.17.7 第 1 条）：银行卡号、身份证号在离开设备去模型之前先遮住。
 *
 * ## 为什么要有这一层
 *
 * 读屏、OCR、用户粘贴的账单、历史消息里的对话，都可能带着卡号或身份证号；
 * 模型请求发往云端供应商，用户并没有逐条同意「把我的卡号发出去」。
 * 验证码已经在 [OtpMask] 里按场景遮了，这一层补的是**所有出站文本**：
 * 不管内容来自屏幕、用户输入还是工具结果，只要形态确定，替换成占位符。
 *
 * ## 宁可不遮也不乱遮？在这里反过来：遮错了代价小，漏了代价大
 *
 * - 遮错一个订单号：模型仍能看到「查这个单号」，只是数字变成占位符，用户可补一句；
 * - 漏掉一个卡号：它就跟着上下文一起出设备，无法收回。
 *
 * 但仍然给两类各加一道「别乱遮」的边界：
 *  - **银行卡号**要求 16–19 位、连号或 4 位一组（空格/连字符分隔）、首数字 2–6、
 *    且通过 Luhn 校验——普通订单号、时间戳、手机号不会被误伤；
 *  - **身份证号**要求 18 位、前 17 位是数字、第 6–14 位是合法出生日期（1900–2099），
 *    最后一位数字或 X/x——18 位随机串里几乎不可能恰好带合法日期。
 *
 * ## 边界（刻意不做）
 *
 * - 只认中国大陆居民身份证 18 位（15 位旧证不认）；不认护照、港澳台证件；
 * - 只认常见银行卡段（2–6 开头），不认 9 开头等少数机构卡；不校验真实发卡行；
 * - **图片不做像素级识别**：截图里的卡号属于图片内容，本层只处理文本；
 * - 发送前打码不改变本地历史：界面和本地存储仍显示原文，只有发给模型的副本被打码。
 *
 * 纯函数、零 Android 依赖，幂等（遮过的文本再遮一次不变）。
 */
object PiiMask {

    const val CARD_MASK: String = "[银行卡号已隐藏]"
    const val ID_MASK: String = "[身份证号已隐藏]"

    /** 对任意文本打码；null 安全，永不抛。 */
    fun mask(text: String?): String {
        if (text == null || text.isEmpty()) return ""
        return runCatching { doMask(text) }.getOrDefault(text)
    }

    private fun doMask(text: String): String {
        val n = text.length
        val sb = StringBuilder(n)
        var i = 0
        while (i < n) {
            if (isAsciiDigit(text[i]) && (i == 0 || !isAsciiAlnum(text[i - 1]))) {
                var j = i
                var digits = 0
                var lastDigitEnd = i
                while (j < n) {
                    val c = text[j]
                    if (isAsciiDigit(c)) {
                        j++
                        digits++
                        lastDigitEnd = j
                    } else if ((c == ' ' || c == '-') && j + 1 < n && isAsciiDigit(text[j + 1]) && digits > 0) {
                        j++
                    } else {
                        break
                    }
                }
                val end = lastDigitEnd
                val nextChar = if (end < n) text[end] else '\u0000'
                val digitBoundaryAfter = end >= n || !isAsciiAlnum(nextChar)

                // 身份证：17 位数字 + 校验位 X/x，且 X 后面不是字母数字（不是更长的串的一部分）。
                if (digits == 17 && (nextChar == 'X' || nextChar == 'x') &&
                    (end + 1 >= n || !isAsciiAlnum(text[end + 1]))
                ) {
                    val full = text.substring(i, end + 1)
                    if (looksLikeId(full)) {
                        sb.append(ID_MASK)
                        i = end + 1
                        continue
                    }
                }

                // 18 位数字（连续）：优先按身份证形态判（带合法出生日期）。
                val raw = text.substring(i, end)
                val compact = raw.filter { isAsciiDigit(it) }
                val onlyDigits = compact.length == raw.length
                if (onlyDigits && digits == 18 && digitBoundaryAfter && looksLikeId(raw)) {
                    sb.append(ID_MASK)
                    i = end
                    continue
                }

                // 银行卡：16–19 位（允许 4 位分组间的空格/连字符）、首数字 2–6、Luhn 校验通过。
                if (digitBoundaryAfter && digits in 16..19 && compact[0] in '2'..'6' && luhnOk(compact)) {
                    sb.append(CARD_MASK)
                    i = end
                    continue
                }

                // 没有命中：原样输出了这段（可能是更长的数字串或不满足校验的数字）。
                sb.append(text, i, end)
                i = end
                continue
            }
            sb.append(text[i])
            i++
        }
        return sb.toString()
    }

    private fun looksLikeId(raw: String): Boolean {
        if (raw.length != 18) return false
        val head = raw.substring(0, 17)
        if (head.any { !isAsciiDigit(it) }) return false
        if (raw[0] !in '1'..'9') return false
        val last = raw[17]
        if (!isAsciiDigit(last) && last != 'X' && last != 'x') return false
        val birth = raw.substring(6, 14)
        return validBirthDate(birth)
    }

    private fun validBirthDate(d: String): Boolean {
        if (d.length != 8 || d.any { !isAsciiDigit(it) }) return false
        val y = d.substring(0, 4).toIntOrNull() ?: return false
        val m = d.substring(4, 6).toIntOrNull() ?: return false
        val day = d.substring(6, 8).toIntOrNull() ?: return false
        if (y !in 1900..2099 || m !in 1..12) return false
        val max = when (m) {
            2 -> if ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        return day in 1..max
    }

    private fun luhnOk(digits: String): Boolean {
        if (digits.any { !isAsciiDigit(it) }) return false
        var sum = 0
        var double = false
        for (i in digits.indices.reversed()) {
            var d = digits[i] - '0'
            if (double) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            double = !double
        }
        return sum % 10 == 0
    }

    private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'

    private fun isAsciiAlnum(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'

    /** 只打码发送副本：所有消息文本、工具结果、工具调用参数里的字符串。图片原样。 */
    fun maskMessages(messages: List<ChatMessage>): List<ChatMessage> = messages.map { msg ->
        when (msg) {
            is SystemMessage -> msg.copy(content = mask(msg.content))
            is UserMessage -> msg.copy(content = mask(msg.content))
            is AssistantMessage -> msg.copy(
                content = mask(msg.content),
                toolCalls = msg.toolCalls.map { call ->
                    call.copy(arguments = maskJson(call.arguments))
                }
            )
            is ToolMessage -> msg.copy(
                content = mask(msg.content),
                arguments = maskJson(msg.arguments)
            )
        }
    }

    private fun maskJson(obj: JsonObject): JsonObject =
        JsonObject(obj.mapValues { (_, v) -> maskElement(v) })

    private fun maskElement(e: JsonElement): JsonElement = when (e) {
        is JsonPrimitive -> if (e.isString) JsonPrimitive(mask(e.content)) else e
        is JsonObject -> maskJson(e)
        is JsonArray -> JsonArray(e.map { maskElement(it) })
        else -> e
    }
}
