/**
 * §11.17.7 第 1 条验证（纯 JVM）：发送前打码。
 *
 * 单测（`PiiMaskTest` / `PiiMaskedClientTest`）钉规则本身；这里钉两件测试管不到的事：
 *  1. **所有供应商真的都包上了**——`ProviderManager.create` 是四条协议共同出口，
 *     只要有一家直接 new 客户端绕过它，那一家就会把卡号原样发出去；
 *  2. **三个请求入口都过打码**（chat / streamText / streamChat），否则流式回答安全、
 *     工具参数却把卡号带出去了。
 */
import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LLMConfig
import com.beichen.polaris.core.ModelInfo
import com.beichen.polaris.core.PingResult
import com.beichen.polaris.core.ProviderManager
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.core.llm.ChatStreamEvent
import com.beichen.polaris.core.llm.PiiMaskedClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

private var pass = 0
private var fail = 0

private fun check(name: String, body: suspend () -> Unit) {
    try {
        runBlocking { body() }
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertFalse(msg: String, cond: Boolean) = assertTrue(msg, !cond)

private const val CARD = "6222021234567894"
private const val ID = "110105199003071234"

private class Capture(
    override val id: String = "capture",
    override val providerId: String = "capture",
) : LLMClient {
    val seen = mutableListOf<List<ChatMessage>>()

    override suspend fun chat(messages: List<ChatMessage>, tools: List<AgentTool>): AssistantMessage {
        seen += messages
        return AssistantMessage("ok")
    }

    override fun streamText(messages: List<ChatMessage>, tools: List<AgentTool>): Flow<String> {
        seen += messages
        return flowOf("chunk")
    }

    override fun streamChat(messages: List<ChatMessage>, tools: List<AgentTool>): Flow<ChatStreamEvent> {
        seen += messages
        return flowOf(ChatStreamEvent.Completed(AssistantMessage("done")))
    }

    override suspend fun listModels(): List<ModelInfo> = emptyList()
    override suspend fun testPing(): PingResult = PingResult(200, "ok")
}

private fun cfg() = LLMConfig(baseUrl = "https://example.invalid/v1", apiKey = "k", model = "m")

fun main() {
    println("[1/3] 文本打码：卡号 / 身份证遮住，订单号与手机号不动")

    check("卡号（含分组）与身份证都打码") {
        val out = PiiMask.mask("卡 6222 0212 3456 7894 身份证 $ID")
        assertTrue("没遮卡号：$out", PiiMask.CARD_MASK in out)
        assertTrue("没遮身份证：$out", PiiMask.ID_MASK in out)
        assertFalse("卡号还在：$out", "6222 0212" in out)
        assertFalse("身份证还在：$out", ID in out)
    }

    check("Luhn 不通过的数字与普通文本保持原样") {
        val order = "订单 6222021234567890 手机 13800138000"
        assertTrue("订单号被误遮：${PiiMask.mask(order)}", PiiMask.mask(order) == order)
    }

    check("打码幂等") {
        val once = PiiMask.mask("$CARD $ID")
        assertTrue("再打一次变了", PiiMask.mask(once) == once)
    }

    println("[2/3] 出口接线：ProviderManager 造出的每个客户端都带打码")

    check("所有内置协议的 create 结果都是 PiiMaskedClient") {
        val pm = ProviderManager()
        for (id in listOf("openai", "claude", "gemini", "deepseek", "my-custom")) {
            val c = pm.create(id, cfg())
            assertTrue("$id 没包打码：${c::class.simpleName}", c is PiiMaskedClient)
        }
    }

    check("create 仍保留原来的身份字段") {
        val pm = ProviderManager()
        val c = pm.create("deepseek", cfg())
        assertTrue("providerId 丢了：${c.providerId}", c.providerId == "deepseek")
    }

    println("[3/3] 三个入口都打码，本地原文不变")

    check("chat / streamText / streamChat 发出去的副本都已打码") {
        val cap = Capture()
        val pm = ProviderManager()
        pm.registerProvider("capture") { cap }
        val client = pm.create("capture", cfg())
        val original = listOf(UserMessage("卡 $CARD 身份证 $ID"))
        client.chat(original, emptyList())
        client.streamText(original, emptyList()).toList()
        client.streamChat(original, emptyList()).toList()

        assertTrue("应该发了三次，实际 ${cap.seen.size}", cap.seen.size == 3)
        for (messages in cap.seen) {
            val text = (messages.single() as UserMessage).content
            assertTrue("卡号发出去：$text", CARD !in text)
            assertTrue("身份证发出去：$text", ID !in text)
            assertTrue("没有打码占位：$text", PiiMask.CARD_MASK in text && PiiMask.ID_MASK in text)
        }
    }

    check("原始消息对象不被改写（界面与本地历史仍显示原文）") {
        val cap = Capture()
        val pm = ProviderManager()
        pm.registerProvider("capture") { cap }
        val original = listOf(UserMessage("卡 $CARD"))
        pm.create("capture", cfg()).chat(original, emptyList())
        val still = (original.single() as UserMessage).content
        assertTrue("原文被改了：$still", CARD in still)
    }

    println("\n=== 汇总: $pass 通过 / $fail 失败 ===")
    if (fail > 0) kotlin.system.exitProcess(1)
}
