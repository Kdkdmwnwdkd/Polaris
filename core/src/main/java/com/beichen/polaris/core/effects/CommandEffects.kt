package com.beichen.polaris.core.effects

import com.beichen.polaris.core.agent.ShellCommandRules
import com.beichen.polaris.core.effects.Effects.Effect
import com.beichen.polaris.core.effects.Effects.Hit
import com.beichen.polaris.core.effects.Effects.Kind

/**
 * 命令的后果预演（总表 §11.21.4 未做项 ③）。
 *
 * ## 为什么不能复用 [Effects]
 *
 * [Effects] 查的是**界面上印的字**（按钮文案、链接标题），取词走 `Playbook.actionOf`，
 * 而它只认 `text/title/label/...` 这些字段。`shell_run` 的参数叫 `command`——不在里面。
 * 于是 `rm -rf /sdcard/DCIM` 这条命令，审批卡上只有一坨 JSON，后果预演恒为空。
 * 这不是「查得不准」，是**根本没查**。
 *
 * 命令也不能丢给 [Effects] 的自然语言规则：那边认「卸载」，而 `pm uninstall` 里
 * 既没有「卸载」两个字也没空格，规则词一条都对不上。命令有自己的语法，就得用自己的判据。
 *
 * ## 与 [ShellCommandRules] 的分工
 *
 * | 谁 | 回答什么 | 用在哪 |
 * |---|---|---|
 * | [ShellCommandRules.needsApproval] | 要不要弹窗 | 审批闸门 |
 * | [ShellCommandRules.isDestructive] | 能不能被「不再询问」记住 | 授权记忆 |
 * | `CommandEffects` | **用户会失去什么** | 审批卡正文、执行日志 |
 *
 * 三者互不替代：`echo x > out.txt` 要弹窗、但不可逆性谈不上（不标红吓人），
 * 而它确实会让 `out.txt` 原来的内容没了——那句话只有这里会说。
 *
 * ## 三条口径，都是为了不把功能做成狼来了
 *
 * | 口径 | 不做会怎样 |
 * |---|---|
 * | 引号内的字面量不算命令 | `git commit -m "fix rm -rf bug"` 每次提交都弹「会删目录」 |
 * | `/dev/null` 不算被覆盖 | `npm install > /dev/null 2>&1` 是最常见写法，报了就是天天报 |
 * | `2>&1` 不是写文件 | 它是 fd 复制；当成重定向会凭空多一句「1 号文件被覆盖」 |
 *
 * 例外一条：`sh -c "rm -rf /"` 的引号内容**就是**命令，抹掉等于放行最该拦的那种。
 * 所以先摘出解释器内联串递归判定，再做引号抹除——顺序不能反。
 *
 * 纯函数、零 Android。
 */
object CommandEffects {

    /**
     * 全部规则 id。**新增规则必须同时在这里登记，并在 `CommandEffectsTest` 的
     * `FIXTURES` 里写一条真实命令**——没有例句的规则就是死规则，而它不报错。
     */
    val RULE_IDS: List<String> = listOf(
        "sh_rm_recursive",
        "sh_rm",
        "sh_rm_glob",
        "sh_shred",
        "sh_dd",
        "sh_mkfs",
        "sh_overwrite",
        "sh_permission",
        "sh_truncate",
        "sh_git_reset",
        "sh_git_clean",
        "sh_git_force_push",
        "sh_pm_wipe",
        "sh_restart",
        "sh_kill",
        "sh_pipe_exec",
        "sh_dynamic",
    )

    /** 重定向到这个目标等于丢弃：写它不损失任何东西。 */
    private val DISCARD_TARGETS = setOf("/dev/null", "/dev/stdout", "/dev/stderr", "/dev/tty")

    /** 可以把 `-c` 后面的字符串当命令再跑一遍的解释器 / 包装器。 */
    private val INLINE_HEADS = setOf("sh", "bash", "zsh", "dash", "ksh", "mksh", "eval", "su", "doas")

