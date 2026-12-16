package com.beichen.polaris.road

import com.beichen.polaris.core.agent.RoadBook
import java.io.File

/**
 * 进程内唯一的 [RoadBook]（§11.19.2 ① 路口预警）。
 *
 * 与 [com.beichen.polaris.notdone.NotDoneStore] 同一条：`RoadBook` 是「整表读进内存 +
 * 每次改动整表写盘」。写点在主循环（每个工具调用收尾时记一次失败），读点有两处
 * （同一主循环的预警查询、设置里「没做的事」页的列表与清空）。两个实例指向同一个
 * 文件时，用户点了「清掉这些路线」，下一次记失败会把旧表整份写回——**清了没用，且不报错**。
 *
 * 按 filesDir 缓存：对话页与设置页可能在不同时机先到，先建后复用。
 */
object RoadStore {

    @Volatile
    private var cached: Pair<String, RoadBook>? = null

    /** 文件位置：`files/road/roads.json`。 */
    fun of(filesDir: File): RoadBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            RoadBook(File(File(filesDir, "road"), "roads.json")).also { cached = key to it }
        }
    }

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     *
     * **只丢缓存，不删文件**：清空是用户在页面上点「清掉这些路线」时 `RoadBook.clear()` 的事。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
