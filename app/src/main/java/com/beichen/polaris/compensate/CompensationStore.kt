package com.beichen.polaris.compensate

import com.beichen.polaris.core.compensate.Compensation
import com.beichen.polaris.core.compensate.CompensationCustom
import com.beichen.polaris.core.compensate.CompensationCustomBook
import com.beichen.polaris.core.compensate.CompensationLedger
import java.io.File

/**
 * 进程内唯一的 [CompensationLedger] 与 [CompensationCustomBook]（§11.20.5 的「事后清单」）。
 *
 * ## 为什么必须是单例
 *
 * 写点有两个：点屏那一刻（`runOnService` 里记一条）与清空（清单页点「清空」）。
 * `CompensationLedger` 是「整表读进内存 + 改动时整表写盘」，两个实例指向同一个文件时
 * 各自持有构造时的快照——用户点了清空，下一次记一条会把整份旧表写回，
 * **清了没用且不报错**（与 [com.beichen.polaris.pit.PitStore] 同一个坑）。
 * 自定义补偿规则表 [CompensationCustomBook] 同一条：设置页写、点屏那一刻读，
 * 两个实例会互相覆盖整表。两份共用同一个 Holder，`reset` 一起丢缓存。
 *
 * ## 为什么按 filesDir 缓存
 *
 * 两个调用点（无障碍服务、设置页）拿不到共同的初始化时机：服务可能先于 Activity
 * 被系统拉起，页面也可能在服务连上之前被打开。用 filesDir 做键，先到先建、后到复用。
 */
object CompensationStore {

    private class Holder(
        val ledger: CompensationLedger,
        val custom: CompensationCustomBook
    )

    @Volatile
    private var cached: Pair<String, Holder>? = null

    private fun holder(filesDir: File): Holder {
        val key = filesDir.absolutePath
        cached?.let { (k, h) -> if (k == key) return h }
        return synchronized(this) {
            cached?.let { (k, h) -> if (k == key) return h }
            val dir = File(filesDir, "compensate")
            Holder(
                ledger = CompensationLedger(File(dir, "notes.json")),
                custom = CompensationCustomBook(File(dir, "custom.json"))
            ).also { cached = key to it }
        }
    }

    /** 文件位置：`files/compensate/notes.json`。 */
    fun of(filesDir: File): CompensationLedger = holder(filesDir).ledger

    /** 自定义补偿路径：`files/compensate/custom.json`（只补内置、不进备份）。 */
    fun custom(filesDir: File): CompensationCustomBook = holder(filesDir).custom

    /**
     * 记一次点击。
     *
     * 判定顺序：内置九类规则优先；内置判不出时再看用户自己写的补充规则
     * （订阅自动续费、境外支付这类内置不敢硬写期限的，§11.20.5）。
     * **都判不出就不记**：宁可清单少一条，也不要把「点了个返回」记成「付款」。
     *
     * @return 是否真记了一条（供 harness 断言，不参与运行逻辑）
     */
    fun note(filesDir: File, label: String?, at: Long = System.currentTimeMillis()): Boolean {
        val text = label?.trim().orEmpty()
        if (text.isEmpty()) return false
        val customRules = CompensationCustom.toRules(custom(filesDir).rules())
        val entry = Compensation.entryOf(text, at, customRules) ?: return false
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
