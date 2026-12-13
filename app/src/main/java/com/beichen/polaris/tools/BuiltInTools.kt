package com.beichen.polaris.tools

import com.beichen.polaris.core.llm.LlmHttp
import com.beichen.polaris.core.llm.primOrNull
import com.beichen.polaris.core.llm.runCancellable
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.TextEncoding
import com.beichen.polaris.core.TextFileSlice
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.io.AtomicJsonFile
import com.beichen.polaris.core.net.BoundedBody
import com.beichen.polaris.core.net.BodySlice
import com.beichen.polaris.core.net.HttpFailStreak
import com.beichen.polaris.core.net.RedirectPolicy
import com.beichen.polaris.core.undo.WriteTicket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/*
 * T02：全部工具改返回统一契约 ToolResult{ok, code, message, hint, data}——
 * 成功用 ToolResult.ok(...)，失败用 ToolResult.fail(code, message, hint)（hint 必填，
 * 教模型下一步该调什么）。回喂文本统一由 core/formatToolResult 生成，UI 与模型历史同源。
 *
 * T03：readOnly 逐项标注——本批任一工具非只读即整批串行，全批只读才并行
 * （coomi A2 has_mutation 思路）。5 个内置工具标注清单：
 *   http_request=true / read_file=true / write_file=false / clipboard=true / send_notification=false
 */