    /** 管道尾部的「执行器」：`curl … | sh` 的 `sh`。 */
    private val PIPE_EXECUTORS = setOf("sh", "bash", "zsh", "dash", "python", "python3", "node")

    /** 下载器：和 [PIPE_EXECUTORS] 出现在同一条管道里才算「下载即执行」。 */
    private val DOWNLOADERS = setOf("curl", "wget")

    /**
     * 这条命令执行后用户会失去什么。
     *
     * @param command 命令原文（`shell_run` 的 `command` 参数，不做预转义）。
     * @param readOnly 只读调用没有外部效果——与 [Effects.of] 同一口径。
     * @return 命中项，按规则的发现顺序；没命中返回空表。
     */
    fun of(command: String, readOnly: Boolean = false): List<Hit> = of(command, readOnly, depth = 0)

    private fun of(command: String, readOnly: Boolean, depth: Int): List<Hit> {
        if (readOnly) return emptyList()
        val raw = command.trim()
        if (raw.isEmpty()) return emptyList()

        val out = LinkedHashMap<String, Hit>()
        // 用 lambda 而不是局部函数：`::add` 这种「对局部函数的引用」Kotlin 不支持。
        val add: (String, String, Kind) -> Unit = { rule, what, kind ->
            out.putIfAbsent(what, Hit(rule, Effect(what, kind)))
        }

        // 顺序不能反：先把 `sh -c "…"` 里的内联命令摘出去递归，再抹引号。
        // 反了就会把「sh -c "rm -rf /"」判成一条什么都没有的 `sh -c`。
        if (depth < MAX_DEPTH) {
            for (seg in ShellCommandRules.segments(raw)) {
                val inner = inlineCommand(seg) ?: continue
                if (inner.isBlank()) continue
                of(inner, readOnly = false, depth = depth + 1).forEach { out.putIfAbsent(it.effect.what, it) }
            }
        }

        val skel = skeleton(raw)
        val segs = ShellCommandRules.segments(skel)

        // 原文里有变量 / 命令替换：作用对象要到执行时才定，这句话本身就得说。
        if (DYNAMIC.containsMatchIn(raw)) {
            add("sh_dynamic", "作用对象由变量决定，执行时才确定", Kind.BREAKS)
        }

        for (seg in segs) segmentEffects(seg, add)
        redirectEffects(skel, add)
        if (pipeExecutesDownload(segs)) {
            add("sh_pipe_exec", "执行的是从网上下载的脚本，内容在下载前无法确定", Kind.BREAKS)
        }

        return out.values.toList()
    }

    /** 给用户看的一行；没有后果时返回 `null`。 */
    fun note(hits: List<Hit>): String? {
        if (hits.isEmpty()) return null
        val parts = hits.sortedBy { it.effect.kind.ordinal }.map { it.effect.what }
        return "执行后会：" + parts.joinToString("、")
    }

    /* ------------------------------------------------------------------ */
    /* 单段判定                                                            */
    /* ------------------------------------------------------------------ */

