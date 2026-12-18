package com.beichen.polaris.tools

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.Relay
import com.beichen.polaris.core.agent.RelayBroker
import com.beichen.polaris.core.llm.primOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * hand_off（总表 §11.19.2 ②）：**把只有人能做的这一步交给用户**，挂起等交回。
 *
 * ## 为什么不是又一个 `ask_user`
 *
 * `ask_user` 要的是一个**答案**（选哪个文件），拿到答案模型继续推理。
 * 接力要的是**用户去做一段活**：去另一个 App 输入验证码、按指纹、确认一笔支付。
 * 用户回来后，界面已经不是模型上次看到的那一页——所以交回后模型必须**先看屏再走**，
 * 而且**不能重做**已经完成的步骤（[Relay.handedBack] 把这两句写在结果里）。
 *
 * ## 超时为什么不能「按默认假设继续」
 *
 * `ask_user` 超时可以猜一个值继续；接力不行——那一步只有人能确认，用户没回来就是没做。
 * 让模型「按假设继续」等于对着一张没填的验证码页往下点。[Relay.timeout] 因此明说
 * 「不要自己继续，停下来说明停在哪」。
 *
 * ## 只用在该用的地方
 *
 * 模型可能拿它偷懒（把该自己点的活甩给用户）。系统提示里写明只用于四类：
 * 验证码、密码、生物识别、支付确认；其他能自己做的动作不要用。
 */
class HandOffTool(
    private val broker: RelayBroker = RelayBroker,
    private val timeoutSec: Int = Relay.DEFAULT_TIMEOUT_SEC
) : AgentTool {

    override val name = "hand_off"

    override val description =
        "把只有人能完成的一步交给用户（输入验证码、支付密码、人脸或指纹、银行 App 二次确认），" +
            "挂起等用户做完并点「交回」。不要用它逃避自己能做的动作。"

    override val systemPrompt =
        "遇到只能由人完成的步骤（验证码、密码、生物识别、支付确认）时，用 hand_off 把这一步交回用户：" +
            "doing 写做到哪，need 写请用户做什么，then 写交回后你接着做什么。" +
            "用户交回后先看当前屏幕再继续，不要重做已完成的步骤；超时没有交回就停下来说明，不要自己继续。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("doing", "string", "做到哪了，一句话（还没做什么可留空）"),
        JsonSchema.prop("need", "string", "请用户做什么，一句话，具体（如「输入短信验证码并点确认」）"),
        JsonSchema.prop("then", "string", "用户交回之后你接着做什么，一句话（可留空）"),
        required = listOf("need")
    )

    /** 只读：把这一步交回用户本身不改设备状态。 */
    override val readOnly = true

    /** 等用户接手不算「工具卡死」：执行器不加预算，等待上限由本工具自己的 timeout 负责。 */
    override val awaitsUser = true

    override suspend fun execute(args: JsonObject): ToolResult {
        val doing = args["doing"]?.primOrNull()?.contentOrNull?.trim().orEmpty()
        val need = args["need"]?.primOrNull()?.contentOrNull?.trim().orEmpty()
        val then = args["then"]?.primOrNull()?.contentOrNull?.trim().orEmpty()

        Relay.validate(doing, need, then)?.let { why ->
            return ToolResult.fail(
                code = "invalid_param",
                message = why,
                hint = "按提示修正参数后重新调用 hand_off：need 必填且不超过 ${Relay.MAX_NEED} 字，" +
                    "doing / then 各不超过 ${Relay.MAX_SIDE} 字。"
            )
        }

        return when (val outcome = broker.handOff(doing, need, then, timeoutSec)) {
            RelayBroker.Outcome.Back -> ToolResult.ok(
                code = "handed_back",
                message = Relay.handedBack()
            )
            RelayBroker.Outcome.Timeout -> ToolResult.fail(
                code = "hand_off_timeout",
                message = Relay.timeout(timeoutSec),
                hint = "不要重复调用 hand_off，也不要按假设继续；停下来说明任务停在哪、还需要用户做什么。"
            )
            RelayBroker.Outcome.Busy -> ToolResult.fail(
                code = "hand_off_busy",
                message = Relay.busy(),
                hint = "等当前交接交回后再继续；不要并发提交。"
            )
            RelayBroker.Outcome.Cancelled -> ToolResult.fail(
                code = "hand_off_cancelled",
                message = Relay.cancelled(),
                hint = "停止后不要继续这一步；等用户重新发话。"
            )
        }
    }
}