/* ------------------------------------------------------------------ */
/* 1. http_request                                                     */
/* ------------------------------------------------------------------ */
class HttpRequestTool(
    // R-13：原来裸构造（OkHttp 默认 10s 读超时），并入 short（10/30s，只放宽）
    //
    // W-54：**不再让 OkHttp 自己跟随重定向**。审批按域名记忆（`ApprovalScope.of`），
    // 而自动跟随会让「批过 api.example.com」变成「批过第一个域名」——302 一次就能
    // 把数据带到别处，用户全程只看见过一个域名。现在关掉自动跟随，逐跳交给
    // [RedirectPolicy] 判定：跨域 / 跨端口 / https 降级 / 超跳数一律停下并如实报告，
    // 由模型或脚本对**新地址**重新发起（那就是一次新的、用户可见的授权）。
    private val client: OkHttpClient = LlmHttp.short.newBuilder()
        // 读超时 30s → 15s（只改这一处，不动 [LlmHttp.short]）。
        //
        // short 是共享档，还喂着余额查询、技能市场、git API；那些接口慢一点是正常的，
        // 全局收紧会把它们误杀。而 http_request 是模型自己挑地址，撞到不通的源是常态，
        // 一次白等 30 秒、连着撞 6 次就是三分多钟——2026-11-24 那轮天气任务 94 秒里
        // 有 60 秒全耗在这种等待上。
        //
        // 15 秒的判断依据：日志里成功的请求最快 0.4 秒、最慢 2.0 秒，快了整整一个量级；
        // 真需要更久的（大文件、慢接口）应该走 shell_run + curl，那里能自己给 --max-time。
        .readTimeout(15, TimeUnit.SECONDS)
        // callTimeout = 20s：readTimeout 只管「两次收到字节之间」，**不管整通时长**。
        //
        // 2026-11-25 真机日志：一个返回 521 的源在断断续续吐字节，每次间隔都不到 15s，
        // 于是 readTimeout 一次也没触发，整通跑了 30.5 秒（`dur=32518ms`），
        // 用户看到的是「点了允许，然后干等半分钟」。上一版只改 readTimeout，
        // 以为「15 秒封顶」，其实封顶的是 callTimeout——它从共享的 short 继承了 60s。
        //
        // 对「模型自己挑地址、撞墙是常态」的场景，总时长必须有上限。20 秒的依据：
        // 日志里成功请求 0.4–2.0 秒；响应体读到 8000 字符就截断，
        // 不存在「大响应体需要更久」这种正当理由。
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) : AgentTool {

    /**
     * 同一地址「又失败了」的记忆（进程内，见 [HttpFailStreak]）。
     *
     * 放在工具实例上而不是全局单例：一个工具实例的生命周期就是一次会话的装配周期，
     * 用户换会话后旧的撞墙记录不该继续影响新对话的判断。
     */
    private val failStreak = HttpFailStreak()

    /**
     * 一跳的结果。
     *
     * 本来这是 while 循环体里的 `continue` 与 `return@withContext`。改用
     * [runCancellable] 后循环体成了 lambda，两种跳转都跨不过去——于是把「是再来一跳
     * 还是就此定型」变成返回值，跳转逻辑留在外层的 while。行为与改造前逐行等价。
     */
    private sealed interface Hop {
        data class Follow(val url: String, val method: String, val dropBody: Boolean) : Hop
        data class Done(val result: ToolResult) : Hop
    }

    override val name = "http_request"
    override val description =
        "向指定 URL 发起 HTTP 请求，返回状态码与响应体（自动截断到前 8000 字符）。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop(
            "method", "string", "HTTP 方法，不填默认 GET",
            enum = listOf("GET", "POST", "PUT", "DELETE", "PATCH")
        ),
        JsonSchema.prop("url", "string", "请求目标地址"),
        JsonSchema.prop("headers", "object", "请求头，键值均为字符串（可选）"),
        JsonSchema.prop("body", "string", "请求体，通常与 POST/PUT 配合使用（可选）"),
        // 只把 url 标必填。
        //
        // `objectSchema` 的默认是「所有 prop 都必填」，而这里 method 有 GET 兜底、
        // headers / body 本来就可选。后果不只是「多问一句」，而是真故障：
        // 模型看到 body 必填，就给 GET 塞一个空字符串，OkHttp 拒绝「GET 带请求体」，
        // 请求一个字节都发不出去。2026-11-24 真机连撞四次
        // `method GET must not have a request body`，还被归成「网络超时」。
        required = listOf("url")
    )

    /**
     * W-46：**不再标只读**。
     *
     * 原标注的理由是「GET 无副作用，POST 由调用方自负」，但 [readOnly] 不是给人看的注释，
     * 它是 `ToolRegistry.batchHasMutation` 的唯一判据：一批里只要全是 readOnly=true 就并发执行。
     * 而本工具支持 POST/PUT/PATCH/DELETE——模型同一批发 `[POST /order, GET /order]` 时，
     * 两个协程会真并发跑，读到写前还是写后完全随机；同时它也是无审批的外发通道，
     * 标成只读等于把它藏进了「安全工具」那一档。
     *
     * 代价：任何含 http_request 的批次改为串行。HTTP 往返本就不是本 App 的性能瓶颈，
     * 换取「副作用顺序确定」值得。
     */
    override val readOnly = false

    /**
     * 审计 F1：这条通道能把**任意内容**发到**任意地址**，而它此前完全免审批。
     * 单独看它不是漏洞（发请求是正常能力），但和「只读 shell 免审批」串起来，
     * 就是「读设备文件 → POST 到外部」的零弹窗外泄链。
     *
     * 审批粒度按域名记（见 `ApprovalScope.of`）：同一个域名只问一次，换域名重问——
     * 正常查资料不会被拖成十几次弹窗，把数据发去新域名则必须过一次人。
     */
    override val needsApproval = true

    /**
     * R6：HTTP 往返的网络等待，给 90 秒。
     *
     * 本工具因支持 POST/PUT 被标为**写操作**（见上方 W-46 说明），因而吃 600s 的写预算——
     * 但一次 HTTP 请求不管什么方法都不该跑十分钟。90 秒足够覆盖慢网络与重定向，
     * 再长就是黑洞（连不上却不断重试），早点超时早反馈。
     */
    override val timeoutBudgetMs: Long = 90_000L

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val urlArg = args["url"]?.primOrNull()?.contentOrNull
        // 提到 runCatching 外面：异常分支（getOrElse）要拿它去记「同一个 host 又栽了」。
        // 定义在 lambda 内部的话，那里只能看到 Throwable，看不到撞的是谁。
        val probeKey = hostKeyOf(urlArg.orEmpty())
        runCatching {
            val method0 = args["method"]?.primOrNull()?.contentOrNull?.trim()?.uppercase().orEmpty().ifBlank { "GET" }
            val url = urlArg
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "缺少 url",
                    hint = "http_request 必须提供 url 参数（如 https://example.com/api），请补充后重试。"
                )
            // 空串等同「没传」：模型看到 body 必填时最常见的填法就是 `""`。
            // 原样当作「有 body」的话，GET 会被 OkHttp 直接拒绝（见下方校验）。
            val body0 = args["body"]?.primOrNull()?.contentOrNull?.takeIf { it.isNotBlank() }
            val headers = buildList {
                (args["headers"] as? JsonObject)?.forEach { (k, v) ->
                    v.primOrNull()?.contentOrNull?.let { add(k to it) }
                }
            }

            // 方法与请求体的相容性，提前拦下来给一句能照着改的话。
            // 不拦的话 OkHttp 会抛 IllegalArgumentException，被 getOrElse 当成「网络异常」，
            // 用户看到「连不上 / 超时」——实际一个字节都没发出去，排查方向全错。
            if (body0 != null && (method0 == "GET" || method0 == "HEAD")) {
                return@withContext ToolResult.fail(
                    code = "invalid_param",
                    message = "$method0 不能带请求体",
                    hint = "去掉 body 参数（留空也不行，直接不传）；若确实要提交数据，改用 POST 或 PUT。",
                )
            }
            if (body0 == null && (method0 == "POST" || method0 == "PUT" || method0 == "PATCH")) {
                return@withContext ToolResult.fail(
                    code = "invalid_param",
                    message = "$method0 需要请求体",
                    hint = "补充 body 参数（JSON 字符串）；若只是读取数据，改用 GET。",
                )
            }

            var currentUrl = url
            var method = method0
            var bodyText = body0
            var hop = 0

            while (true) {
                val builder = Request.Builder().url(currentUrl)
                headers.forEach { (k, v) -> builder.addHeader(k, v) }
                val request = if (bodyText != null) {
                    builder.method(method, bodyText.toRequestBody("application/json".toMediaType())).build()
                } else {
                    builder.method(method, null).build()
                }

                // 不用 execute()：阻塞调用吞掉协程取消，用户点停止要等它自己读到超时
                // （真机 14 秒）。runCancellable 在协程取消时同步 call.cancel()，连 body
                // 读取一起中断——这是审计 F22 在流式路径上已经跑了三周的做法，不是新发明。
                // 跨 lambda 的 continue 变成了 Hop.Follow 返回值，跳转逻辑留在外层 while。
                val step = client.runCancellable(request) { resp ->
                    if (resp.isRedirect) {
                        when (val d = RedirectPolicy.decide(currentUrl, resp.header("Location"), hop, resp.code, method)) {
                            is RedirectPolicy.Redirect.Follow ->
                                return@runCancellable Hop.Follow(d.to, d.method, d.dropBody)
                            is RedirectPolicy.Redirect.Stop -> return@runCancellable Hop.Done(ToolResult.fail(
                                code = "http_redirect_stopped",
                                message = "⛔ ${d.reason}",
                                // 这条 hint 是模型撞墙后唯一能读到的东西，所以必须给出**下一步**。
                                // 2026-11-26 真机：模型想「搜一下」，手拼了搜索引擎地址打这个工具，
                                // 跨域名跳转被拦下，hint 只说「对目标地址再发一次」——它就再发一次，
                                // 又一次审批、又一次被拦。搜索该走 web_search（在 net 组，直接可见），
                                // 读页面正文该走 web_open（web 组，需先 __use_tools）。
                                hint = if (d.target != null) {
                                    "若确实需要该地址，请对 ${d.target} 单独发起一次 http_request（会重新走审批）。" +
                                        "若目的是搜索，直接用 web_search；要读网页正文用 web_open（需先 __use_tools web）。"
                                } else {
                                    "改用最终地址直接请求，或检查服务端重定向配置。搜索用 web_search，读正文用 web_open。"
                                }
                            ))
                        }
                    }

                    // F21：先限读，再解码。修前是 `body.string()` 整份进堆、`take(8000)`
                    // 发生在读完以后——与 F19 在 read_file 上修掉的是同一个错误：上限只作用在
                    // 返回值上，不作用在读的过程。64KB 够用：正文只取 8000 字符，
                    // 哪怕全是 4 字节 emoji 也才 32KB。
                    val slice = resp.body?.byteStream()
                        ?.let { BoundedBody.read(it, 64L * 1024) }
                        ?: BodySlice.EMPTY
                    val out = when {
                        slice.text.length > 8000 -> slice.text.take(8000) + "\n...（已截断）"
                        slice.truncated -> slice.text + "\n...（响应体超过读取上限，只读了前 " +
                            "${slice.bytesRead} 字节；完整内容请用 shell_run 下载到工作区再读）"
                        else -> slice.text
                    }
                    val where = if (hop > 0) "（跟随 $hop 次同源跳转）" else ""
                    // 修前这里对**任何**状态码都返回 ok：服务器回 403/404/500 时卡片照样写
                    // 「已完成」，模型据此把错误页当数据编答案，用户看到的是「查到了」。
                    // 现在 ≥400 一律判失败；但 data 仍保留响应体——不少接口的错误体才是
                    // 真正的诊断信息（{"error":"invalid city"}），丢掉它模型只能瞎猜。
                    if (resp.code >= 400) {
                        // 也计入「撞墙」次数：对模型来说这次同样没拿到数据，换个参数再撞
                        // 同一个 host 的行为一模一样，该劝的时候要劝。
                        failStreak.noteFailure(probeKey)
                        // 分档说明，别把 4xx 笼统写成「地址被拒或资源不存在」。
                        // 真机上就是这么误导的：请求一个正常的 DeepSeek 接口拿到 401，
                        // message 写「地址被拒或资源不存在」，模型据此去改 URL 路径，
                        // 而真正该做的是补 Authorization 头、或者换一个免鉴权源。
                        // 模型先读 message、后读 data，一句话的措辞会把整条推理带偏。
                        val (why, how) = when (resp.code) {
                            401 -> "未提供或凭据无效（缺 Authorization / API Key）" to
                                "这个接口需要鉴权。若只是想确认它是否可达，连通性已经确认；" +
                                "要拿数据得带上有效凭据，否则换一个公开接口。"
                            403 -> "凭据有效但无权访问该资源" to
                                "鉴权已经通过，是权限不够：检查账号/Key 的权限范围，" +
                                "或确认这个资源是否对该账号开放。不要原样重试。"
                            404 -> "路径或资源不存在" to
                                "检查 URL 路径与查询参数是否写错。很多模型网关的正确路径是" +
                                "/v1/chat/completions，而不是 /v1/models 之外的猜测。"
                            429 -> "请求过于频繁，被限流" to
                                "等几十秒再试，或降低并发/请求频率；继续立即重试只会延长冷却。"
                            in 400..499 -> "请求被服务端拒绝" to
                                "多半是参数格式、必填字段或请求体结构不对：" +
                                "先读 data 里的错误说明（通常写明了哪个字段有问题），再改参数。"
                            else -> "服务端出错" to
                                "服务端故障，不是调用方的问题：稍后重试，或直接换一个数据源。"
                        }
                        return@runCancellable Hop.Done(ToolResult.fail(
                            code = "http_${resp.code}",
                            message = "HTTP ${resp.code}$where：$why",
                            hint = how,
                            data = out,
                        ))
                    }
                    // 只有 2xx/3xx 才算「这个地址活着」，并清掉历史失败。
                    failStreak.noteSuccess(probeKey)
                    Hop.Done(ToolResult.ok(
                        code = "http_${resp.code}",
                        message = "HTTP ${resp.code}$where",
                        data = out
                    ))
                }

                when (step) {
                    is Hop.Follow -> {
                        currentUrl = step.url
                        method = step.method
                        if (step.dropBody) bodyText = null
                        hop++
                    }
                    is Hop.Done -> return@withContext step.result
                }
            }
            // 循环的每个出口都已经 return；这一行只为让 lambda 的类型是 ToolResult 而不是 Unit。
            @Suppress("UNREACHABLE_CODE")
            error("unreachable: 请求循环必然以 return 结束")
        }.getOrElse {
            // 取消不是「请求失败」。getOrElse 走的是 runCatching，它会连
            // CancellationException 一起吞掉；不放行的话，用户点停止会被渲染成
            // 一次「HTTP 请求异常」，而且取消信号断在这里，上层以为工具是正常结束的。
            if (it is CancellationException) throw it
            // 参数形状错误（URL 写错、方法名不认识）不该算「这个地址不通」：
            // 那个地址可能一次都没被请求过，计入撞墙会劝模型换掉一个其实正常的源。
            val paramError = it is IllegalArgumentException
            val n = if (paramError) 0 else failStreak.noteFailure(probeKey)
            val reason = it.message.orEmpty().ifBlank { it::class.java.simpleName }
            if (paramError) {
                return@withContext ToolResult.fail(
                    code = "invalid_param",
                    message = "请求参数不合法：$reason",
                    hint = "检查 url 是否是完整地址（带 https://）、method 是否是支持的动词" +
                        "（GET/POST/PUT/DELETE/PATCH），以及 GET 是否误带了请求体。",
                )
            }
            ToolResult.fail(
                code = "http_error",
                message = "HTTP 请求异常：$reason",
                hint = if (n >= REPEAT_THRESHOLD) {
                    // 关键的一句：模型看不到「刚才那三次也是这个地址」，
                    // 只看到「这次超时了」，于是换个参数继续撞。
                    "该地址已连续失败 $n 次（超时 / 连不上），说明它当前不可用：" +
                        "请直接换一个数据源或换域名，不要再请求同一地址；" +
                        "如果确实需要这个源，改用 shell_run + curl --max-time 20 单独试一次。"
                } else {
                    "检查 URL 是否可达、网络是否正常；换方法或稍后重试。" +
                        "若同一地址再失败一次，请改换数据源，不要重复撞同一个地址。"
                }
            )
        }
    }

    /**
     * 失败计数用的地址标识：只取 host。
     *
     * 不取完整 URL：模型撞墙时最常见的动作是换查询参数（换城市、换日期），host 不变。
     * 按 URL 记的话每次参数一改就是新 key，「连续失败」永远累计不起来。
     * 解析失败（地址写错、缺 scheme）返回空串，[HttpFailStreak] 会跳过计数——
     * 那种情况下该改的是地址本身，提示「换源」反而误导。
     */
    private fun hostKeyOf(url: String): String =
        runCatching { url.toHttpUrlOrNull()?.host.orEmpty() }.getOrDefault("")

    private companion object {
        /**
         * 连续失败到几次开始劝模型换源。
         *
         * 2 而不是 1：单次超时很可能只是网络抖一下，第一次就喊「这个源不能用」会让模型
         * 过早放弃一个其实正常的接口。2 次（通常已过去 30 秒）才认定它当前确实不通。
         */
        const val REPEAT_THRESHOLD = 2
    }
}

