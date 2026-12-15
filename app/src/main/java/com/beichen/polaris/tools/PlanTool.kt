package com.beichen.polaris.tools

import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.agent.ActivePlaybook
import com.beichen.polaris.core.agent.DoneCriteria
import com.beichen.polaris.core.agent.PlanBroker
import com.beichen.polaris.core.agent.Rehearsal
import com.beichen.polaris.core.effects.Effects
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * plan_propose（W-25，缺口 #58 / #62）：**先演练、再提交计划、用户批准后才执行**。
 *
 * ## 两段式（总表 §11.21.1）
 * - 第一段只读：步骤里用「」标出的目标，必须先 `ui_tree` 确认存在，结果回填 `verified`；
 * - 第二段执行：批准后按同一份计划走，不再重新规划。
 *
 * 为什么要有第一段：模型完全可以在没打开过任何页面的情况下写「第 5 步点确认退款」。
 * 用户看到的是一句没有依据的话，走到第 5 步才发现按钮不存在。演练把「路不通」
 * 提前到批准之前，代价只是首次任务多一轮只读推理。
 *
 * ## 风险不靠模型自评
 * 出界/不可撤由 [Rehearsal] 按文案关键词判，与 `UiDangerWords` 同源。总表 §3.2 的
 * 实证是模型自报成功率 70–75%、实际 20–35%——让它自己说「这步危险吗」必然漏报。
 *
 * ## 为什么必须真的挂起
 * 若只返回「计划已提交」，模型会自己继续干，用户根本来不及看。这里挂起等待
 * （[PlanBroker]），批准才返回 `plan_approved`，拒绝返回 `plan_rejected` 并带原因。
 *
 * ## 超时的安全侧默认
 * 300 秒无响应 → `plan_timeout`，明确告诉模型**未获批准，不得执行破坏性步骤**。
 */
