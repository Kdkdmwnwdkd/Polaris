package com.beichen.polaris.core.terminal

/**
 * `shell_run` 的命令长度上限（总表 §11.17.7 第 4 条）。
 *
 * DSH-Go 那组资源上限里，北辰原本只有「20 分钟超时」与「输出过长截断」：
 * 命令本身没有字节上限，模型可以把整份文件塞进一条 `printf ... > x` 或 heredoc 里，
 * 一次调用撑爆参数区、也把上下文预算吃光。这里补上 **2048 字节（UTF-8）**。
 *
 * 三条口径：
 *  - **按 UTF-8 字节数，不按字符数**：中文一个字 3 字节，2000 个汉字不是 2000 字节而是 6000；
 *    按 `String.length` 算会把 3 倍长的命令放过去，报错时数字也对不上用户看到的内容。
 *  - **超了直接拒绝，绝不截断后执行**：截断一条命令等于执行另一条命令——`... && rm -rf x`
 *    被截在中间就是完全不同的指令，比拒绝危险得多。
 *  - **超长不用先审批**：执行层必然拒绝的命令，弹一次审批再告诉用户不能跑只是浪费一次点击。
 *
 * 时长仍保留 20 分钟（见 `ShellTool.SHELL_COMMAND_TIMEOUT_MS` 的注释：编译/打包要十几分钟，
 * DSH-Go 的 30/60 秒是给单条短命令设计的）；输出截断沿用 `ToolOutputTruncator`（24000 字符），
 * 截断时退出码照常返回（`ShellTool` 已在回执头里报 `result.exitCode`）。
 */
object ShellCommandLimits {

    /** 单条命令的 UTF-8 字节上限。 */
    const val MAX_COMMAND_BYTES: Int = 2048

    /**
     * 检查结果。
     *
     * @param ok 是否在上限内
     * @param bytes 这条命令的 UTF-8 字节数
     */
    data class Check(val ok: Boolean, val bytes: Int) {
        /** 超出多少字节（未超为 0）。 */
        val excess: Int get() = (bytes - MAX_COMMAND_BYTES).coerceAtLeast(0)
    }

    /** 统计 UTF-8 字节数并判定是否在上限内。空串也在上限内（由调用方报 empty_command）。 */
    fun check(command: String): Check {
        val bytes = command.toByteArray(Charsets.UTF_8).size
        return Check(ok = bytes <= MAX_COMMAND_BYTES, bytes = bytes)
    }

    /** 只问「能不能执行」。 */
    fun fits(command: String): Boolean = check(command).ok

    /** 拒绝时给模型看的 message：说清多少字节、上限多少、超了多少，并明说不截断。 */
    fun failureMessage(check: Check): String =
        "命令过长：${check.bytes} 字节（上限 $MAX_COMMAND_BYTES 字节，超出 ${check.excess} 字节）。" +
            "不会截断后执行。"

    /** 拒绝时给模型的 hint：指向能立刻改用的做法。 */
    const val FAILURE_HINT: String =
        "把长内容用 write_file 写入文件后再执行脚本，或拆成多条较短的命令。不要原样重试。"
}