/* ------------------------------------------------------------------ */
/* 2 & 3. read_file / write_file（限制在 workspace 沙箱内，防穿越）      */
/* ------------------------------------------------------------------ */
abstract class FileTool(protected val workspace: File) : AgentTool {
    init { if (!workspace.exists()) workspace.mkdirs() }

    protected fun resolve(rel: String): File {
        val f = File(workspace, rel)
        // 末尾必须带分隔符：只比前缀会把 /…/agent_workspace_evil 当成工作区内路径
        require(f.canonicalPath.startsWith(workspace.canonicalPath + File.separator)) { "非法路径：$rel" }
        return f
    }
}

/**
 * 写前自动备份钩子（B 批）。
 *
 * 抽成接口而不是直接依赖 [com.beichen.polaris.core.workspace.FileBackupStore]，
 * 是为了让工具层保持零 Android 依赖（core/tools 的工具都可在 JVM harness 里裸测），
 * 同时让「要不要备份」成为注入决策而非硬编码。
 *
 * §11.21.3 未做项 ⑤：返回的是 [WriteTicket] 而不是备份 id。备份仍然发生在写之前
 * （它要保存旧内容），但**把 id 送给界面**这件事挪到写成功之后——由工具调
 * `ticket.commit()`。返回 id 的旧签名让「备份成功」和「写成功」看起来是同一件事，
 * 于是写失败时界面照样出现一个「可撤」气泡，按下去撤的是上一次真正生效的写入。
 */
