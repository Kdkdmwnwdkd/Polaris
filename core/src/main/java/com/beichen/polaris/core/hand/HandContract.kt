package com.beichen.polaris.core.hand

/**
 * 「手」的契约：**动作是数据，选谁执行是纯函数。**
 *
 * ## 为什么要有这一层（总表 §5.2）
 *
 * 修前，每个 UI 工具各写一遍「有服务走服务、没服务试 shizuku」：
 * `runOnService(shizukuCommand = {...})` 的 lambda 参数就是耦合点——工具自己知道
 * 兜底命令长什么样。等官方口子（AppFunction 声明式调用）开了，要在**每个**工具里
 * 再加一个分支，那就是总表说的「重构整个循环」。
 *
 * 现在把「这个动作谁能做」抬成一张表，工具只说 `HandAction`，不说命令。
 *
 * ## 三条规则为什么必须是纯函数
 *
 * 它们全都属于「做错也不崩，只在真机上烂」那一类：
 *
 * | 规则 | 写错的后果 | 真机可发现性 |
 * |---|---|---|
 * | 读树只能无障碍 | 路由到 shell，`input` 命令没有读树能力，返回一句含糊的失败 | 低——模型只会以为"这页读不到" |
 * | 非 ASCII 不能走 shell | `input text 你好` 静默不输入，界面没变 → 判 `_no_effect` → 提示"确认目标 clickable" | **极低**——提示完全指错方向 |
 * | 优先级：无障碍 > shell | 反了就会在无障碍正常时也走 shell，丢掉动作回执与审批上下文 | 中——功能能用，但质量下降 |
 *
 * 所以本文件 import 零 `android.*`，全部可在 JVM 上断言。
 */

/** 手上要做的动作——与「用谁的手」无关。 */
sealed interface HandAction {

    /** 按屏幕坐标点击（坐标来自 `ui_tree` 的 bounds 中心点）。 */
    data class Tap(val x: Int, val y: Int) : HandAction

    /**
     * 按屏幕坐标长按。
     *
     * 单列而不复用 [Swipe]（起止点相同、带时长）：两者在**语义**上不是一件事，
     * 长按是否生效可以靠后续界面变化判断，滑动不行。混成一个会让以后
     * 「长按要抖动、滑动不要抖动」这类差别无处安放。
     */
    data class LongPress(val x: Int, val y: Int, val durationMs: Int = 600) : HandAction

    /** 按屏幕坐标滑动。 */
    data class Swipe(
        val fromX: Int,
        val fromY: Int,
        val toX: Int,
        val toY: Int,
        val durationMs: Int
    ) : HandAction

    /** 向当前焦点输入框写入文本。 */
    data class TypeText(val text: String) : HandAction

    /** 系统级按键：home / back / recent。 */
    data class Key(val key: String) : HandAction

    /**
     * 按文本/资源 id 找节点并点击。
     * **只有能读界面的手才做得到**——shell 的 `input` 没有查找能力。
     */
    data class TapNode(val selector: String) : HandAction

    /** 读取当前界面结构。 */
    data object ReadTree : HandAction
}

/** 手的身份。wire 值进日志与工具返回文案，稳定不变。 */
enum class HandId(val wire: String) {
    /** 无障碍服务：能读树、能按节点点、有动作回执。 */
    ACCESSIBILITY("accessibility"),

    /** shell（Shizuku / 无线调试）：只能发 `input` 命令，读不到界面。 */
    SHELL("shell")

    ;

    override fun toString(): String = wire
}

/**
 * 一只手的自述。
 *
 * [available] = false 时 [unavailableReason] 必须非空——拒绝文案里要直接写这句，
 * 用户看到的是「去哪开什么」，不是「失败了」。
 */
data class HandDeclaration(
    val id: HandId,
    val available: Boolean,
    val unavailableReason: String? = null
) {
    init {
        require(available || !unavailableReason.isNullOrBlank()) {
            "手不可用时必须说明原因：$id"
        }
    }
}

/** 路由结论：要么交给某只手，要么明确拒绝（并说清缺什么）。 */
sealed interface HandDecision {

    /** 交给 [hand] 执行；[why] 进日志，便于解释"为什么这次走了这条路"。 */
    data class Use(val hand: HandId, val why: String) : HandDecision

