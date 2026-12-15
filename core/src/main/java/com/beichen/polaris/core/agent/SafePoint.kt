package com.beichen.polaris.core.agent

/**
 * 停止之后，状态能不能直接接手（总表 §11.21.7「可中断性」的后半）。
 *
 * ## 这一层要回答的问题
 *
 * [StopSummary] 说的是「这一轮做过什么」；用户真正要决定的是**下一步怎么办**：
 *  - 直接接着用？
 *  - 还是先去看一眼？
 *  - 刚才的改动能不能撤？
 *
 * 三个问题对应三种状态，混在一起就会说错：
 *
 * | 停下的位置 | 用户该做什么 | 说错的代价 |
 * |---|---|---|
 * | 只读了页面 / 文件写完整（原子写） | 直接用 | 白让用户核对一遍 |
 * | 屏幕上点了两步 | 能用，但那两步撤不回来 | 用户以为能退，回头找不到按钮 |
 * | shell 报错 / 命令跑到一半 | **先看一眼**，可能留了半截 | 用户直接用，基于半截产物继续做事 |
 *
 * 中间那一行是本层最容易被做错的地方：它**既是干净的、又退不回来**。
 * 「干净」说的是状态完整（点完了就是点完了），「退不回来」说的是没有回头路。
 * 把两者合并成一句话，会得到「停得干净，可以放心」——而用户真正需要知道的是后者。
 *
 * ## 为什么不做「自动退回最近 safePoint」
 *
 * 总表原文的设计是：停止时运行层自动退到最近一个 safePoint。真做下来有两条硬约束：
 *
 * 1. **工作区里没有「半截」可退**。写文件从 W-20 起是原子写（临时文件 + rename），
 *    停在任何时刻文件要么是旧版、要么是新版，不存在「退到干净点」这回事；
 *    真正会留半截的是 `shell_run` 的 `>` 重定向，而它**没有备份可退**。
 * 2. **自动撤回会撤掉用户想要的结果**。「停止」是「别再往下做了」，不是「刚才那些不算」。
 *    把已经生效的改动自动撤掉，等于替用户做了一个他没要求的决定——而这正是 §11.21.3
 *    反对的「擅自替用户做主」，只是方向反过来。
 *
 * 所以本层只做判定与指路：告诉用户哪里干净、哪里不干净、能退的从哪儿退（编辑器 → 自动备份，
 * 那条路 [com.beichen.polaris.core.workspace.FileBackupStore] 已经验证过能真撤）。
 * **不新增一个按下去会撤掉用户成果的按钮。**
 *
 * ## 零 Android
 *
 * 全是纯字符串判定，harness 可以在 JVM 里直接测。这类错在真机上的表现是
 * 「界面一切正常，用户默默按错判断继续做事」——不崩溃、不报错、没有日志。
 */
object SafePoint {

    /**
     * 一步动作对状态的影响类别。
     *
     * 判定**顺序即判据**：只读优先于一切。把 `ui_` 前缀放在只读前面，
     * `ui_tree` / `ui_screenshot` 这些只读工具会被说成「撤不回来」——
     * 用户白紧张一次，久了就不再信这句话。
     */
    enum class Kind {
        /** 只读：不改任何状态。 */
        READ,

        /** 工作区文件写：原子写 + 写前备份，完整且可退。 */
        FILE,

        /** 碰屏：动作完整，但撤不回来。 */
        SCREEN,

        /** 其他写：shell / MCP / 记忆等——成功没有回头路，失败可能留半截。 */
        OTHER
    }

    /**
     * 本回合的一步。
     *
     * @param tool 工具名
     * @param readOnly 只读标记；`null` = 拿不到定义。**按写处理**（与 [StopSummary] 同向）
     * @param ok 是否有结论地成功（业务失败为 false）
     * @param halted 被中断 / 终态未到（与 [StopSummary] 的 halted 同一批）
     * @param target 文件写的相对路径（用于告诉用户具体是哪个文件）
     * @param command `shell_run` 的命令原文（用来分清只读命令与带重定向的写）
     */
    data class Act(
        val tool: String,
        val readOnly: Boolean?,
        val ok: Boolean,
        val halted: Boolean = false,
        val target: String = "",
        val command: String = ""
    )

