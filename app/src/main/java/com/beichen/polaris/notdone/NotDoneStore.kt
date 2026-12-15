package com.beichen.polaris.notdone

import com.beichen.polaris.core.agent.NotDoneBook
import java.io.File

/**
 * 进程内唯一的 [NotDoneBook]（§11.19.6「没做，为什么」）。
 *
 * ## 为什么必须是单例
 *
 * 与 [com.beichen.polaris.pit.PitStore] 同一条：`NotDoneBook` 是「整表读进内存 +
 * 每次改动整表写盘」。写点有三个（对话页拒绝审批、超时、熔断记 STUCK），
 * 读点有两个（审批卡、设置里的「没做的事」页）。两个实例指向同一个文件时，
 * 用户在页面点了「清空」，下一次记一条会把旧表整份写回——**清了没用，且不报错**。
 *
 * ## 为什么按 filesDir 缓存
 *
 * 调用点拿不到共同的初始化时机：设置页可能先于对话页被打开（进程重建后直接进设置），
 * 服务也可能先拉起。用 filesDir 做键，先到先建、后到复用。
 */
object NotDoneStore {

    @Volatile
    private var cached: Pair<String, NotDoneBook>? = null

    /** 文件位置：`files/notdone/notdone.json`。 */
    fun of(filesDir: File): NotDoneBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            NotDoneBook(File(File(filesDir, "notdone"), "notdone.json")).also { cached = key to it }
        }
    }

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     *
     * **只丢缓存，不删文件**：清空是用户在「没做的事」页点清空时 `NotDoneBook.clear()` 的事。
     * 在这里顺手删文件，会把「重置测试环境」变成「用户记录没了」。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