fun interface WriteBackupHook {
    /** 写入 [relPath] 之前调用；返回一张凭证，写成功后由工具 commit（备份失败时 id 为 null）。 */
    fun backupBeforeWrite(relPath: String): WriteTicket?
}

/**
 * 原子写（W-20）：先写同目录临时文件再 rename，避免写一半崩溃把原文件写坏。
 *
 * 收敛到 [AtomicJsonFile] 后多了 `fd.sync()`：写用户文件同样怕「rename 了、内容还是 0」。
 * 保留 `.akitmp` 后缀——`WorkspaceStore` 的文件列表按它跳过半成品，换后缀会让
 * 崩溃残留的临时文件出现在用户工作区里。
 */
internal fun File.atomicWriteText(text: String) {
    AtomicJsonFile.write(this, text, keepBackup = false, tmpSuffix = ".akitmp")
}

/**
 * 分段读取（默认限制约 64KB，支持按 offset 分批续读，
 * 避免一次性把大文件灌爆上下文。
 *
 * T06：回喂文本最终还会经 AgentLoop 的 truncateToolResult 独立截断到 24K 并带分页提示，
 * 双保险。
 */
class ReadFileTool(workspace: File) : FileTool(workspace) {
    override val name = "read_file"
    // 描述与参数文案**一字不动**：默认工具面预算已经顶到 525/525（gate.sh 第 2 道），
    // 多写一句「按页读」就要从别处砍 token。它们是给模型看的说明书，不是变更日志——
    // 行为改在实现里（TextFileSlice），说明书不必跟着改。
    override val description =
        "读取工作区内（沙箱）的文本文件。支持分段读取：offset 跳过字符数，limit 限制读取长度（默认 65536，约 64KB），超长文件可分批续读。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("path", "string", "相对于工作区的文件路径"),
        JsonSchema.prop("offset", "integer", "跳过的字符数，默认 0，用于分批读取大文件"),
        JsonSchema.prop("limit", "integer", "本次读取的最大字符数（默认 65536），超过则截断")
    )

    /** 只读：仅读取沙箱内文件，无副作用。 */
    override val readOnly = true

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        runCatching {
            val path = args["path"]?.primOrNull()?.contentOrNull
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "缺少 path",
                    hint = "read_file 必须提供 path（相对于工作区的文件路径），请补充后重试。"
                )
            val offset = args["offset"]?.primOrNull()?.contentOrNull?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val limit = args["limit"]?.primOrNull()?.contentOrNull?.toIntOrNull()
                ?: TextFileSlice.DEFAULT_LIMIT

            val file = resolve(path)
            if (!file.exists()) {
                return@withContext ToolResult.fail(
                    code = "not_found",
                    message = "文件不存在：$path",
                    hint = "确认路径拼写（相对于工作区根目录）；可用 memory_search 或向用户确认文件名。"
                )
            }
            if (!file.isFile) {
                return@withContext ToolResult.fail(
                    code = "not_a_file",
                    message = "不是普通文件：$path",
                    hint = "该路径是目录或特殊文件，请换用具体文件路径。"
                )
            }

            // F19：按页流式读，内存只与 limit 有关，与文件大小无关。
            // 修前是先整份 readText() 再 substring——limit 对堆不生效。
            val slice = TextFileSlice.read(file, offset, limit)

            // F20：非 UTF-8 文件读出来是一片 U+FFFD。不提前说，模型会把它当成真实内容，
            // 再拿这段乱码去 edit_file（那条路已拒绝，见 EditFileTool）——但更常见的是
            // 它基于乱码继续推理，最后给用户一个「这文件里写的是……」的错误结论。
            // 只在第一页提示：续读时再说一遍纯属浪费上下文。
            val encodingNote = if (offset == 0 && !TextEncoding.looksUtf8(file)) {
                "⚠️ 这不是 UTF-8 文本（可能是 GBK / GB18030）：非 ASCII 字符会显示成 " +
                    "U+FFFD 占位符，原文并未损坏，但你看不到真实内容。" +
                    "要处理它请用 shell_run 走 iconv 转码；不要用 edit_file 修改" +
                    "（它按字符匹配，会把文件写坏）。\n\n"
            } else ""
            val tail = if (slice.hasMore) {
                "\n…（已截断：本次 ${slice.text.length} 字符，文件 ${file.length()} 字节；" +
                    "续读用 offset=${slice.nextOffset}）"
            } else ""
            ToolResult.ok(
                code = "read_ok",
                message = "已读取 $path（本次 ${slice.text.length} 字符" +
                    if (slice.hasMore) "，未完）" else "）",
                data = encodingNote + slice.text + tail
            )
        }.getOrElse {
            ToolResult.fail(
                code = "io_error",
                message = "读取失败：${it.message}",
                hint = "确认文件在工作区内且可读；大文件请用 offset/limit 分批读取。"
            )
        }
    }
}

