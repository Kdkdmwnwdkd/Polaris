package com.beichen.polaris.core.workspace

import com.beichen.polaris.core.io.AtomicJsonFile
import java.io.File

/**
 * 单文件版本备份（B 批）：Agent 每次写文件前，自动把**将要被覆盖的那一个文件**的旧内容留一份。
 *
 * ## 为什么不用 CheckpointStore
 * [CheckpointStore] 是整目录快照——语义是「我手动点了个检查点」，用于人工回滚。
 * 但 Agent 的写路径是自动的、连续的、高频的：`write_file` / `edit_file` 可能一秒钟
 * 调用十几次。整目录快照每次都要复制整个工作区，开销和磁盘占用都不可接受。
 *
 * 所以这里做**粒度相反**的版本：只备份「本次要动的那个文件」。
 * - 写新文件 → 记录「此前不存在」，回滚即删除该文件；
 * - 改旧文件 → 记录旧内容，回滚即写回旧内容。
 *
 * 这是「编辑自动 checkpoint」的形态：**每次改动都有一个
 * 可撤销的落点**，而不是让用户自己记得手动拍快照。
 *
 * ## 目录布局
 * ```
 * <filesDir>/file_backups/
 *   ├── <id>.meta            # id / relPath / 时间 / 是否原本存在 / 字节数
 *   └── <id>/                # 旧内容副本（文件名与 relPath 一致，保留子目录结构）
 * ```
 *
 * 纯文件操作、无 Android 依赖，可被 JVM harness 直接断言。
 */