    /**
     * 判定结果。四个桶各自对应一句人话，互不替代。
     *
     * @param half 可能留了半截的动作（只说 [StopSummary] 没覆盖的那类，见 [judge]）
     * @param retreat 写完整、能退的文件（去重保序）
     * @param screen 屏幕上完成、撤不回来的步数
     * @param quiet 其他完成、没有回头路的步数
     * @param written shell 重定向写到的文件（没有备份可退，但至少说得出名字）
     */
    data class Verdict(
        val half: List<String> = emptyList(),
        val retreat: List<String> = emptyList(),
        val screen: Int = 0,
        val quiet: Int = 0,
        val written: List<String> = emptyList()
    ) {
        val empty: Boolean
            get() = half.isEmpty() && retreat.isEmpty() && screen == 0 && quiet == 0 && written.isEmpty()
    }

    /** 工作区里**有备份、能真退**的两个工具。其余写操作不在此列（见 [Kind.OTHER]）。 */
    private val FILE_TOOLS = setOf("write_file", "edit_file")

    private const val SCREEN_PREFIX = "ui_"

    /** 一句里最多列几个名字；再多就失去可读性。 */
    private const val MAX_NAMES = 3

    /** 路径展示上限：超过就只留末两段（深层路径会把整句挤没）。 */
    private const val MAX_PATH = 28

    /**
     * 分类。只读 → 文件写 → 碰屏 → 其他写，前一档命中不再往后看。
     *
     * `shell_run` 在注册表里恒为 `readOnly = false`（命令内容决定风险），
     * 真正只读的命令靠 [command] 交叉判定：审批层放行的只读命令，停止摘要也必须
     * 按只读算——否则 `ls` 成功被说成「没有回头路」、`ls` 报错被说成「停在半截」，
     * 用户白紧张两次之后就不再信这句话。拿不到定义（`readOnly == null`）时不看命令，
     * 维持「未知按写算」。
     */
    fun kindOf(tool: String, readOnly: Boolean?, command: String = ""): Kind = when {
        readOnly == true -> Kind.READ
        tool in FILE_TOOLS -> Kind.FILE
        tool == SHELL_TOOL && readOnly == false &&
            ShellCommandRules.isReadOnlyCommand(command) -> Kind.READ
        tool.startsWith(SCREEN_PREFIX) -> Kind.SCREEN
        else -> Kind.OTHER
    }

    private const val SHELL_TOOL = "shell_run"

