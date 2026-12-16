package com.beichen.polaris.ui

import com.beichen.polaris.core.agent.StepMark
import com.beichen.polaris.memory.MemoryStore
import com.beichen.polaris.stepmark.StepMarkStore
import java.io.File

/**
 * 用户点「这步不该这么点」时的写入（§11.19.2 ③）。
 *
 * 两处一起写：
 *  1. **标注表**（`StepMarkStore` 单例）——下次同一步再出现在审批卡上时补一行提醒；
 *  2. **记忆库**（`MemoryStore`，kind = preference，pinned）——变成一条负知识，
 *     之后的会话都会随提示词给模型看（「用户标注过不该这么做：点了「确认」」）。
 *
 * 只在第一次标注（`hits == 1`）时写记忆：重复点同一步只把次数加上去，
 * 不要在记忆库里堆一串内容相同的条目（记忆库只有 500 格，每格都值钱）。
 */
object StepMarkActions {

    /**
     * @return 是否记下（键非法 / 空返回 false，不写记忆）
     */
    fun mark(filesDir: File, key: String, memory: MemoryStore): Boolean {
        val note = StepMarkStore.of(filesDir).record(key) ?: return false
        if (note.hits == 1) {
            runCatching {
                memory.add(
                    content = StepMark.memoryContent(note),
                    kind = "preference",
                    tags = listOf("标注", "负知识"),
                    salience = 8,
                    pinned = true
                )
            }
        }
        return true
    }
}
