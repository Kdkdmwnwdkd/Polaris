package com.beichen.polaris.core.agent

import com.beichen.polaris.core.effects.CommandReview
import com.beichen.polaris.core.effects.Effects
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 审批弹窗里的「将执行」预览。
 *
 * ## 修的是什么
 *
 * 原来只有一句 `args.toString().take(500)`。而审批的**判定**用的是全量参数
 * （[ApprovalScope.of] 解析 `command` / `url` / 路径）。两者不同源时，危险的那一半
 * 很可能正好在被砍掉的尾部：
 *
 * ```
 * {"command":"cd ~/work && ./gradlew assembleRelease && rm -rf build/cache && ..."}
 * ```
 *
 * 前 500 字符恰好停在 `rm -rf` 之前，用户看到的是「构建一下」，点「允许」，
 * 实际执行的是构建 + 删除。这不是文案瑕疵，是审批通道的信息差——
 * **用户同意的是他看到的东西，不是我们实际执行的东西**。
 *
 * ## 为什么还是截断
 *
 * 完全放开会把 `ui_screenshot` 的 base64 参数（几百 KB）塞进 Compose 文本排版，
 * 弹窗会卡住甚至 OOM。所以保留上限，但改成**保头保尾**：
 * 头部给上下文（哪个工具、什么参数），尾部给结局（`&& rm -rf` 藏在这里）。
 *
 * 中间被省略的部分显式写出来（省略了多少字符），用户至少知道「这里还有东西」，
 * 而不是以为看到的就是全部。
 */
object ApprovalPreview {

    /**
     * 预览上限。
     *
     * 2000 字符 ≈ 一整条复杂 shell 命令 + 若干参数，仍远小于一张截图的 base64。
     * 保留下来的尾部占 7 成：命令的结局（重定向、`&&` 串接、目标路径）都在末尾。
     */
    const val DEFAULT_LIMIT = 2_000

    /** 头部占比。3 成够看清「这是什么参数」，7 成留给尾部。 */
    private const val HEAD_RATIO = 0.3

    /** 省略标记的预留长度（实际文案随数字长度浮动，这里只保证总量不失控）。 */
    private const val MARKER_RESERVE = 48

    /**
     * 生成预览。长度不超过 [limit] 时原样返回——**不做任何改写**，
     * 让「短参数」的弹窗与判定输入逐字节一致。
     */
    fun of(args: String, limit: Int = DEFAULT_LIMIT): String {
        if (args.length <= limit) return args
        val headLen = (limit * HEAD_RATIO).toInt().coerceAtLeast(1)
        val tailLen = (limit - headLen - MARKER_RESERVE).coerceAtLeast(1)
        val omitted = args.length - headLen - tailLen
        if (omitted <= 0) return args
        return buildString(headLen + tailLen + MARKER_RESERVE) {
            append(args, 0, headLen)
            append("\n…（中间省略 ").append(omitted).append(" 字符，以下是结尾）…\n")
            append(args, args.length - tailLen, args.length)
        }
    }

