package com.beichen.polaris.core.undo

/**
 * 对话页的撤销气泡：agent 写完文件的那一刻给一个真能按的「撤销」（总表 §11.21.3 未做项 ①）。
 *
 * 编辑器早在 2026-12-10 就有 15 秒气泡，但**对话页没有**：agent 写完文件，界面只在
 * 审批卡和计划卡片里说过「会改什么」，真改完的那一刻反而什么都不给。用户想撤，
 * 得自己知道「设置 → 编辑器 → 自动备份」这条路——而绝大多数人不知道。
 *
 * 这一层只做判定与措辞（零 Android），窗口状态机复用 [UndoWindow]：
 *
 * 1. **没副本不给按钮**。`backupBeforeWrite` 失败时返回 null，给了按钮也撤不回来，
 *    那才是骗人——和编辑器同一个口径。
 * 2. **不认识的工具不给气泡**。宁可不给，也不猜「这个工具大概会写文件」：
 *    猜错的代价是用户按了「撤销」，撤的却是别的东西。
 * 3. **多文件只说最近一份，并明说只撤这一份**。一回合改三个文件时，气泡只有一个；
 *    不说清楚，用户会以为按下去三个都回去了。这是最容易做成「静默装」的地方。
 * 4. **失败说状态，不说「撤销失败」四个字**。用户要知道的是「现在这文件是哪一版」，
 *    不是「操作没成功」这种等于没说的话。
 */
object WriteUndo {

    /** 写文件类工具 → 气泡里的动作词。 */
    const val ACTION_WRITE = "写入"
    const val ACTION_EDIT = "改动"

    /** 路径显示上限。再长就在**保留尾部**的前提下截断——文件名比目录重要。 */
    private const val MAX_PATH = 48

    /**
     * 工具名 → 动作词。
     *
     * 只认这两个。将来新增写文件的工具必须显式加进来：漏加的表现是「没有撤销气泡」，
     * 用户以为这次改动撤不了；但如果反过来默认放行，漏掉的是「凭什么叫这个工具会写文件」，
     * 表现是按了撤销却撤错对象——两种坏法里选轻的那个。
     */
    fun action(tool: String): String? = when (tool) {
        "write_file" -> ACTION_WRITE
        "edit_file" -> ACTION_EDIT
        else -> null
    }

    /**
     * 该不该给气泡。
     *
     * 两条都要满足：认识这个工具（见 [action]）、真的留到了副本。
     */
    fun canOffer(tool: String, backupId: String?): Boolean =
        action(tool) != null && !backupId.isNullOrBlank()

    /**
     * 气泡文案：「写入 notes/a.txt」。
     *
     * 路径为空时只给动作词（「写入」），不留一个悬空的空格——那句话读起来像被截断了，
     * 用户会以为是显示 bug。
     */
    fun label(tool: String, path: String): String {
        val act = action(tool) ?: ACTION_WRITE
        val shown = shortPath(path)
        return if (shown.isEmpty()) act else "$act $shown"
    }

    /**
     * 本回合还改了几个文件。
     *
     * 只有一份时返回 null（不啰嗦）。多于一份必须说——否则用户以为整个回合都撤了，
     * 而实际只撤了最近那一份，剩下几个还躺在改过之后的状态里。
     */
    fun note(total: Int): String? =
        if (total <= 1) null
        else "本回合还改了 ${total - 1} 个文件，这里只撤这一份；其余在「编辑器 → 自动备份」"

    /**
     * 跨会话恢复之后又发生了新写入时的补充说明（§11.21.3 未做项 ③）。
     *
     * [note] 说的是「本回合」；而恢复出来的那一份**不是本回合的**（它来自上次进程、
     * 或是另一个对话切回来）。把两者混成一句「本回合还改了 1 个」是假话——用户会去
     * 本回合的历史里找一个不存在的文件。所以历史单独一句，且不提「本回合」。
     */
    fun noteWithHistory(total: Int, history: Int): String? {
        if (history <= 0) return note(total)
        val h = "另有之前的 ${history} 次改动未撤"
        val base = note(total)
        return if (base == null) "$h；可在「编辑器 → 自动备份」里回滚" else "$base；$h"
    }

    /**
     * 撤销没成功时的一句话。
     *
     * 必须回答「现在是什么状态」，不能只说「撤销失败」——那句话说了等于没说，
     * 用户还得自己去翻文件确认。
     */
    fun failure(label: String): String = "没撤回来：$label 现在仍是改过之后的样子"

    /**
     * 路径归一：反斜杠 → 斜杠、折叠重复斜杠、去掉 `./` 前缀、
     * 绝对路径只留末两段、超长保留尾部。
     *
     * 绝对路径那条不是为了好看：工作区的真实路径是
     * `/data/user/0/com.beichen.polaris/files/agent_workspace/…`，整条塞进气泡会把
     * 真正要看的文件名挤到屏幕外，而且把内部目录结构摊给用户看没有任何用处。
     */
    fun shortPath(raw: String): String {
        var p = raw.trim().replace('\\', '/')
        while (p.contains("//")) p = p.replace("//", "/")
        while (p.startsWith("./")) p = p.substring(2)
        // 盘符式绝对路径（C:/…）与 Unix 绝对路径同一个处理：只留末两段
        val absolute = p.startsWith("/") || Regex("^[A-Za-z]:/").containsMatchIn(p)
        if (absolute) {
            val segs = p.split('/').filter { it.isNotEmpty() }
            p = when {
                segs.size <= 2 -> segs.joinToString("/")
                else -> "…/" + segs.takeLast(2).joinToString("/")
            }
        }
        if (p.length > MAX_PATH) p = "…" + p.takeLast(MAX_PATH)
        return p
    }
}