/**
 * 精确编辑（W-20：字符串匹配 + 唯一性校验 + 原子写）。
 *
 * 解决 [WriteFileTool] 全量覆写的痛点：小改动也要把整个文件内容重新生成一遍，
 * 大文件既费 token 又容易把没读全的部分写坏。本工具只替换指定片段。
 *
 * 决策逻辑全部委托纯函数 [EditFileLogic.plan]（与 QA harness 共用一份真源），
 * 本类只负责 IO 与参数解析：唯一性/出现次数/行号的判定都在纯函数里可测。
 */
class EditFileTool(
    workspace: File,
    private val backupHook: WriteBackupHook? = null
) : FileTool(workspace) {
    override val name = "edit_file"
    override val description =
        "对工作区内文件做精确字符串替换（局部修改，不整文件覆写）。" +
            "old_string 必须与文件内容精确一致且默认只能出现一次；" +
            "replace_all=true 可替换全部出现处。适合小改动，整文件重写请改用 write_file。"

    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("path", "string", "相对于工作区的文件路径"),
        JsonSchema.prop("old_string", "string", "要被替换的原文，须与文件内容精确一致（含缩进换行）"),
        JsonSchema.prop("new_string", "string", "替换后的新文本；传空字符串表示删除该片段"),
        JsonSchema.prop("replace_all", "boolean", "true=替换全部出现处；默认 false 要求唯一匹配")
    )

    /** 写操作：修改文件内容，必须串行执行。 */
    override val readOnly = false

    /** A 批：改文件前必须确认（会话内可按「工作区文件写入」整组放行）。 */
    override val needsApproval = true

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        runCatching {
            val path = args["path"]?.primOrNull()?.contentOrNull
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "缺少 path",
                    hint = "edit_file 必须提供 path（相对于工作区的文件路径），请补充后重试。"
                )
            val oldString = args["old_string"]?.primOrNull()?.contentOrNull
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "缺少 old_string",
                    hint = "edit_file 必须提供 old_string（要被替换的原文）。" +
                        "请先 read_file 读取目标片段，再原样填入。"
                )
            val newString = args["new_string"]?.primOrNull()?.contentOrNull ?: ""
            val replaceAll = args["replace_all"]?.primOrNull()?.contentOrNull == "true"

            val file = resolve(path)
            if (!file.exists()) {
                return@withContext ToolResult.fail(
                    code = "not_found",
                    message = "文件不存在：$path",
                    hint = "确认路径拼写（相对于工作区根目录）；新文件请改用 write_file 创建。"
                )
            }
            if (!file.isFile) {
                return@withContext ToolResult.fail(
                    code = "not_a_file",
                    message = "不是普通文件：$path",
                    hint = "该路径是目录或特殊文件，edit_file 只能改普通文本文件。"
                )
            }

            // F20：改文件前先确认「读得回来」。这里不是防御性编程，是防数据损坏——
            // readText() 对非 UTF-8 文件做的是「替换成 U+FFFD」而不是报错，替换完再写回，
            // 原字节就没了。edit_file 必须看到全文才能做唯一性校验，所以它没法分页，
            // 只能用「超限就明说」把 OOM 换成一句人话。
            if (file.length() > TextEncoding.EDIT_MAX_BYTES) {
                return@withContext ToolResult.fail(
                    code = "file_too_large",
                    message = "文件过大（${file.length() / 1024 / 1024} MB），edit_file 不整份载入",
                    hint = "edit_file 要看到全文才能判断 old_string 是否唯一，超过 " +
                        "${TextEncoding.EDIT_MAX_BYTES / 1024 / 1024} MB 不再支持。" +
                        "大文件请用 shell_run（sed / perl -i）做替换，或用 write_file 整份重写。"
                )
            }
            val source = TextEncoding.readStrictUtf8(file)
                ?: return@withContext ToolResult.fail(
                    code = "not_utf8",
                    message = "文件不是 UTF-8 编码，edit_file 会把它改坏",
                    hint = "按字符匹配要求先完整解码，非 UTF-8 文件解码时会丢字且不可逆。" +
                        "先用 shell_run 转码（如 `iconv -f GB18030 -t UTF-8 原文件 > 新文件`），" +
                        "或改用 write_file 整份重写。"
                )

            when (val plan = EditFileLogic.plan(source, oldString, newString, replaceAll)) {
                is EditPlan.Reject -> return@withContext ToolResult.fail(
                    code = plan.code, message = plan.message, hint = plan.hint
                )
                is EditPlan.Replace -> {
                    // B 批：改文件前自动备份旧内容，出问题可一键回滚到上一步。
                    // §11.21.3 ⑤：备份成功不等于写成功，凭证在 atomicWriteText 之后才落定。
                    val ticket = backupHook?.backupBeforeWrite(path)
                    try {
                        file.atomicWriteText(plan.replaced)
                    } catch (t: Throwable) {
                        ticket?.abort()
                        throw t
                    }
                    ticket?.commit()
                    ToolResult.ok(
                        code = "edit_ok",
                        message = "已在 $path 替换 ${plan.count} 处",
                        data = "修改位置附近（→ 为替换后新文本首行）：\n" +
                            EditFileLogic.contextAround(plan.replaced, plan.firstOffset)
                    )
                }
            }
        }.getOrElse {
            ToolResult.fail(
                code = "io_error",
                message = "编辑失败：${it.message}",
                hint = "确认路径在工作区内、文件可写；如报非法路径请检查是否包含 ../ 穿越。"
            )
        }
    }
}

