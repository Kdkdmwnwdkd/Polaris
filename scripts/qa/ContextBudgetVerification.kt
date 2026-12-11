#!/usr/bin/env kotlin
/**
 * W-10 QA 行为验证 harness：上下文预算治理（[com.beichen.polaris.core.agent.ContextBudget]）。
 *
 * 背景：W-9 之前上下文只按「消息条数」（40 条）滑动，而单条工具结果上限 24k 字符——
 * 条数对体积没有解释力；且截图 base64 每轮全量重发（768px JPEG 约 6~12 万字符）。
 * 真机体感「越跑越慢、越跑越贵」的上下文侧根因即此。
 *
 * 本 harness 只测**纯函数**（零 Android 依赖，JVM 直跑）：
 *  A. 估算口径：CJK/ASCII 配比、图片按张计价（不按 base64 字符数）；
 *  B. 图片裁剪：只留最近 N 张工具截图、首条用户消息的图不裁、入参不被修改；
 *  C. 预算压缩：超限丢最老完整步、保留任务锚点与当前步、tool_call↔tool 结果配对不破、
 *     条数硬上限继续生效、未超限时零改动。
 *
 * 运行方式见 scripts/qa/run-context-budget-verification.sh（离线，仅用 Gradle 缓存内构件）。
 */

import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.SystemMessage
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.ToolMessage
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.ContextBudget
import kotlinx.serialization.json.JsonObject

/* ------------------------------ 迷你断言框架 ------------------------------ */

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("  PASS  $name")
    } catch (t: Throwable) {
        failures += name
        println("  FAIL  $name -> ${t.message}")
    }
}

private fun assertTrue(name: String, cond: Boolean) {
    if (!cond) throw AssertionError("expected true: $name")
}

private fun assertNear(name: String, expected: Int, actual: Int, tolerance: Int) {
    if (kotlin.math.abs(expected - actual) > tolerance) {
        throw AssertionError("[$name] expected $expected ±$tolerance but was $actual")
    }
}

private fun assertEquals(name: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("[$name] expected <$expected> but was <$actual>")
}

/* ------------------------------ 测试数据 ------------------------------ */

private fun big(n: Int): String = "测".repeat(n)

/** 10 万字符的假 data URL：若按字符计 token 会得 2.5 万，正确口径只算 900。 */
private fun fakeImage(): String = "data:image/jpeg;base64," + "A".repeat(100_000)

private fun call(id: String, name: String) = ToolCall(id, name, JsonObject(emptyMap()))

/** 一「步」= assistant(tool_calls) + 工具结果 + 截图回灌，返回 4 条消息。 */
private fun step(id: String, chars: Int, withImage: Boolean = true, isError: Boolean = false): List<ChatMessage> {
    val out = mutableListOf<ChatMessage>(
        AssistantMessage("", listOf(call(id, "ui_tree"))),
        ToolMessage(id, "ui_tree", JsonObject(emptyMap()), big(chars), isError)
    )
    if (withImage) out += UserMessage("请看下面由工具返回的画面：", listOf(fakeImage()))
    return out
}

private fun pairingIntact(messages: List<ChatMessage>): Boolean {
    for (i in messages.indices) {
        val t = messages[i] as? ToolMessage ?: continue
        var j = i - 1
        var matched = false
        while (j >= 0) {
            val a = messages[j] as? AssistantMessage
            if (a != null) {
                matched = a.toolCalls.any { it.id == t.id }
                break
            }
            j--
        }
        if (!matched) return false
    }
    return true
}