    /**
     * 带工具名的预览（2026-11-21）。
     *
     * `ui_batch` 一次性提交多个界面动作，整批只审批一次。如果卡片上只显示
     * `{"steps":[{"action":"tap","x":540,"y":320},…]}` 这一坨，用户看不懂就会直接点
     * 「允许」——那这次审批等于没有。所以对它单独生成人话摘要，其余工具走原路径，
     * **逐字节不变**（批处理之外的行为零改动）。
     */
    fun of(
        toolName: String,
        args: JsonObject,
        limit: Int = DEFAULT_LIMIT,
        pkg: String = "",
        /** §11.21.4 ④：用户自定义语义依赖规则（只补充、不替换内置规则）。 */
        extraRules: List<Effects.Rule> = emptyList()
    ): String {
        val human = if (toolName == BATCH_TOOL) batchSummary(args) else simpleSummary(toolName, args)
        val base = human ?: args.toString()
        // §11.21.4：审批卡是「点之前」最后一处能跟用户说话的地方。
        // 后果写在正文后面，不是弹第二个窗——问两遍会让人直接点允许。
        //
        // 命令走另一条判据：`Playbook.actionOf` 只认 text/title 这些字段，
        // `shell_run` 的参数叫 `command`，走自然语言那条恒为空——`rm -rf` 会
        // 一句不提地躺在 JSON 里。命令有自己的语法，就得用自己的规则表。
        //
        // §11.21.4 ③：命令的「读哪儿」与「丢什么」合成一次查询（CommandReview）。
        // 原来只拼后果：读相册而弹窗的命令正文不说为什么问，混合命令（读相册 + 删目录）
        // 只说删目录，用户以为批准的是删除。
        val note = if (toolName in COMMAND_TOOLS) {
            CommandReview.noteOf(commandOf(args))
        } else {
            // §11.21.4 ②：带上当前前台包名——同 id 的 App 专属规则会顶掉通用那条。
            // 空串 / 脏值自动回退通用表（例如审批时已经离开目标 App）。
            // §11.21.4 ④：再补上用户自己写的语义依赖规则（只追加，不顶掉内置）。
            Effects.note(Effects.of(actionText(toolName, args), pkg = pkg, extra = extraRules))
        }
        return of(if (note == null) base else "$base\n$note", limit)
    }

    /** 参数里带 `command` 的工具：`shell_run` 与后台版 `shell_background`。 */
    private val COMMAND_TOOLS = setOf("shell_run", "shell_background")

