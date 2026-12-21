package com.beichen.polaris.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.beichen.polaris.core.agent.ProgressNote
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * §11.17.4 (3)：运行态 → 系统常驻进度通知的宿主（挂在组装根，谁在哪个页面都成立）。
 *
 * 组件只接两个纯布尔（与 §11.17.4 (1) 光带同一组五态算出来的），不持任何界面状态
 * （R14 窄接口）——状态判定、文案、节拍全在 [ProgressNote]，这里只做计时与转调。
 *
 * 四条口径：**OFF 撤下并清锚点**（下一轮重新起表）/ **连续在跑不重置锚点**
 * （RUNNING ↔ WAITING 切换按同一回合接着算）/ **WAITING 不设唤醒**（`awaitCancellation`
 * 挂到状态变化，文字不随时间变就不必每分钟醒一次）/ **同文不重发**（`changed` 判过才调）。
 *
 * 边界：只在组合活着（Activity 未销毁）时更新；进程被杀，通知随应用一起被系统清掉。
 */
@Composable
fun RunProgressHost(running: Boolean, waitingForUser: Boolean) {
    val context = LocalContext.current.applicationContext
    val state = ProgressNote.stateOf(running, waitingForUser)
    // 计时锚点：配置变化（旋转）不归零；只有 OFF 分支才清（下一回合重新起表）。
    var startedAt by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(state) {
        if (state == ProgressNote.State.OFF) {
            startedAt = 0L
            RunProgressNotifier.cancel(context)
            return@LaunchedEffect
        }
        if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()
        var prevState: ProgressNote.State? = null
        var prevText = ""
        while (isActive) {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            val text = ProgressNote.text(state, elapsed)
            if (ProgressNote.changed(prevState, prevText, state, text)) {
                RunProgressNotifier.show(context, state, text)
                prevState = state
                prevText = text
            }
            if (!ProgressNote.needsTicker(state)) awaitCancellation()
            delay(ProgressNote.refreshDelayMs(elapsed))
        }
    }
}