class FileBackupStore(
    private val root: File,
    private val workspace: File,
    /** 错误回调（默认吞掉——备份是兜底，失败不该影响写入）。 */
    private val onError: (String) -> Unit = {},
    /**
     * 保留条数上限：超出后自动清理最旧的。
     *
     * 为什么做成构造参数：原来是 `prune(keep = 50)` 的默认值，但**全仓库没有任何地方调用它**
     * ——备份从写入那天起就没被清理过，一直无限增长。用户如果频繁让 Agent 改文件，
     * 备份目录能涨到几百 MB 且全是垃圾。
     *
     * 现在由 [FileBackupStoreFactory] 从设置读（默认 50），并在写入路径上定期触发。
     */
    private val keep: Int = DEFAULT_KEEP,
    /**
     * 写回之后的比对函数（默认按字节比，见 [sameContentDefault]）。
     *
     * 做成可注入，是为了让「写回校验不通过」这条分支**能被测到**：在正常文件系统上
     * `copyTo` 要么成功要么抛异常，几乎造不出「写完了但内容不对」——可那恰恰是
     * 磁盘满、被截断、写到一半被杀时的真实形态。注入一个恒 false 的比对方，
     * 验的是规则本身：**校验不过就必须报失败，不许报成功**。
     */
    private val contentEquals: (File, File) -> Boolean = ::sameContentDefault
) {

    /**
     * 一次备份的元信息。
     *
     * @param seq 同毫秒内的递增序号，用于在时间戳相同的备份之间**稳定**排序。
     *   没有它，[list] 对同毫秒备份的先后顺序就是不确定的，而 [restoreFile]
     *   恰恰依赖严格的「从新到旧」顺序（见该函数的说明）。
     */
    data class Backup(
        val id: String,
        val relPath: String,
        val timeMs: Long,
        val existedBefore: Boolean,
        val sizeBytes: Long,
        val seq: Int = 0,
        /**
         * 这条备份是哪来的：[KIND_WRITE] = 写之前自动留的；[KIND_UNDO] = 回滚之前留的。
         *
         * 分开记的原因在 [restoreDetailed] 的注释里：回滚前必须给「现在的样子」留一份，
         * 否则点错一次就永久丢掉改动；但如果两种备份混在一起，`restoreFile` 会把
         * 撤销副本也当成一个历史落点去恢复，界面上的「改过几次」也变成假的。
         */
        val kind: String = KIND_WRITE
    )

    /** 进程内序号状态：[nextSeq] 的落点。见 companion object 中的全局计数。 */

    /** 距上次清理已写入的次数（见 [backupBeforeWrite] 末尾的定期清理）。 */
    private var writesSincePrune = 0

    init {
        runCatching { root.mkdirs() }
    }

    /**
     * 在写入 [relPath] 之前调用：备份该文件的当前内容。
     *
     * 幂等性：同一文件连续被写多次会产生多条备份（历史链条完整）。
     * 回滚时按时间倒序取最近一条即可回到「上一步」的状态。
     *
     * @param relPath 相对工作区的路径（与 write_file / edit_file 的 path 参数同源）
     * @param kind 备份来源（写前 / 回滚前），见 [Backup.kind]
     * @return 新建的备份 id；失败返回 null（**不阻断写入**——备份是兜底，不是前置条件）
     */
    fun backupBeforeWrite(relPath: String, kind: String = KIND_WRITE): String? = runCatching {
        val safeRel = sanitizeRel(relPath) ?: return null
        val target = File(workspace, safeRel)
        // 目标逃出工作区 → 不备份（也不该发生，resolve() 已经拦过）
        if (!target.canonicalPath.startsWith(workspace.canonicalPath + File.separator)) return null

        val ts = System.currentTimeMillis()
        // id 必须**唯一**。
        //
        // 早期实现只用「时间戳 + 相对路径」，但同一毫秒内对同一文件的连续写入
        // （Agent 批量改文件时很常见）会算出**完全相同的 id**——后一条备份的 meta
        // 直接覆盖前一条，旧内容副本也被写进同一个目录，于是「改了三次只剩一条备份」，
        // 批量回滚退不干净、而且是静默的（少了一条备份，但界面看不出异常）。
        //
        // 加一个单调递增的序号兜底：同一毫秒内的多次备份也不会撞。
        val seq = nextSeq(ts)
        val id = "${ts}_${seq}_${safeRel.replace(Regex("[^A-Za-z0-9._-]"), "_").take(60)}"
        val existed = target.isFile
        val size = if (existed) target.length() else 0L

        if (existed) {
            // 旧内容存进 <id>/ 目录，保持相对路径结构，避免同名文件互相覆盖
            val backupFile = File(File(root, id), safeRel)
            backupFile.parentFile?.mkdirs()
            target.copyTo(backupFile, overwrite = true)
        } else {
            File(root, id).mkdirs()
        }

        // 原子写：meta 写坏 = [list] 里少一条备份，而备份文件本身还在，
        // 用户看到的是「这条改动的备份没了」。备份是回滚的唯一依据，不能靠运气。
        AtomicJsonFile.write(
            File(root, "$id.meta"),
            buildString {
                appendLine("relPath=$safeRel")
                appendLine("timeMs=$ts")
                appendLine("seq=$seq")
                appendLine("existedBefore=$existed")
                appendLine("sizeBytes=$size")
                appendLine("kind=$kind")
            },
            keepBackup = false
        )
        id
    }.onFailure { onError("备份失败（不阻断写入）：${it.message}") }.getOrNull()
        .also {
            // 定期清理：每 [PRUNE_EVERY] 次写入扫一次目录。
            //
            // 不每次 prune 的原因：prune 要 listFiles 遍历 + 读每个 .meta，单次几十条还行，
            // 但 Agent 连续改文件时一秒能写十几次，每次都扫就是白白拖慢写入路径。
            // 每 20 次清理一次，最坏情况多留 19 条，完全可以接受。
            if (it != null && ++writesSincePrune >= PRUNE_EVERY) {
                writesSincePrune = 0
                runCatching { prune(keep) }
            }
        }

    /**
     * 回滚一次备份：把该备份记录的旧内容写回工作区。
     *
     * 备份时文件原本不存在 → 回滚即**删除**当前文件（撤销「新建」）。
     *
     * @return 成功返回 true。**只有回读校验通过才算成功**——见 [restoreDetailed]。
     */
    fun restore(id: String): Boolean = restoreDetailed(id) == RestoreResult.OK

    /**
     * 回滚一次备份，并把**失败原因**带出来（2026-12-09，总表 §11.21.3）。
     *
     * ## 修的两个「装成功」
     *
     * 1. **删除失败也报成功。** 原实现 `if (target.exists()) target.delete()` 不看返回值，
     *    接着 `return true`。目标是被占用、是目录、权限不足时，文件还在，界面却弹「已回滚」。
     * 2. **写回失败也报成功。** `copyTo` 之后直接 `true`。磁盘满、文件被另一个进程占着、
     *    只读挂载，都可能写了个半截或根本没写。备份是唯一依据，它说「已还原」而实际没有，
     *    用户会以为改动没了——然后继续在错的状态上干活。
     *
     * 所以现在两道校验：删除后确认真的不存在；写回后按块比对内容（不整份读进内存，
     * 见 [sameContentDefault]）。
     *
     * ## 为什么回滚前要先留一份
     *
     * 「撤销」本身也是一种改动。用户在编辑器里点「回滚」点错了——那一版就永久没了：
     * 备份是根据「写之前的内容」造的，写回之后磁盘上再没有任何地方存着刚被覆盖掉的内容。
     * 于是「撤销」不可撤销，这跟 §11.21.3 要求的那句「气泡写着撤销，按下去就必须真能还原」
     * 刚好相反。
     *
     * 所以回滚前先给**当前内容**造一条 [KIND_UNDO] 备份：想反悔就用它再回滚一次。
     * 代价是每次回滚多一条备份（保留上限仍是 [keep]，会被 [prune] 正常淘汰）。
     *
     * @param keepCurrent 回滚前是否给当前内容留副本。批量回滚（[restoreFile]）只在整组
     *   开始时留一次——每步都留会造出一串中间态垃圾，而用户想反悔的只有「整组回滚前」那一刻。
     */
    fun restoreDetailed(id: String, keepCurrent: Boolean = true): RestoreResult = runCatching {
        val meta = File(root, "$id.meta")
        if (!meta.isFile) return@runCatching RestoreResult.NO_BACKUP
        val props = meta.readLines()
            .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
            .associate { it[0] to it[1] }
        val relPath = sanitizeRel(props["relPath"] ?: return@runCatching RestoreResult.NO_BACKUP)
            ?: return@runCatching RestoreResult.PATH_ESCAPE
        val existed = props["existedBefore"]?.toBooleanStrictOrNull()
            ?: return@runCatching RestoreResult.NO_BACKUP
        val target = File(workspace, relPath)
        if (!target.canonicalPath.startsWith(workspace.canonicalPath + File.separator)) {
            return@runCatching RestoreResult.PATH_ESCAPE
        }

        // 先留「现在的样子」：回滚点错了还能回来。
        // 只在目标确实是普通文件时留——文件不存在时留一条「原本不存在」的备份没有意义。
        if (keepCurrent && target.isFile) backupBeforeWrite(relPath, KIND_UNDO)

        if (!existed) {
            // 原本不存在 → 撤销创建。删除必须看结果：失败时文件还在，界面不能说「已回滚」。
            if (target.exists() && !target.delete()) return@runCatching RestoreResult.DELETE_FAILED
            return@runCatching if (target.exists()) RestoreResult.DELETE_FAILED else RestoreResult.OK
        }
        val src = File(File(root, id), relPath)
        if (!src.isFile) return@runCatching RestoreResult.COPY_FAILED
        target.parentFile?.mkdirs()
        val copied = runCatching { src.copyTo(target, overwrite = true) }.isSuccess
        if (!copied) return@runCatching RestoreResult.COPY_FAILED
        if (!contentEquals(target, src)) return@runCatching RestoreResult.VERIFY_FAILED
        RestoreResult.OK
    }.getOrElse { RestoreResult.COPY_FAILED }

    /**
     * 回滚结果。[OK] 之外的每一档都要能在界面上说成一句人话——「回滚失败」四个字
     * 既不能告诉用户文件现在是什么状态，也不能告诉他下一步该怎么办。
     */
    enum class RestoreResult {
        OK,
        /** 备份记录不在了（被 [prune] 清掉、或 meta 被删）。 */
        NO_BACKUP,
        /** 记录指向工作区之外（手改过 meta）。 */
        PATH_ESCAPE,
        /** 备份内容读不出，或写回失败（磁盘满 / 被占用 / 只读）。 */
        COPY_FAILED,
        /** 写回后回读比对不一致：文件可能是半截。 */
        VERIFY_FAILED,
        /** 撤销「新建」时删不掉（被占用 / 不是普通文件）。 */
        DELETE_FAILED;

        val ok: Boolean get() = this == OK

        /** 给用户看的一句话（编辑器直接拿去弹 Toast）。 */
        fun label(): String = when (this) {
            OK -> "已回滚"
            NO_BACKUP -> "找不到这份备份，可能已被自动清理"
            PATH_ESCAPE -> "备份记录指向工作区之外，已拒绝写回"
            COPY_FAILED -> "备份内容读不出或写回失败（文件可能被占用）"
            VERIFY_FAILED -> "写回后校验不一致，文件可能只写了一半"
            DELETE_FAILED -> "删不掉这个文件（可能被占用，或它不是一个普通文件）"
        }
    }

    /** 列出全部备份，按时间倒序（最近的在最前）。 */
    fun list(): List<Backup> {
        val metas = root.listFiles { f -> f.name.endsWith(".meta") } ?: return emptyList()
        return metas.mapNotNull { mf ->
            runCatching {
                val id = mf.name.removeSuffix(".meta")
                val props = mf.readLines()
                    .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
                    .associate { it[0] to it[1] }
                Backup(
                    id = id,
                    relPath = props["relPath"] ?: "",
                    timeMs = props["timeMs"]?.toLongOrNull() ?: 0L,
                    existedBefore = props["existedBefore"]?.toBooleanStrictOrNull() ?: false,
                    sizeBytes = props["sizeBytes"]?.toLongOrNull() ?: 0L,
                    seq = props["seq"]?.toIntOrNull() ?: 0,
                    // 老记录没有这个字段（2026-12-09 之前落的）→ 一律当写前备份：
                    // 那些记录确实是 write_file / edit_file 造的。
                    kind = props["kind"] ?: KIND_WRITE
                )
            }.getOrNull()
        }.filter { it.relPath.isNotEmpty() }
            // 复合排序：先时间倒序，时间相同再按 seq 倒序。
            //
            // 只按 timeMs 排是不够的——同一毫秒内的多条备份（Agent 连续改同一个文件
            // 很常见）时间戳完全相同，而 Kotlin 的 sortedBy 是**稳定**排序，
            // 相同 key 会保留 listFiles() 的原始顺序，而那个顺序是文件系统决定的、
            // 完全不确定的。于是同毫秒备份的「谁更新」就随机了，而 [restoreFile]
            // 要求严格倒序恢复，顺序一乱就会退不干净。
            .sortedWith(compareByDescending<Backup> { it.timeMs }.thenByDescending { it.seq })
    }

    /** 某文件的最近一条备份（回滚「上一步」用）。 */
    fun latestFor(relPath: String): Backup? =
        list().firstOrNull { it.relPath == relPath }

    /**
     * 这份备份现在还能不能真的回滚（§11.21.3 ③ 跨会话撤销用）。
     *
     * 两个都要在：`<id>.meta` 是记录，`<id>/` 是内容。只判 meta 会在「内容被清、
     * meta 留下」时报「可撤」，按下去 `restoreDetailed` 返回 `COPY_FAILED`——
     * 按钮写着能撤、实际不能，比不给更坏（和「没副本不给按钮」同一条口径）。
     *
     * id 来自磁盘上的撤销记录：用户改不了应用私有目录，但记录可能被写坏。
     * 含路径分隔符或 `..` 的 id 一律不认——`File(root, "../x.meta")` 会逃出备份目录，
     * 那是另一类问题（[restoreDetailed] 已有同类防护，这里只是不让它成为「存在」的假证据）。
     */
    fun has(id: String): Boolean {
        if (id.isBlank() || id.contains("..") || id.any { it == '/' || it == '\\' }) return false
        return File(root, "$id.meta").isFile && File(root, id).isDirectory
    }

    /**
     * 同一文件的多个备份归为一组（C 批）。
     *
     * Agent 改一个文件常常连改好几轮，备份就是好几条。用户视角关心的是
     * 「这个文件被我改了几次、能一次性退回去吗」，而不是一长串平铺的条目。
     *
     * 组内按时间**倒序**（最近的在最前），与 [list] 的全局顺序一致。
     */
    data class FileGroup(
        val relPath: String,
        /** 该文件的全部备份，按时间倒序。 */
        val backups: List<Backup>
    ) {
        /** 最近一次改动的时间。 */
        val latestTimeMs: Long get() = backups.firstOrNull()?.timeMs ?: 0L

        /** 最近一次改动的序号（与 [latestTimeMs] 一起用于组的稳定排序）。 */
        val latestSeq: Int get() = backups.firstOrNull()?.seq ?: 0

        /** 改动次数（= 备份条数）。 */
        val changeCount: Int get() = backups.size
    }

    /**
     * 按文件分组列出备份，组间按最近改动时间倒序。
     *
     * 纯函数性质：同一 relPath 的所有备份必然聚到同一组。
     */
    fun grouped(): List<FileGroup> {
        val byPath = list()
            .groupBy { it.relPath }
            // 组内沿用 list() 已经排好的顺序（时间倒序 + seq 倒序）。
            // groupBy 保序，所以这里无需再排一次——再排反而可能丢掉 seq 的次序。
        return byPath.entries
            .map { (path, bs) -> FileGroup(path, bs) }
            .sortedWith(compareByDescending<FileGroup> { it.latestTimeMs }.thenByDescending { it.latestSeq })
    }

    /**
     * 批量回滚某文件的**全部**备份，把该文件退回到 Agent 第一次动它之前的状态。
     *
     * 关键：**必须按时间倒序逐条 restore**。
     *
     * 设文件原内容为 C0，Agent 依次写了 C1、C2、C3，对应备份 b1(before=C0)、
     * b2(before=C1)、b3(before=C2)。若正序恢复（b1→b2→b3），最终落盘的是 C2，
     * **退不干净**；倒序恢复（b3→b2→b1）最终落盘 C0，才真正「退到没动过」。
     *
     * @return 实际恢复的条数；0 表示该文件没有可回滚的备份
     */
    fun restoreFile(relPath: String): Int {
        // 只回滚「写前」备份。回滚前留的那份（[KIND_UNDO]）是给用户反悔用的，
        // 它不是历史落点：混进来会让「改过几次」变成假的，也会让整组回滚多退一步。
        val targets = list().filter { it.relPath == relPath && it.kind == KIND_WRITE }
        if (targets.isEmpty()) return 0
        // 整组回滚前留一次「现在的样子」（不是每步留——那会造出一串中间态垃圾，
        // 而用户想反悔的只有「整组回滚之前」那一刻）。
        backupBeforeWrite(relPath, KIND_UNDO)
        // list() 已按时间倒序，天然满足「从新到旧」逐条恢复
        var n = 0
        targets.forEach { b ->
            if (restoreDetailed(b.id, keepCurrent = false).ok) n++
        }
        return n
    }

    /**
     * 批量回滚**所有**文件的全部备份（一次性把工作区退回到 Agent 动手之前）。
     *
     * 每个文件内部各自倒序恢复；文件之间互不影响（不同 relPath）。
     *
     * @return 实际恢复的条数
     */
    fun restoreAll(): Int {
        var n = 0
        grouped().forEach { g -> n += restoreFile(g.relPath) }
        return n
    }

    /**
     * 一次备份与**当前文件**的差异（D 批 · 备份差异视图）。
     *
     * 语义：备份记录的是「这次写入**之前**的内容」，所以
     * `diff(备份内容 → 当前内容)` 展示的正是 **Agent 那一次改了什么**。
     *
     * @return null 表示备份不存在或读不出旧内容（新建文件的备份没有旧内容，
     *   这时返回一个「全部新增」的 diff 更贴切——见下面的处理）
     */
    data class BackupDiff(
        val id: String,
        val relPath: String,
        val lines: List<TextDiff.Line>,
        val stats: TextDiff.Stats,
        /** 当前文件已不存在（Agent 后来删掉了） */
        val currentMissing: Boolean
    )

    fun diffToCurrent(id: String): BackupDiff? = runCatching {
        val meta = File(root, "$id.meta")
        if (!meta.isFile) return null
        val props = meta.readLines()
            .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 } }
            .associate { it[0] to it[1] }
        val relPath = props["relPath"] ?: return null
        val existed = props["existedBefore"]?.toBooleanStrictOrNull() ?: return null

        // 备份时文件原本不存在（新建）→ 旧内容视为空
        val before = if (!existed) "" else {
            val src = File(File(root, id), relPath)
            if (!src.isFile) return null
            runCatching { src.readText() }.getOrNull() ?: return null
        }
        val target = File(workspace, relPath)
        val missing = !target.isFile
        val after = if (missing) "" else runCatching { target.readText() }.getOrDefault("")

        val lines = TextDiff.lines(before, after)
        BackupDiff(id, relPath, lines, TextDiff.stats(before, after), missing)
    }.getOrNull()

    /** 删除一条备份。 */
    fun delete(id: String): Boolean = runCatching {
        File(root, id).deleteRecursively()
        File(root, "$id.meta").delete()
        true
    }.getOrDefault(false)

    /**
     * 清理超出上限的旧备份（保留最近 [keep] 条）。
     *
     * @param keep ≤ 0 表示**不清理**（用户明确要全留）。这里必须显式挡住，
     *   否则 `all.size <= 0` 恒不成立，会把所有备份删光——一个参数写错就清空全部历史。
     */
    fun prune(keep: Int = DEFAULT_KEEP): Int {
        if (keep <= 0) return 0
        val all = list()
        if (all.size <= keep) return 0
        var removed = 0
        all.drop(keep).forEach {
            if (delete(it.id)) removed++
        }
        return removed
    }

    /**
     * 相对路径安全化：拒绝绝对路径与 .. 穿越，返回 null 表示非法。 */
    private fun sanitizeRel(rel: String): String? {
        val t = rel.trim().replace('\\', '/')
        if (t.isEmpty()) return null
        if (t.startsWith("/")) return null
        val parts = t.split("/")
        if (parts.any { it == ".." }) return null
        return t
    }

    /**
     * 生成同一毫秒内的单调递增序号。
     *
     * 备份 id 里必须带一个不会重复的序号，否则同一毫秒内对同一文件的连续写入
     * 会算出完全相同的 id——后一条备份的 meta 直接覆盖前一条，旧内容副本也被写进
     * 同一个目录，于是「改了三次只剩一条备份」，批量回滚退不干净，**而且是静默的**
     * （界面上只是少了一条备份，看不出任何异常）。
     *
     * 规则：
     * - 时间戳前进 → 序号重置为 1（新的一毫秒从 1 开始）；
     * - 时间戳不变 → 序号 +1；
     * - 时间戳**倒退**（系统时钟被调整）→ 序号继续 +1，绝不复用。
     *
     * 第三条很关键：只按「相等就加一」判断，一旦时钟回拨就可能算出和历史重复的组合。
     */
    private fun nextSeq(ts: Long): Int = synchronized(SEQ_LOCK) {
        if (ts > lastSeqTs) {
            lastSeqTs = ts
            lastSeqValue = 1
        } else {
            lastSeqValue += 1
        }
        lastSeqValue
    }

    companion object {
        /** 默认目录名（备份仓落位）。 */
        const val DIR_NAME = "file_backups"

        /** 默认保留条数。 */
        const val DEFAULT_KEEP = 50

        /** 写前自动备份（write_file / edit_file 触发）。 */
        const val KIND_WRITE = "write"

        /** 回滚前留的副本：给「撤销」本身一次反悔机会。 */
        const val KIND_UNDO = "undo"


        /** 每写多少次触发一次清理（见 [backupBeforeWrite]）。 */
        private const val PRUNE_EVERY = 20

        /**
         * 全局序号状态。
         *
         * 放在 companion 里而不是实例字段里：备份目录可能被**多个 FileBackupStore
         * 实例**指向同一片磁盘（工厂缓存、界面重建、测试里另起实例都会发生），
         * 若每个实例各持一份计数器，两个实例在同一毫秒内各算一次 seq=1，
         * 照样会撞出相同的 id。放到全局就彻底堵死这条路。
         */
        private val SEQ_LOCK = Any()
        private var lastSeqTs = 0L
        private var lastSeqValue = 0
    }
}

