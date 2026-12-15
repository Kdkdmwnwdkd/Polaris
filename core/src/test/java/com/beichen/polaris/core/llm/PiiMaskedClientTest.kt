package com.beichen.polaris.core.llm

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.LLMConfig
import com.beichen.polaris.core.ModelInfo
import com.beichen.polaris.core.PingResult
import com.beichen.polaris.core.ProviderManager
import com.beichen.polaris.core.ToolCall
import com.beichen.polaris.core.UserMessage
import com.beichen.polaris.core.agent.PiiMask
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 包装层：三个入口都必须打码；ProviderManager 造出的每个客户端都得包上这一层。
 */
class PiiMaskedClientTest {

    private class FakeDelegate(
        override val id: String = "fake",
        override val providerId: String = "fake-provider",
        private val seen: MutableList<List<ChatMessage>>,
    ) : LLMClient {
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

    private val card = "6222021234567894"
    private fun userMsg() = UserMessage("卡号 $card")

    @Test
    fun `chat 与两个流式入口都打码，身份字段原样转发`() = runBlocking {
        val seen = mutableListOf<List<ChatMessage>>()
        val client = PiiMaskedClient(FakeDelegate(seen = seen))
        assertEquals("fake-provider", client.providerId)
        assertEquals("fake", client.id)

        client.chat(listOf(userMsg()), emptyList())
        client.streamText(listOf(userMsg()), emptyList()).toList()
        client.streamChat(listOf(userMsg()), emptyList()).toList()

        assertEquals("三个入口各发一次", 3, seen.size)
        for (messages in seen) {
            val content = (messages.single() as UserMessage).content
            assertTrue(content, content.contains(PiiMask.CARD_MASK))
            assertFalse(content, content.contains(card))
        }
    }

    @Test
    fun `流式事件原样透传`() = runBlocking {
        val seen = mutableListOf<List<ChatMessage>>()
        val client = PiiMaskedClient(FakeDelegate(seen = seen))
        val events = client.streamChat(listOf(userMsg()), emptyList()).toList()
        assertEquals(1, events.size)
        assertEquals("done", (events.single() as ChatStreamEvent.Completed).message.content)
    }

    @Test
    fun `ProviderManager 造出的客户端默认打码`() = runBlocking {
        val seen = mutableListOf<List<ChatMessage>>()
        val pm = ProviderManager()
        pm.registerProvider("capture") { FakeDelegate(id = "capture", providerId = "capture", seen = seen) }
        val client = pm.create(
            "capture",
            LLMConfig(baseUrl = "https://example.invalid/v1", apiKey = "k", model = "m")
        )
        assertEquals("capture", client.providerId)
        client.chat(
            listOf(
                UserMessage(
                    "卡号 $card",
                    images = emptyList(),
                )
            ),
            emptyList()
        )
        val sent = (seen.single().single() as UserMessage).content
        assertTrue(sent, sent.contains(PiiMask.CARD_MASK))
        assertFalse(sent, sent.contains(card))
    }

    @Test
    fun `工具调用参数里的卡号也打码`() = runBlocking {
        val seen = mutableListOf<List<ChatMessage>>()
        val client = PiiMaskedClient(FakeDelegate(seen = seen))
        val msgs = listOf(
            com.beichen.polaris.core.AssistantMessage(
                content = "",
                toolCalls = listOf(
                    ToolCall("c1", "ui_input", buildJsonObject { put("text", "卡号 $card") })
                ),
            )
        )
        client.chat(msgs, emptyList())
        val sent = (seen.single().single() as com.beichen.polaris.core.AssistantMessage)
        val argText = sent.toolCalls.single().arguments.toString()
        assertTrue(argText, argText.contains(PiiMask.CARD_MASK))
        assertFalse(argText, argText.contains(card))
    }
}
