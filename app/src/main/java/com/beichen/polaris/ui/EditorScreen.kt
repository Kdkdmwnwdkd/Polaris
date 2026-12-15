package com.beichen.polaris.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.undo.UndoEligible
import com.beichen.polaris.core.undo.UndoOffer
import com.beichen.polaris.core.undo.UndoTake
import com.beichen.polaris.core.undo.UndoWindow
import com.beichen.polaris.core.workspace.CheckpointStore
import com.beichen.polaris.core.workspace.FileBackupStore
import com.beichen.polaris.core.workspace.FileBackupStoreFactory
import com.beichen.polaris.core.workspace.TextDiff
import com.beichen.polaris.core.workspace.WorkspaceStore
import kotlinx.coroutines.delay

/**
 * 编辑器页（调研文档「第 6 步：编辑器 + Git 检查点」直译）。
 *
 * 两态：列表态（工作区文件 + 检查点）↔ 编辑态（多行文本编辑 + 保存 / 检查点）。
 * 检查点用 [CheckpointStore] 目录快照实现（零依赖、离线安全，语义等价 git 检查点）。
 */
@Composable
fun EditorScreen(focusBackup: Boolean = false, onFocusConsumed: () -> Unit = {}) {
    val context = LocalContext.current

    var current by remember { mutableStateOf<String?>(null) }
    var editorText by remember { mutableStateOf("") }
    var dirty by remember { mutableStateOf(false) }
    var tree by remember { mutableStateOf(WorkspaceStore.listTree(context)) }
    var collapsed by remember { mutableStateOf(setOf<String>()) }
    var checkpoints by remember { mutableStateOf(CheckpointStore.list(context)) }
    var backupGroups by remember { mutableStateOf(FileBackupStoreFactory.default(context).grouped()) }
    // D 批：正在查看差异的备份（非 null 时弹层展示）
    var diffTarget by remember { mutableStateOf<FileBackupStore.BackupDiff?>(null) }
    var newName by remember { mutableStateOf("") }
    var cpLabel by remember { mutableStateOf("") }

    // §11.21.3 后半：保存 / 删除之后不问，直接做，但给一个真的能按的撤销气泡。
    // 窗口逻辑全在 core/undo（零 Android），这里只负责显示与倒计时。
    val undoWindow = remember { UndoWindow() }
    var undoOffer by remember { mutableStateOf<UndoOffer?>(null) }
    var undoNow by remember { mutableStateOf(System.currentTimeMillis()) }
    // 上一次撤销没成功 → 这次保存前先问一句（「退化成事前问」的落点）
    var askBeforeSave by remember { mutableStateOf(false) }
    // 编辑器里有未保存的修改时点撤销 → 先问一句，否则刚打的字会被静默吞掉
    var askBeforeUndo by remember { mutableStateOf(false) }

    fun refresh() {
        tree = WorkspaceStore.listTree(context)
        checkpoints = CheckpointStore.list(context)
        backupGroups = FileBackupStoreFactory.default(context).grouped()
    }

    /** 保存并开撤销窗口；供保存按钮与「上次没撤回来」的确认弹层共用。 */
    fun saveNow(file: String) {
        val store = FileBackupStoreFactory.default(context)
        // 保存前先留副本。
        //
        // 以前编辑器保存**根本不产生备份**（只有 agent 的 write_file 才走 backupHook），
        // 也就是说：用户在编辑器里手改一次、保存，上一版就永久没了，备份列表里也找不到。
        // 这里补上的正是那份缺失的副本——没有它，后面的「撤销」按钮就是个装饰。
        val before = store.backupBeforeWrite(file)
        if (!WorkspaceStore.write(context, file, editorText)) {
            Toast.makeText(context, "保存失败", Toast.LENGTH_SHORT).show()
            return
        }
        dirty = false
        refresh()
        // 传的是**动作**（"保存"），不是文件名：文件叫「支付记录.txt」不该被拦。
        val canUndo = UndoEligible.canOffer(
            text = "保存",
            outbound = false,
            localReversible = true,
            hasBackup = before != null
        )
        val offer = if (canUndo) undoWindow.offer(before, "保存 $file", System.currentTimeMillis()) else null
        undoOffer = offer
        if (offer == null) {
            // 没副本就不给按钮：给了也撤不回来，那才是骗人。
            Toast.makeText(context, "已保存 $file（没留到副本，撤不回来）", Toast.LENGTH_LONG).show()
        }
    }

    /** 真正执行一次撤销，并把五档结果分开说清。 */
    fun performUndo() {
        var result: FileBackupStore.RestoreResult? = null
        val taken = undoWindow.take(System.currentTimeMillis()) { id ->
            FileBackupStoreFactory.default(context).restoreDetailed(id).also { result = it }.ok
        }
        undoOffer = undoWindow.peek(System.currentTimeMillis())
        when (taken) {
            is UndoTake.Undone -> {
                // 内容回到旧版后必须重读，否则编辑器里显示的还是刚保存的那一版。
                current?.let { f -> editorText = WorkspaceStore.read(context, f) ?: "" }
                dirty = false
                refresh()
                Toast.makeText(context, "已撤销：${taken.label}", Toast.LENGTH_SHORT).show()
            }
            is UndoTake.Failed -> {
                val detail = result?.label()
                Toast.makeText(
                    context,
                    if (detail != null) "${taken.reason}（${detail}）" else taken.reason,
                    Toast.LENGTH_LONG
                ).show()
            }
            UndoTake.TooLate ->
                Toast.makeText(context, "已超过 15 秒，按保存处理", Toast.LENGTH_SHORT).show()
            UndoTake.Nothing -> Unit
        }
    }

    /** 点「撤销」的入口：编辑器有未保存修改时先问，避免把刚打的字一起吞掉。 */
    fun undoNowRun() {
        // 这跟「撤错对象」是同一类错——不报错，只是用户刚写的东西没了。
        if (dirty) {
            askBeforeUndo = true
            return
        }
        performUndo()
    }

    // 倒计时：每 200ms 推进一次，到点由 UndoWindow 自己置 EXPIRED，气泡随之消失。
    // key 用备份 id：新动作会让旧 effect 结束、新 effect 从头计时。
    LaunchedEffect(undoOffer?.backupId) {
        while (true) {
            val now = System.currentTimeMillis()
            undoNow = now
            val alive = undoWindow.peek(now)
            undoOffer = alive
            if (alive == null) break
            delay(200)
        }
    }

    // D 批：差异弹层放在最外层，与备份列表的嵌套层级解耦
    diffTarget?.let { d ->
        BackupDiffDialog(diff = d, onDismiss = { diffTarget = null })
    }

    if (askBeforeSave) {
        AkConfirmDialog(
            title = "上次撤销没成功",
            message = "上一版内容没能还原。这次保存会直接覆盖当前文件——先确认一下再继续。",
            confirmText = "仍然保存",
            onConfirm = {
                askBeforeSave = false
                undoWindow.acknowledge()
                current?.let { saveNow(it) }
            },
            onDismiss = { askBeforeSave = false }
        )
    }

    if (askBeforeUndo) {
        AkConfirmDialog(
            title = "撤销会丢掉刚改的内容",
            message = "你在保存之后又改过这个文件，还没保存。撤销会把它恢复成上一版——刚改的那段会没有。",
            confirmText = "丢弃并撤销",
            danger = true,
            onConfirm = {
                askBeforeUndo = false
                // 不在这里清 dirty：撤销成功会重读文件并自然清掉；
                // 撤销失败时那点未保存的修改还在编辑器里，脏标记也该留着。
                performUndo()
            },
            onDismiss = { askBeforeUndo = false }
        )
    }

    Column(Modifier.fillMaxSize()) {
        PageTopBar(
            title = AppDest.EDITOR.title,
            actionIcon = if (current != null) Icons.AutoMirrored.Outlined.ArrowBack else null,
            actionDescription = "返回列表",
            onAction = { current = null; dirty = false }
        )

        // 撤销气泡放在最外层：列表态也要能撤（删除文件后已经退回列表了）。
        // 显示条件由 UndoWindow 决定（到点自己 EXPIRED），这里只管画。
        undoOffer?.let { o ->
            val seconds = ((o.remainingMs(undoNow) + 999) / 1000).toInt()
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgentSpacing.space5, vertical = AgentSpacing.space2)
            ) {
                Row(
                    Modifier.padding(
                        start = AgentSpacing.space3,
                        end = AgentSpacing.space2,
                        top = 2.dp,
                        bottom = 2.dp
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${o.label} · ${seconds} 秒内可撤",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    AkTextButton(text = "撤销", onClick = { undoNowRun() })
                    AkTextButton(text = "不用", onClick = {
                        // 主动关掉等同接受窗口到点：之后不可再撤，责任才清。
                        undoWindow.dismiss()
                        undoOffer = undoWindow.peek(System.currentTimeMillis())
                    })
                }
            }
        }

        val open = current
        if (open == null) {
            // ——— 列表态：文件 + 检查点 ———
            val listScroll = rememberPersistentScrollState()
            // §11.21.7：从停止气泡的「去自动备份」进来时，直接滚到列表最下方的备份区。
            // 等首帧布局把 maxValue 算出来（ScrollState 初始值是 Int.MAX_VALUE）；
            // 备份区是列表最后一块，滚到底就是它。消费一次后把全局标记清掉，
            // 之后从别处进编辑器不再强制跳到底。
            LaunchedEffect(focusBackup) {
                if (!focusBackup) return@LaunchedEffect
                snapshotFlow { listScroll.maxValue }.first { it != Int.MAX_VALUE }
                listScroll.scrollTo(listScroll.maxValue)
                onFocusConsumed()
            }
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(listScroll)
                    .padding(AgentSpacing.space5)
            ) {
                AkSectionCard(
                    title = "工作区",
                    icon = Icons.Outlined.Description,
                    description = "与 Agent 工具同一个目录（agent_workspace），支持子目录；点目录折叠/展开。"
                ) {
                    if (tree.isEmpty()) {
                        Text(
                            "暂无文件，在下方新建。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        // W-27：文件树（目录可折叠）。折叠目录下的子项直接跳过。
                        tree.forEach { entry ->
                            val hidden = collapsed.any { entry.path.startsWith("$it/") }
                            if (!hidden) {
                                TreeRow(
                                    entry = entry,
                                    collapsed = entry.path in collapsed,
                                    onToggle = {
                                        collapsed = if (entry.path in collapsed) {
                                            collapsed - entry.path
                                        } else collapsed + entry.path
                                    },
                                    onOpen = {
                                        val t = WorkspaceStore.read(context, entry.path)
                                        if (t != null) {
                                            // 换了文件就关掉旧气泡：它撤的是上一个文件，
                                            // 留着会让「撤销」变成撤错对象（不报错，只是撤错）。
                                            undoWindow.dismiss()
                                            undoOffer = null
                                            current = entry.path; editorText = t; dirty = false
                                        } else {
                                            Toast.makeText(context, "无法读取 ${entry.path}", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                )
                                Spacer(Modifier.height(AgentSpacing.space1))
                            }
                        }
                    }
                    Spacer(Modifier.height(AgentSpacing.space3))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MonoInput(
                            value = newName,
                            onValueChange = { newName = it },
                            placeholder = "新文件，如 src/main.js",
                            imeSend = Icons.Outlined.Add,
                            onSend = {
                                val n = newName.trim()
                                when {
                                    n.isEmpty() -> Unit
                                    com.beichen.polaris.core.workspace.WorkspacePaths.safeRelPath(n) == null ->
                                        Toast.makeText(context, "路径含非法字符（不允许 ..）", Toast.LENGTH_SHORT).show()
                                    !WorkspaceStore.create(context, n) ->
                                        Toast.makeText(context, "文件已存在", Toast.LENGTH_SHORT).show()
                                    else -> { newName = ""; refresh(); Toast.makeText(context, "已创建 $n", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        )
                    }
                }

                Spacer(Modifier.height(AgentSpacing.space4))

                AkSectionCard(
                    title = "检查点",
                    icon = Icons.Outlined.Storage,
                    description = "快照整个工作区，可随时恢复（目录快照，等价 git 检查点）。"
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MonoInput(
                            value = cpLabel,
                            onValueChange = { cpLabel = it },
                            placeholder = "检查点备注，如 完成登录脚本",
                            imeSend = Icons.Outlined.Save,
                            onSend = {
                                val cp = CheckpointStore.create(context, cpLabel.ifBlank { "checkpoint" })
                                if (cp != null) {
                                    cpLabel = ""; refresh()
                                    Toast.makeText(context, "已创建检查点 ${cp.id}", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "创建检查点失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(AgentSpacing.space3))
                    if (checkpoints.isEmpty()) {
                        Text(
                            "暂无检查点。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        checkpoints.forEach { cp ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        cp.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        "${CheckpointStore.formatTime(cp.timeMs)} · ${cp.fileCount} 文件 · ${cp.sizeBytes}B",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                AkTextButton(text = "恢复", onClick = {
                                    if (CheckpointStore.restore(context, cp.id)) {
                                        refresh(); Toast.makeText(context, "已恢复到「${cp.label}」", Toast.LENGTH_SHORT).show()
                                    } else Toast.makeText(context, "恢复失败", Toast.LENGTH_SHORT).show()
                                })
                                Icon(
                                    imageVector = Icons.Outlined.Delete,
                                    contentDescription = "删除",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            CheckpointStore.delete(context, cp.id); refresh()
                                        }
                                        .padding(6.dp)
                                )
                            }
                            Spacer(Modifier.height(AgentSpacing.space2))
                        }
                    }
                }

                Spacer(Modifier.height(AgentSpacing.space4))

                // B 批：Agent 写路径的自动备份。Agent 每次 write_file / edit_file
                // 之前都会自动留一份旧内容，这里列出这些落点，可一键回滚到上一步。
                //
                // C 批：按**文件分组**展示（同一文件被改了几次一目了然），
                // 并提供「回滚本文件」（退回到该文件被首次改动前）与「全部回滚」。
                AkSectionCard(
                    title = "自动备份",
                    icon = Icons.Outlined.History,
                    description = "Agent 每次写入文件前自动留下的旧版本。按文件分组，可单文件回滚或一次性全部回滚（新建的文件回滚即删除）。"
                ) {
                    if (backupGroups.isEmpty()) {
                        Text(
                            "暂无自动备份。Agent 修改工作区文件后会在这里出现。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        // 顶部：一次性全部回滚
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "共 ${backupGroups.size} 个文件、${backupGroups.sumOf { g -> g.backups.count { it.kind == FileBackupStore.KIND_WRITE } }} 次改动",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            AkTextButton(text = "全部回滚", onClick = {
                                val store = FileBackupStoreFactory.default(context)
                                val n = store.restoreAll()
                                refresh()
                                Toast.makeText(context, "已回滚 $n 处改动", Toast.LENGTH_SHORT).show()
                            })
                        }
                        Spacer(Modifier.height(AgentSpacing.space3))

                        backupGroups.forEach { g ->
                            Column(Modifier.fillMaxWidth()) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            g.relPath,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            buildString {
                                                append(CheckpointStore.formatTime(g.latestTimeMs))
                                                append(" · ")
                                                // 只数「写前备份」：撤销副本（KIND_UNDO）不是一次改动，
                                                // 把它算进去会出现「回滚完反而显示改过 4 次」。
                                                append("被改动 ${g.backups.count { it.kind == FileBackupStore.KIND_WRITE }} 次")
                                                append(" · ")
                                                append(if (g.backups.last().existedBefore) "可退回最初内容" else "原本不存在（回滚将删除）")
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    AkTextButton(text = "回滚本文件", onClick = {
                                        val store = FileBackupStoreFactory.default(context)
                                        val expected = g.backups.count { it.kind == FileBackupStore.KIND_WRITE }
                                        val n = store.restoreFile(g.relPath)
                                        refresh()
                                        Toast.makeText(
                                            context,
                                            // 部分成功要说部分成功：一句「回滚失败」既说不清现在是什么状态，
                                            // 也说不出下一步该干什么。
                                            when {
                                                expected == 0 -> "没有可回滚的改动"
                                                n >= expected -> "已回滚 ${g.relPath}（$n 处）"
                                                n > 0 -> "只回滚了 $n/$expected 处，其余写回失败"
                                                else -> "回滚失败：备份内容读不出或文件被占用"
                                            },
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    })
                                }
                                // 该文件的历史落点（倒序 = 最近在前），可单条回滚
                                g.backups.forEach { b ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            buildString {
                                                append(CheckpointStore.formatTime(b.timeMs))
                                                append(" · ")
                                                append(
                                                    when {
                                                        // 回滚前留的那份：写清它是干什么的，否则用户会以为
                                                        // 「我回滚了，怎么还多出一次改动」。
                                                        b.kind == FileBackupStore.KIND_UNDO ->
                                                            "撤销前的版本 ${b.sizeBytes}B"
                                                        b.existedBefore -> "旧内容 ${b.sizeBytes}B"
                                                        else -> "新建文件（回滚将删除）"
                                                    }
                                                )
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f)
                                        )
                                        AkTextButton(text = "看改动", onClick = {
                                            val d = FileBackupStoreFactory.default(context).diffToCurrent(b.id)
                                            if (d == null) {
                                                Toast.makeText(context, "读取备份内容失败", Toast.LENGTH_SHORT).show()
                                            } else {
                                                diffTarget = d
                                            }
                                        })
                                        AkTextButton(text = "回滚", onClick = {
                                            // 回滚本身也是一次改动：store 会在写回前给当前内容留一份副本，
                                            // 所以这一下点错了也还能再撤回来（KIND_UNDO）。
                                            val r = FileBackupStoreFactory.default(context).restoreDetailed(b.id)
                                            if (r.ok) {
                                                refresh()
                                                Toast.makeText(context, "已回滚 ${b.relPath}", Toast.LENGTH_SHORT).show()
                                            } else {
                                                Toast.makeText(context, r.label(), Toast.LENGTH_LONG).show()
                                            }
                                        })
                                    }
                                }
                            }
                            Spacer(Modifier.height(AgentSpacing.space3))
                        }
                    }
                }
            }
        } else {
            // ——— 编辑态：多行编辑 + 保存 / 删除 / 检查点 ———
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = AgentSpacing.space5, vertical = AgentSpacing.space3)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = open + if (dirty) " *" else "",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(AgentSpacing.space3))
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(AgentSpacing.space3)
                ) {
                    val language = com.beichen.polaris.core.workspace.WorkspacePaths.languageOf(open)
                    BasicTextField(
                        value = editorText,
                        onValueChange = { editorText = it; dirty = true },
                        modifier = Modifier.fillMaxSize(),
                        textStyle = EditorMonoStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        // W-27：语法高亮只改显示，写进文件的仍是原文
                        visualTransformation = SyntaxHighlightTransformation(
                            language = language,
                            keywordColor = MaterialTheme.colorScheme.primary,
                            stringColor = MaterialTheme.colorScheme.tertiary,
                            commentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                            numberColor = MaterialTheme.colorScheme.secondary
                        )
                    )
                }
                Spacer(Modifier.height(AgentSpacing.space3))
                Row(horizontalArrangement = Arrangement.spacedBy(AgentSpacing.space2)) {
                    AkPrimaryButton(
                        text = "保存",
                        onClick = {
                            // 上一次撤销没成功 → 这次覆盖前先问一句。
                            // 这就是「还原失败就退化成事前问」：不是每次都问，
                            // 只在真的出过「撤不回来」之后问。
                            if (undoWindow.needsAsk) askBeforeSave = true else saveNow(open)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    AkOutlinedButton(
                        text = "检查点",
                        onClick = {
                            if (WorkspaceStore.write(context, open, editorText)) dirty = false
                            val cp = CheckpointStore.create(context, "编辑 $open")
                            refresh()
                            if (cp != null) Toast.makeText(context, "已创建检查点 ${cp.id}", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(AgentSpacing.space2))
                Row(horizontalArrangement = Arrangement.spacedBy(AgentSpacing.space2)) {
                    AkTextButton(text = "删除此文件", tint = MaterialTheme.colorScheme.error, onClick = {
                        // 删除同样先留副本：恢复 = 把这份副本写回去，走同一条撤销通道。
                        val before = FileBackupStoreFactory.default(context).backupBeforeWrite(open)
                        WorkspaceStore.delete(context, open)
                        current = null; dirty = false; refresh()
                        val canUndo = UndoEligible.canOffer(
                            text = "删除",
                            outbound = false,
                            localReversible = true,
                            hasBackup = before != null
                        )
                        val offer =
                            if (canUndo) undoWindow.offer(before, "删除 $open", System.currentTimeMillis()) else null
                        undoOffer = offer
                        if (offer == null) {
                            Toast.makeText(context, "已删除 $open（没留到副本，撤不回来）", Toast.LENGTH_LONG).show()
                        }
                    })
                }
            }
        }
    }
}

/**
 * 工作区树节点（W-27）：目录可折叠（点击切换），文件点击打开。
 * 缩进按 [WorkspaceStore.TreeEntry.depth]，每层 14dp——文件多也看得清层级。
 */
@Composable
private fun TreeRow(
    entry: WorkspaceStore.TreeEntry,
    collapsed: Boolean,
    onToggle: () -> Unit,
    onOpen: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { if (entry.isDir) onToggle() else onOpen() }
            .padding(
                start = AgentSpacing.space2 + (entry.depth * 14).dp,
                end = AgentSpacing.space3,
                top = AgentSpacing.space2,
                bottom = AgentSpacing.space2
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = when {
                entry.isDir && collapsed -> Icons.Outlined.Folder
                entry.isDir -> Icons.Outlined.FolderOpen
                else -> Icons.Outlined.Description
            },
            contentDescription = if (entry.isDir) (if (collapsed) "展开" else "折叠") else "打开",
            tint = if (entry.isDir) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(19.dp)
        )
        Spacer(Modifier.width(AgentSpacing.space2))
        Text(
            entry.name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (!entry.isDir) {
            val lang = com.beichen.polaris.core.workspace.WorkspacePaths.languageOf(entry.path)
            if (lang != null) {
                Text(
                    lang,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** 等宽单行输入 + 右侧动作（复用输入栏 chip 语汇的紧凑 36dp 圆形动作）。 */
@Composable
private fun MonoInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    imeSend: androidx.compose.ui.graphics.vector.ImageVector,
    onSend: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = AgentSpacing.space4, vertical = AgentSpacing.space2),
            contentAlignment = Alignment.CenterStart
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = EditorMonoStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                singleLine = true,
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(placeholder, style = EditorMonoStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        inner()
                    }
                },
                // onSend 由外层通过 IME action 不便暴露，改由右侧按钮触发；这里保留 singleLine
            )
        }
        Spacer(Modifier.width(AgentSpacing.space2))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onSend)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = imeSend,
                    contentDescription = "执行",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/** 编辑器等宽文本样式（noFontPadding）。 */
private val EditorMonoStyle: TextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 19.sp,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    textAlign = TextAlign.Start
)

/**
 * D 批：备份差异弹层。
 *
 * 为什么需要它：备份页原本只有「回滚」——那是个**不可逆**动作，用户盲点很危险。
 * 先看一眼「这次到底改了什么」（+N −M 行），再决定要不要退，才是安全的交互。
 *
 * 视觉：等宽字体、逐行着色（新增 primary 底、删除 error 底），前缀 `+` / `−` / 空格
 * 让色弱用户也能分辨（不只靠颜色）。
 */
@Composable
private fun BackupDiffDialog(
    diff: FileBackupStore.BackupDiff,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(AgentSpacing.space5)) {
                Text(
                    text = "改动对比",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = buildString {
                        append(diff.relPath)
                        append(" · ")
                        append(diff.stats.label)
                        if (diff.currentMissing) append(" · 当前文件已删除")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(AgentSpacing.space3))

                if (diff.stats.isEmpty && !diff.currentMissing) {
                    Text(
                        "这条备份与当前内容完全一致。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    // 只渲染「有变化」的上下文：纯 SAME 的中间段折叠成「… 未变 N 行 …」，
                    // 否则一个 500 行文件里改 2 行，用户要滚 500 行才看得到改动点。
                    val shown = remember(diff.id) { compactDiff(diff.lines) }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(LocalAkColors.surface1)
                            .verticalScroll(rememberPersistentScrollState())
                            .padding(AgentSpacing.space3)
                    ) {
                        shown.forEach { row ->
                            when (row) {
                                is DiffRow.Gap -> Text(
                                    text = "… 未变 ${row.count} 行 …",
                                    style = machineText,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                is DiffRow.Item -> DiffLineView(row.line)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(AgentSpacing.space4))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    AkTextButton(text = "关闭", onClick = onDismiss)
                }
            }
        }
    }
}

/** 折叠后的 diff 行：普通行 / 被折叠的未变段。 */
private sealed interface DiffRow {
    data class Item(val line: TextDiff.Line) : DiffRow
    data class Gap(val count: Int) : DiffRow
}

/** 保留改动行 + 前后各 2 行上下文，其余 SAME 段折叠。 */
private fun compactDiff(lines: List<TextDiff.Line>, context: Int = 2): List<DiffRow> {
    val keep = BooleanArray(lines.size)
    lines.forEachIndexed { i, l ->
        if (l.kind != TextDiff.Kind.SAME) {
            for (k in (i - context)..(i + context)) {
                if (k in lines.indices) keep[k] = true
            }
        }
    }
    val out = ArrayList<DiffRow>()
    var i = 0
    while (i < lines.size) {
        if (keep[i]) {
            out += DiffRow.Item(lines[i])
            i++
        } else {
            var j = i
            while (j < lines.size && !keep[j]) j++
            out += DiffRow.Gap(j - i)
            i = j
        }
    }
    return out
}

/** 单行：前缀 + 行号 + 内容；新增/删除各有一层淡底。 */
@Composable
private fun DiffLineView(line: TextDiff.Line) {
    val (prefix, bg, fg) = when (line.kind) {
        TextDiff.Kind.ADD -> Triple(
            "+",
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
            MaterialTheme.colorScheme.onSurface
        )
        TextDiff.Kind.DEL -> Triple(
            "−",
            MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
            MaterialTheme.colorScheme.onSurface
        )
        TextDiff.Kind.SAME -> Triple(" ", Color.Transparent, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val no = (line.newNo ?: line.oldNo)?.toString().orEmpty()
    Row(
        Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(vertical = 1.dp)
    ) {
        Text(
            text = prefix,
            style = machineText,
            color = fg,
            modifier = Modifier.width(14.dp)
        )
        Text(
            text = no.padStart(4),
            style = machineText,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(34.dp)
        )
        Text(
            text = line.text.ifEmpty { " " },
            style = machineText,
            color = fg
        )
    }
}