/**
 * 默认的「写回是否成功」比对：先比长度，再**按块**比内容。
 *
 * 按块而不是整份读：这是回滚路径，用户可能刚让 Agent 改了一个 30MB 的日志文件，
 * 一次「撤销」不该把 60MB 读进堆里（架构守卫那条「无上限读取」也盯着这里）。
 * 长度不同已经能抓到绝大多数半写（截断、磁盘满），剩下的靠逐块比。
 *
 * 顶层函数而不是成员：构造参数的默认值不能引用 `this`，而默认比对器必须是默认值，
 * 否则调用方每处都要传。真正想验「校验失败会不会说失败」的测试可以注入自己的比对器。
 */
private fun sameContentDefault(a: File, b: File): Boolean {
    if (!a.isFile || !b.isFile) return false
    if (a.length() != b.length()) return false
    return runCatching {
        a.inputStream().use { ia ->
            b.inputStream().use { ib ->
                val ba = ByteArray(COPY_CHUNK_BYTES)
                val bb = ByteArray(COPY_CHUNK_BYTES)
                while (true) {
                    val na = ia.read(ba)
                    val nb = ib.read(bb)
                    if (na != nb) return@runCatching false
                    if (na <= 0) return@runCatching true
                    if (!java.util.Arrays.equals(ba, 0, na, bb, 0, nb)) return@runCatching false
                }
                @Suppress("UNREACHABLE_CODE")
                true
            }
        }
    }.getOrDefault(false)
}

/** 比对时的块大小：一次 64KB，跟流式复制的常用块一致。 */
private const val COPY_CHUNK_BYTES = 64 * 1024
