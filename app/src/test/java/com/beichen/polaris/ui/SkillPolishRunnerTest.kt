package com.beichen.polaris.ui

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LlmHttpException
import com.beichen.polaris.core.PingResult
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.PiiMask
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillPolish
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * §11.17.5 第七格：模型润色的模型出口（SkillPolishRunner）的行为判据。
 *
 * 每条对着一种「不报错、只是白花钱或把人说懵」的坏法：
 *  - 本地档也去调模型 → 抢 prefill，还可能被轻聊提示整条替换；
 *  - 把带卡号的原文发出去 → 上一次打码白做；
 *  - 模型改完一样 / 回复不成步骤还说成功 → 用户点「用这一版」什么都没变；
 *  - 异常 message 原样上屏 → 响应 JSON 或 Key 片段进界面；
 *  - 用户关掉弹窗的取消被翻成「这次没改成」→ 取消变成一次失败提示。
 */
class SkillPolishRunnerTest {

    private class FakeClient(
        private val reply: String = "",
        private val boom: Throwable? = null
    ) : LLMClient {
        override val id: String = "fake"
        var calls = 0
        var lastMessages: List<ChatMessage> = emptyList()

        override suspend fun chat(messages: List<ChatMessage>, tools: List<AgentTool>): AssistantMessage {
            calls++
            lastMessages = messages
            boom?.let { throw it }
            return AssistantMessage(reply)
        }

        override suspend fun testPing(): PingResult = throw UnsupportedOperationException()
    }

    private fun draft(
        title: String = "退单",
        steps: List<String> = listOf("打开应用【{应用}】", "点击界面上的一个控件", "在输入框里填【{内容}】")
    ) = SkillDraftBox.Draft(
        id = 1L,
        title = title,
        goal = "把订单退了",
        steps = steps,
        createdAtMs = 1_000L,
        expiresAtMs = 9_000_000L
    )

    private fun runner(
        client: FakeClient,
        local: Boolean = false,
        requested: IntArray = IntArray(1)
    ) = SkillPolishRunner(
        isLocal = { local },
        taskClient = {
            requested[0]++
            client
        },
        io = Dispatchers.Unconfined
    )

    @Test
    fun `本地档不取客户端、不调模型，直接说清不润色`() {
        val client = FakeClient(reply = "标题：不该出现\n1. 不该出现")
        val requested = IntArray(1)
        val r = runBlocking { runner(client, local = true, requested = requested).request(draft(), "改短点") }
        assertTrue("应返回失败：$r", r is SkillPolishRunner.Outcome.Failed)
        assertEquals("文案来自 SkillPolish.TEXT_LOCAL", SkillPolish.TEXT_LOCAL, (r as SkillPolishRunner.Outcome.Failed).message)
        assertEquals("不该请求任务客户端", 0, requested[0])
        assertEquals("更不该调模型", 0, client.calls)
    }

    @Test
    fun `云端档发打码后的消息，返回解析好的提案`() {
        val client = FakeClient(
            reply = "标题：快速退单\n1. 打开应用【{应用}】\n2. 点订单\n3. 申请退款"
        )
        val requested = IntArray(1)
        val r = runBlocking {
            runner(client, requested = requested).request(draft(), "把卡 6222020200000005 删掉，步骤短一点")
        }
        assertTrue("应返回提案：$r", r is SkillPolishRunner.Outcome.Ready)
        r as SkillPolishRunner.Outcome.Ready
        assertEquals("标题", "快速退单", r.title)
        assertEquals("步骤", listOf("打开应用【{应用}】", "点订单", "申请退款"), r.steps)
        assertEquals("取一次客户端", 1, requested[0])
        assertEquals("调一次模型", 1, client.calls)
        assertEquals("两条消息", 2, client.lastMessages.size)
        val sent = (client.lastMessages[1] as UserMessage).content
        assertFalse("要求里的卡号在发送前已打码", "6222020200000005" in sent)
        assertTrue("遮成占位符", PiiMask.CARD_MASK in sent)
        assertTrue("带上用户要求", "步骤短一点" in sent)
    }

