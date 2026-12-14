package com.beichen.polaris.backup

import com.beichen.polaris.core.backup.AutoBackup
import com.beichen.polaris.core.io.AtomicJsonFile
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 自动备份的策略与结果（[AutoBackup.State]）落盘。
 *
 * ## 为什么不是 SharedPreferences
 *
 * 它要存 URI、时间戳、上次的文件名与失败原因，字段会随版本增加。SharedPreferences
 * 加字段不难，但**没有原子替换**：写到一半被杀会留下一半旧值一半新值，而这些值
 * 里有一个是「上次成功时间」——它被写坏，界面就会说「三个月前」，而实际是刚备份过。
 * 用全仓统一的 [AtomicJsonFile]，最坏回到上一版，不会拿到半截。
 *
 * ## 为什么缓存
 *
 * 读点在设置页每帧（[summary]），写点只在一次备份结束。每次重读磁盘既慢又会在
 * 写入过程中读到旧值。按 filesDir 缓存一份，写成功后同步更新缓存。
 */
object AutoBackupStore {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var cached: Pair<String, AutoBackup.State>? = null

    /** 与撤销记录、判据库同一种布局：`files/auto-backup/state.json`。 */
    private fun fileOf(filesDir: File) = File(File(filesDir, DIR), "state.json")

    fun of(filesDir: File): AutoBackup.State {
        val key = filesDir.absolutePath
        cached?.let { (k, v) -> if (k == key) return v }
        return synchronized(this) {
            cached?.let { (k, v) -> if (k == key) return v }
            // isValid 交给解析器：主文件被写坏时回退 .bak，而不是把一个半截 JSON
            // 当成「用户从没设过」——那会让开关与目录突然回到默认，看着像设置丢了。
            val loaded = runCatching {
                AtomicJsonFile.readWithBackupOrNull(fileOf(filesDir)) { text ->
                    runCatching { json.decodeFromString<AutoBackup.State>(text) }.isSuccess
                }?.let { json.decodeFromString<AutoBackup.State>(it) }
            }.getOrNull() ?: AutoBackup.State()
            cached = key to loaded
            loaded
        }
    }

    /** 写回；返回是否落盘成功。失败也要更新内存缓存——否则界面显示的状态与实际不符。 */
    fun save(filesDir: File, state: AutoBackup.State): Boolean {
        val key = filesDir.absolutePath
        synchronized(this) { cached = key to state }
        return runCatching {
            AtomicJsonFile.write(fileOf(filesDir), json.encodeToString(AutoBackup.State.serializer(), state))
        }.getOrDefault(false)
    }

    /**
     * 丢缓存（`AppGraph` 一键重置与 harness 用）。**只丢缓存，不删文件**——
     * 与 `PitStore.reset` / `DoneLibraryStore.reset` 同一条：顺手删文件会把
     * 「重置测试环境」变成「用户设置没了」。
     */
    fun reset() {
        synchronized(this) { cached = null }
    }

    private const val DIR = "auto-backup"
}
