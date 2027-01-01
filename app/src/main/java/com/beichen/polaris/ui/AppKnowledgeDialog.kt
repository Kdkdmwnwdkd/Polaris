package com.beichen.polaris.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.agent.AppKnowledge

/**
 * P1-2 App 常识包的「可改」入口（设置页 → App 常识包）。
 *
 * 直接编辑 JSON：数据本身是纯数据（版本 + App 列表 + tips），不给它再造一套表单——
 * 表单每加一个字段就要在 core 里再开一个字段，数据反而被表单绑死。这里只做两件事：
 * 保存前用 [AppKnowledge.parse] 验一遍（坏 JSON 不让存）、恢复内置一键撤回覆盖。
 */
@Composable
fun AppKnowledgeDialog(context: Context, onDismiss: () -> Unit) {
    val bundled = remember { AppKnowledgeStore.bundledText(context).trim() }
    var text by remember { mutableStateOf(AppKnowledgeStore.overrideText(context)?.trim() ?: bundled) }
    var error by remember { mutableStateOf<String?>(null) }
    val pack = remember { AppKnowledgeStore.pack(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App 常识包") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "内置 ${pack?.apps?.size ?: 0} 个高频 App 的常用操作常识（版本 ${pack?.version?.ifBlank { "未知" } ?: "未知"}）。" +
                        "只在当前前台 App 命中时进提示词，与技能共用 5 条 / ${AppKnowledge.MAX_CHARS} 字预算。" +
                        "直接改 JSON 保存即可；点「恢复内置」撤回自定义内容。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.heightIn(min = 8.dp))
                AkTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    label = "知识包 JSON",
                    singleLine = false,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Spacer(Modifier.heightIn(min = 6.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = text.trim()
                val saved =
                    if (trimmed == bundled) AppKnowledgeStore.setOverride(context, null)
                    else AppKnowledgeStore.setOverride(context, trimmed)
                if (saved) onDismiss()
                else error = "读不出来：需要 version 与非空的 apps（每条含 pkg / tips）"
            }) { Text("保存") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    AppKnowledgeStore.setOverride(context, null)
                    onDismiss()
                }) { Text("恢复内置") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}
