package com.beichen.polaris.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.beichen.polaris.core.mcp.server.McpClientSnippet
import com.beichen.polaris.core.qr.QrCode

/**
 * P2-1 MCP 对外「一键接入」弹窗：选客户端 → 复制配置片段 / 扫码。
 *
 * 只在这里出现明文令牌（与「生成访问令牌」同一次配对），不落盘、不再展示；
 * 片段与二维码都含令牌，底部写着提醒。
 *
 * 二维码给「手机和电脑分开拿」的用户：电脑端用任意扫码工具扫手机屏幕，得到
 * 一行 `polaris-mcp://connect?port=…&token=…`，不用手抄 43 位令牌。
 * 同一台机器（USB）走 `adb reverse`。
 */
@Composable
internal fun McpConnectDialog(
    port: Int,
    token: String,
    clientName: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var client by remember { mutableStateOf(McpClientSnippet.Client.CLAUDE_CODE) }
    val snippet = McpClientSnippet.snippet(client, port, token)
    val qrMatrix = remember(port, token) {
        McpClientSnippet.qrPayload(port, token)?.let { payload ->
            runCatching { QrCode.encode(payload) }.getOrNull()
        }
    }
    val adb = McpClientSnippet.adbReverse(port)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("接入电脑上的 Agent") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (port <= 0 || (snippet == null && qrMatrix == null && adb == null)) {
                    Text(
                        "服务还没启动（拿不到端口）：先打开上面的开关启动监听，再重新生成令牌。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    return@Column
                }

                Text(
                    "给「$clientName」用：选电脑上的客户端，复制配置粘贴即可。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(AgentSpacing.space2))

                McpClientSnippet.Client.values().forEach { c ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { client = c }
                            .padding(vertical = AgentSpacing.space1),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = client == c, onClick = { client = c })
                        Column {
                            Text(c.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                c.where,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(AgentSpacing.space2))
                if (snippet != null) {
                    SelectionContainer {
                        Text(
                            snippet,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Spacer(Modifier.height(AgentSpacing.space2))
                    OutlinedButton(onClick = {
                        copyText(context, "MCP 配置", snippet)
                    }) {
                        Text("复制配置片段")
                    }
                } else {
                    Text(
                        "这段配置生成不了（令牌含特殊字符），重新生成令牌后再试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (qrMatrix != null) {
                    Spacer(Modifier.height(AgentSpacing.space3))
                    Text(
                        "二维码（含访问令牌，可在电脑端扫码读出端口与令牌）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(AgentSpacing.space2))
                    SelectionContainer {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                McpClientSnippet.qrPayload(port, token).orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Spacer(Modifier.height(AgentSpacing.space2))
                    QrImage(matrix = qrMatrix, modifier = Modifier.size(200.dp))
                }

                if (adb != null) {
                    Spacer(Modifier.height(AgentSpacing.space3))
                    Text(
                        "手机用 USB 连着电脑时，先在电脑执行一次端口映射：",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(
                            adb,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                Spacer(Modifier.height(AgentSpacing.space4))
                Text(
                    "手机测试模式",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(AgentSpacing.space1))
                Text(
                    McpClientSnippet.SMOKE_PROMPT,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = {
                    copyText(context, "手机测试指令", McpClientSnippet.SMOKE_PROMPT)
                }) {
                    Text("复制测试指令")
                }

                Spacer(Modifier.height(AgentSpacing.space2))
                Text(
                    McpClientSnippet.TOKEN_WARNING,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
}