fun main() {
    println("== W10-A 估算口径（CJK 感知 / 图片按张计价）==")
    check("空串 = 0 token") {
        assertEquals("empty", 0, ContextBudget.estimateTokens(""))
    }
    check("1000 个汉字 ≈ 1000 token") {
        assertNear("cjk", 1000, ContextBudget.estimateTokens(big(1000)), 100)
    }
    check("4000 个 ASCII ≈ 1000 token") {
        assertNear("ascii", 1000, ContextBudget.estimateTokens("a".repeat(4000)), 100)
    }
    check("图片按张计价：10 万字符 base64 只算 900，不按字符数") {
        val msg = UserMessage("看图", listOf(fakeImage()))
        val tokens = ContextBudget.messageTokens(msg)
        assertNear("image-token", 900 + 2, tokens, 50)
    }
    check("整段历史 = 各条之和") {
        val msgs = listOf<ChatMessage>(SystemMessage("提示"), UserMessage("你好"))
        assertEquals("sum", ContextBudget.messageTokens(msgs[0]) + ContextBudget.messageTokens(msgs[1]), ContextBudget.totalTokens(msgs))
    }
    check("本地 llama 通道：预算压到 2k（n_ctx 默认 4096，不能按云端 24k 发）") {
        assertEquals("local", ContextBudget.LOCAL_LLAMA_BUDGET_TOKENS, ContextBudget.budgetForProvider("local-llama", 24_000))
    }
    check("云端通道：预算原样（不动用户配置）") {
        assertEquals("cloud", 24_000, ContextBudget.budgetForProvider("openai", 24_000))
    }
    check("本地通道配置更小：尊重配置，绝不上调") {
        assertEquals("min", 1_000, ContextBudget.budgetForProvider("local-llama", 1_000))
    }
    check("W11 单条结果上限：本地 2k 预算 → 2.4k 字符（原来 24k 单条就爆）") {
        assertEquals("local-limit", 2_400, ContextBudget.toolResultLimitChars("local-llama", 24_000))
    }
    check("W11 单条结果上限：云端仍 24k 封顶（行为不变）") {
        assertEquals("cloud-cap", 24_000, ContextBudget.toolResultLimitChars("openai", 24_000))
    }
    check("W11 单条结果上限：云端小预算按 1.2 倍收敛") {
        assertEquals("cloud-small", 6_000, ContextBudget.toolResultLimitChars("openai", 5_000))
    }
    check("W11 单条结果上限：极预算有 1000 字符下限（不截成残句）") {
        assertEquals("floor", 1_000, ContextBudget.toolResultLimitChars("local-llama", 100))
    }

    println("\n== W10-B 图片裁剪（只留最近 N 张工具截图）==")
    check("4 张工具截图 keepLast=2：前 2 张剥图 + 追加省略标记，后 2 张原样") {
        val anchor = UserMessage("任务：按这张图改", listOf(fakeImage())) // 锚点图不裁
        val imgs = (1..4).map { UserMessage("请看下面由工具返回的画面：", listOf(fakeImage())) }
        val input = listOf<ChatMessage>(SystemMessage("s"), anchor) + imgs
        val out = ContextBudget.pruneImages(input, keepLast = 2)
        assertEquals("size", input.size, out.size)
        assertTrue("anchor intact", (out[1] as UserMessage).images.isNotEmpty())
        assertTrue("1st pruned", (out[2] as UserMessage).images.isEmpty())
        assertTrue("2nd pruned", (out[3] as UserMessage).images.isEmpty())
        assertTrue("note added", (out[2] as UserMessage).content.endsWith(ContextBudget.PRUNED_IMAGE_NOTE))
        assertTrue("3rd intact", (out[4] as UserMessage).images.isNotEmpty())
        assertTrue("4th intact", (out[5] as UserMessage).images.isNotEmpty())
    }
    check("图片数 ≤ keepLast：原样返回同一实例（零分配）") {
        val input = listOf<ChatMessage>(SystemMessage("s"), UserMessage("u"), UserMessage("请看下面由工具返回的画面：", listOf(fakeImage())))
        assertTrue("same instance", ContextBudget.pruneImages(input, keepLast = 2) === input)
    }
    check("入参不被修改（首张工具截图的 images 仍在原列表里）") {
        val img = UserMessage("请看下面由工具返回的画面：", listOf(fakeImage()))
        val input = listOf<ChatMessage>(SystemMessage("s"), UserMessage("u"), img, img.copy(), img.copy())
        ContextBudget.pruneImages(input, keepLast = 1)
        assertTrue("input untouched", (input[2] as UserMessage).images.isNotEmpty())
    }

    println("\n== W10-C 预算压缩（丢最老完整步 / 保锚点与当前步 / 配对不破）==")
    val sys = SystemMessage("系统提示")
    val anchor = UserMessage("任务：打开设置并截图")
    val s1 = step("c1", 4000)
    val s2 = step("c2", 4000)
    val s3 = step("c3", 4000)
    val history = listOf<ChatMessage>(sys, anchor) + s1 + s2 + s3 + AssistantMessage("完成")

    check("未超预算：原样返回同一实例（零分配、零抖动）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 1_000_000)
        assertTrue("same instance", out === history)
    }
    check("超预算：丢掉最老一步（c1 的 tool 结果与其截图回灌一起消失）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 10_000)
        assertTrue("c1 dropped", out.none { it is ToolMessage && it.id == "c1" })
        assertTrue("c2 kept", out.any { it is ToolMessage && it.id == "c2" })
        assertTrue("c3 kept", out.any { it is ToolMessage && it.id == "c3" })
    }
    check("保留任务锚点（首条用户消息永不被丢）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 3_000)
        assertTrue("anchor kept", out.any { it is UserMessage && it.content.startsWith("任务：") })
    }
    check("保留当前步（最后一步的工具结果不丢）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 3_000)
        assertTrue("last step kept", out.any { it is ToolMessage && it.id == "c3" })
    }
    check("配对不变量：每个 tool 结果都有同 id 的 assistant tool_call") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 8_000)
        assertTrue("pairing", pairingIntact(out))
    }
    check("丢整步：截图回灌只紧跟保留的工具结果（不留孤立「请看画面」）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 7_000)
        out.forEachIndexed { i, m ->
            if (m is UserMessage && m.content.startsWith("请看下面由工具返回的画面")) {
                assertTrue("image at $i must follow a tool result", i > 0 && out[i - 1] is ToolMessage)
            }
        }
    }
    check("压缩结果 ≤ 预算（能压到的情况下）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 8_000)
        assertTrue("within budget: ${ContextBudget.totalTokens(out)}", ContextBudget.totalTokens(out) <= 8_000)
    }
    check("条数硬上限：预算充足时仍按 maxMessages 裁到上限内") {
        val tiny = (1..6).flatMap { step("t$it", 10, withImage = false) }
        val input = listOf<ChatMessage>(sys, anchor) + tiny + AssistantMessage("完成")
        val out = ContextBudget.fitToBudget(input, budgetTokens = 1_000_000, maxMessages = 6)
        assertTrue("size ${out.size} <= 6", out.size <= 6)
        assertTrue("pairing", pairingIntact(out))
    }
    check("只有锚点 + 当前步时无可丢：原样返回") {
        val input = listOf<ChatMessage>(sys, anchor, AssistantMessage("完成"))
        assertTrue("same instance", ContextBudget.fitToBudget(input, budgetTokens = 1) === input)
    }
    check("空历史：原样返回（不崩）") {
        assertTrue("empty", ContextBudget.fitToBudget(emptyList(), budgetTokens = 1).isEmpty())
    }
    check("确定性：同一输入两次压缩结果一致（无状态 = 无抖动）") {
        val a = ContextBudget.fitToBudget(history, budgetTokens = 9_000)
        val b = ContextBudget.fitToBudget(history, budgetTokens = 9_000)
        assertEquals("deterministic", a, b)
    }

    println("\n== W10-D 折叠：丢掉的段换成一条摘要，而不是凭空消失 ==")

    check("折叠：被丢的段换成一条用户消息（不新增系统消息）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 6_000)
        val notes = out.filterIsInstance<UserMessage>().filter { it.content.contains("[早前对话已折叠]") }
        assertTrue("exactly one note: ${notes.size}", notes.size == 1)
        assertTrue("system count unchanged", out.count { it is SystemMessage } == 1)
    }
    check("折叠条是摘要不是搬运：长度受控，且带工具线索") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 6_000)
        val note = out.filterIsInstance<UserMessage>().first { it.content.contains("[早前对话已折叠]") }
        assertTrue("short: ${note.content.length}", note.content.length <= 320)
        assertTrue("mentions tool: ${note.content}", note.content.contains("ui_tree"))
    }
    check("折叠后仍守预算、锚点与配对不变量") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 6_000)
        assertTrue("within: ${ContextBudget.totalTokens(out)}", ContextBudget.totalTokens(out) <= 6_000)
        assertTrue("anchor kept", out.any { it is UserMessage && it.content.startsWith("任务：") })
        assertTrue("pairing", pairingIntact(out))
    }
    check("折叠可关：fold=false 回到纯丢弃（可回滚）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 6_000, fold = false)
        assertTrue("no note", out.none { it is UserMessage && it.content.contains("[早前对话已折叠]") })
        assertTrue("pairing", pairingIntact(out))
    }
    check("折叠确定性：同一输入两次逐字一致（不破坏请求视图可重复性）") {
        val a = ContextBudget.fitToBudget(history, budgetTokens = 6_000)
        val b = ContextBudget.fitToBudget(history, budgetTokens = 6_000)
        assertEquals("deterministic", a, b)
    }
    check("剩余空间不足：不硬塞摘要，退回纯丢弃") {
        // 预算刚好卡在丢一步之后的余量上：room < 60 token，摘要塞不下
        val tight = ContextBudget.fitToBudget(history, budgetTokens = 9_900)
        assertTrue("no note when no room", tight.none { it is UserMessage && it.content.contains("[早前对话已折叠]") })
    }

    println("\n== W10-E 失败步最后丢（§7 第 3 条：isError 曾零命中）==")

    // 四步：e1(失败) → s2(成功) → e3(失败) → s4(成功，末步被钉住)。
    // 只超一点点预算（只需丢一步）时，丢的必须是**最老的成功步 s2**，
    // 而不是更老的失败步 e1——这就是本条修复的全部意义。
    val bad1 = step("e1", 4000, isError = true)
    val good2 = step("s2", 4000)
    val bad3 = step("e3", 4000, isError = true)
    val good4 = step("s4", 4000)
    val mixed = listOf<ChatMessage>(sys, anchor) + bad1 + good2 + bad3 + good4 + AssistantMessage("完成")
    val oneStepOver = ContextBudget.totalTokens(mixed) - 1

    check("只超 1 token：先丢成功步，失败步留着（原实现会丢更老的失败步）") {
        val out = ContextBudget.fitToBudget(mixed, budgetTokens = oneStepOver, fold = false)
        assertTrue("s2 dropped", out.none { it is ToolMessage && it.id == "s2" })
        assertTrue("e1 kept", out.any { it is ToolMessage && it.id == "e1" })
        assertTrue("pairing", pairingIntact(out))
    }
    check("两个失败步都留：丢的仍是最老的成功步（批内自老向新）") {
        val out = ContextBudget.fitToBudget(mixed, budgetTokens = oneStepOver, fold = false)
        assertTrue("e3 kept", out.any { it is ToolMessage && it.id == "e3" })
        assertTrue("s4 kept (last step pinned)", out.any { it is ToolMessage && it.id == "s4" })
    }
    check("预算紧到丢光成功步仍超：失败步照样被丢（不是永久保护）") {
        val tight = ContextBudget.fitToBudget(mixed, budgetTokens = 2_000, fold = false)
        assertTrue("e1 finally dropped", tight.none { it is ToolMessage && it.id == "e1" })
        assertTrue("e3 finally dropped", tight.none { it is ToolMessage && it.id == "e3" })
        assertTrue("last step still kept", tight.any { it is ToolMessage && it.id == "s4" })
        assertTrue("pairing", pairingIntact(tight))
    }
    check("无失败步：丢弃顺序与旧行为一致（纯自老向新，回归）") {
        val out = ContextBudget.fitToBudget(history, budgetTokens = 10_000)
        assertTrue("c1 dropped", out.none { it is ToolMessage && it.id == "c1" })
        assertTrue("c2 kept", out.any { it is ToolMessage && it.id == "c2" })
        assertTrue("c3 kept", out.any { it is ToolMessage && it.id == "c3" })
    }
    check("条数上限触发时同样先丢成功步（预算充足也不反序）") {
        // mixed 共 15 条（2 + 4×3 + 1）；上限 14 只需丢一个 3 条的段
        val out = ContextBudget.fitToBudget(mixed, budgetTokens = 1_000_000, maxMessages = 14, fold = false)
        assertTrue("s2 dropped", out.none { it is ToolMessage && it.id == "s2" })
        assertTrue("e1 kept", out.any { it is ToolMessage && it.id == "e1" })
        assertTrue("within limit", out.size <= 14)
    }

    println("\n=== 汇总: $passed passed, ${failures.size} failed ===")
    if (failures.isNotEmpty()) {
        println("失败项：")
        failures.forEach { println("  - $it") }
        kotlin.system.exitProcess(1)
    }
}