    private fun segmentEffects(segment: String, add: (String, String, Kind) -> Unit) {
        val words = segment.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .dropWhile { it.contains('=') && !it.startsWith("-") }   // 跳过 `FOO=1 cmd`
        val head = words.firstOrNull()?.substringAfterLast('/') ?: return
        val args = words.drop(1)
        val flags = args.filter { it.startsWith("-") }
        val shortFlags = flags.filter { !it.startsWith("--") }
        val targets = args.filter { !it.startsWith("-") }

        when {
            // rm：递归与单文件的后果差一个量级，必须分开说。
            head == "rm" -> {
                val recursive = shortFlags.any { 'r' in it || 'R' in it } || "--recursive" in flags
                if (recursive) {
                    add("sh_rm_recursive", "删掉的整棵目录不可恢复", Kind.LOSES)
                    add("sh_rm_recursive", "目录里的其他文件一起没了", Kind.LOSES)
                } else {
                    add("sh_rm", "删掉的文件不可恢复", Kind.LOSES)
                }
                if (targets.any { '*' in it || '?' in it }) {
                    add("sh_rm_glob", "通配符会一次删掉多个文件", Kind.LOSES)
                }
            }

            head == "shred" -> add("sh_shred", "内容被覆写，恢复软件也找不回", Kind.LOSES)

            head == "dd" -> {
                add("sh_dd", "目标被整段覆盖，原内容不可恢复", Kind.LOSES)
                if (args.any { it.startsWith("of=/dev/") }) {
                    add("sh_dd", "整个分区被覆写，系统可能起不来", Kind.BREAKS)
                }
            }

            head.startsWith("mkfs") || head in setOf("mke2fs", "wipefs", "fdisk", "parted", "sgdisk") ->
                add("sh_mkfs", "整个分区被清空", Kind.LOSES)

            // mv / cp：目标位置已有同名文件就会被顶掉。`-n` / `--no-clobber` 是明确不覆盖。
            head == "mv" || head == "cp" -> {
                val noClobber = "-n" in flags || "--no-clobber" in flags
                if (!noClobber) add("sh_overwrite", "目标位置同名文件被覆盖", Kind.BREAKS)
            }

            head == "chmod" || head == "chown" || head == "chgrp" -> {
                val recursive = shortFlags.any { 'R' in it } || "--recursive" in flags
                if (recursive) add("sh_permission", "整棵目录的权限一起改，别的程序可能进不去", Kind.BREAKS)
            }

            head == "truncate" -> add("sh_truncate", "文件内容被清空", Kind.LOSES)

            head == "git" -> gitEffects(args, add)

            head == "pm" || head == "adb" -> {
                // pm uninstall / pm clear / adb shell pm clear 都归这一档。
                if ("uninstall" in words) add("sh_pm_wipe", "应用及其本地数据被移除，恢复不回来", Kind.LOSES)
                if ("clear" in words || "wipe" in words) add("sh_pm_wipe", "应用数据被清空，恢复不回来", Kind.LOSES)
            }

            head in setOf("reboot", "shutdown", "halt", "poweroff") -> {
                add("sh_restart", "没保存的内容会丢", Kind.LOSES)
                add("sh_restart", "正在跑的会话会中断", Kind.BREAKS)
            }

            head in setOf("kill", "pkill", "killall") ->
                add("sh_kill", "被结束的进程里没保存的状态丢了", Kind.LOSES)
        }
    }

    private fun gitEffects(args: List<String>, add: (String, String, Kind) -> Unit) {
        val joined = args.joinToString(" ")
        if ("reset" in args && "--hard" in args) {
            add("sh_git_reset", "没提交的改动全没了", Kind.LOSES)
        }
        if ("clean" in args && args.any { it.startsWith("-") && 'f' in it }) {
            add("sh_git_clean", "没被 git 跟踪的文件被删掉", Kind.LOSES)
        }
        if ("push" in args && ("--force" in args || args.any { it == "-f" } || joined.contains("--force-with-lease"))) {
            add("sh_git_force_push", "远端分支历史被覆盖，别人下次拉取会冲突", Kind.BREAKS)
        }
    }

    /* ------------------------------------------------------------------ */
    /* 重定向                                                              */
    /* ------------------------------------------------------------------ */

    /**
     * `>` / `>>` 的后果。
     *
     * 三个必须排除的写法（否则天天误报）：`2>&1`（fd 复制）、`>&2`（同上）、
     * `> /dev/null`（丢弃，不损失任何东西）。
     */
    private fun redirectEffects(skel: String, add: (String, String, Kind) -> Unit) {
        for (m in REDIRECT.findAll(skel)) {
            val op = m.groupValues[1]
            val target = m.groupValues[2]
            if (target in DISCARD_TARGETS || target.startsWith("/dev/fd/")) continue
            if (op == ">>") {
                add("sh_overwrite", "追加进去的内容撤不回", Kind.LOSES)
            } else {
                add("sh_overwrite", "目标文件原来的内容被覆盖", Kind.LOSES)
            }
        }
    }

