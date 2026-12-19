package com.beichen.polaris.tools

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.IntentLedger
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.time.Monotonic
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * §11.19.3 意图回声第二格：「目标回声」工具（`echo_intent`）。
 *
 * 过程流里的 [com.beichen.polaris.core.agent.IntentEcho] 已经能把每一步工具调用翻成人话；
 * 这里补的是**动手前的一句目标复述**——用户说「退掉那个」，模型先说清「我要退的是【订单
 * 20261127001，￥89，未发货】」，用户扫一眼就知道对象对不对。
 *
 * 三条口径：
 *  - **不是问、不打断**：只记进 [IntentLedger] 并摊在过程流里，不等待、不阻塞下一步；
 *  - **只摊开、不拦任何调用**：同 `IntentEcho`——不改审批与执行判定（没有「没回声就拦」的硬闸）；
 *  - `readOnly = true`、SAFE、不弹审批卡：它不碰设备、不写盘，只往本回合的账本里记一句。
 */
class EchoIntentTool : AgentTool {

    override val name = "echo_intent"

    override val description =
        "动手前把要做的事用一句话说给用户听（如「我要退的是【订单 20261127001，￥89，未发货】」）。" +
            "不是问、不打断；用户扫一眼知道对不对。只摊开，不拦调用。"

    override val systemPrompt =
        "动手改动任何东西之前，先用 echo_intent 复述你要做的事（对象、金额、数量写清楚）；用户没说不对就继续。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("text", "string", "一句话：我要做的是…"),
        required = listOf("text")
    )

    override val readOnly = true

    override suspend fun execute(args: JsonObject): ToolResult {
        val raw = args["text"]?.primOrNull()?.contentOrNull
            ?: return ToolResult.fail(
                "missing_param",
                "缺少 text（用一句话复述你要做的事）。",
                "例：我要退的是【订单 20261127001，￥89，未发货】。"
            )
        return when (val out = IntentLedger.record(Monotonic.nowMs(), raw)) {
            is IntentLedger.Outcome.Empty -> ToolResult.fail(
                "empty_intent",
                "要复述的那句话是空的，没摊开。",
                "用一句话写清要做的是哪件事、对象是谁。"
            )
            is IntentLedger.Outcome.Echoed -> ToolResult.ok(
                code = if (out.firstInTurn) "intent_echoed" else "intent_echoed_again",
                message = "已摊开给用户：${out.entry.text}",
                data = if (out.firstInTurn) {
                    "这不是问：用户不回应就继续；用户说不对就停手。"
                } else {
                    "本回合的意图已改口为这一句（账本里仍是这一回合的一条）。"
                }
            )
        }
    }
}
