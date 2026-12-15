package com.beichen.polaris.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 停止气泡的动作 id：能落盘、能读回、旧文件不炸（§11.21.7）。
 *
 * 三个坏法都不会报错，只在用户回头找按钮时出现：
 * ① 写入侧带上了、读回侧 `when` 忘了带 → 切走再回来按钮消失；
 * ② 逐轮重建（`ConversationRecord.toUiItems()`）漏传 → 当场有按钮、切回会话没有；
 * ③ 没写进 JSON（误加 `@Transient`）→ 当场有按钮、重启后没有。
 */
class UiActionPersistenceTest {

    @Test
    fun `停止气泡的动作能落盘并读回`() {
        val item = UiItem.Assistant(
            "⏹ 已停止。\n停得干净：改动的 a.txt 已写完整，要退的话去「编辑器 → 自动备份」。",
            timeMs = 1L,
            synthetic = true,
            action = UiAction.OPEN_FILE_BACKUP
        )
        val rec = item.toMsgRecord()
        assertEquals(UiAction.OPEN_FILE_BACKUP, rec.action)

        val back = rec.toUiItem() as UiItem.Assistant
        assertEquals(UiAction.OPEN_FILE_BACKUP, back.action)
        assertTrue("合成标记也要保住", back.synthetic)
    }

    @Test
    fun `普通回答默认不带动作`() {
        val rec = UiItem.Assistant("模型回答").toMsgRecord()
        assertEquals("", rec.action)
        assertEquals("", (rec.toUiItem() as UiItem.Assistant).action)
    }

    @Test
    fun `序列化真的写入了 action 且旧 JSON 读回为空`() {
        val rec = UiItem.Assistant("停止", synthetic = true, action = UiAction.OPEN_FILE_BACKUP).toMsgRecord()
        val json = Json.encodeToString(MsgRecord.serializer(), rec)
        assertTrue("JSON 里应有 action：$json", json.contains("\"action\""))

        val legacyJson = """{"id":"x","role":"assistant","content":"老消息"}"""
        val decoded = Json.decodeFromString(MsgRecord.serializer(), legacyJson)
        assertEquals("老记录没有动作，不能崩", "", decoded.action)
    }

    @Test
    fun `切回会话逐轮重建也保住动作`() {
        val user = UiItem.User("干点什么").toMsgRecord()
        val stop = UiItem.Assistant(
            "⏹ 已停止。",
            timeMs = 2L,
            synthetic = true,
            action = UiAction.OPEN_FILE_BACKUP
        ).toMsgRecord()
        val record = ConversationRecord(
            id = "c1",
            title = "t",
            createdAt = 0,
            updatedAt = 0,
            turns = listOf(TurnRecord(user, variants = listOf(stop)))
        )
        val bubble = record.toUiItems().filterIsInstance<UiItem.Assistant>().single()
        assertEquals(UiAction.OPEN_FILE_BACKUP, bubble.action)
    }
}