    /**
     * 判定本回合停在哪儿。
     *
     * 每条规则都对应一种「说错了也不报错」的坏法：
     *
     * 1. **被中断的写不在这里重复**。`halted` 的动作已经由 [StopSummary] 单独说了
     *    「是否已生效不确定」；再说一遍「停在半截」只是同一件事说两遍，用户会以为
     *    是两个问题。这里只在「有结论的失败」上补——失败也可能留痕（shell 的 `>`）。
     * 2. **文件写失败 = 干净**。原子写失败意味着目标文件没被碰过（临时文件没 rename），
     *    这时候说「可能半截」会让用户去核对一个没发生的问题。
     * 3. **文件写被中断 = 干净但不提**。同上：原子写要么旧版要么新版；「不确定是哪个」
     *    已由停止摘要说过，这里不再加码。
     * 4. **只有 OTHER 失败算半截**。`shell_run` 报错时命令可能已经写了一半文件，
     *    而它没有备份可退——这是唯一「需要用户动手看一眼」的场景。
     * 5. **成功的 OTHER 算「没有回头路」**。`shell_run` 命令跑完了，状态是完整的，
     *    但撤不回来；把它并进「干净」而不提，用户会去编辑器找备份，找不到。
     */
    fun judge(acts: List<Act>): Verdict {
        val half = ArrayList<String>()
        val retreat = ArrayList<String>()
        var screen = 0
        var quiet = 0

        val written = ArrayList<String>()
        for (a in acts) {
            when (kindOf(a.tool, a.readOnly, a.command)) {
                Kind.READ -> Unit

                Kind.FILE -> if (!a.halted && a.ok) {
                    retreat += short(a.target.ifBlank { a.tool })
                }

                Kind.SCREEN -> if (!a.halted && a.ok) screen++

                Kind.OTHER -> {
                    val targets = if (a.tool == SHELL_TOOL) {
                        ShellCommandRules.writeTargets(a.command).map { short(it) }
                    } else {
                        emptyList()
                    }
                    when {
                        a.halted -> Unit
                        a.ok -> if (targets.isNotEmpty()) written += targets else quiet++
                        // 失败也算半截：shell 的重定向可能已经写了前半段。
                        targets.isNotEmpty() ->
                            half += "「${a.tool}」写 ${names(targets)} 可能停在半截"
                        else -> half += "「${a.tool}」报错可能留下半截"
                    }
                }
            }
        }
        return Verdict(half, retreat.distinct(), screen, quiet, written.distinct())
    }

    /** 便捷入口：直接给一句（没有要说的话时返回 null，界面据此不追加）。 */
    fun line(acts: List<Act>): String? = line(judge(acts))

    /**
     * 拼一句人话。返回 null 表示**什么都不该说**——
     * 只读、或一步没跑时，[StopSummary] 已经把话说完了，再加一句只会稀释它。
     */
    fun line(v: Verdict): String? {
        if (v.empty) return null

        if (v.half.isNotEmpty()) {
            val sb = StringBuilder("⚠️ 停在半截：")
            sb.append(v.half.joinToString("、")).append("，建议先确认一下当前状态。")
            // 半截归半截，已经写完整的那几个文件仍是能退的——两件事分开说，
            // 不要因为有一处半截就把「能退」也吞掉。
            if (v.retreat.isNotEmpty()) {
                sb.append("改动的 ").append(names(v.retreat))
                    .append(" 已写完整，要退的话去「编辑器 → 自动备份」。")
            }
            return sb.toString()
        }

        val sb = StringBuilder("停得干净")
        var first = true
        if (v.retreat.isNotEmpty()) {
            sb.append("：改动的 ").append(names(v.retreat))
                .append(" 已写完整，要退的话去「编辑器 → 自动备份」")
            first = false
        }
        if (v.screen > 0) {
            sb.append(if (first) "：" else "；")
            sb.append("屏幕上完成的 ").append(v.screen).append(" 步撤不回来")
            first = false
        }
        if (v.written.isNotEmpty()) {
            sb.append(if (first) "：" else "；")
            sb.append("写到了 ").append(names(v.written)).append("（没有备份，退不回来）")
            first = false
        }
        if (v.quiet > 0) {
            sb.append(if (first) "：" else "；")
            sb.append("另有 ").append(v.quiet).append(" 步没有回头路")
        }
        sb.append("。")
        return sb.toString()
    }

    /** 路径太长只留末两段；短路径原样。 */
    private fun short(path: String): String {
        val p = path.trim()
        if (p.length <= MAX_PATH) return p
        val parts = p.split('/').filter { it.isNotEmpty() }
        return if (parts.size <= 2) p else "…/" + parts.takeLast(2).joinToString("/")
    }

    /** 去重保序、最多 [MAX_NAMES] 个；超出给计数。 */
    private fun names(list: List<String>): String {
        val distinct = list.distinct()
        return if (distinct.size <= MAX_NAMES) {
            distinct.joinToString("、")
        } else {
            distinct.take(MAX_NAMES).joinToString("、") + " 等 ${distinct.size} 个"
        }
    }
}
