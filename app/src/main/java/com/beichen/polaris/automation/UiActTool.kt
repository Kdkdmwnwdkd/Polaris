package com.beichen.polaris.automation

import com.beichen.polaris.compensate.CompensationStore
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.ir.IrAction
import com.beichen.polaris.core.ir.IrOutcome
import com.beichen.polaris.core.ir.IrResolver
import com.beichen.polaris.core.ir.IrScreen
import com.beichen.polaris.core.ir.IrVerdict
import com.beichen.polaris.core.ir.IrVerify
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.pit.PitStamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * ui_act（总表 §11.19.1 Action IR）：**按语义执行一步界面动作，不写坐标。**
 *
 * ## 为什么要有它
 *
 * `ui_tap(540, 1200)` / `ui_click(text=…)` 里只有「点到什么」，没有「对什么做什么」。
 * 换成 `select(订单 20261127001)` / `fill(收件人, 张三)` / `commit(确认退款)` 之后：
 * 回放是一句人话（而不是一对坐标）；技能存语义（App 改版后文案还在就能用）；
 * 并且**动作自带一次读回验证**（[IrVerify]）——「页面变了」与「真的成了」分得开。
 *
 * ## 这一层只做三件事
 *
 * 1. 读当前屏 → [IrScreen.parse]；
 * 2. 解析语义动作指向哪个节点 → [IrResolver.resolve]（文案 / id / 可编辑，三层）；
 * 3. 执行后读回一屏 → [IrVerify.verdict]，把 VERIFIED / CHANGED / UNCHANGED / UNKNOWN
 *    写进结果——**不把「页面变了」说成「点对了」**。
 *
 * 不改任何审批与执行判定：审批组与 [com.beichen.polaris.automation.UiClickTool] 同在
 * `UI_ACTION`，高危词判定与 `ui_click` 同一张表（`UiDangerWords`）。
 */
class UiActTool : AgentTool {

    override val name = "ui_act"

    /** 危险操作：真实点按/输入，改变设备状态。与 ui_click 同组审批。 */
    override val needsApproval = true

    override val readOnly = false

    override val description =
        "按语义做一步界面动作（不写坐标）：select 选中对象、fill 在输入框填值（target 文案 + value）、" +
            "commit 提交动作（target 是可见文案）。执行后读回界面验证；定位不到返回候选。"

    override val systemPrompt = "界面操作优先用 ui_act（select/fill/commit），拿不到文案才用 ui_tap 坐标。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("act", "string", "select / fill / commit", enum = listOf("select", "fill", "commit")),
        JsonSchema.prop("target", "string", "可见文案（对象 / 输入框 / 动作）"),
        JsonSchema.prop("value", "string", "fill 要填的文本"),
        required = listOf("act", "target")
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        // 读屏 = 读隐私：与 ui_tree 同一个隐身边界（§7 第 7 条），必须在任何读树之前。
        SensitiveScreenGuard.blockIfSensitive(name)?.let { return it }
        val act = args["act"]?.primOrNull()?.contentOrNull?.trim().orEmpty()
        val target = args["target"]?.primOrNull()?.contentOrNull?.trim().orEmpty()
        val value = args["value"]?.primOrNull()?.contentOrNull

        if (target.isEmpty()) {
            return ToolResult.fail(
                code = "missing_param",
                message = "缺少 target",
                hint = "ui_act 必须提供 target：select/commit 给屏幕上的可见文案，fill 给输入框的文案或 id。"
            )
        }
        val action: IrAction = when (act) {
            "select" -> IrAction.Select(target)
            "commit" -> IrAction.Commit(target)
            "fill" -> {
                if (value == null) {
                    return ToolResult.fail(
                        code = "missing_param",
                        message = "fill 需要 value",
                        hint = "act=fill 时同时提供 target（输入框文案）和 value（要填的文本）；清空输入框时 value 传空串。"
                    )
                }
                IrAction.Fill(target, value)
            }
            "" -> return ToolResult.fail(
                code = "missing_param",
                message = "缺少 act",
                hint = "act 只能取 select / fill / commit。"
            )
            else -> return ToolResult.fail(
                code = "unknown_act",
                message = "未知的语义动作：$act",
                hint = "act 只能取 select / fill / commit。"
            )
        }

