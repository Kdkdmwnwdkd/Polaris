package com.beichen.polaris.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.beichen.polaris.core.settings.SettingUndoBook
import kotlinx.coroutines.delay

/**
 * 设置页的撤销气泡（§11.21.3 未做项 ②）。
 *
 * 样式与对话页的 [ChatUndoBar] 一致（同一套 15 秒窗口、同样的「撤销 / 不用」），
 * 但没抽公共 Composable：两者的数据模型不同（一个带备份 id、一个带设置值），
 * 抽布局要先把两边都泛化，而 [ChatUndoBar] 正被 `writeundo` 组的变异与四条
 * 读源码断言钉着——为一个还没出现第三个调用方的共性去动它，不划算。
 *
 * 设置页的差别在**没有第二行补充说明**：一次只改一项，说不出「只撤这一份」这种话。
 */
@Composable
fun SettingUndoBar(
    offer: SettingUndoBook.Offer,
    onPeek: () -> Unit,
    onUndo: () -> Unit,
    onDismiss: () -> Unit
) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    // key 用「项 + 开窗时刻」：同一项连改两次要重新计时，不会沿用上一窗口的剩余秒数。
    LaunchedEffect(offer.id, offer.openedAtMs) {
        while (true) {
            now = System.currentTimeMillis()
            onPeek()
            if (now >= offer.expiresAtMs) break
            delay(200)
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgentSpacing.space5, vertical = AgentSpacing.space2)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(
                start = AgentSpacing.space3,
                end = AgentSpacing.space2,
                top = 2.dp,
                bottom = 2.dp
            )
        ) {
            val seconds = ((offer.remainingMs(now) + 999) / 1000).toInt()
            Text(
                "${offer.label} · ${seconds} 秒内可撤",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f)
            )
            AkTextButton(text = "撤销", onClick = onUndo)
            AkTextButton(text = "不用", onClick = onDismiss)
        }
    }
}

/**
 * 设置页的挂载点：`SettingsScreen` 只加一行调用，收集两个流 + 弹提示都在这里。
 *
 * 与 [ChatUndoHost] 同一个理由单独成 Composable：页面本体行数紧张，
 * 而这里要两个 `collectAsStateWithLifecycle` 与一个 Toast effect。
 */
@Composable
fun SettingUndoHost(facade: SettingUndoFacade) {
    val offer by facade.offer.collectAsStateWithLifecycle()
    val notice by facade.notice.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // 结果与「不可撤销的原因」都走 Toast：设置页没有消息条位置，
    // 而这两句话都是「看一眼就知道」级别的信息。弹完立刻清，避免重组重复弹。
    LaunchedEffect(notice) {
        notice?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            facade.clearNotice()
        }
    }

    offer?.let {
        SettingUndoBar(
            offer = it,
            onPeek = { facade.peek() },
            onUndo = { facade.take() },
            onDismiss = { facade.dismiss() }
        )
    }
}
