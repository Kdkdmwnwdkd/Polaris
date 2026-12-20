package com.beichen.polaris.core.undo

/**
 * 跨会话撤销：把「还有一次写入可撤」这件事落到磁盘上（总表 §11.21.3 未做项 ③）。
 *
 * 15 秒气泡原来只活在内存里：低端机上「agent 改完文件 → 切去微信看一眼 → 回来时进程已被杀」
 * 是常态，重开之后气泡没了，用户以为撤销期已过（其实还剩几秒）。更麻烦的是切会话：
 * 窗口属于上一个对话，却在当前对话里照样显示，按下去撤的是另一段上下文里的文件。
 *
 * 所以这一层只做两件事，都零 Android、都能在 JVM 里断言：
 *
 * 1. **编码**：一条记录写成可读的 `key=value` 行（与备份 meta 同一种形状，排障时肉眼能看）；
 * 2. **判定**：重启/切会话后，这条记录还该不该变成一个能按的按钮。
 *
 * ## 为什么判定要这么严
 *
 * 撤销的坏法不是崩溃，而是「按下去撤错了东西」。跨进程之后，内存里的上下文全丢了，
 * 唯一能相信的只有记录里的时间与磁盘上的备份。所以四条口径，每条都对应一种静默的错：
 *
 * | 口径 | 不这么做会怎样 |
 * |---|---|
 * | **按绝对时间过期，不续窗** | 重启后 `now + 15 秒` 重开一次，等于把窗口无限续命；用户按下去撤的是几分钟前、甚至几天前的版本 |
 * | **窗口长度不许被记录改写** | 记录文件被改一行就能把 15 秒变 1 小时；这是「用户改不了私有目录」之外的第二道锁 |
 * | **时钟回拨不信任** | 把系统时间往回拨几分钟，已过期的窗口就复活了，而它指向的版本早已被后来的改动覆盖 |
 * | **备份不在就不显示** | 备份会被保留策略清理；按钮还在、按下去必然失败，比不给更坏 |
 *
 * 会话匹配单独成一档 [UndoResume.OtherConversation]：**不匹配时不许清记录**。
 * 用户切走再切回来（15 秒内）应该还能看到那颗按钮；清掉就等于「切一下会话，撤销没了」。
 */
data class UndoRecord(
    /** 备份 id（[com.beichen.polaris.core.workspace.FileBackupStore] 产出）。 */
    val backupId: String,
    /** 气泡文案，例如「写入 notes/a.txt」。 */
    val label: String,
    /** 开窗的墙钟时刻。 */
    val openedAtMs: Long,
    /** 截止时刻；**必须**是 `openedAtMs + span`，不接受别的值。 */
    val expiresAtMs: Long,
    /** 写入发生在哪个会话；空串 = 未知（与空串的当前会话互相匹配）。 */
    val conversationId: String = "",
    /**
     * 写的是哪个文件（工具层送进来的原样路径）；空串 = 不知道（旧记录 / 未提供）。
     *
     * 2026-12-20 补：恢复出来的窗口按撤销失败时，要靠它回答「哪个文件没退回去」。
     * 不能从 [label] 反推——`shortPath` 把不同深度的同名文件压成一样的「…/notes/a.txt」，
     * 按文案猜就会把补问问到另一个文件上。空串只表示「不知道」，不补问。
     */
    val path: String = ""
)

/** 一条记录在「现在」这个时刻的判决。 */
sealed interface UndoResume {
    /** 还能撤：把 [offer] 装进窗口即可（**不再重算 15 秒**）。 */
    data class Live(val offer: UndoOffer) : UndoResume

    /** 已过窗口：视为用户接受，记录该清。 */
    data object Expired : UndoResume

    /** 备份被清理 / 被删：按钮按下去必然失败，不显示，记录该清。 */
    data object MissingBackup : UndoResume

    /** 时钟比记录时刻还早（回拨）：无法判断过了多久，宁可不给这次机会。 */
    data object Untrusted : UndoResume

    /** 记录本身坏了（截断、字段缺失、窗口长度被改）：当成没有。 */
    data object Invalid : UndoResume

    /** 记录属于别的会话：**不清**，等用户切回来。 */
    data object OtherConversation : UndoResume

    /** 磁盘上根本没有记录。 */
    data object None : UndoResume
}

object PendingUndo {

    /** 编码版本。换格式时递增；旧版本一律当没有（宁可少一次撤销，不猜字段含义）。 */
    const val VERSION = "1"

    /**
     * 允许的时钟抖动量。
     *
     * 系统时间被 NTP 校正回退几百毫秒是正常的；这时把一条**本来有效**的记录判成不可信，
     * 用户会看到「气泡闪一下就没了」。2 秒足够盖住抖动，又远小于「回拨几分钟让旧窗口复活」
     * 所需的量。
     */
    const val MAX_SKEW_MS: Long = 2_000L

