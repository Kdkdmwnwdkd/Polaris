package com.beichen.polaris.core.undo

import com.beichen.polaris.core.io.AtomicJsonFile
import java.io.File

/**
 * 「还有一次写入可撤」这条记录的落盘点。
 *
 * 抽成接口只有一个理由：判定逻辑（[PendingUndoBook]）要能在 JVM 里被断言，
 * 而真实文件路径属于接线层。测试用内存实现，生产用 [FileUndoPersistence]。
 *
 * 三个方法都不允许抛异常：撤销是兜底，兜底自身出错不该把写入路径带崩
 * （`record` 是在工具线程、文件刚写成功之后调用的）。
 */
interface UndoPersistence {
    fun load(): UndoRecord?

    fun save(record: UndoRecord)

    /** 清掉记录。返回后 [load] 必须读到 null（除非磁盘真的写不进去）。 */
    fun clear()
}

/**
 * 落到 `<filesDir>/undo/pending.tab` 的实现。
 *
 * 用 [AtomicJsonFile] 而不是 `writeText`：跨会话撤销的全部价值就在「进程随时会被杀」，
 * 而这时半截文件恰好是最可能的形态——写坏一条记录，下次启动要么恢复出一个空按钮，
 * 要么一个都不恢复，而且都不报错。
 */
class FileUndoPersistence(private val file: File) : UndoPersistence {

    override fun load(): UndoRecord? = runCatching {
        if (!file.isFile || file.length() <= 0L) return null
        PendingUndo.decode(file.readText())
    }.getOrNull()

    override fun save(record: UndoRecord) {
        runCatching { AtomicJsonFile.write(file, PendingUndo.encode(record), keepBackup = false) }
    }

    /**
     * 清记录。**先写空串再删文件**，两步都试：
     *
     * 只 delete 的话，删除失败（被占用）会留下一条完整记录，进程重启就复活成按钮；
     * 只写空串的话，文件会一直在目录里（无害，但下次排障时看到一条「空记录」要多想一秒）。
     * 顺序反过来先删后写，删除成功时写空串又会把文件造回来——所以必须先写后删。
     */
    override fun clear() {
        runCatching { AtomicJsonFile.write(file, "", keepBackup = false) }
        runCatching { if (file.length() > 0L) file.delete() }
    }
}

/**
 * 跨会话撤销的记录簿：一条记录的「开 → 存 → 判 → 清」。
 *
 * [UndoWindow] 管的是**内存里那颗按钮**，这里管的是**它跨进程的存根**。两者分开的原因：
 * 窗口每 200ms 被 peek 一次，不能让一次 peek 变成一次磁盘读。
 *
 * ## 缓存与一次性读盘
 *
 * 进程启动后第一次 [resume] 读一次盘，之后全部在内存里判（[record]）。这不是为了省 IO，
 * 而是为了让「用户切走再切回来」这件事的代价与磁盘无关——切会话不该有一次 stat。
 * 只有真的要把按钮画出来时，才会由 `backupExists` 去问备份还在不在（见调用方）。
 *
 * ## 只留一条
 *
 * 与窗口同一个口径：新写入顶掉旧的。两条记录会让「按撤销撤的是哪一份」变成猜。
 */
class PendingUndoBook(
    private val store: UndoPersistence?,
    private val spanMs: Long = UndoWindow.DEFAULT_SPAN_MS,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val conversation: () -> String? = { null },
    private val backupExists: (String) -> Boolean = { true }
) {

    private var record: UndoRecord? = null
    private var loaded = false

    /** 当前记着的这条（测试与界面判断「有没有东西可恢复」用）。 */
    fun current(): UndoRecord? = record

    /**
     * 写入成功之后登记一条。
     *
     * 时间由调用方传入，且**必须与 [UndoWindow.offer] 用的是同一个值**：如果这里自己再取
     * 一次 `now()`，两次调用跨一毫秒，内存里的窗口与磁盘上的记录就差 1ms；重启后恢复出的
     * 按钮比原来晚 1ms 消失。差别小到测不出来，但「内存与落盘是同一份事实」这件事
     * 一旦破了，后面每次加字段都会再破一次。
     */
    fun open(backupId: String, label: String, openedAtMs: Long, path: String = ""): UndoRecord {
        val r = UndoRecord(
            backupId = backupId,
            label = label,
            openedAtMs = openedAtMs,
            expiresAtMs = openedAtMs + spanMs,
            conversationId = conversation().orEmpty(),
            // 2026-12-20：恢复出来的窗口按撤销失败时，靠它补问同一个文件（不从 label 反推）。
            path = path
        )
        record = r
        // 已经从磁盘读到过 / 刚写过，之后不必再读：否则 clear 掉一条之后，
        // 下一次 resume 又把同一个文件读回来（写失败时尤其会复活）。
        loaded = true
        store?.save(r)
        return r
    }

    /** 窗口结束（撤销成功 / 撤销失败 / 用户点不用 / 新回合开始）：记录一起清。 */
    fun clear() {
        record = null
        loaded = true
        store?.clear()
    }

    /**
     * 当前记录的会话与界面上正在看的会话是否同一个。
     *
     * 没有记录时返回 true：此时判断由窗口自己负责（例如撤销完之后窗口还在 UNDONE，
     * 不该因为「记录没了」就被当成换会话而隐藏提示）。
     */
    fun matchesConversation(): Boolean {
        val r = record ?: return true
        return r.conversationId == conversation().orEmpty()
    }

    /**
     * 现在这条记录还能不能变成按钮。
     *
     * 每次调用都会重新判时间（[PendingUndo.judge] 是纯函数），所以「Live 之后过了两秒」
     * 会自然变成 Expired，不需要外部再传事件。返回值里除 Live / OtherConversation / None
     * 之外，都代表这条记录**已经作废**，本方法内部会顺手清掉——调用方不需要（也不应该）
     * 再判一次，否则「谁负责清」会散成两处。
     */
    fun resume(): UndoResume {
        if (!loaded) {
            loaded = true
            record = store?.load()
        }
        val r = record ?: return UndoResume.None
        val v = PendingUndo.judge(r, now(), spanMs, conversation(), backupExists)
        if (v is UndoResume.Live || v is UndoResume.OtherConversation || v is UndoResume.None) {
            return v
        }
        // 过期 / 备份没了 / 坏了 / 时钟不可信：这条记录再也不会变成按钮。
        // 留在盘上只会让下次启动再判一遍，且排障时多一条噪音。
        record = null
        store?.clear()
        return v
    }
}

/**
 * 生产接线：把「文件 + 备份仓 + 当前会话」拼成一个记录簿。
 *
 * 存在的理由只有一个——`ChatViewModel` 行数冻结，那段构造必须压在一行里。
 * 但别把它做成「随便少传一个参数也能跑」：三个参数各对应一种错配（写盘位置、
 * 备份是否还在、会话归属），少任何一个都会在真机上表现成「撤销时有时无」。
 */
object PendingUndoBooks {
    fun file(
        file: File,
        backupExists: (String) -> Boolean,
        conversation: () -> String?
    ): PendingUndoBook = PendingUndoBook(
        store = FileUndoPersistence(file),
        conversation = conversation,
        backupExists = backupExists
    )
}
