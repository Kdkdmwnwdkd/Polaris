package com.beichen.polaris.backup

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.AppScope
import com.beichen.polaris.core.backup.AutoBackup
import com.beichen.polaris.core.lifecycle.AppBackgroundHooks
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自动备份：把整包写进用户选的那个目录（§11.21.8 ① 的最后一格）。
 *
 * ## 为什么挂在「切到后台」上，而不是定时任务
 *
 * 备份的价值在「用户不再记得它」的时刻——换机、刷机、手机丢了。定时任务（WorkManager）
 * 在这台设备上已经被 W-17 用掉了，而且它最小周期 15 分钟、实际会被系统合并到几小时，
 * 语义不可预期。切后台是**确定的、免费的**信号：用户不再看它了，正是写盘最不打扰的时刻。
 * 加上 [AutoBackup.decide] 的最小间隔，切十次后台最多写一次。
 *
 * ## 为什么不是「连云盘」
 *
 * 这个 App 没有服务器。用户选的那个目录可以就是某个云盘 App 的同步目录——
 * 同步由云盘自己做，我们不碰网络、不碰账号。代价是我们只知道「写没写成功」，
 * 别的什么都不知道；所以失败必须记得住、说得清（[AutoBackup.failureText]）。
 *
 * ## 三条不能省的
 *
 * 1. **先记尝试再写**。进程若在写的过程中被杀，下次看到 `lastAttemptAt` 已更新，
 *    不会立刻重来；否则目录真的坏了时会变成每次切后台写一遍失败。
 * 2. **写之前校验持久授权**。重装、清除数据、云盘 App 卸载都会让授权失效，
 *    这时 createDocument 抛的异常类型因 ROM 而异，靠异常分类不如先查 `persistedUriPermissions`。
 * 3. **失败也要落盘**。只在内存里记失败，重启后界面又说「上次备份：3 天前」——
 *    用户会以为只是没到时间。
 */
internal object AutoBackupRunner {

    private const val TAG = "AutoBackup"

    /** 同一时刻只跑一次：快速切前后台会连着触发两次，写同一目录会互相踩。 */
    private val running = AtomicBoolean(false)

    sealed interface RunResult {
        data class Ok(val name: String, val bytes: Long, val kept: Int) : RunResult
        data class Skipped(val why: String) : RunResult
        data class Failed(val text: String) : RunResult
    }

    /**
     * 进程启动时装一次。owner 用本 object：它是单例，活到进程结束，
     * 被回收的只可能是 App 自己——那时也不需要备份了。
     */
    fun install(app: Application) {
        AppBackgroundHooks.register(this) { runSafely(app, "background") }
    }