class PlanTool(
    private val broker: PlanBroker = PlanBroker,
    /** PLAN 模式是否开启：影响系统提示的强度（工具本身始终可调）。 */
    private val planModeEnabled: () -> Boolean = { false },
    /**
     * 当前屏幕文案（无障碍树 JSON），可为 null。
     *
     * 用它做**屏幕证据**：锚点在屏上就自动算已验证，不再采信模型自报。
     * 拿不到（无障碍没开）时退回自报，不因为读不到屏就不让提计划。
     */
    private val screenText: suspend () -> String? = { null },
    private val timeoutSec: Int = 300,
    /**
     * §11.21.4 ②：当前前台包名（已抹掉自家）。拿不到传空串 → 通用规则。
     *
     * 计划通常在自家对话页提交，此时前台是自己 → 空串 → 通用表；只有悬浮窗里
     * 真停在目标 App 上时才拿得到包名。
     */
    private val foregroundPackage: () -> String = { "" },
    /**
     * §11.21.4 ④：用户自定义语义依赖规则（「卸载微信 → 小程序登录态没了」）。
     * 与审批卡、执行日志同源；只补充内置规则，不替换。
     */
    private val extraEffects: () -> List<Effects.Rule> = { emptyList() },
    /**
     * 「上次做这类事，做完时是这样的」（§11.21.8 ① 的跨设备那一半）。
     *
     * 参数是 `summary + steps` 的原文：由判据库自己判任务类，这里不判断——
     * 判类词表只有一张，分两处维护迟早走偏（`Effects` / `Rehearsal` 都吃过这个亏）。
     *
     * 返回值只进计划卡片，**不进任何判定**：它是提示，不是判据。
     */
    private val suggest: (String) -> String? = { null }
) : AgentTool {

    override val name = "plan_propose"

    override val description =
        "提交一份多步计划并等待用户批准。步骤里要点的界面目标用「」标出，先用 ui_tree " +
            "只读确认存在，把结果写进 verified 再提交；批准后按这份计划执行。被拒绝时按用户意见重规划。" +
            "有副作用的计划必须给 expect（做完的标准），否则不会提交给用户。"

    /**
     * 系统提示随模式变化：
     *  - PLAN 模式：强指令——3 步以上的任务必须先提计划，且先演练再提交；
     *  - AUTO 模式：温和建议——破坏性操作前建议先计划。
     */
    override val systemPrompt: String
        get() = if (planModeEnabled()) {
            "当前是「先计划后执行」模式：任何需要 3 步以上、或会改变设备/文件状态的任务，" +
                "**必须先调用 plan_propose 提交计划并等用户批准**，批准前只能做只读探查" +
                "（read_file / ui_tree / web_search 等）。要点的界面目标用「」标出来" +
                "（如「确认退款」），先用 ui_tree 只读确认它确实在屏幕上，再带 verified " +
                "（`1=ok,2=missing`）提交——没演练的计划不会提交给用户。被拒绝就按用户意见" +
                "修改后重新提交；超时视为未批准，不得执行破坏性步骤。"
        } else {
            "遇到破坏性/不可逆操作（批量删除、安装卸载应用、连续点按），建议先 plan_propose " +
                "让用户确认；界面目标用「」标出并先只读确认（verified），普通任务直接做。"
        }

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("summary", "string", "一句话说明要做什么（≤200 字）"),
        JsonSchema.prop(
            "steps", "string",
            "执行步骤，每行一条（可带 1. 2. 前缀）。要点的界面目标用「」标出，如：点「确认退款」"
        ),
        JsonSchema.prop(
            "expect", "string",
            "做完的标准，每行一条：`出现：退款成功` / `不出现：请输入支付密码` / `工具成功：write_file`。" +
                "会写进计划卡片，并在回合结束时按本回合的屏幕与工具结果自动核一遍"
        ),
        JsonSchema.prop(
            "verified", "string",
            "只读演练结果：1=ok,2=missing,3=skip。带「」的步骤必须先验，否则计划不会提交给用户"
        ),
        required = listOf("summary", "steps")
    )

    /** 只读：提交计划本身不改设备状态（批准后的执行才由其他工具完成）。 */
    override val readOnly = true

    /** R2：等用户批准不算「工具卡死」，执行器不加预算（本工具自己有 300s 等待上限）。 */
    override val awaitsUser = true

    override suspend fun execute(args: JsonObject): ToolResult {
        val summary = args["summary"]?.primOrNull()?.contentOrNull.orEmpty().trim()
        val rawSteps = args["steps"]?.primOrNull()?.contentOrNull.orEmpty()
        val steps = Rehearsal.parse(rawSteps)

        PlanLogic.validate(summary, steps.map { it.text })?.let {
            return ToolResult.fail(
                code = "bad_plan", message = it,
                hint = "summary 一句话说清目标；steps 每行一条、动词开头（如「读取 config.json」），" +
                    "不超过 ${PlanLogic.MAX_STEPS} 步。"
            )
        }

        val expectRaw = args["expect"]?.primOrNull()?.contentOrNull.orEmpty()
        val criteria = DoneCriteria.parse(expectRaw)
        val verified = Rehearsal.parseVerified(args["verified"]?.primOrNull()?.contentOrNull)
        // 读屏失败不影响提计划：证据缺失时退回模型自报（并在 data 里说明没验到）。
        val screen = runCatching { screenText() }.getOrNull()
        val result = Rehearsal.of(steps, verified, screen)

        // 第一段没走完：不挂起、不惊动用户，退回去让它先把界面看一眼。
        // 这里用 ok 而不是 fail：计划本身没错，缺的是一步只读验证。
        if (result.blocked) {
            return ToolResult.ok(
                code = "rehearsal_required",
                message = "计划还没先看过界面，暂未提交用户批准（${result.needsRehearsal.size} 步待确认）",
                data = Rehearsal.rehearsalRequest(result)
            )
        }

        // §11.21.8 ①：会出界 / 不可撤的计划，必须写清「凭什么说做完了」。
        // 只在有副作用的计划上拦：普通的三步只读任务多要一句，就是纯粹的摩擦，
        // 而摩擦多了用户会教模型「随便写一句」——那句判据反而更假。
        val risky = result.risks.any {
            it.kind == Rehearsal.Kind.OUT_OF_BOUNDS || it.kind == Rehearsal.Kind.IRREVERSIBLE
        }
        if (criteria.isEmpty() && risky) {
            return ToolResult.ok(
                code = "expect_required",
                message = "这份计划会改动设备或花钱，但没写「做完的标准」，暂未提交用户批准。" +
                    "补一个 expect（每行一条）：`出现：退款成功`、`不出现：请输入支付密码`、" +
                    "`工具成功：write_file`；写不出可核的标准，说明这步还看不清，先说给用户听。",
                data = "expect 示例：\n" + DoneCriteria.EXAMPLE
            )
        }

        val shown = listOfNotNull(summary, result.headline()).joinToString("　")
        // §11.21.8 ①：上次做这类事的样子。放在**批准之前**——用户是拿这一行判断
        // 「这次要的标准合不合理」的。算不出来就不显示，卡片上不出现空块。
        // 刻意不写进 ToolResult 的 data：模型看见就会照抄，而那正是「拿上一次的
        // 证据宣布这一次完成」的入口。
        val hint = runCatching {
            suggest(listOf(summary, steps.joinToString("\n") { it.text }).joinToString("\n"))
        }.getOrNull()
        // §11.21.4：后果预演写进对应步骤行。只查「」里的目标，不查整句——
        // 计划是给人看的人话，「告诉用户退款会扣积分」这种句子提到退款，但不会做退款。
        // 没标「」的步骤不查：没有明确界面目标，后果无从谈起；宁可漏，不可把解释报成动作。
        val pkg = foregroundPackage()
        val lines = result.cardLines().mapIndexed { i, line ->
            val note = result.steps.getOrNull(i)?.anchor?.let {
                Effects.note(Effects.of(it, pkg = pkg, extra = extraEffects()))
            }
            if (note == null) line else "$line　$note"
        }
        val decision = broker.propose(
            shown, lines, expectRaw.trim().ifBlank { null }, timeoutSec, hint
        )
        return when (decision) {
            is PlanBroker.Decision.Approved -> {
                // §11.21.1 第二段：批准即上锁。之后计划外的出界动作会被
                // `ToolExecutor` 拦下——「不再重新规划」从一句话变成一条约束。
                // 判据跟着计划一起生效，也一起失效（见 ActivePlaybook.doneCriteria）。
                ActivePlaybook.start(steps.map { it.text }, criteria)
                ToolResult.ok(
                    code = "plan_approved",
                    message = "用户已批准计划（${steps.size} 步），按这份计划执行",
                    data = result.brief()
                )
            }

            is PlanBroker.Decision.Rejected -> ToolResult.fail(
                code = "plan_rejected",
                message = if (decision.reason.isBlank()) "用户拒绝了该计划" else "用户拒绝：${decision.reason}",
                hint = "按用户意见修改计划后重新调用 plan_propose；不要忽略拒绝直接执行。"
            )

            is PlanBroker.Decision.Timeout -> ToolResult.fail(
                code = "plan_timeout",
                message = "等待批准超时（${timeoutSec} 秒），计划未获批准",
                hint = "未获批准时**不得执行破坏性步骤**；可先做只读探查，再重新提交计划，" +
                    "或直接告知用户需要确认。"
            )

            is PlanBroker.Decision.Busy -> ToolResult.fail(
                code = "plan_busy",
                message = "已有待批计划，请等待用户处理后再提交",
                hint = "不要重复提交；等用户批准/拒绝当前计划后继续。"
            )
        }
    }
}