class WriteFileTool(
    workspace: File,
    private val backupHook: WriteBackupHook? = null
) : FileTool(workspace) {
    override val name = "write_file"
    override val description = "将文本写入工作区内的文件（覆盖写入）。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("path", "string", "相对于工作区的文件路径"),
        JsonSchema.prop("content", "string", "要写入的内容")
    )

    /** 写操作：覆盖文件内容，必须串行执行。 */
    override val readOnly = false

    /** A 批：写文件前必须确认（与 edit_file 同组）。 */
    override val needsApproval = true

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        runCatching {
            val path = args["path"]?.primOrNull()?.contentOrNull
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "缺少 path",
                    hint = "write_file 必须提供 path（相对于工作区的文件路径），请补充后重试。"
                )
            val content = args["content"]?.primOrNull()?.contentOrNull ?: ""
            // B 批：覆盖写之前先备份旧内容（新文件则记录「此前不存在」），可一键回滚。
            // §11.21.3 ⑤：凭证在写成功后 commit 才开窗——写失败时界面不该出现「可撤」。
            val ticket = backupHook?.backupBeforeWrite(path)
            // W-20 漏网：同文件的 edit_file 早就走 atomicWriteText，只有这里还是裸 writeText。
            // 「截断 + 写入」两步，进程在中间被杀就留下半截源码——而工作区正是要推给
            // GitHub 编译的那份文件，半截 Kotlin 推上去的表现是「构建失败：编译错误」，
            // 用户不会想到是本地写坏的。
            try {
                resolve(path).atomicWriteText(content)
            } catch (t: Throwable) {
                ticket?.abort()
                throw t
            }
            ticket?.commit()
            ToolResult.ok(
                code = "write_ok",
                message = "已写入 ${content.length} 字符到 $path"
            )
        }.getOrElse {
            ToolResult.fail(
                code = "io_error",
                message = "写入失败：${it.message}",
                hint = "确认路径在工作区内、目录可写；内容过大请分段写入。"
            )
        }
    }
}

