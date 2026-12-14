package com.beichen.polaris.core.agent

import com.beichen.polaris.core.GuardVerdict

/**
 * 「结果不明」的动作：判定口径 + 重放守卫（§11.17.7 第 3 条，对接 §11.18.9 的 Unknown 态）。
 *
 * 动作已经发出去了、却没拿到结论（写操作超时 / 通道断线 / 工具自己报超时），
 * 此刻「成没成」是不知道的。这时最危险的补救不是停手，是「再来一次」：
 * 原样重试是可能做两遍；换个工具或换条通道（`ui_tap` → `ui_click`、容器 → 提权后端）
 * 还是同一件事做两遍，而且看起来像「换了条路」，日志里不留痕。
 *
 * 所以这里只允许一种后续：**先用只读调用核实**。
 *  - 有未核实的未知项时，写调用一律拦（`code = [CODE_BLOCKED]`），不论工具名与参数；
 *  - 只读调用放行——它本身就是核实手段；
 *  - **成功**的只读调用才清掉未知项（只读失败说明没看到东西，不算核实过）。
 *
 * 为什么不按「同动作指纹」只管同参重试：换通道重放恰恰是换了工具名或换了参数，
 * 指纹对不上——那正是要拦的东西。按「未知未清 → 写调用暂停」拦，换哪条路都绕不过去，
 * 而放行只读又不会把路堵死：模型读一眼屏幕/文件，核实完就恢复。
 *
 * 状态生命周期与 [FailureGuard] 相同（**回合作用域**，见 W-8）：随 `failureGuard` 持有，
 * 回合入口 [FailureGuard.resetForTurn] 清空，跨回合/跨会话不继承。
 */
data class UnknownPending(val tool: String, val code: String)

object UnknownReplay {

    /** 未知未核实时拦下写调用的结果码。 */
    const val CODE_BLOCKED = "unknown_needs_verify"

    /**
     * 属于「结果不明」的结果码（**只在写操作上生效**）。
     *
     *  - `tool_timeout_unknown`：执行器写工具超时的专用码（`ToolExecutor.timeoutOutcome`）；
     *  - `timeout`：工具自己超时（如 shell 会话池 / 提权通道到点，命令可能仍在后台跑）；
     *  - `mcp_timeout`：MCP 写工具超时（远端可能已经执行）。
     *
     * 只读工具的 `timeout` 不算——没有副作用，重试没有代价。
     * `http_request` 的连接级失败统一成 `http_error`，分不出「请求没发出」与「发出去没回音」，
     * 把它也算未知会让断网变成「必须核实才能动」；宁可不收（边界如实写在这里）。
     */
    val UNKNOWN_CODES: Set<String> = setOf(
        "tool_timeout_unknown",
        "timeout",
        "mcp_timeout"
    )

    /** 这次结果算不算「结果不明」（写操作 + 失败 + 超时类结果码）。 */
    fun isUnknownResult(code: String, isError: Boolean, readOnly: Boolean): Boolean =
        isError && !readOnly && code in UNKNOWN_CODES

    /** 一次调用能不能算「核实过了」：成功的只读调用才算。 */
    fun isVerified(readOnly: Boolean, isError: Boolean): Boolean = readOnly && !isError

    /** 结果码的人话，给拦截文案用（不把内部码印到给模型看的句子里）。 */
    fun reasonText(code: String): String = when (code) {
        "tool_timeout_unknown", "timeout" -> "超时"
        "mcp_timeout" -> "远端超时"
        else -> "没拿到结果"
    }

    fun blockMessage(p: UnknownPending): String =
        "上一步「${p.tool}」结果不明（${reasonText(p.code)}），可能已经生效。"

    fun blockHint(p: UnknownPending): String =
        "不要重试，也不要换工具或换通道重放同一动作（例如把 ui_tap 换成 ui_click、把 shell 换一条通道）。" +
            "先用只读方式核实当前状态（如 ui_tree 看屏幕、read_file 读文件、查消息/订单是否已提交），" +
            "确认「${p.tool}」那一步到底有没有生效；只读核实成功后写操作会自动恢复。" +
            "如果核实不了，就把情况和用户说清楚。"
}

/**
 * 重放守卫的状态机。全部状态只有一个「待核实的未知项」，方法用 `@Synchronized`
 * 保护——同一批的只读工具可能在协程里并发执行（[FailureGuard] 同样有并发读写的先例）。
 */
class UnknownReplayGuard {

    private var pending: UnknownPending? = null

    /** 当前待核实的未知项；null = 没有。 */
    @Synchronized
    fun pending(): UnknownPending? = pending

    /**
     * 执行前判定：有未核实的未知项时，**写调用**一律拦，只读放行。
     *
     * @return 拦截结果；null = 放行。
     */
    @Synchronized
    fun check(readOnly: Boolean): GuardVerdict.Blocked? {
        val p = pending ?: return null
        if (readOnly) return null
        return GuardVerdict.Blocked(
            code = UnknownReplay.CODE_BLOCKED,
            message = UnknownReplay.blockMessage(p),
            hint = UnknownReplay.blockHint(p)
        )
    }

    /**
     * 一次调用结束后的记账。
     *
     * @return true = 本次成功的只读调用清掉了未知项（核对完成，调用方可记日志）。
     */
    @Synchronized
    fun onExecuted(tool: String, code: String, isError: Boolean, readOnly: Boolean): Boolean {
        if (UnknownReplay.isUnknownResult(code, isError, readOnly)) {
            pending = UnknownPending(tool, code)
            return false
        }
        if (pending != null && UnknownReplay.isVerified(readOnly, isError)) {
            pending = null
            return true
        }
        return false
    }

    /** 清空（回合切换 / 重置）。 */
    @Synchronized
    fun clear() {
        pending = null
    }
}
