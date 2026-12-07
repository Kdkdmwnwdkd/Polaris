#!/usr/bin/env kotlin
/**
 * 前缀稳定性 harness：**工具表字节是否足以让 KV 缓存复用**（总表 §7 第 2 条）。
 *
 * ## 这条为什么值得单独立一个 harness
 *
 * 供应商的 KV 缓存按**请求体前缀逐字节**匹配。工具表在请求体里排在最前（system 之后、
 * 消息之前），它只要变一个字节，后面全部作废：云端全额计费（价差约 10 倍）、
 * 端侧从头 prefill（用户只感觉「这轮特别慢」）。
 *
 * 而工具表**极易在无声无息中变成不稳定的**：
 * - 排序少一个二级键（只按 rank 不按 name）→ 同组内工具顺序跟着注册序走；
 * - 有人把 `mapOf` 换成 `hashMapOf` 构 schema → 字段顺序变成哈希序；
 * - 有人为了好看给 description 拼上「当前 X 个」这类每轮变的数字。
 *
 * 这三种错**都不会报错**，单测也不会红，真机上只表现为「变慢、变贵」。
 * 所以判据必须直接量字节，而不是读代码「看起来对」。
 *
 * ## 判据的取法
 *
 * 全部用**乱序输入**和**重复调用的字节比对**，不用「断言某个固定字符串」——
 * 后者会在工具改名时假红，而真问题（顺序依赖输入）却验不出来。
 *
 * 运行：bash scripts/qa/run-prefix-stability-verification.sh
 */

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.JsonSchema
import com.beichen.polaris.core.KernelExposure
import com.beichen.polaris.core.ToolResult
import com.beichen.polaris.core.ToolSchemaJson
import com.beichen.polaris.core.capability.CapabilityManifest
import kotlinx.serialization.json.JsonObject
import java.util.Random

private var pass = 0
private val fails = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        pass++
        println("  ✅ $name${if (detail.isEmpty()) "" else "  ($detail)"}")
    } else {
        fails += name
        println("  ❌ $name${if (detail.isEmpty()) "" else "  ($detail)"}")
    }
}

/**
 * 假工具：名字用仓库里的真名（决定分组与排序位置），描述按真实长度写。
 *
 * 参数 schema 刻意做成**三个字段**（含一个 enum、一个数组），这样序列化歧义
 * （键序、null 字段是否写出）才有机会暴露；单字段的 schema 无论怎么实现都一样。
 */
private val NAMES = listOf(
    "app_launch", "app_list", "clipboard", "device_notifications", "edit_file",
    "http_request", "memory_search", "memory_write", "read_file", "shell_run",
    "ui_click", "ui_input", "ui_key", "ui_screenshot", "ui_swipe", "ui_tap", "ui_tree",
    "web_open", "web_search", "workflow_list", "write_file",
    // 推不出分组的前缀：模拟插件 / 第三方注册的工具（落进常驻的 misc 组）
    "weather", "wordcount"
)

private fun fakeTools(): List<AgentTool> = NAMES.map { n ->
    object : AgentTool {
        override val name: String = n
        override val description: String =
            "$n：执行 $n 相关操作。适用于需要 $n 的场景；调用前请确认参数有效，" +
                "返回结果可能是文本或结构化数据，失败时会给出原因与重试建议。"

        override val parameters: JsonSchema = JsonSchema(
            type = "object",
            properties = mapOf(
                "target" to JsonSchema.Property("string", "目标对象"),
                "mode" to JsonSchema.Property(
                    type = "string",
                    description = "执行模式",
                    enum = listOf("fast", "safe")
                ),
                "flags" to JsonSchema.Property(
                    type = "array",
                    description = "附加开关",
                    items = JsonSchema.Property("string", "开关名")
                )
            ),
            required = listOf("target")
        )

        override suspend fun execute(args: JsonObject): ToolResult = ToolResult.ok(message = "ok")
    }
}

/**
 * 按 OpenAI function-calling 的报文结构拼出工具表。
 *
 * 用真实序列化入口 [ToolSchemaJson.objectSchema]，不手写拼接——手写会把
 * 「序列化层自己不稳定」这个最可能的问题排除在测量之外。
 */
private fun payload(tools: List<AgentTool>): String = buildString {
    for (t in tools) {
        append("{\"type\":\"function\",\"function\":{\"name\":")
        append(quote(t.name))
        append(",\"description\":")
        append(quote(t.description))
        append(",\"parameters\":")
        append(ToolSchemaJson.objectSchema(t.parameters).toString())
        append("}}")
    }
}

