package com.beichen.polaris.workflow

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.beichen.polaris.core.AgentLogger
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 定时任务巡检 Worker（W-17）。
 *
 * 所有工作流共用一个 15 分钟周期任务（WorkManager 的最短周期），每次只做「找出到期项 → 发通知」，
 * 不在后台跑 Agent（原因见 [WorkflowNotifier]）。这样：
 *  - 不需要为每个工作流分别注册 WorkRequest（增删改时无需重新排程）；
 *  - 手机休眠/重启后由 WorkManager 自行恢复，语义稳定。
 */
class WorkflowWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val store = WorkflowStore(File(applicationContext.filesDir, DIR))
        val now = System.currentTimeMillis()

        // 指定 id（§11.19.5 一次性触发的延时任务带过来的）：只处理那一条
        val explicitId = inputData.getString(KEY_WORKFLOW_ID)
        if (explicitId != null) {
            val wf = store.get(explicitId) ?: return Result.success()
            if (!wf.enabled) return Result.success()
            // 到点前 / 已被周期巡检提醒过（lastRunAt 落盘）都不再重复通知。
            // 早于到点（时钟/调度提前）就重排一次，不能静默丢掉这条。
            if (!isWorkflowDue(wf, wf.lastRunAt, now)) {
                if (wf.trigger.type == WorkflowTrigger.TYPE_ONCE && wf.lastRunAt == null) {
                    WorkflowScheduler.scheduleNextOnce(applicationContext, store.list(), now)
                }
                return Result.success()
            }
            WorkflowNotifier.notify(applicationContext, wf)
            store.markRun(wf.id, now, "已触发（等待前台执行）")
            // 这条排完了：若账本里还有下一条待触发的一次性任务，立刻接上排程
            WorkflowScheduler.scheduleNextOnce(applicationContext, store.list(), now)
            return Result.success()
        }

        val due = store.list().filter { isWorkflowDue(it, it.lastRunAt, now) }
        if (due.isEmpty()) return Result.success()
        due.forEach { wf ->
            WorkflowNotifier.notify(applicationContext, wf)
            // 先标记再执行：避免周期任务在用户尚未处理时反复提醒
            store.markRun(wf.id, now, "已提醒（点开通知即执行）")
        }
        // 到期里可能有一条一次性任务：提醒完把下一条待触发的接上
        WorkflowScheduler.scheduleNextOnce(applicationContext, store.list(), now)
        AgentLogger.i(TAG, "本轮提醒 ${due.size} 个定时任务：${due.joinToString { it.name }}")
        return Result.success()
    }

    companion object {
        private const val TAG = "WorkflowWorker"
        const val DIR = "workflow"
        const val KEY_WORKFLOW_ID = "workflow_id"
    }
}

/**
 * 排程入口（W-17）。
 *
 * 使用方法：
 *  - App 启动时 [ensureScheduled]（幂等，重复调用不会产生多份周期任务）；
 *  - 用户点「立即运行」时走 `WorkflowFacade.runWorkflowNow`（前台对话，不经本调度器）。
 */
object WorkflowScheduler {

    private const val UNIQUE_NAME = "agentkit_workflow_tick"

    private const val UNIQUE_ONCE = "agentkit_workflow_once"

    /** 注册（或更新）周期巡检；幂等。 */
    fun ensureScheduled(context: Context) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<WorkflowWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            AgentLogger.i("WorkflowScheduler", "周期巡检已注册（15 分钟）")
        }.onFailure {
            AgentLogger.w("WorkflowScheduler", "注册失败：${it.message}")
        }
        rescheduleOnce(context)
    }

    /**
     * §11.19.5：按「最近一条待触发的一次性任务」排一次 WorkManager 延时任务。
     *
     * 为什么不能只靠 15 分钟周期巡检：周期任务最粗 15 分钟一格，「20 分钟后继续」
     * 会被拖到 30 分钟才响——对「代你等」就是迟到一半。所以一次性触发单独用
     * WorkManager 的 `OneTimeWorkRequest` 按 absolute 时刻排延时（唯一工作名 REPLACE，
     * 任何一个工作流增删改后重排一次即可，不会堆多条）。
     *
     * 没有待触发的一次性任务时取消这条唯一工作——否则删掉的任务到点还会弹通知。
     */
    fun scheduleNextOnce(context: Context, workflows: List<Workflow>, now: Long) {
        val next = workflows
            .filter {
                it.enabled && it.trigger.type == WorkflowTrigger.TYPE_ONCE &&
                    it.lastRunAt == null && it.trigger.atMillis > now
            }
            .minByOrNull { it.trigger.atMillis }
        val wm = WorkManager.getInstance(context)
        if (next == null) {
            wm.cancelUniqueWork(UNIQUE_ONCE)
            return
        }
        val delay = next.trigger.atMillis - now
        val request = OneTimeWorkRequestBuilder<WorkflowWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(WorkflowWorker.KEY_WORKFLOW_ID to next.id))
            .build()
        wm.enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, request)
        AgentLogger.i("WorkflowScheduler", "一次性任务「${next.name}」已排程（${delay / 60_000L} 分钟后）")
    }

    /** 重读账本并按最近一条待触发的一次性任务重排（工作流增删改后调用；失败只记日志）。 */
    fun rescheduleOnce(context: Context) {
        runCatching {
            scheduleNextOnce(
                context,
                WorkflowStore(File(context.filesDir, WorkflowWorker.DIR)).list(),
                System.currentTimeMillis()
            )
        }.onFailure {
            AgentLogger.w("WorkflowScheduler", "一次性任务重排失败：${it.message}")
        }
    }
}