    private fun commandOf(args: JsonObject): String =
        (args["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** 这次审批会作用到哪些对象：单步取参数里的文案，批处理把每步的文案拼起来。 */
    private fun actionText(toolName: String, args: JsonObject): String {
        if (toolName != BATCH_TOOL) return Playbook.actionOf(args)
        val steps = args["steps"] as? JsonArray ?: return ""
        // 只取 click 的文案。input 里的字是**搜索词**：在搜索框里打「退款」不会退款，
        // 拼进来会让每一次「搜索退款政策」都弹一句「运费险用掉」——假提示比没提示贵。
        return steps.joinToString(" ") { el ->
            val step = el as? JsonObject ?: return@joinToString ""
            val action = (step["action"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (action == "click") Playbook.actionOf(step) else ""
        }
    }

    private const val BATCH_TOOL = "ui_batch"

    /**
     * 命令摘要的截断长度。取 160：常见的一行 `cd x && ./gradlew …` 大概 60–120 字，
     * 160 能让多数命令完整露出来；再长的（一整段 python -c）截断后仍有头部语义，
     * 结尾由「共 N 字」交代清楚，不假装这就是全部。
     */
    private const val COMMAND_PREVIEW_CHARS = 160

    /**
     * 单步工具的人话摘要（2026-12-02）。
     *
     * 起因是真机截图：第 2 档下 `ui_tree` 弹出的卡片正文只有一个 `{}`——
     * 参数本来就是空的。用户看到的是一张「确认执行危险操作 / ui_tree / {}」，
     * 除了工具名什么都不含。这种卡片只能盲点允许，于是每次看屏幕都白问一次。
     *
     * 只覆盖**参数本身不含信息**的几种情形，其余工具原样走 JSON：
     * 编不出准确摘要的时候宁可难看，也不要在用户按下允许前给他一句猜的。
     */
    private fun simpleSummary(toolName: String, args: JsonObject): String? = when (toolName) {
        // 只读，且不改动屏幕。把「只读」写出来，用户才知道这一步按下去不会动他的东西。
        "ui_tree" -> if (args.isEmpty()) "读取当前屏幕上的文字与控件（只读，不改动屏幕）" else null
        "ui_screenshot" -> if (args.isEmpty()) "截取当前屏幕画面（会看到屏幕上的全部内容）" else null
        "ui_tap", "ui_click" -> {
            val x = (args["x"] as? JsonPrimitive)?.contentOrNull
            val y = (args["y"] as? JsonPrimitive)?.contentOrNull
            val text = Playbook.actionOf(args)
            // 带文案时把文案写进来：正文若只有一对坐标，用户看不出自己批的是哪个按钮，
            // 而后面的后果预演（§11.21.4）就会变成「点 (540,1200)，还会顺带用掉运费险」
            // ——说了后果，没说是什么事。
            when {
                text.isNotEmpty() && x != null && y != null -> "点击「${text.take(30)}」($x, $y)"
                text.isNotEmpty() -> "点击「${text.take(30)}」"
                x != null && y != null -> "点击屏幕上的 ($x, $y)"
                else -> null
            }
        }
        // §11.19.1 Action IR：语义动作的审批正文——「选中【订单 20261127001】」。
        // 与 ui_click 同口径：编不出准确摘要（target 为空）时回退原始 JSON。
        "ui_act" -> {
            val target = Playbook.actionOf(args).take(30)
            if (target.isEmpty()) null else when ((args["act"] as? JsonPrimitive)?.contentOrNull?.trim()) {
                "select" -> "选中【$target】"
                "fill" -> "在【$target】填入文本（${
                    ((args["value"] as? JsonPrimitive)?.contentOrNull ?: "").length
                } 字）"
                "commit" -> "提交【$target】"
                else -> "界面动作【$target】"
            }
        }
        // 命令正文原来走 JSON：`{"command":"rm -rf /sdcard/DCIM"}`。看清它要读一串引号和
        // 转义，而这一行恰恰是用户决定按不按「允许」的依据。换成原样引用，保留命令本身
        // （不改写、不概括——改了就不等于要执行的东西了），只在过长时截尾。
        "shell_run", "shell_background" -> {
            val cmd = commandOf(args).trim()
            when {
                cmd.isEmpty() -> null
                cmd.length <= COMMAND_PREVIEW_CHARS -> "运行命令：$cmd"
                else -> "运行命令：" + cmd.take(COMMAND_PREVIEW_CHARS) + "…（共 ${cmd.length} 字）"
            }
        }
        else -> null
    }

    /**
     * 把 `{"steps":[{"action":"tap","x":540,"y":320},…]}` 翻成
     * 「3 个界面动作：\n1. 点 (540, 320)\n2. 输入「天气」\n3. 按 enter」。
     *
     * 结构不符（没有 steps、或空数组）时返回 null，让调用方回退到原始 JSON——
     * 宁可难看，也不要在看不懂参数的情况下编一句摘要。
     */
    internal fun batchSummary(args: JsonObject): String? {
        val steps = args["steps"] as? JsonArray ?: return null
        if (steps.isEmpty()) return null
        val lines = steps.mapIndexedNotNull { i, el ->
            val step = el as? JsonObject ?: return@mapIndexedNotNull null
            val action = (step["action"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            "${i + 1}. ${describeStep(action, step)}".trim()
        }
        if (lines.isEmpty()) return null
        return "${steps.size} 个界面动作（按顺序执行，失败即停）：\n" + lines.joinToString("\n")
    }

    private fun describeStep(action: String, step: JsonObject): String {
        fun s(k: String) = (step[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        fun n(k: String) = (step[k] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        return when (action) {
            "tap" -> "点 (${n("x") ?: "?"}, ${n("y") ?: "?"})"
            "long_press" -> "长按 (${n("x") ?: "?"}, ${n("y") ?: "?"})"
            "click" -> if (s("text").isNotBlank()) "点「${s("text").take(30)}」"
            else "点 #${s("resource_id").take(30)}"
            "input" -> "输入「${s("text").take(60)}」"
            "key" -> "按 ${s("key")} 键"
            "swipe" -> "从 (${n("start_x") ?: "?"}, ${n("start_y") ?: "?"}) " +
                "滑到 (${n("end_x") ?: "?"}, ${n("end_y") ?: "?"})"
            "tree" -> "读取界面结构"
            "wait" -> "等 ${n("ms") ?: 0}ms"
            else -> action.ifBlank { "未知动作" }
        }
    }
}
