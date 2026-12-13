package com.beichen.polaris.core.undo

/**
 * §11.21.3 未做项 ⑤：撤销气泡不能比事实早半步。
 *
 * 这一格修的是一个时序错误，而不是产品口径。前一版 `ToolAssembler.writeHook` 长这样：
 *
 * ```kotlin
 * deps.fileBackupStore.backupBeforeWrite(path).also { deps.onWriteBackup(tool, path, it) }
 * ```
 *
 * 备份成功、**写还没发生**，气泡就已经在界面上写着「12 秒内可撤」。如果紧接着的
 * `atomicWriteText` 抛异常（目录被删、磁盘满、路径在 rename 前被占用），用户会看到
 * 一张工具卡写着「写入失败」，旁边却挂着一个「可撤」的按钮——点下去 `restoreDetailed`
 * 把旧内容写回去，内容本来就没变，所以「撤销成功」，而用户以为自己救回了什么。
 *
 * 反过来更糟的一种：用户看到「失败」就去别处补救（重试、重新发一遍），
 * 而气泡还在，15 秒内误触一次，把上一次**成功的**写入撤掉——那一次是真的改了文件。
 *
 * 正确的顺序只有一种：**备份在写前，开窗在写成功后**。备份必须在前（它要保存旧内容），
 * 所以不能简单把整段挪到写之后；能挪的只有「把备份 id 送出去」这一刻。
 * [WriteTicket] 就是这个「还没到说的时候」的凭证：
 *
 * - 写成功 → [commit]，把（工具名、路径、备份 id）交给界面开窗；
 * - 写失败 → 什么都不做（[abort] 是为了读代码的人一眼看到「这里结束了」，不是必须调）。
 *
 * 四条口径，每条都对着一种「不报错、只是把人带错」的坏法：
 *
 * 1. **没 commit 就不送**。写失败时气泡出现，等于对用户说「刚才那一下能撤」，
 *    而事实是那一下没发生。
 * 2. **只送一次**。`commit` 被调用两次（工具实现里手滑、以后有人加分支）会让同一份
 *    写入算成两次，`ChatUndoFacade.total` 多一，「本回合还改了 N 个文件」就是假的。
 * 3. **abort 之后不许 commit**。先判失败、后补一句 commit 的写法在异常分支里很容易出现；
 *    允许它等于把第 1 条作废。
 * 4. **备份 id 为空也要送**。写成功但备份失败（磁盘满、备份目录不可写）时，旧气泡
 *    必须被顶掉：它挂在上一份文件上，15 秒内按下去撤的是另一份。送出去由
 *    `ChatUndoFacade` 判「没副本 → 不开窗但关旧窗」，不在这一层提前返回。
 *
 * 纯 Kotlin、零 Android：这一层的正确性可以在 JVM 里逐条断言，不用等真机。
 *
 * @param tool 工具名（`write_file` / `edit_file`），原样透传——归一与措辞在 `WriteUndo`
 * @param path 相对路径，原样透传——归一在 `ChatUndoFacade` 那一层做
 * @param backupId 备份 id；null = 没留到副本，仍然要送（见口径 4）
 * @param deliver 真正把三样交给界面的回调
 */
class WriteTicket(
    val tool: String,
    val path: String,
    val backupId: String?,
    private val deliver: (tool: String, path: String, backupId: String?) -> Unit
) {

    private enum class State { OPEN, SETTLED }

    private var state = State.OPEN

    /** 已经落定（commit 或 abort 过一次）。落定后 commit 不再产生任何效果。 */
    val isSettled: Boolean get() = state == State.SETTLED

    /**
     * 写成功了：把三样送出去。
     *
     * 回调异常被吞掉：文件已经写成功是事实，界面层出错（气泡没画出来）不该把工具结果
     * 改写成「写入失败」。宁可少一个气泡，不许把成功说成失败。
     *
     * @return true = 这一次真的送了；false = 之前已经落定过（重复调用 / 已 abort）
     */
    fun commit(): Boolean {
        if (state == State.SETTLED) return false
        state = State.SETTLED
        runCatching { deliver(tool, path, backupId) }
        return true
    }

    /**
     * 写失败了：这张凭证作废，之后 commit 不送。
     *
     * 幂等；对旧气泡**不做任何事**——失败的写不是一次动作，不该把上一次成功的撤销机会顶掉
     * （与 `ChatUndoFacade.record` 里「不认识的工具不打断窗口」是同一个理由）。
     *
     * 已经留好的备份不在这里删：删备份是另一条有自己保留策略的路径，失败路径上多做一步
     * 只会多一个可能出错的地方。
     */
    fun abort() {
        state = State.SETTLED
    }
}
