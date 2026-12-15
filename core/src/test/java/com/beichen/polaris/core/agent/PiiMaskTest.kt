package com.beichen.polaris.core.agent

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发送前打码（总表 §11.17.7 第 1 条）。
 *
 * 判据钉两种相反的错：
 *  - 漏遮：卡号 / 身份证号跟着文本发给模型，发出去就收不回；
 *  - 乱遮：把订单号、手机号、日期、时间戳全遮掉，模型没法继续做事。
 */
class PiiMaskTest {

    @Test
    fun `连续银行卡号被打码`() {
        val out = PiiMask.mask("请帮我查这张卡 6222021234567894 的余额")
        assertTrue(out, out.contains(PiiMask.CARD_MASK))
        assertFalse(out, out.contains("6222021234567894"))
        assertEquals("请帮我查这张卡 ${PiiMask.CARD_MASK} 的余额", out)
    }

    @Test
    fun `四位一组带空格或连字符的卡号也打码`() {
        assertEquals("卡 ${PiiMask.CARD_MASK}", PiiMask.mask("卡 6222 0212 3456 7894"))
        assertEquals("卡 ${PiiMask.CARD_MASK}", PiiMask.mask("卡 4111-1111-1111-1111"))
        // 卡号直接贴在中文后面也要打码（不能把中文当字母边界）。
        assertEquals("卡号${PiiMask.CARD_MASK}", PiiMask.mask("卡号6222021234567894"))
    }

    @Test
    fun `Luhn 不通过的 16 位数字不误伤`() {
        // 这是常见订单号形态：长度像卡号但不满足 Luhn。
        val text = "订单号 6222021234567890 已发货"
        assertEquals(text, PiiMask.mask(text))
    }

    @Test
    fun `18 位身份证号被打码（含 X 结尾）`() {
        assertEquals("身份证 ${PiiMask.ID_MASK}", PiiMask.mask("身份证 11010519491231002X"))
        assertEquals("身份证 ${PiiMask.ID_MASK}", PiiMask.mask("身份证 11010519491231002x"))
        assertEquals("身份证 ${PiiMask.ID_MASK}", PiiMask.mask("身份证 110105199003071234"))
    }

    @Test
    fun `18 位但不是合法出生日期的号码不误伤`() {
        val order = "202312161234567890"
        assertEquals("单号 $order", PiiMask.mask("单号 $order"))
    }

    @Test
    fun `手机号日期与时间戳保持原样`() {
        val text = "手机 13800138000，日期 2026-12-15，时间戳 1734249600000，验证码 123456"
        assertEquals(text, PiiMask.mask(text))
    }

    @Test
    fun `英文数字紧邻的流水号不误伤`() {
        val sku = "SN6222021234567894"
        assertEquals("货号 $sku", PiiMask.mask("货号 $sku"))
    }

    @Test
    fun `同一段文字里两类都打码且互不干扰`() {
        val out = PiiMask.mask("卡 6222 0212 3456 7894 户主 110105199003071234")
        assertEquals("卡 ${PiiMask.CARD_MASK} 户主 ${PiiMask.ID_MASK}", out)
    }

    @Test
    fun `打码是幂等的`() {
        val once = PiiMask.mask("卡 6222021234567894 身份证 110105199003071234")
        assertEquals(once, PiiMask.mask(once))
    }

    @Test
    fun `空值安全`() {
        assertEquals("", PiiMask.mask(null))
        assertEquals("", PiiMask.mask(""))
    }

    @Test
    fun `消息列表里所有文本字段都打码且图片不动`() {
        val card = "6222021234567894"
        val id = "110105199003071234"
        val msgs = listOf(
            SystemMessage("system $card"),
            UserMessage("user $card", images = listOf("data:image/png;base64,AAAA")),
            AssistantMessage(
                content = "assistant $id",
                toolCalls = listOf(
                    ToolCall(
                        "c1", "ui_input",
                        buildJsonObject {
                            put("text", JsonPrimitive("卡号 $card"))
                            put("nested", buildJsonObject { put("id", JsonPrimitive(id)) })
                        }
                    )
                )
            ),
            ToolMessage(
                id = "c1", name = "ui_tree",
                arguments = JsonObject(mapOf("note" to JsonPrimitive("身份证 $id"))),
                content = "屏幕文字：卡号 $card",
            ),
        )
        val out = PiiMask.maskMessages(msgs)
        val joined = out.joinToString("\n") { it.toString() }
        assertFalse(joined, joined.contains(card))
        assertFalse(joined, joined.contains(id))
        assertTrue(joined, joined.contains(PiiMask.CARD_MASK))
        assertTrue(joined, joined.contains(PiiMask.ID_MASK))
        assertEquals(
            "图片不处理",
            listOf("data:image/png;base64,AAAA"),
            (out[1] as UserMessage).images,
        )
        // 原列表里的消息不被修改（发送副本与本地历史分离）。
        assertTrue(msgs[1].toString().contains(card))
    }
}
