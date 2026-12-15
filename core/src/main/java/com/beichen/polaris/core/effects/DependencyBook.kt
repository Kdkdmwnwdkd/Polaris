package com.beichen.polaris.core.effects

import com.beichen.polaris.core.io.AtomicJsonFile
import java.io.File

/**
 * 自定义语义依赖表的落盘（§11.21.4 ④）。
 *
 * 位置由调用方给（app 层 `DependencyStore` 固定在 `files/effects/dependencies.json`）。
 * 整表读入、整表写回，所以**必须走单例**：两个实例各自持有旧表时，一个删了一条，
 * 另一个下一次写会把删掉的整份写回——不报错，只是「删了没用」。
 *
 * 写失败不让主流程崩：记不住一条自定义规则，远没有「因为写规则把对话打挂」严重。
 */
class DependencyBook(private val file: File) {

    private val lock = Any()
    private var rules: List<DependencyRule> = emptyList()

    init {
        load()
    }

    /** 当前整表（返回不可变副本）。 */
    fun rules(): List<DependencyRule> = synchronized(lock) { rules }

    /** 加一条：校验不通过时**不落盘、不改表**，原样把理由带回去给界面。 */
    fun add(action: String, rawEffects: String): DependencyRules.AddResult = synchronized(lock) {
        when (val r = DependencyRules.add(rules, action, rawEffects)) {
            is DependencyRules.AddResult.Ok -> {
                rules = r.rules
                persist()
                r
            }
            is DependencyRules.AddResult.Rejected -> r
        }
    }

    /** 删一条；真的删掉了返回 true（界面据此刷新）。 */
    fun remove(action: String): Boolean = synchronized(lock) {
        val next = DependencyRules.remove(rules, action)
        if (next.size == rules.size) return false
        rules = next
        persist()
        true
    }

    fun clear(): Boolean = synchronized(lock) {
        if (rules.isEmpty()) return false
        rules = emptyList()
        persist()
        true
    }

    /**
     * 备份恢复时合并进来（本机已有的动作词保留，包里多出来的补进来）。
     * 返回合并后新增的条数；与 [DependencyRules.merge] 同一口径。
     */
    fun mergeAll(incoming: List<DependencyRule>): Int = synchronized(lock) {
        val merged = DependencyRules.merge(rules, incoming)
        val added = merged.size - rules.size
        if (merged == rules) return 0
        rules = merged
        persist()
        added
    }

    /** 读主文件，坏了回退 `.bak`；全程不抛出（文件不存在 / 无权限都当空表）。 */
    private fun load() {
        val text = AtomicJsonFile.readWithBackupOrNull(file) {
            DependencyRules.decodeOrNull(it) != null
        }
        rules = DependencyRules.decode(text)
    }

    private fun persist() {
        val payload = runCatching { DependencyRules.encode(rules) }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }
}
