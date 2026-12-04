package com.beichen.polaris.mcp

import com.beichen.polaris.core.ToolRegistry
import com.beichen.polaris.core.mcp.ClientMcpToolLoader
import com.beichen.polaris.core.mcp.McpServerConfig
import com.beichen.polaris.core.mcp.McpSyncResult
import com.beichen.polaris.core.mcp.McpToolBinder
import com.beichen.polaris.core.mcp.McpToolLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 单台 MCP 服务器最多接入的工具数（工具描述要进系统提示，不能无限扩张）。 */
internal const val MCP_MAX_TOOLS_PER_SERVER = 30

/** 全部 MCP 服务器合计的工具上限（超出部分不注册，日志会记录实际接入数）。 */
internal const val MCP_MAX_TOOLS_TOTAL = 60

/**
 * MCP 工具的同步与「首条消息等待」闸门（W-14 / R-07 / W-19）。
 *
 * 从 `ChatViewModel` 搬出来，是因为它有三件事本来就不该由界面层决定：
 *  - **何时连**：启动一次、MCP 页改完回调一次；
 *  - **连谁**：读配置（[loadServers]），只连 enabled 的，停用/删除的当场撤工具；
 *  - **首条消息要不要等**：注册是异步的，抢在注册前发消息模型就看不见这些工具。
 *
 * ## 为什么不是 `AgentLoop` 的一部分
 * 主循环只该知道「工具表里有什么」。MCP 的连接生命周期比一次回合长得多
 * （服务器挂着，回合一直接着换），把连接管理塞进循环会让每轮都重新想「要不要连」。
 *
 * ## 零 Android / 零 Compose
 * 配置怎么读由 [loadServers] 注入，日志由 [log] 注入；这样这层能在 JVM 里直接跑断言
 * （`McpToolsControllerTest`），不需要 Robolectric 或真机。
 *
 * ## 线程模型
 * [refresh] 一律异步，失败不抛——服务器挂了不能让 App 启动失败。binder 内部有互斥锁，
 * 启动与用户改配置两次刷新撞在一起也不会重复连接或漏撤销。
 */
internal class McpToolsController(
    private val scope: CoroutineScope,
    registry: ToolRegistry,
    private val loadServers: () -> List<McpServerConfig>,
    private val log: (String) -> Unit = {},
    loader: McpToolLoader = ClientMcpToolLoader(),
    maxToolsPerServer: Int = MCP_MAX_TOOLS_PER_SERVER,
    maxToolsTotal: Int = MCP_MAX_TOOLS_TOTAL
) {
    private val binder = McpToolBinder(
        registry = registry,
        loader = loader,
        maxToolsPerServer = maxToolsPerServer,
        maxToolsTotal = maxToolsTotal
    )

    /**
     * 注册完成信号（W-19）。**所有路径都要放行**：成功、失败、没配置都一样——
     * 这个闸门只回答「还要不要等」，不回答「连上没有」。
     */
    private val ready = CompletableDeferred<Unit>()

    /** 最近一次同步结果（诊断用；未同步过为 null）。 */
    @Volatile
    var lastResult: McpSyncResult? = null
        private set

    /** 注册是否已尘埃落定（成功或失败）。 */
    val isReady: Boolean get() = ready.isCompleted

    /**
     * 把配置现状同步进工具表：新增的装上，被停用/删除的撤掉，改地址的重连。
     *
     * 同步语义（该撤谁）在 `McpToolSync.kt`，那边是纯函数、有行为断言；这里只负责
     * 读配置 + 起协程 + 记一条日志。重复调用幂等。
     *
     * 返回 [Job] 只为「等这一次同步真的跑完」——首条消息要等的是第一次，
     * 但测试与后续诊断需要能拿到任意一次。调用方可以忽略返回值。
     */
    fun refresh(): Job = scope.launch(Dispatchers.IO) {
        try {
            // 配置读坏了按「没有服务器」处理：宁可这次不接，也不让启动路径崩。
            val servers = runCatching { loadServers() }.getOrDefault(emptyList())
            val r = binder.sync(servers)
            lastResult = r
            if (r.installed > 0 || r.revoked > 0 || r.failed.isNotEmpty()) {
                log("工具同步：+${r.installed} -${r.revoked}，在用 ${r.total}，失败 ${r.failed.size}")
            }
        } finally {
            if (!ready.isCompleted) ready.complete(Unit)
        }
    }

    /**
     * 等注册完成，最多 [timeoutMs]（默认 8 秒）。
     *
     * 超时不是错误：服务器慢不该卡住用户发第一条消息，到点照常跑，
     * 下一轮模型自然能看到后到的工具。
     */
    suspend fun awaitReady(timeoutMs: Long = 8_000) {
        if (ready.isCompleted) return
        withTimeoutOrNull(timeoutMs) { ready.await() }
    }
}
