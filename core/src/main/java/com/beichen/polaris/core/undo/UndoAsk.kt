package com.beichen.polaris.core.undo

/**
 * §11.21.3 未做项 ④：撤销失败之后，下一次改**同一个文件**要先问（「退化成事前问」）。
 *
 * ## 为什么这条线是断的
 *
 * 2026-12-10 那轮把 `UndoWindow.needsAsk` 接到了编辑器：保存前弹一句「上次撤销没成功，
 * 这次会直接覆盖」。但对话页没人读它——agent 的 `write_file` 走审批链，而审批链只认
 * 工具组与档位，不知道「上一次撤销失败了」这件事。
 *
 * 最坏的一档恰恰是「完全放权」：`FILE_WRITE` 在那一档静默放行，于是用户按了撤销、
 * 看到「没撤回来：写入 notes/a.txt 现在仍是改过之后的样子」，下一句它就把这个文件
 * 又改了一遍——用户以为文件还在旧版，实际是在「改过之后的版本」上又叠了一层。
 * 这不会崩、不会报错，只是用户手里的版本比他以为的少了一代。
 *
 * ## 三条口径
 *
 * 1. **只问同一个文件**。撤销失败只与「覆盖这份内容」有关；写别的文件时弹一句
 *    「上次撤销没成功」只会让用户觉得这功能坏了，而「完全放权」的用户尤其不能接受
 *    莫名其妙多出来的确认。
 * 2. **只问一次**。弹过卡就 `acknowledge`——用户已经知道了。不清标记会把他自己选的
 *    「完全放权」变成「每步都问」，那是另一种骗人。
 * 3. **路径按结构比，不按显示比**。`WriteUndo.shortPath` 会把
 *    `/data/user/0/…/agent_workspace/notes/a.txt` 压成 `…/notes/a.txt`，两个不同深度的
 *    同名文件在那一层看起来一样；拿它做判定会把「问 A 文件」变成「问 B 文件」。
 *
 * 纯 Kotlin、零 Android，可在 JVM 与 harness 里真编真跑。
 */
object UndoAsk {

    /**
     * 这次调用要不要因「上次撤销没成功」而强制问一次。
     *
     * `failedPath` 为 null 表示没有失败记录（或失败发生在别的进程里，见局限）。
     * 不看档位：本判定的用途就是**盖过档位的静默放行**——逐步确认档本来每次都问，
     * 这里返回 true 也只会让卡片多一行说明，不会多弹一次。
     */
    fun shouldAsk(tool: String, targetPath: String?, failedPath: String?): Boolean {
        if (failedPath.isNullOrBlank()) return false
        // 只认写文件的两个工具：撤销失败与「覆盖这个文件」有关，与读屏、跑命令无关。
        if (WriteUndo.action(tool) == null) return false
        return sameFile(targetPath, failedPath)
    }

    /** 审批卡正文前的一行说明：说清「为什么要多问你一句」，不推断文件当前是哪一版。 */
    fun note(path: String): String {
        val shown = WriteUndo.shortPath(path)
        val what = if (shown.isEmpty()) "这个文件" else shown
        // 不写「现在仍是改过之后的版本」：撤销失败之后用户可能又在编辑器里改过，
        // 那句话在那种情况下是假的。只陈述确定的事实——那一次没退回去。
        return "上次撤销没成功：$what 没退回去。这一步会直接改它。"
    }

    /**
     * 两个路径是否指向同一个文件。
     *
     * 归一后直接比；一边绝对一边相对时按**段边界**做后缀匹配（相对路径都相对同一个
     * 工作区根，而绝对路径的尾巴才是工作区内的那一段）。不做大小写归一：
     * Android 文件系统区分大小写，把 `A.txt` 与 `a.txt` 当成一个文件才是错。
     */
    fun sameFile(a: String?, b: String?): Boolean {
        val x = norm(a) ?: return false
        val y = norm(b) ?: return false
        if (x == y) return true
        val ax = x.startsWith("/")
        val ay = y.startsWith("/")
        return when {
            ax && !ay -> x.endsWith("/$y")
            ay && !ax -> y.endsWith("/$x")
            else -> false
        }
    }

    /**
     * 归一：反斜杠、折叠 `//`、去 `./` 前缀、按段折叠 `..`、去尾随斜杠。
     *
     * `..` 只在还有可退的段时折叠；绝对路径不会退到根之上（`/../x` 仍是 `/x`，
     * 与文件系统一致），相对路径无法折叠时保留 `..`（那是调用方传错了，不该被
     * 悄悄改写成另一个路径）。
     */
    internal fun norm(raw: String?): String? {
        var p = raw?.trim().orEmpty().replace('\\', '/')
        while (p.contains("//")) p = p.replace("//", "/")
        while (p.startsWith("./")) p = p.substring(2)
        p = p.trimEnd('/')
        if (p.isEmpty()) return null
        val abs = p.startsWith("/")
        val segs = ArrayDeque<String>()
        for (s in p.split('/')) {
            when (s) {
                "", "." -> {}
                ".." -> if (segs.isNotEmpty() && segs.last() != "..") segs.removeLast()
                        else if (!abs) segs.addLast("..")
                else -> segs.addLast(s)
            }
        }
        val joined = segs.joinToString("/")
        val out = if (abs) "/$joined" else joined
        return if (out.isEmpty() || out == "/") null else out
    }
}
