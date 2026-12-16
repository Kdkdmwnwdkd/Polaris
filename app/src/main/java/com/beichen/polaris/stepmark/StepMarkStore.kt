package com.beichen.polaris.stepmark

import com.beichen.polaris.core.agent.StepMarkBook
import java.io.File

/**
 * 进程内唯一的 [StepMarkBook]（§11.19.2 ③「标注入库」）。
 *
 * 与 [com.beichen.polaris.notdone.NotDoneStore] 同一条：`StepMarkBook` 是
 * 「整表读进内存 + 每次改动整表写盘」。写点在对话页（点「这步不该这么点」），
 * 读点在审批卡与「没做的事」页；两个实例时用户点了「清掉这些标注」，
 * 下一次标注会把旧表整份写回——**清了没用，且不报错**。
 *
 * 按 filesDir 缓存：对话页与页面可能在不同时机先到，先建后复用。
 */
object StepMarkStore {

    @Volatile
    private var cached: Pair<String, StepMarkBook>? = null

    /** 文件位置：`files/stepmark/marks.json`。 */
    fun of(filesDir: File): StepMarkBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            StepMarkBook(File(File(filesDir, "stepmark"), "marks.json"))
                .also { cached = key to it }
        }
    }

    /** 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。只丢缓存，不删文件。 */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
