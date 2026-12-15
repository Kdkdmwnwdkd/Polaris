package com.beichen.polaris.core.compensate

import com.beichen.polaris.core.io.AtomicJsonFile
import java.io.File

/**
 * 自定义补偿路径的落盘（§11.20.5）。
 *
 * 位置由调用方给（app 层 `CompensationStore` 固定在 `files/compensate/custom.json`）。
 * 整表读入、整表写回，所以**必须走单例**：两个实例各自持有旧表时，一个删了一条，
 * 另一个下一次写会把删掉的整份写回——不报错，只是「删了没用」。
 *
 * 写失败不让主流程崩：记不住一条用户写的路径，远没有「因为写规则把对话打挂」严重。
 */
class CompensationCustomBook(private val file: File) {

    private val lock = Any()
    private var rules: List<CustomCompensation> = emptyList()

    init {
        load()
    }

    /** 当前整表（返回不可变副本）。 */
    fun rules(): List<CustomCompensation> = synchronized(lock) { rules }

    /** 加一条：校验不通过时**不落盘、不改表**，原样把理由带回去给界面。 */
    fun add(word: String, how: String, who: String, rawWindow: String): CompensationCustom.AddResult =
        synchronized(lock) {
            when (val r = CompensationCustom.add(rules, word, how, who, rawWindow)) {
                is CompensationCustom.AddResult.Ok -> {
                    rules = r.rules
                    persist()
                    r
                }
                is CompensationCustom.AddResult.Rejected -> r
            }
        }

    /** 删一条；真的删掉了返回 true（界面据此刷新）。 */
    fun remove(word: String): Boolean = synchronized(lock) {
        val next = CompensationCustom.remove(rules, word)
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

    /** 读主文件，坏了回退 `.bak`；全程不抛出（文件不存在 / 无权限都当空表）。 */
    private fun load() {
        val text = AtomicJsonFile.readWithBackupOrNull(file) {
            CompensationCustom.decodeOrNull(it) != null
        }
        rules = CompensationCustom.decode(text)
    }

    private fun persist() {
        val payload = runCatching { CompensationCustom.encode(rules) }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }
}
