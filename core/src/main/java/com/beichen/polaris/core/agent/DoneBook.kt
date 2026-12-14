package com.beichen.polaris.core.agent

import com.beichen.polaris.core.io.AtomicJsonFile
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 判据库的落盘形态（总表 §11.21.8 ①）。
 *
 * 与 `PitBook` 同构：整表读进内存、每次改动整表原子写。分开写而不是复用 PitBook 的
 * 文件，是因为两者的清除时机不一样——用户在设置里「忘掉这些坑」时不该顺手把
 * 「这类事做完长什么样」也忘了；反过来，判据库过期不作废，坑图会。
 *
 * ## 为什么不缓存过期判断
 *
 * [hint] 每次现算「离上次多久」：一天之内可能跨零点，缓存的结果会在第二天
 * 还说「今天」。这张表只有几条，现算的开销可以忽略。
 */
class DoneBook(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) {

    private val lock = Any()
    private var notes: List<DoneNote> = emptyList()

    init {
        load()
    }

    /**
     * 记一次「做成」；返回记完之后的整表（调用方通常不看，harness 会）。
     *
     * @param tasks 本次计划从 [DoneLibrary.tasks] 判出来的任务类
     */
    fun remember(tasks: List<String>, lines: List<String>, at: Long = now()): List<DoneNote> {
        synchronized(lock) {
            notes = DoneLibrary.remember(notes, tasks, lines, at)
        }
        persist()
        return snapshot()
    }

    /** 提计划时的那行提示；没有可提示的返回 null（卡片上不出现这块）。 */
    fun hint(tasks: List<String>, at: Long = now()): String? {
        val found = DoneLibrary.find(snapshot(), tasks)
        return DoneLibrary.hint(found, at)
    }

    fun snapshot(): List<DoneNote> = synchronized(lock) { notes.toList() }

    fun size(): Int = synchronized(lock) { notes.size }

    /**
     * 备份恢复：把别的设备的记录并进来，只写一次盘。
     *
     * 与 `PitBook.mergeAll` 同一条纪律（批量 + 一次落盘），理由也一样：
     * 逐条 remember 会触发多次整表写盘，而恢复是一次性动作。
     */
    fun mergeAll(incoming: List<DoneNote>, at: Long = now()): List<DoneNote> {
        synchronized(lock) {
            notes = DoneLibrary.merge(notes, incoming, at)
        }
        persist()
        return snapshot()
    }

    /**
     * 忘掉某一类（判据库页面上的「忘掉这一类」）。
     *
     * 与 [clear] 分开存在，因为需求不同：某一类的提示过时了（App 改版后那句话不再出现），
     * 用户只想丢掉这一类；全清会把另外六类的经验一起抹掉，而他下次遇到同类任务时
     * 仍然希望被提醒。
     *
     * 只按 id 精确匹配：任务类是我们自己判出来的有限集合，不需要模糊匹配，
     * 匹配错了会删掉用户没想删的记录。
     */
    fun forget(task: String): List<DoneNote> {
        synchronized(lock) { notes = notes.filter { it.task != task } }
        persist()
        return snapshot()
    }

    /** 清空（备份恢复前的一键重置与设置页用）。 */
    fun clear() {
        synchronized(lock) { notes = emptyList() }
        persist()
    }

    private fun load() {
        val parsed = runCatching {
            if (file.exists()) json.decodeFromString<List<DoneNote>>(file.readText()) else null
        }.getOrNull() ?: return
        synchronized(lock) { notes = parsed.take(DoneLibrary.MAX_NOTES) }
    }

    /**
     * 原子写。失败不让主流程崩：记不住一条判据，远没有「因为记判据把对话打挂」严重。
     * 与 `PitBook.persist` 同一个取舍。
     */
    private fun persist() {
        val payload = runCatching { json.encodeToString(snapshot()) }.getOrNull() ?: return
        runCatching { AtomicJsonFile.write(file, payload) }
    }

    companion object {
        /** 与坑图同一种序列化配置：多出来的字段忽略，将来加字段不会让老文件读不出来。 */
        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }
    }
}
