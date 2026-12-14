package com.beichen.polaris.pit

import com.beichen.polaris.core.agent.DoneBook
import java.io.File

/**
 * 进程内唯一的 [DoneBook]（判据库）。
 *
 * ## 为什么必须是单例
 *
 * 理由与 [PitStore] 逐条相同：`DoneBook` 是「整表读进内存 + 每次改动整表写盘」，
 * 两个实例指向同一个文件时，各自持有一份构造时的快照，后写盘的会把先写盘的整表
 * 覆盖掉。判据库的写点有两个（回合收尾、备份恢复），读点一个（提计划时），
 * 分属不同的类——不收敛到一个入口，就会重现坑图那次「清了又回来」。
 *
 * ## 为什么按 filesDir 缓存而不是 App 级初始化
 *
 * 与 [PitStore] 同一条：调用方拿得到 `Context.filesDir`，拿不到共同的启动时机。
 * 用绝对路径做键，先到先建、后到复用。
 */
object DoneLibraryStore {

    @Volatile
    private var cached: Pair<String, DoneBook>? = null

    /** 与坑图/撤销记录同一种布局：`files/done/done.json`。 */
    fun of(filesDir: File): DoneBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            DoneBook(File(File(filesDir, "done"), "done.json")).also { cached = key to it }
        }
    }

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     *
     * **只丢缓存，不删文件**——与 [PitStore.reset] 同一条：在这里顺手删文件会把
     * 「重置测试环境」变成「用户数据没了」。下一次 [of] 会重新从磁盘读一份。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