private fun quote(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** 全量按 0..n-1 打乱（Fisher–Yates，种子固定：失败时可复现）。 */
private fun shuffled(all: List<AgentTool>, seed: Long): List<AgentTool> {
    val r = Random(seed)
    val out = all.toMutableList()
    for (i in out.lastIndex downTo 1) {
        val j = r.nextInt(i + 1)
        val t = out[i]; out[i] = out[j]; out[j] = t
    }
    return out
}

private fun planOf(all: List<AgentTool>, active: MutableSet<String> = mutableSetOf()) =
    KernelExposure.plan(all, providerId = "openai", forceFull = false, active = active)

fun main() {
    val all = fakeTools()

    println("== A 工具表顺序与注册序无关（§7 第 2 条核心） ==")

    // 基准：清单顺序
    val base = planOf(all)
    val baseNames = base.visible.map { it.name }
    check("基准可见数 > 0", baseNames.isNotEmpty(), "${baseNames.size} 个")

    // 20 次不同打乱，名字序列必须完全一致
    val variants = (1L..20L).map { planOf(shuffled(all, it)).visible.map { it.name } }
    val distinct = variants.distinct()
    check(
        "打乱输入 20 次，可见工具顺序完全一致",
        distinct.size == 1,
        "得到 ${distinct.size} 种序列"
    )

    // 字节级：payload 也必须一致（名字一致但描述/schema 顺序不同的话这里会红）
    val basePayload = payload(base.visible)
    val payloadVariants = (1L..20L).map { payload(planOf(shuffled(all, it)).visible) }.distinct()
    check(
        "打乱输入 20 次，工具表字节完全一致",
        payloadVariants.size == 1,
        "得到 ${payloadVariants.size} 种字节序列，${basePayload.length} 字符"
    )

    println("\n== B 序列化确定性（同一输入重复序列化） ==")

    val s1 = ToolSchemaJson.objectSchema(all.first().parameters).toString()
    val s2 = ToolSchemaJson.objectSchema(all.first().parameters).toString()
    check("同一 schema 两次序列化逐字节相同", s1 == s2)
    check("schema 序列化含全部嵌套字段", listOf("enum", "items", "required").all { it in s1 })

    // LinkedHashMap 的插入序必须被保留：字段顺序变了，前缀就变了
    val order = listOf("target", "mode", "flags").map { s1.indexOf("\"$it\"") }
    check("schema 字段按声明顺序输出", order == order.sorted(), "位置 $order")

    println("\n== C 只有工具面变才变（active 不变 → 字节不变） ==")

    val act = mutableSetOf<String>()
    val p1 = planOf(all, act)
    val actNames1 = act.toSet()
    val p2 = planOf(all, act)
    check("同一 active 连续两次 plan，激活集合不变", act.toSet() == actNames1, "$actNames1")
    check("同一 active 连续两次 plan，工具表字节相同", payload(p1.visible) == payload(p2.visible))

    // 扩组后：file 组工具的相对顺序必须仍是原序列的子序列（防「扩组导致全表重排」）
    val appTool = object : AgentTool {
        override val name = "app_list"
        override val description = "列出已安装应用"
        override val parameters: JsonSchema = JsonSchema(
            properties = mapOf("filter" to JsonSchema.Property("string", "过滤词")),
            required = emptyList()
        )
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult.ok(message = "ok")
    }
    val withApp = all + appTool
    val act2 = mutableSetOf("ui")
    val expanded = planOf(withApp, act2)
    val fileSeq = baseNames.filter { CapabilityManifest.groupOf(it) == "file" }
    val expandedSeq = expanded.visible.map { it.name }
    val keptInOrder = fileSeq.filter { it in expandedSeq }
    check(
        "扩组后 file 组工具仍按原顺序出现",
        keptInOrder == fileSeq,
        "${keptInOrder.size} 个"
    )
    check(
        "扩组确实新增了工具",
        expandedSeq.size > baseNames.size,
        "${baseNames.size} → ${expandedSeq.size}"
    )

    println("\n== D 工具表里不含每轮会变的内容 ==")

    // 时间戳 / 日期 / 计数这类东西一旦进了 description 或 schema，前缀每轮都会断。
    val tsPatterns = listOf(
        Regex("""\b\d{4}-\d{2}-\d{2}\b"""),
        Regex("""\b\d{1,2}:\d{2}(:\d{2})?\b"""),
        Regex("""当前(时间|时刻)"""),
        Regex("""今天是""")
    )
    val hit = tsPatterns.firstOrNull { it.containsMatchIn(basePayload) }
    check("工具表不含时间戳/日期/当前时间", hit == null, hit?.pattern ?: "")

    // 元工具（__use_tools）的描述里带组清单，它随 active 变是**有意**的；
    // 但它必须排在业务工具之后，否则它的变化会把业务工具的前缀一起拖下水。
    check(
        "两个元工具固定在末尾",
        base.visible.takeLast(2).map { it.name }.toSet() ==
            setOf(KernelExposure.USE_TOOLS, KernelExposure.FIND_TOOLS)
    )

    println("\n=== 汇总: $pass passed, ${fails.size} failed ===")
    if (fails.isNotEmpty()) {
        fails.forEach { println("  FAIL: $it") }
        kotlin.system.exitProcess(1)
    }
}
