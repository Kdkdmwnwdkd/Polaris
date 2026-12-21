package com.beichen.polaris.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.beichen.polaris.MainActivity
import com.beichen.polaris.core.AgentLogger
import com.beichen.polaris.core.agent.ProgressNote

/**
 * §11.17.4 (3)：运行进度落成一条系统通知（标准通知 API，唯一在每台安卓上都成立的路）。
 *
 * 为什么不是厂商灵动岛：小米超级岛 / ColorOS 流体云 / MagicOS 胶囊都要白名单与私有接口，
 * 公开 SDK 里没有。标准通知交出去之后长什么样由系统决定——支持接管进度通知的系统会把它
 * 放到系统级位置（胶囊 / 流体云 / 状态栏），不支持的落在通知栏与锁屏。我们不假装能指定。
 *
 * 四条纪律（各有对应的读源码断言）：
 *  - **固定 id 原地更新**：整轮只占通知栏一行，不堆成一列（与 `WorkflowNotifier` 一样在
 *    出错时静默：未授通知权限只记日志，不让一次发送失败拖垮任务）。
 *  - **低优先级 + 只响一次**：`IMPORTANCE_LOW`、`setOnlyAlertOnce(true)`、`PRIORITY_LOW`——
 *    进度通知每换一次字就响一声会让人关掉整个 App 的通知。
 *  - **不编百分比**：`setProgress(0, 0, true)`（不确定进度）只在 `spinning` 时设置；
 *    等用户确认时不设 progress（留空 = 不显示条，不是「100% 满条」）。
 *  - **正文全部来自 [ProgressNote]**：本文件不读会话、任务、工具名——锁屏默认展示正文（F18）。
 */
object RunProgressNotifier {

    private const val TAG = "RunProgressNotifier"

    /** 独立的「运行进度」通道；与定时任务、Agent 通知都分开，可单独关。 */
    const val CHANNEL_ID = "agentkit_run_progress"

    /** 固定通知 id：同一个任务期间始终更新这一条。 */
    const val NOTIFY_ID = 0x0B17

    fun show(context: Context, state: ProgressNote.State, text: String) {
        if (state == ProgressNote.State.OFF) {
            cancel(context)
            return
        }
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(ProgressNote.title(state))
            .setContentText(text)
            .setOngoing(ProgressNote.ongoing(state))
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
        if (ProgressNote.spinning(state)) {
            // 没有总步数就不编百分比：不确定进度（系统自己转圈），等用户确认时停转。
            builder.setProgress(0, 0, true)
        }
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFY_ID, builder.build())
        }.onFailure {
            AgentLogger.w(TAG, "运行进度通知发送失败（可能未授予通知权限）：${it.message}")
        }
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFY_ID) }
    }

    private fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "运行进度",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "任务运行期间显示进度，结束后自动消失"
                setShowBadge(false)
            }
        )
    }
}
