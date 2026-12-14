package com.beichen.polaris.ui

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.TokenUsage
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UiItem
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.TurnGauge
import com.beichen.polaris.core.compensate.Note
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §11.21.5 未做项：失败 / 被停止回合的小票接线（ReceiptFacade.interrupted）。
 *
 * 判定本身在 `RunReceiptTest` / `TurnGaugeTest`；这里守的是「接得对不对」：
 * 读数是不是取自 checkpoint 快照而不是丢掉的 history、被打断的回合流量是否只算本轮、
 * 用户切走时是否整段不算、边界清单有没有因为失败就被吞掉。
 */
class ReceiptFacadeInterruptTest {

    private val model = "deepseek-chat"

    private fun card(id: String, url: String) = UiItem.Tool(
        call = ToolCall(id, "ui_screenshot", JsonObject(emptyMap())),
        result = "ok",
        isError = false,
        images = listOf(url)
    )

    @Test
    fun `被打断时用快照读数，并说清没跑完`() {
        val reading = TurnGauge.Reading(
            steps = 2,
            toolIds = setOf("c1"),
            usage = TokenUsage(20_000, 2_000),
            usageReported = true
        )
        val facade = ReceiptFacade(ownerActive = { true }, gauge = { reading })
        facade.begin()
        facade.interrupted(listOf(card("c1", "x".repeat(1_000))), model, stopped = true)
        val line = facade.notice.value!!
        assertTrue("开头要说没跑完且是停止", line.startsWith("这轮没跑完（已停止）：2 步"))
        assertTrue("钱按已回传用量算", "约 0.05 元" in line)
        assertTrue("流量按本轮卡算", "750 B" in line)
    }

    @Test
    fun `失败前缀与停止分开`() {
        val reading = TurnGauge.Reading(1, emptySet(), TokenUsage(20_000, 2_000), true)
        val facade = ReceiptFacade(ownerActive = { true }, gauge = { reading })
        facade.begin()
        facade.interrupted(emptyList(), model, stopped = false)
        val line = facade.notice.value!!
        assertTrue("失败说得出错", line.startsWith("这轮没跑完（出错了）："))
        assertFalse("不能读成已停止", "已停止" in line)
    }

    @Test
    fun `重来留下的旧卡不算进被打断回合的流量`() {
        val reading = TurnGauge.Reading(1, setOf("c2"), TokenUsage(20_000, 2_000), true)
        val facade = ReceiptFacade(ownerActive = { true }, gauge = { reading })
        facade.begin()
        facade.interrupted(
            listOf(card("c1", "x".repeat(2_000_000)), card("c2", "x".repeat(1_000))),
            model,
            stopped = false
        )
        val line = facade.notice.value!!
        assertTrue("只算 c2", "750 B" in line)
        assertFalse("旧卡的 MB 不能出现", "MB" in line)
    }

    @Test
    fun `用户已切走时整段 tail 不算流量`() {
        val reading = TurnGauge.Reading(1, setOf("c1"), TokenUsage(20_000, 2_000), true)
        val facade = ReceiptFacade(ownerActive = { false }, gauge = { reading })
        facade.begin()
        facade.interrupted(listOf(card("c1", "x".repeat(2_000_000))), model, stopped = true)
        val line = facade.notice.value!!
        assertTrue("步数照报", "1 步" in line)
        assertFalse("别人的截图不算", "MB" in line || "KB" in line || " B" in line)
    }

    @Test
    fun `用量没回传时不写成不到一分钱`() {
        val reading = TurnGauge.Reading(2, emptySet(), TokenUsage.EMPTY, usageReported = false)
        val facade = ReceiptFacade(ownerActive = { true }, gauge = { reading })
        facade.begin()
        facade.interrupted(emptyList(), model, stopped = true)
        val line = facade.notice.value!!
        assertTrue("说清是没回传", "费用未知（用量未回传）" in line)
        assertFalse("0 tokens 不是几分钱", "不到 1 分钱" in line)
    }

    @Test
    fun `成功回合没回传用量也不写成免费`() {
        val facade = ReceiptFacade(ownerActive = { true })
        facade.begin()
        facade.finish(
            listOf(
                SystemMessage("sys"),
                UserMessage("问题"),
                AssistantMessage("答", usage = null),
                ToolMessage("c1", "ui_tap", content = "ok"),
                ToolMessage("c2", "ui_tap", content = "ok")
            ),
            emptyList(),
            model
        )
        val line = facade.notice.value!!
        assertTrue("成功回合也要说未知", "费用未知（用量未回传）" in line)
    }

    @Test
    fun `被打断的回合边界清单不能吞掉`() {
        val now = System.currentTimeMillis()
        val note = Note(
            rule = "transfer",
            label = "转账",
            subject = "张三 200 元",
            how = "退回",
            who = "对方",
            at = now,
            deadlineAt = now + 3_600_000L
        )
        val reading = TurnGauge.Reading(1, emptySet(), TokenUsage(1_000, 100), true)
        val facade = ReceiptFacade(
            ownerActive = { true },
            boundaryNotes = { listOf(note) },
            gauge = { reading }
        )
        facade.begin()
        facade.interrupted(emptyList(), model, stopped = false)
        val line = facade.notice.value!!
        assertTrue("边界清单的那一句要跟着出现", "1 步出了设备边界" in line)
    }

    @Test
    fun `没什么可说时打断不占一行`() {
        val facade = ReceiptFacade(ownerActive = { true })
        facade.begin()
        facade.interrupted(emptyList(), model, stopped = true)
        assertNull("零步零秒零用量无边界：不打扰", facade.notice.value)
    }
}