    /** 切后台触发的入口：不阻塞主线程，失败只记日志（界面在下一次打开时读状态）。 */
    fun runSafely(app: Application, reason: String, force: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        AppScope.app.launch {
            try {
                when (val r = run(app, reason, force)) {
                    is RunResult.Ok -> AgentLogger.i(TAG, "已备份 ${r.name}（${AutoBackup.sizeText(r.bytes)}，保留 ${r.kept} 份）")
                    is RunResult.Skipped -> AgentLogger.i(TAG, "跳过：${r.why}")
                    is RunResult.Failed -> AgentLogger.w(TAG, "失败：${r.text}")
                }
            } catch (t: Throwable) {
                // run() 内部已经把业务异常变成 Failed；走到这里是记账本身失败（磁盘满等），
                // 不能再抛：这是后台钩子，抛出去只会变成一条没人看的线程异常。
                AgentLogger.w(TAG, "记账失败：${t.message}")
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * 用户在设置页点「立即备份一次」。返回结果给界面，不走日志。
     *
     * 调用方须在 IO 线程（界面用 `withContext(Dispatchers.IO)`）；这里同步跑完，
     * 因为用户点完就在等那句「已备份」。
     */
    fun runNow(app: Application): RunResult {
        if (!running.compareAndSet(false, true)) {
            return RunResult.Skipped("正在备份，稍等一下")
        }
        return try {
            run(app, "manual", force = true)
        } catch (t: Throwable) {
            RunResult.Failed(AutoBackup.failureText(AutoBackup.classify(t), t.message))
        } finally {
            running.set(false)
        }
    }

    /** 开启 / 关闭。关掉不清目录：那是用户的文件，关开关不等于删他的东西。 */
    fun setEnabled(app: Application, enabled: Boolean) {
        val st = AutoBackupStore.of(app.filesDir)
        AutoBackupStore.save(app.filesDir, st.copy(enabled = enabled))
    }

    /**
     * 绑定目录。**必须 take 持久授权**——临时授权在进程重启后失效，
     * 表现是「第一天好好的，第二天开始每天失败」。
     */
    fun attach(app: Application, tree: Uri): Boolean {
        val ok = runCatching {
            app.contentResolver.takePersistableUriPermission(
                tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }.isSuccess
        if (!ok) {
            // 个别 ROM 不允许持久化（与背景图那次同一条）：不拦绑定，本次会话仍能写，
            // 但要让用户知道重启后可能需要重选。
            AgentLogger.w(TAG, "持久授权失败，重启后可能需要重新选择目录")
        }
        val st = AutoBackupStore.of(app.filesDir)
        AutoBackupStore.save(
            app.filesDir,
            st.copy(treeUri = tree.toString(), enabled = true, lastError = null)
        )
        return ok
    }

    // —— 真正的活 ——

    private fun run(app: Application, reason: String, force: Boolean): RunResult {
        val filesDir = app.filesDir
        val now = System.currentTimeMillis()
        val state = AutoBackupStore.of(filesDir)
        val tree = state.treeUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: return RunResult.Skipped("没选目录")

        val stamp = AutoBackupSource.stamp?.invoke() ?: return RunResult.Skipped("备份数据还没准备好")
        when (val d = AutoBackup.decide(state, now, stamp, force)) {
            is AutoBackup.Decision.Skip -> return RunResult.Skipped(d.why)
            AutoBackup.Decision.Go -> Unit
        }

        // 先记「试过了」：写的过程中被杀，下次不会立刻重来。
        AutoBackupStore.save(filesDir, state.copy(lastAttemptAt = now))

        return try {
            if (!hasWritePermission(app, tree)) {
                throw SecurityException("no write permission on $tree")
            }
            val bytes = AutoBackupSource.compose?.invoke() ?: error("备份内容还没准备好")
            val name = AutoBackup.name(now)
            writeDocument(app, tree, name, bytes)
            // 清理：只删自己的旧份，且至少留一份（判定全在 AutoBackup.toDelete）。
            val entries = listEntries(app, tree)
            val doomed = AutoBackup.toDelete(entries.map { it.file }).toSet()
            var kept = entries.count { AutoBackup.isOurs(it.file.name) }
            for (e in entries) {
                if (e.file.name in doomed) {
                    runCatching { DocumentsContract.deleteDocument(app.contentResolver, e.uri) }
                        .onSuccess { kept-- }
                        .onFailure { AgentLogger.w(TAG, "删旧份失败：${e.file.name}（${it.message}）") }
                }
            }
            AutoBackupStore.save(
                filesDir,
                AutoBackupStore.of(filesDir).copy(
                    lastSuccessAt = now,
                    lastBytes = bytes.size.toLong(),
                    lastName = name,
                    lastError = null,
                    lastStamp = stamp,
                    kept = kept.coerceAtLeast(1),
                )
            )
            RunResult.Ok(name, bytes.size.toLong(), kept.coerceAtLeast(1))
        } catch (t: Throwable) {
            val text = AutoBackup.failureText(AutoBackup.classify(t), t.message)
            // 失败要落盘：只留内存里，重启后界面又会说「上次备份：3 天前」，用户不会去查。
            AutoBackupStore.save(filesDir, AutoBackupStore.of(filesDir).copy(lastError = text))
            RunResult.Failed(text)
        }
    }

    private fun hasWritePermission(app: Application, tree: Uri): Boolean =
        app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }

    private fun writeDocument(app: Application, tree: Uri, name: String, bytes: ByteArray) {
        val resolver = app.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree)
        )
        // 同名先删：时钟回拨或连点「立即备份」都可能撞出同一个文件名（精确到分钟）。
        // 只删自己命名规则内的，别的文件不碰。
        listEntries(app, tree).firstOrNull { it.file.name == name }?.let {
            runCatching { DocumentsContract.deleteDocument(resolver, it.uri) }
        }
        val doc = DocumentsContract.createDocument(resolver, parent, "application/zip", name)
            ?: error("无法在所选目录创建文件（目录可能只读）")
        resolver.openOutputStream(doc)?.use { it.write(bytes) }
            ?: error("无法写入所选文件")
    }

    private class Entry(val file: AutoBackup.File, val uri: Uri)

    private fun listEntries(app: Application, tree: Uri): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree,
            DocumentsContract.getTreeDocumentId(tree)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = ArrayList<Entry>()
        app.contentResolver.query(children, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                out += Entry(
                    AutoBackup.File(name, c.getLong(2), c.getLong(3)),
                    DocumentsContract.buildDocumentUriUsingTree(tree, id)
                )
            }
        }
        return out
    }
}

/**
 * 自动备份需要的两样东西，由 [com.beichen.polaris.ui.BackupUseCase] 在构造时装上。
 *
 * 为什么用「进程级探针」而不是把 store 全传进来：备份内容的组装只有一处定义
 * （`BackupUseCase.composeBytes`），它已经持有全部 store；再在这里造一套等于开第二个真相来源，
 * 而两份组装迟早不一致——那正是这一格最贵的坏法（自动备份恢复出来少东西）。
 *
 * 与 `CompletionNotifier.foregroundProbe` 同一种做法：方向是「有状态的一方 → 无状态的一方」，
 * 不形成环。
 */
internal object AutoBackupSource {
    @Volatile
    var compose: (() -> ByteArray)? = null

    @Volatile
    var stamp: (() -> String)? = null
}
