package com.beichen.polaris.effects

import com.beichen.polaris.core.effects.DependencyBook
import com.beichen.polaris.core.effects.DependencyRules
import com.beichen.polaris.core.effects.Effects
import java.io.File

/**
 * 自定义语义依赖表的进程内单例（§11.21.4 ④）。
 *
 * 位置：`files/effects/dependencies.json`（与坑图 `files/pits/`、判据库 `files/done/`
 * 同一种按主题分目录的布局）。
 *
 * **必须走单例**：设置页写（加/删）、审批卡与计划卡片读（每次动作现查），
 * 四处各自 new 一个 [DependencyBook] 时，一边删了一边还拿着旧表——下一次写回
 * 会把删掉的整份写回，不报错，只是「删了没用」。与 `PitStore` / `DoneLibraryStore`
 * 同一条理由。
 */
object DependencyStore {

    @Volatile
    private var cached: Pair<String, DependencyBook>? = null

    fun of(filesDir: File): DependencyBook {
        val key = filesDir.absolutePath
        cached?.let { (k, book) -> if (k == key) return book }
        return synchronized(this) {
            cached?.let { (k, book) -> if (k == key) return book }
            DependencyBook(File(File(filesDir, "effects"), "dependencies.json"))
                .also { cached = key to it }
        }
    }

    /** 直接给 [Effects.of] 用的规则形式（自定义规则 → 规则表）。 */
    fun effectsOf(filesDir: File): List<Effects.Rule> =
        DependencyRules.toRules(of(filesDir).rules())

    /**
     * 丢弃进程内缓存（`AppGraph` 的一键重置与 harness 用）。
     * **只丢缓存，不删文件**——与 [com.beichen.polaris.pit.PitStore.reset] 同一条。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }
}