    /** 没有手能做这个动作。[hint] 必填——教用户/模型下一步该干什么。 */
    data class Refuse(val code: String, val message: String, val hint: String) : HandDecision
}

/**
 * 路由：给定动作与当前各路手的可用性，决定谁来做。
 *
 * 判定顺序即优先级，不可调换：
 * 1. **能力**：这个动作有没有手做得到（读树/按节点点只有无障碍）
 * 2. **参数**：文本是不是 shell 能送的（非 ASCII 走不了 `input text`）
 * 3. **可用性**：无障碍优先，挂了才退 shell
 * 4. **都说清**：全都不可用时，把每只手的原因逐条列出，不合并成"失败了"
 */
object HandRouter {

    fun route(action: HandAction, hands: List<HandDeclaration>): HandDecision {
        val accessibility = hands.firstOrNull { it.id == HandId.ACCESSIBILITY }
        val shell = hands.firstOrNull { it.id == HandId.SHELL }

        // 1. 能力表：只有能读界面的手才做得到
        if (requiresTreeReading(action)) {
            val a = accessibility
            if (a != null && a.available) {
                return HandDecision.Use(HandId.ACCESSIBILITY, "该动作需要读取界面结构，只有无障碍能做")
            }
            return HandDecision.Refuse(
                code = "needs_accessibility",
                message = "当前动作需要读取界面结构，无障碍不可用",
                hint = buildString {
                    append("这类动作（读界面、按文本/ID 点击）无法通过调试通道完成——")
                    append("`input` 命令只能按坐标发手势，读不到界面内容。")
                    append("请到「设置 → 无障碍 → 北辰」重新开启服务后重试。")
                    a?.unavailableReason?.let { append("当前状态：").append(it) }
                }
            )
        }

        // 2. 参数：非 ASCII 文本送不进 `input text`（系统限制，不是我们的 bug）
        if (action is HandAction.TypeText && !isShellTypeable(action.text)) {
            val a = accessibility
            if (a != null && a.available) {
                return HandDecision.Use(
                    HandId.ACCESSIBILITY,
                    "文本含非 ASCII 字符，调试通道送不了，只能走无障碍"
                )
            }
            return HandDecision.Refuse(
                code = "input_needs_accessibility",
                message = "这段文字只能通过无障碍输入，当前无障碍不可用",
                hint = buildString {
                    append("调试通道的 `input text` 只接受 ASCII 可打印字符（空格可以，换行和中文不行），")
                    append("所以中文/emoji 无法走这条路。")
                    append("请到「设置 → 无障碍 → 北辰」重新开启服务后再试。")
                    a?.unavailableReason?.let { append("当前状态：").append(it) }
                }
            )
        }

        // 3. 可用性：无障碍优先——它有动作回执与审批上下文，shell 没有
        if (accessibility != null && accessibility.available) {
            return HandDecision.Use(HandId.ACCESSIBILITY, "无障碍可用，优先走完整链路")
        }
        if (shell != null && shell.available) {
            return HandDecision.Use(HandId.SHELL, "无障碍不可用，退回调试通道")
        }

        // 4. 都不可用：逐条列原因，不合并成一句"失败了"
        return HandDecision.Refuse(
            code = "no_hand_available",
            message = "当前没有可用的操作通道",
            hint = buildString {
                append("两条通道都不可用，请按下面逐条处理：")
                append("① 无障碍：")
                append(accessibility?.unavailableReason ?: "未接入（服务未连接）")
                append("；② 调试通道：")
                append(shell?.unavailableReason ?: "未接入（未安装 Shizuku 且未配对无线调试）")
                append("。")
            }
        )
    }

    /** 该动作是否必须能读界面。 */
    private fun requiresTreeReading(action: HandAction): Boolean =
        action is HandAction.ReadTree || action is HandAction.TapNode

    /**
     * 文本能否通过 `adb shell input text` 送达。
     *
     * 只放行 ASCII 可打印字符（0x20~0x7E）。不放行换行、制表符、中文、emoji——
     * 系统 `input` 对它们的处理是**静默丢弃**，不是报错，这正是最坏的一种失败。
     *
     * 空串不拦：那是上层参数校验的事（这里放行，送出去也不会产生副作用）。
     */
    fun isShellTypeable(text: String): Boolean =
        text.all { it.code in 0x20..0x7E }
}