    @Test
    fun `模型改完一样或回复不成步骤时给明确失败，不假装成功`() {
        val same = FakeClient(
            reply = "标题：退单\n1. 打开应用【{应用}】\n2. 点击界面上的一个控件\n3. 在输入框里填【{内容}】"
        )
        val r1 = runBlocking { runner(same).request(draft(), "") }
        assertEquals(SkillPolish.TEXT_SAME, (r1 as SkillPolishRunner.Outcome.Failed).message)

        val prose = FakeClient(reply = "好的，我把步骤改得更短了：先打开应用，然后点提交。")
        val r2 = runBlocking { runner(prose).request(draft(), "") }
        assertEquals(SkillPolish.TEXT_UNUSABLE, (r2 as SkillPolishRunner.Outcome.Failed).message)
    }

    @Test
    fun `没配模型与上游异常都翻成中文失败，不原样回显 message`() {
        val ex = RuntimeException("sk-secret-token 401 body {\"error\":\"raw\"}")
        val r = runBlocking { runner(FakeClient(boom = ex)).request(draft(), "") }
        val msg = (r as SkillPolishRunner.Outcome.Failed).message
        assertFalse("异常 message 不能上屏：$msg", "sk-secret" in msg)
        assertFalse("响应体不能上屏", "raw" in msg)
        assertTrue("要说清草稿没动", "草稿没动" in msg)
        assertTrue("要能看出异常类型", "RuntimeException" in msg)

        val unavailable = runBlocking {
            runner(FakeClient(boom = PolishUnavailable("还没配置可用的云端模型，先去模型页填好"))).request(draft(), "")
        }
        val umsg = (unavailable as SkillPolishRunner.Outcome.Failed).message
        assertTrue("没配模型说清去哪配：$umsg", "模型页" in umsg && "草稿没动" in umsg)
    }

    @Test
    fun `failureText 按类型分清 401、429、5xx、超时、网络与其他`() {
        val auth = SkillPolishRunner.failureText(LlmHttpException(401, "Incorrect API key"))
        assertTrue("401 说 Key 不对：$auth", "Key" in auth && "401" in auth && "草稿没动" in auth)
        val rate = SkillPolishRunner.failureText(LlmHttpException(429, "too many"))
        assertTrue("429 说限流：$rate", "限流" in rate)
        val server = SkillPolishRunner.failureText(LlmHttpException(503, "unavailable"))
        assertTrue("5xx 说服务端出错：$server", "服务" in server && "503" in server)
        val rejected = SkillPolishRunner.failureText(LlmHttpException(400, "bad request"))
        assertTrue("其它 4xx 说被拒绝：$rejected", "被拒绝" in rejected && "400" in rejected)
        val timeout = SkillPolishRunner.failureText(SocketTimeoutException("read timed out"))
        assertTrue("超时说等太久：$timeout", "等太久" in timeout)
        val io = SkillPolishRunner.failureText(IOException("connection reset by peer"))
        assertTrue("网络不通与超时分开：$io", "网络不通" in io)
        assertFalse("底层 message 不原样回显", "connection reset" in io)
        val other = SkillPolishRunner.failureText(IllegalStateException("raw detail"))
        assertTrue("兜底带类型：$other", "IllegalStateException" in other && "草稿没动" in other)
    }

    @Test
    fun `取消原样抛出，不翻成一次失败提示`() {
        val r = runCatching {
            runBlocking {
                runner(FakeClient(boom = CancellationException("用户关掉了弹窗"))).request(draft(), "")
            }
        }
        val e = r.exceptionOrNull()
        assertTrue("应是 CancellationException：$e", e is CancellationException)
        assertFalse("不能变成 Outcome.Failed", r.getOrNull() is SkillPolishRunner.Outcome.Failed)
    }
}