    /**
     * 去掉「不能当命令读」的部分：引号里的字面量、`#` 注释。
     *
     * 抹成空格而不是删除，是为了让**位置不变**——后面按空白分词、按位置取重定向目标，
     * 都不需要重新算偏移。
     */
    private fun skeleton(raw: String): String {
        val out = StringBuilder(raw.length)
        var quote = ' '
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                quote != ' ' -> {
                    if (c == '\\' && i + 1 < raw.length) {
                        out.append("  ")
                        i += 2
                        continue
                    }
                    if (c == quote) quote = ' '
                    out.append(' ')
                }
                c == '\\' && i + 1 < raw.length -> {
                    out.append(c).append(' ')
                    i += 2
                    continue
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    out.append(' ')
                }
                // `#` 只有落在行首或空白后才开注释；`a#b` 里的 # 是普通字符。
                c == '#' && (i == 0 || raw[i - 1].isWhitespace()) -> {
                    var j = i
                    while (j < raw.length && raw[j] != '\n') j++
                    repeat(j - i) { out.append(' ') }
                    i = j
                    continue
                }
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /* ------------------------------------------------------------------ */
    /* 内联命令与管道                                                       */
    /* ------------------------------------------------------------------ */

    /**
     * `sh -c "…"` / `su root -c "…"` / `eval "…"` 里那段真正的命令。
     *
     * 找不到返回 null。刻意不做层层解包（`sh -c "sh -c '…'"`）：递归一层已经覆盖
     * 日常写法，再深就是拿正则拼 shell 解析器了。
     */
    private fun inlineCommand(segment: String): String? {
        val words = segment.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val head = words.firstOrNull()?.trim('"', '\'')?.substringAfterLast('/') ?: return null
        if (head !in INLINE_HEADS) return null
        if (head == "eval") return words.drop(1).joinToString(" ").trim('"', '\'').trim()
        val ci = words.indexOfFirst { it.startsWith("-") && !it.startsWith("--") && 'c' in it.drop(1) }
        if (ci < 0) return null
        return words.drop(ci + 1).joinToString(" ").trim('"', '\'').trim().ifEmpty { null }
    }

    /** `curl x | sh` / `wget x | bash`：执行的东西在下载前无法确定。 */
    private fun pipeExecutesDownload(segs: List<String>): Boolean {
        if (segs.size < 2) return false
        val hasDownloader = segs.any { seg -> headOf(seg) in DOWNLOADERS }
        if (!hasDownloader) return false
        return segs.any { seg -> headOf(seg) in PIPE_EXECUTORS }
    }

    private fun headOf(segment: String): String {
        val words = segment.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .dropWhile { it.contains('=') && !it.startsWith("-") }
        return words.firstOrNull()?.substringAfterLast('/').orEmpty()
    }

    /** 递归上限：`sh -c "sh -c 'rm -rf /'"` 之外就不追了。 */
    private const val MAX_DEPTH = 2

    /**
     * 变量与命令替换：`$X`、`${X}`、`$(cmd)`、反引号。
     *
     * 出现任意一种，这条命令的作用对象就不是字面量——`rm -rf $DIR` 到底删哪儿，
     * 要到执行那一刻才知道。这不是后果，但它决定了「上面那些后果会不会发生」，
     * 所以必须和后果一起说。
     */
    private val DYNAMIC = Regex("""[$][A-Za-z_{(@0-9*#?!]|`""")

    /**
     * 重定向：[1] 是操作符，[2] 是目标。
     *
     * `(?!&)` 挡掉 `>&2`（fd 复制，不写文件）。`2>&1` 不需要另外挡——`>` 后面
     * 紧跟的 `&` 已经把它排除了；而 `2> f`（写 fd 2 到文件）仍然照报，那确实在写文件。
     */
    private val REDIRECT = Regex("""(>>?)(?!&)\s*([^\s;|&<>()]+)""")
}
