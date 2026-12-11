package com.beichen.polaris.pit

import com.beichen.polaris.core.pit.PitBook
import java.io.File

/**
 * 进程内唯一的 [PitBook]。
 *
 * ## 为什么必须是单例
 *
 * `PitBook` 是「整表读进内存 + 每次改动整表写盘」的形态。两个实例指向同一个文件时，
 * 各自持有一份**构造时的快照**，后写盘的会把先写盘的整表覆盖掉：
 *
 *  - 用户在坑图页点了「忘掉」，清空落盘；
 *  - 但对话页那个实例的内存里还有旧记录，下一次记坑时整表写回，
 *    **刚清掉的记录全回来了**。
 *
 * 这个坏法不报错、不崩溃，用户只会觉得「清了没用」。所以入口只有一个。
 *
 * ## 为什么按 filesDir 缓存而不是 App 级初始化
 *
 * 两个调用点（ChatViewModel 与坑图页）都拿得到 `Context.filesDir`，但拿不到一个
 * 共同的初始化时机：坑图页可能在对话页之前被打开（进程重建后直接进设置）。
 * 用 filesDir 做键，先到先建、后到复用，不需要任何启动顺序。
 */
object PitStore {

    @Volatile
    private var cached: Pair<String, PitBook>? = null

    /** 位置与 [ChatViewModel] 里的历史路径一致：`files/pits/pits.json`。 */
    fun of(filesDir: File): PitBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            PitBook(File(File(filesDir, "pits"), "pits.json")).also { cached = key to it }
        }
    }

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     *
     * **只丢缓存，不删文件**：清坑是用户点「忘掉」时 `PitBook.clear()` 的事。
     * 在这里顺手删文件会把「重置测试环境」变成「用户数据没了」，而调用方
     * （`AppGraph`）明确禁止删用户文件。下一次 [of] 会重新从磁盘读一份。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