        val svc = AutomationBridge.service
        if (!AutomationBridge.isReady() || svc == null) return viaDebugChannel(action)

        return try {
            val beforeSnap = withContext(Dispatchers.Main) { svc.getFreshUiTreeSnapshot() }
            if (com.beichen.polaris.core.agent.SelfWindow.isSelf(beforeSnap.rootPackage, svc.packageName)) {
                return ToolResult.fail(
                    code = com.beichen.polaris.core.agent.SelfWindow.CODE,
                    message = com.beichen.polaris.core.agent.SelfWindow.message(),
                    hint = "先切到目标应用再调用 ui_act。"
                )
            }
            val before = IrScreen.parse(beforeSnap.json)
                ?: return ToolResult.fail(
                    code = "screen_unreadable",
                    message = "当前界面读不到可解析的节点",
                    hint = "先 ui_tree 看看当前屏幕；仍为空则改用 ui_click / ui_tap。"
                )

            val hit = when (val outcome = IrResolver.resolve(before, action)) {
                is IrOutcome.Miss -> {
                    val extra = if (outcome.candidates.isEmpty()) "" else "屏幕上最接近的候选：${outcome.candidates.joinToString("、")}；"
                    return ToolResult.fail(
                        code = "act_not_found",
                        message = "没找到「$target」",
                        hint = extra + "先 ui_tree 确认文案后重试；仍找不到就改用 ui_click / ui_tap。"
                    )
                }
                is IrOutcome.Hit -> outcome
            }

            val ok: Boolean = withContext(Dispatchers.Main) {
                executeOnService(svc, action, hit.node.center)
            }
            if (!ok) {
                return ToolResult.fail(
                    code = "act_failed",
                    message = "「$target」定位到了（${hit.via}），但动作没有执行成功",
                    hint = "先 ui_tree 确认界面是否有变化——可能被弹窗遮挡或该元素不可点；" +
                        "改用 ui_click / ui_tap 按坐标重试一次。"
                )
            }

            // 等界面落定：变了就立刻读回，没变最多等 600ms（与动作回执同一经验值）。
            var afterSnap = withContext(Dispatchers.Main) { svc.getUiTreeSnapshot() }
            var waited = 0L
            while (afterSnap.json == beforeSnap.json && waited < SCREEN_SETTLE_MS) {
                delay(SCREEN_SETTLE_POLL_MS)
                waited += SCREEN_SETTLE_POLL_MS
                afterSnap = withContext(Dispatchers.Main) { svc.getUiTreeSnapshot() }
            }
            val after = IrScreen.parse(afterSnap.json)
            val verdict = IrVerify.verdict(action, before, after)

            // 与 ui_tree / ui_click 同一条账：这一屏要留给审批层与坑图。
            UiScreenText.remember(afterSnap.json)
            PageStamp.remember(afterSnap.rootPackage.orEmpty(), PitStamp.of(afterSnap.json))
            if (action !is IrAction.Fill) {
                // §11.20.5：出边界动作的补偿清单——点成功了才记（失败那次什么都没发生）。
                CompensationStore.note(svc.filesDir, action.target)
            }
            AgentLogger.i(
                "UiAct",
                "act=${action.describe()} via=${hit.via} verdict=${verdict.wire} waited=${waited}ms"
            )
            ToolResult.ok(
                code = codeOf(verdict),
                message = "已${action.describe()}（${verdict.phrase()}）" + tailOf(verdict)
            )
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            ToolResult.fail(
                code = "exception",
                message = "执行异常：${e.message}",
                hint = "确认自动化服务在线后重试；持续失败请告知用户手动操作。"
            )
        }
    }

    /** 无障碍在线时真正做动作：select/commit 点文案节点；fill 先聚焦输入框再写入。 */
    private suspend fun executeOnService(
        svc: AgentAccessibilityService,
        action: IrAction,
        center: Pair<Int, Int>?
    ): Boolean = when (action) {
        is IrAction.Fill -> {
            val focused = svc.clickByText(action.target) || (center != null && svc.tap(center.first, center.second))
            if (!focused) {
                false
            } else {
                delay(120) // 等焦点落到输入框上（比连续两次无障碍动作的间隔略长）
                svc.inputText(action.value)
            }
        }
        is IrAction.Select, is IrAction.Commit -> svc.clickByText(action.target)
    }

    /**
     * 无障碍不可用时的调试通道（Shizuku / 无线调试）：只能做点击类动作，读不到验证。
     *
     * fill 不走这里：调试通道的 `input text` 只接受 ASCII 可打印字符，中文/emoji/换行
     * 会被静默丢弃（与 `ui_input` 同一条边界），硬走只会「界面没变化」而指错方向。
     */
    private suspend fun viaDebugChannel(action: IrAction): ToolResult {
        if (action is IrAction.Fill) {
            return ToolResult.fail(
                code = "input_needs_accessibility",
                message = "fill 需要无障碍服务：调试通道的 input text 只能送 ASCII 可打印字符（中文、emoji、换行都不行）。",
                hint = "到「设置 → 无障碍 → 北辰」重新开启服务后重试；或先 ui_click 点输入框再 ui_input。"
            )
        }
        val tree = ShellUiBackend.dumpTree()
            ?: return ToolResult.fail(
                code = "service_not_ready",
                message = "自动化未启用：需要无障碍服务，或一条可用的调试通道（Shizuku / 无线调试）。",
                hint = "任选其一后重试：①「设置 → 自动化」开总开关并授予无障碍权限；" +
                    "② 到「权限中心 → 调试通道」完成 Shizuku 授权；" +
                    "③ 到「设置 → 调试通道」用配对码连一次无线调试。"
            )
        val screen = IrScreen.parse(tree.json())
            ?: return ToolResult.fail(
                code = "screen_unreadable",
                message = "调试通道读到的界面无法解析",
                hint = "改用 ui_tap 按 ui_tree 的 bounds 点击。"
            )
        return when (val outcome = IrResolver.resolve(screen, action)) {
            is IrOutcome.Miss -> {
                val extra = if (outcome.candidates.isEmpty()) "" else "屏幕上最接近的候选：${outcome.candidates.joinToString("、")}；"
                ToolResult.fail(
                    code = "act_not_found",
                    message = "没找到「${action.target}」",
                    hint = extra + "先 ui_tree 确认文案后重试。"
                )
            }
            is IrOutcome.Hit -> {
                val res = ShellUiBackend.clickByText(action.target)
                if (!res.clicked) {
                    ToolResult.fail(
                        code = "act_failed",
                        message = "「${action.target}」定位到了，但调试通道点击失败",
                        hint = res.reason ?: "改用 ui_tap 按 ui_tree 的 bounds 坐标点击。"
                    )
                } else {
                    ToolResult.ok(
                        code = "act_ok_via_debug",
                        message = "已${action.describe()}（${res.channelLabel ?: "调试通道"}；调试通道读不回界面，无验证结论）"
                    )
                }
            }
        }
    }

    private fun codeOf(verdict: IrVerdict): String = when (verdict) {
        IrVerdict.VERIFIED -> "act_ok_verified"
        IrVerdict.CHANGED -> "act_ok_changed"
        IrVerdict.UNCHANGED -> "act_ok_unchanged"
        IrVerdict.UNKNOWN -> "act_ok_unknown"
    }

    /** 给模型的下一步：把「不知道」的部分说清楚，别让模型拿 CHANGED 当 VERIFIED 用。 */
    private fun tailOf(verdict: IrVerdict): String = when (verdict) {
        IrVerdict.UNCHANGED -> "——界面没有变化：先 ui_tree 确认，不要重复点同一处。"
        IrVerdict.CHANGED -> "——界面变了，但还没有直接证据说明这一步成了，先 ui_tree 确认结果。"
        IrVerdict.UNKNOWN -> "——执行后读不到界面，无法确认结果。"
        IrVerdict.VERIFIED -> ""
    }

    private companion object {
        const val SCREEN_SETTLE_MS = 600L
        const val SCREEN_SETTLE_POLL_MS = 80L
    }
}
