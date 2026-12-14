package com.beichen.polaris.compensate

import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.CompensationLedger
import java.io.File

/**
 * 进程内唯一的 [CompensationLedger]（§11.20.5 的「事后清单」账本）。
 *
 * ## 为什么必须是单例
 *
 * 写点有两个：点屏那一刻（`runOnService` 里记一条）与清空（清单页点「清空」）。
 * `CompensationLedger` 是「整表读进内存 + 改动时整表写盘」，两个实例指向同一个文件时
 * 各自持有构造时的快照——用户点了清空，下一次记一条会把整份旧表写回，
 * **清了没用且不报错**（与 [com.beichen.polaris.pit.PitStore] 同一个坑）。
 *
 * ## 为什么按 filesDir 缓存
 *
 * 两个调用点（无障碍服务、设置页）拿不到共同的初始化时机：服务可能先于 Activity
 * 被系统拉起，页面也可能在服务连上之前被打开。用 filesDir 做键，先到先建、后到复用。
 */
object CompensationStore {

    @Volatile
    private var cached: Pair<String, CompensationLedger>? = null

    /** 文件位置：`files/compensate/notes.json`。 */
    fun of(filesDir: File): CompensationLedger {
        val key = filesDir.absolutePath
        cached?.let { (k, ledger) -> if (k == key) return ledger }
        return synchronized(this) {
            cached?.let { (k, ledger) -> if (k == key) return ledger }
            CompensationLedger(File(File(filesDir, "compensate"), "notes.json"))
                .also { cached = key to it }
        }
    }

    /**
     * 记一次点击。
     *
     * **判不出规则就不记**：`Compensation.of` 返回 null 时不落盘。宁可清单少一条，
     * 也不要把「点了个返回」记成「付款」——指错门牌比不指更贵（用户会跑去一个
     * 根本没有这笔订单的页面找退款）。
     *
     * @return 是否真记了一条（供 harness 断言，不参与运行逻辑）
     */
    fun note(filesDir: File, label: String?, at: Long = System.currentTimeMillis()): Boolean {
        val text = label?.trim().orEmpty()
        if (text.isEmpty()) return false
        val entry = Compensation.entryOf(text, at) ?: return false
        of(filesDir).record(listOf(entry), at)
        return true
    }

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     *
     * **只丢缓存，不删文件**：清空是用户在清单页点「清空」时 `clear()` 的事。
     * 在这里顺手删文件，会把「重置测试环境」变成「用户账单没了」。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