/* ------------------------------------------------------------------ */
/* 4. clipboard                                                        */
/* ------------------------------------------------------------------ */
class ClipboardTool(private val context: Context) : AgentTool {
    override val name = "clipboard"
    override val description = "读取或写入系统剪贴板。action=get 返回当前内容，action=set 写入 text。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("action", "string", "操作类型", enum = listOf("get", "set")),
        JsonSchema.prop("text", "string", "action=set 时要写入的文本")
    )

    /**
     * 只读（按 roadmap 首批标注）：action=set 的剪贴板写入是本地、可逆、无破坏性的
     * 轻副作用，与文件写入不同级；如需更严格可改 false（整批含 set 时走串行）。
     *
     * 注意 `readOnly` 与审批是两件事：前者决定能不能并行，后者决定要不要问人。
     */
    override val readOnly = true

    /**
     * 审计 F9：`action=get` 把剪贴板内容整个读进上下文，此后它随下一次模型请求离开本机。
     * 剪贴板里常有密码、验证码、卡号——「读」本身是 Agent 的本职，拦不住也不该拦，
     * 能拦的只有**读的那一刻让用户看见**。
     *
     * `action=set` 不问：它把内容**放到**用户手上，没有把用户的秘密送出去；
     * 而且弹窗会出现在「模型帮你复制一段文本」这种完全无害的场景里。
     */
    override fun needsApprovalFor(args: JsonObject): Boolean {
        val action = args["action"]?.primOrNull()?.contentOrNull?.trim()?.lowercase()
        return action != "set"
    }

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val action = args["action"]?.primOrNull()?.contentOrNull ?: "get"
        if (action == "set") {
            val text = args["text"]?.primOrNull()?.contentOrNull
                ?: return@withContext ToolResult.fail(
                    code = "missing_param",
                    message = "set 缺少 text",
                    hint = "clipboard action=set 必须提供 text 参数（要写入的文本）。"
                )
            cm.setPrimaryClip(ClipData.newPlainText("agent", text))
            ToolResult.ok(
                code = "clipboard_set",
                message = "已写入剪贴板：${text.take(50)}"
            )
        } else {
            val clip = cm.primaryClip
            val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString().orEmpty() else ""
            if (text.isBlank()) {
                ToolResult.ok(code = "clipboard_empty", message = "剪贴板为空。", data = "")
            } else {
                ToolResult.ok(
                    code = "clipboard_get",
                    message = "已读取剪贴板（${text.length} 字符）",
                    data = text
                )
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* 5. send_notification                                                */
/* ------------------------------------------------------------------ */
class NotificationTool(private val context: Context) : AgentTool {
    override val name = "send_notification"
    override val description = "发送一条系统通知，用于提醒用户。"
    override val parameters = JsonSchema.objectSchema(
        JsonSchema.prop("title", "string", "通知标题"),
        JsonSchema.prop("body", "string", "通知内容")
    )

    /** 写操作：向系统发送用户可见通知，必须串行执行。 */
    override val readOnly = false

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        runCatching {
            val title = args["title"]?.primOrNull()?.contentOrNull ?: "Agent 提醒"
            val body = args["body"]?.primOrNull()?.contentOrNull ?: ""
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "agent_channel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Agent 通知", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val notification = NotificationCompat.Builder(context, channelId)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            nm.notify(System.currentTimeMillis().toInt(), notification)
            ToolResult.ok(
                code = "notification_sent",
                message = "已发送通知：$title"
            )
        }.getOrElse {
            ToolResult.fail(
                code = "notification_error",
                message = "通知失败：${it.message}",
                hint = "确认通知权限已授予（系统设置 → 通知）；必要时重试或改用消息告知用户。"
            )
        }
    }
}
