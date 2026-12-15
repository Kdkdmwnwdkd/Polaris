package com.beichen.polaris.core.llm

import com.beichen.polaris.core.AgentTool
import com.beichen.polaris.core.AssistantMessage
import com.beichen.polaris.core.ChatMessage
import com.beichen.polaris.core.LLMClient
import com.beichen.polaris.core.ModelInfo
import com.beichen.polaris.core.PingResult
import com.beichen.polaris.core.agent.PiiMask
import kotlinx.coroutines.flow.Flow

/**
 * 出站消息的打码装饰器（总表 §11.17.7 第 1 条「发送前打码」）。
 *
 * 包在 [com.beichen.polaris.core.ProviderManager] 造出的每一个客户端外面，
 * 而不是逐个协议客户端的序列化函数里各插一行——四套协议（OpenAI 兼容 / Claude /
 * Gemini / 本地）各改一次，迟早漏一家；漏的那家不会报错，只会把卡号发出去。
 *
 * 只在**发送那一刻**打码：原始 [ChatMessage] 列表不被修改，本地历史与界面仍显示原文。
 * 三个入口（`chat` / `streamText` / `streamChat`）都过 [PiiMask.maskMessages]，
 * 流式与非流式不会出现「文字回答打了码、工具参数没打」。
 */
class PiiMaskedClient(private val delegate: LLMClient) : LLMClient {

    override val id: String get() = delegate.id
    override val providerId: String get() = delegate.providerId

    override suspend fun chat(
        messages: List<ChatMessage>,
        tools: List<AgentTool>
    ): AssistantMessage = delegate.chat(PiiMask.maskMessages(messages), tools)

    override fun streamText(
        messages: List<ChatMessage>,
        tools: List<AgentTool>
    ): Flow<String> = delegate.streamText(PiiMask.maskMessages(messages), tools)

    override fun streamChat(
        messages: List<ChatMessage>,
        tools: List<AgentTool>
    ): Flow<ChatStreamEvent> = delegate.streamChat(PiiMask.maskMessages(messages), tools)

    override suspend fun listModels(): List<ModelInfo> = delegate.listModels()

    override suspend fun testPing(): PingResult = delegate.testPing()
}