    // —— 编码：key=value 行，与 FileBackupStore 的 meta 同一种形状 ——
    //
    // 不用 JSON 的原因：这条记录只有六个字段，而 JSON 解析失败时的异常路径要额外
    // 包一层；行协议的坏法只有「少一行」，decode 返回 null 就结束了。
    // path 是 2026-12-20 新增的可缺省行：旧记录没有它 → 空串（不补问），
    // 旧版本读到带 path 的新记录也会忽略这行——所以不升 VERSION。

    fun encode(r: UndoRecord): String = buildString {
        append("v=").append(VERSION).append('\n')
        append("backupId=").append(esc(r.backupId)).append('\n')
        append("label=").append(esc(r.label)).append('\n')
        append("openedAtMs=").append(r.openedAtMs).append('\n')
        append("expiresAtMs=").append(r.expiresAtMs).append('\n')
        append("conversationId=").append(esc(r.conversationId)).append('\n')
        append("path=").append(esc(r.path)).append('\n')
    }

    fun decode(text: String): UndoRecord? {
        if (text.isBlank()) return null
        val props = text.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
            .associate { it[0] to it[1] }
        if (props["v"] != VERSION) return null
        val id = unesc(props["backupId"] ?: return null).trim()
        val label = unesc(props["label"] ?: return null).trim()
        val opened = props["openedAtMs"]?.toLongOrNull() ?: return null
        val expires = props["expiresAtMs"]?.toLongOrNull() ?: return null
        // 空 id / 空文案在开窗那一刻就不该存在（见 UndoWindow.offer）；它们出现在记录里
        // 只可能是文件被改过或写坏了——这种记录不能变成按钮。
        if (id.isEmpty() || label.isEmpty()) return null
        // 旧记录没有 path 行：当作不知道（空串），不拒绝整条——15 秒窗口内还该给撤销按钮。
        val path = unesc(props["path"] ?: "")
        return UndoRecord(id, label, opened, expires, unesc(props["conversationId"] ?: ""), path)
    }

    /**
     * 判决顺序本身就是判据，改动顺序会改变行为：
     *
     * 1. **无效**（结构）——先排除读不懂的东西；
     * 2. **时钟不可信**——回拨时「过期」这条判断本身就不成立，必须先拦；
     * 3. **过期**——按绝对时间，`>=` 边界；
     * 4. **换会话**——不清记录，只收起；
     * 5. **备份没了**——此时再查磁盘，且只在真的要显示时才查；
     * 6. 剩下才是 Live。
     *
     * 把 5 放到 4 前面会让「切会话」也去 stat 一次磁盘，切来切去就是白跑 IO；
     * 把 2 放到 3 后面则回拨时永远判不出过期。
     */
    fun judge(
        record: UndoRecord?,
        nowMs: Long,
        spanMs: Long,
        conversationId: String?,
        backupExists: (String) -> Boolean
    ): UndoResume {
        val r = record ?: return UndoResume.None
        if (r.backupId.isBlank() || r.label.isBlank()) return UndoResume.Invalid

        val opened = r.openedAtMs
        val expires = r.expiresAtMs
        val span = expires - opened
        // 窗口长度必须是「正数且不超过当前配置」。超过 = 记录被改写，不能认。
        // 用 spanMs 而不是写死 15000：以后窗口若调整，旧记录跟着失效，而不是偷偷多给。
        if (opened <= 0L || span <= 0L || span > spanMs) return UndoResume.Invalid

        // 记录时刻在「现在」之后超过抖动窗口 = 时钟被回拨（或记录来自未来）。
        if (nowMs < opened - MAX_SKEW_MS) return UndoResume.Untrusted

        if (nowMs >= expires) return UndoResume.Expired

        if ((conversationId ?: "") != r.conversationId) return UndoResume.OtherConversation

        if (!backupExists(r.backupId)) return UndoResume.MissingBackup

        return UndoResume.Live(
            UndoOffer(
                backupId = r.backupId,
                label = r.label,
                openedAtMs = opened,
                expiresAtMs = expires
            )
        )
    }

    // 反斜杠必须**先**转义，否则 "\\n" 会被还原成换行——一个文件名里带反斜杠的极端
    // 情况会把一条记录拆成两行，decode 之后 label 少半截。
    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

    private fun unesc(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    '\\' -> append('\\')
                    // 不认识的转义原样保留：宁可显示一个反斜杠，也不吞字符。
                    else -> { append(c); append(s[i + 1]) }
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }
}
