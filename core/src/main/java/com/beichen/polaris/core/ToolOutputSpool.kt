package com.beichen.polaris.core

import java.io.File
import java.io.FileOutputStream

/**
 * 工具结果「截断即丢」的补救：超长结果把**完整全文**留在本机工作区隐藏目录，
 * 回喂给模型的省略提示里写明路径，模型需要细节时用现成的 `read_file` 按
 * `offset/limit` 取回（零新工具、零新依赖，纯 JDK）。
 *
 * ## 为什么是「留一份」而不是「全塞进上下文」
 *
 * `truncateToolResult` 超 24k 字符时保头保尾、中间省略；旧提示叫模型「改用分页参数
 * （如 read_file 的 offset/limit）」，可 `shell_run` / 网页抓取 / 搜索结果根本没有分页参数，
 * 截掉的那段就永久没了，模型只能重跑一次同样的命令或放弃。现在截断同时把原文落到
 * `<workspace>/.tool-output/out-<时间戳>-<序号>.txt`，想追问细节就 `read_file` 读它，
 * 不想看就只付那一行提示。
 *
 * ## 边界
 *
 * - 目录名以 `.` 开头：`WorkspaceStore.listTree` 跳过隐藏项，所以工作区文件树、检查点快照
 *   都看不见它，也不会把它打进用户文件列表。
 * - 只在本地：文件在应用私有工作区；发往模型前仍由统一打码链路处理，落盘的是工具原始输出
 *   （读回要逐字节一致，否则读代码 / 日志会缺字）。
 * - 双上限防写爆盘：单条超过 [maxEntryChars] 不落盘（退回旧省略提示）；保留 [maxFiles] 份、
 *   总共不超过 [maxTotalBytes] 字节、超过 [ttlMs] 的旧档先删；只删自己命名规则内的文件。
 * - 写盘失败（目录被占、磁盘满）不抛给调用方：`keep` 返回 null，调用方退回旧提示。
 *
 * 纯 JVM：只依赖 `java.io.File`，可在 JVM harness 里裸测；时钟可注入。
 */
class ToolOutputSpool(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxFiles: Int = MAX_FILES,
    private val ttlMs: Long = TTL_MS,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
    private val maxEntryChars: Int = MAX_ENTRY_CHARS,
    private val dirName: String = DIR_NAME,
) {
    private val lock = Any()
    private var seq = 0

    /**
     * 把 [text] 的完整内容落到本目录，返回**相对工作区**的路径（`<dirName>/out-…txt`），
     * 失败或超单条上限返回 null。同一毫秒多次调用靠序号区分，绝不覆盖旧档。
     */
    fun keep(text: String): String? {
        if (text.length > maxEntryChars) return null
        if (text.toByteArray(Charsets.UTF_8).size > maxTotalBytes) return null
        val now = clock().coerceAtLeast(0L)
        return synchronized(lock) {
            runCatching {
                if (dir.exists() && !dir.isDirectory) return null
                if (!dir.exists() && !dir.mkdirs()) return null
                val stamp = now.toString().padStart(13, '0')
                var file: File
                do {
                    seq++
                    file = File(dir, "out-$stamp-$seq.txt")
                } while (file.exists())
                if (!writeAtomic(file, text)) return null
                pruneLocked(now)
                if (!file.isFile) return null
                "$dirName/${file.name}"
            }.getOrNull()
        }
    }

    /** 目录里当前属于本存档的文件数（测试 / 诊断用）。 */
    fun count(): Int = synchronized(lock) {
        dir.listFiles()?.count { it.isFile && stampOf(it.name) != null } ?: 0
    }

    /**
     * 清理旧档：先删超过 [ttlMs] 的，再按文件名（时间戳 + 序号）从旧到新删到
     * 数量 ≤ [maxFiles]、总字节 ≤ [maxTotalBytes]。只动 `out-<13位时间戳>-<序号>.txt`。
     */
    private fun pruneLocked(now: Long) {
        val files = dir.listFiles()?.filter { it.isFile && stampOf(it.name) != null }
            ?.sortedBy { it.name } ?: return
        val kept = ArrayList<File>(files.size)
        for (f in files) {
            val ts = stampOf(f.name) ?: continue
            if (now - ts > ttlMs) f.delete() else kept.add(f)
        }
        while (kept.size > maxFiles) {
            kept.removeAt(0).delete()
        }
        var total = kept.sumOf { it.length() }
        while (total > maxTotalBytes && kept.isNotEmpty()) {
            val victim = kept.removeAt(0)
            total -= victim.length()
            victim.delete()
        }
    }

    private fun writeAtomic(file: File, text: String): Boolean = runCatching {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (tmp.renameTo(file)) true else {
            tmp.delete()
            false
        }
    }.getOrDefault(false)

    companion object {
        /** 工作区里的隐藏子目录名。 */
        const val DIR_NAME: String = ".tool-output"
        /** 最多保留几份完整结果。 */
        const val MAX_FILES: Int = 40
        /** 旧档保留时长：24 小时。 */
        const val TTL_MS: Long = 24L * 60 * 60 * 1000
        /** 全部存档的字节上限。 */
        const val MAX_TOTAL_BYTES: Long = 8L * 1024 * 1024
        /** 单条文本的字符上限（再大不落盘，直接退回旧提示）。 */
        const val MAX_ENTRY_CHARS: Int = 1_000_000

        private val NAME = Regex("^out-(\\d{13})-\\d+\\.txt$")

        /** 文件名里的时间戳；不是本存档命名的文件返回 null。 */
        internal fun stampOf(name: String): Long? =
            NAME.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()
    }
}

/**
 * [truncateToolResult] 的进程级存档点：启动装配工具表时指向 `<workspace>/.tool-output`，
 * 之后任一截断（主循环 / 子代理 / 技能桥）都自动落一份完整结果，无需逐处传参。
 *
 * 没装（单测 / 旧 harness）时 [current] 为 null，省略提示与改造前逐字节相同。
 */
object ToolResultSpill {
    @Volatile
    private var spool: ToolOutputSpool? = null

    fun install(spool: ToolOutputSpool?) {
        this.spool = spool
    }

    /** 指向工作区隐藏目录 `<workspace>/.tool-output`。 */
    fun installForWorkspace(workspace: File) {
        spool = ToolOutputSpool(File(workspace, ToolOutputSpool.DIR_NAME))
    }

    fun current(): ToolOutputSpool? = spool

    /** 测试 / 重置用（登记在 AppGraph）：断开存档点（不删已落盘的文件）。 */
    fun reset() {
        spool = null
    }
}
