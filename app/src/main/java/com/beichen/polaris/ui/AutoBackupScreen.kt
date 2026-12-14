package com.beichen.polaris.ui

import android.app.Application
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.backup.AutoBackupRunner
import com.beichen.polaris.backup.AutoBackupStore
import com.beichen.polaris.core.backup.AutoBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自动备份（§11.21.8 ① 的最后一格：从「能带过去」到「一直在那儿」）。
 *
 * ## 为什么值得单独一页
 *
 * 它改变的不是「能不能备份」，而是**用户需要记得的事少了一件**。备份真正的用户
 * 是「手机丢了的那个人」，而那时他已经没法打开这个 App 去点导出。放在设置的一行里
 * 说不清「写到哪、留几份、失败了怎么办」，而这三件恰好都是「以为有、其实没有」的源头。
 *
 * ## 四条文案决定
 *
 * 1. **必须说清写到哪个目录**。用户选完就忘，三个月后要恢复时根本不知道去哪个 App 找。
 * 2. **必须说清「不是我们同步的」**。同步是云盘 App 做的；写成「自动同步到云端」，
 *    用户会以为某个环节失败时我们能补——我们看不到那一段。
 * 3. **失败必须显示在页面上，不能只留一句 toast**。toast 一闪而过，而这类失败
 *    往往发生在用户不看屏幕的时候（切后台触发）。
 * 4. **关掉不等于删文件**。开关只停写入；目录里已有的包是用户的，删不删由他决定。
 */
@Composable
fun AutoBackupScreen() {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as Application
    val scope = rememberCoroutineScope()

    // 页面自己的状态：这一页不进 ChatViewModel（那边每个字段都要过行数冻结），
    // 而它读的本来就是单例，没有需要跨页共享的中间态。
    var state by remember { mutableStateOf(AutoBackupStore.of(ctx.filesDir)) }
    var busy by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    val now = remember { System.currentTimeMillis() }

    fun reload() {
        state = AutoBackupStore.of(ctx.filesDir)
    }

    val pickDir = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val tree = result.data?.data ?: return@rememberLauncherForActivityResult
        val persisted = AutoBackupRunner.attach(app, tree)
        reload()
        lastResult = if (persisted) {
            "已选好目录，之后每次有改动会在退到后台时自动备份一次"
        } else {
            // 与背景图那次同一条：个别 ROM 不给持久授权。不拦用户，但别让他以为万无一失。
            "已选好目录。这台手机上授权可能不持久——重启后如果不再备份，回来重选一次"
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "选一个目录，北辰会在这里留几份最近的完整备份。目录可以就是某个云盘 App " +
                "的同步文件夹——上传由那个 App 做，北辰不联网、也不知道云端发生了什么。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        AkGroup(
            title = "自动备份",
            description = AutoBackup.summary(state, now)
        ) {
            AkListItem(
                icon = Icons.Outlined.CloudUpload,
                title = "开启自动备份",
                description = if (state.enabled) "退到后台时，有改动才写一份" else "关着：不会自动备份",
                trailing = {
                    AkSwitch(checked = state.enabled, onCheckedChange = { on ->
                        if (on && state.treeUri.isNullOrBlank()) {
                            // 先选目录再开：先开后选会出现一段「开着但没地方写」，
                            // 状态行会显示「还没选目录，等于没开」——用户以为开关是坏的。
                            pickDir.launch(treeIntent())
                        } else {
                            AutoBackupRunner.setEnabled(app, on)
                            reload()
                            lastResult = null
                        }
                    })
                }
            )
            AkListItem(
                icon = Icons.Outlined.Folder,
                title = if (state.treeUri.isNullOrBlank()) "选择备份目录" else "换一个目录",
                description = state.treeUri?.let { shortTree(it) } ?: "还没选，选了才会开始备份",
                onClick = { pickDir.launch(treeIntent()) }
            )
            AkListItem(
                icon = Icons.Outlined.CloudUpload,
                title = if (busy) "正在备份…" else "立即备份一次",
                description = "不用等退到后台",
                enabled = !busy && !state.treeUri.isNullOrBlank(),
                onClick = {
                    busy = true
                    lastResult = null
                    scope.launch {
                        // runNow 内部已经把业务异常变成 Failed，这里再兜一层是因为
                        // busy 是界面状态：协程真抛出去（OOM、取消），按钮会永远停在
                        // 「正在备份…」——那比报错更像坏了。
                        val r = runCatching {
                            withContext(Dispatchers.IO) { AutoBackupRunner.runNow(app) }
                        }.getOrElse { AutoBackupRunner.RunResult.Failed("备份失败：${it.message}") }
                        lastResult = when (r) {
                            is AutoBackupRunner.RunResult.Ok ->
                                "已备份 ${AutoBackup.sizeText(r.bytes)}，目录里现在 ${r.kept} 份"
                            is AutoBackupRunner.RunResult.Skipped -> "没有备份：${r.why}"
                            is AutoBackupRunner.RunResult.Failed -> r.text
                        }
                        busy = false
                        reload()
                    }
                }
            )
        }

        lastResult?.let { text ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp),
                color = if (state.lastError != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(22.dp))
        Text(
            text = "只保留最近 ${AutoBackup.MAX_KEEP} 份（文件名以 beichen-auto- 开头）。" +
                "目录里你自己的文件不会被删。备份包含会话、记忆、踩坑记录、偏好与做完的样子，" +
                "不含 API Key——换机恢复后要重填。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "关掉这个开关不会删掉目录里已有的备份——那些文件是你的。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(32.dp))
    }
}

/**
 * 系统目录选择器。
 *
 * 两个 flag 一个都不能少：`ACTION_OPEN_DOCUMENT_TREE` 返回的是「树」授权，
 * 少了 persistable 那一项，`takePersistableUriPermission` 在部分 ROM 上会直接抛。
 */
private fun treeIntent(): Intent =
    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
    }

/**
 * 目录 URI 给人看的样子。
 *
 * 不原样打印：`content://com.android.externalstorage.documents/tree/primary%3ADownload`
 * 对用户没有意义，而他真正要判断的是「这是不是那个云盘文件夹」——那靠结尾那段。
 * 解不出就显示最后一段原文，不编一个好看的名字。
 */
private fun shortTree(uri: String): String {
    val tail = uri.substringAfterLast("%3A").substringAfterLast('/').ifBlank { uri }
    val decoded = runCatching { java.net.URLDecoder.decode(tail, "UTF-8") }.getOrDefault(tail)
    return "…/$decoded"
}
