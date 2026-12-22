package com.beichen.polaris.memory

import com.beichen.polaris.core.agent.PiiMask
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 记忆导出：把记忆库拼成一份 Markdown。
 *
 * ## 为什么是纯函数
 *
 * 零 Android、零 Compose，只吃 `List<MemoryItem>`。这样 JVM 上就能把边界跑全：
 * 空库、特殊字符、多行内容、已失效条目、一万条不 OOM。导出是**用户唯一的备份出口**，
 * 它出错的方式（截断、转义丢字、顺序错乱）在界面上都看不出来——只能靠断言。
 *
 * ## 格式
 *
 * ```
 * # 北辰 · 记忆库
 *
 * 共 2 条（有效 1 · 已失效 1），导出于 2026-12-03 23:50。
 *
 * ## 1. 偏好 · 重要度 8 · 置顶
 *
 * - 标签：偏好、风格
 * - 记录：2026-11-01 10:22 ｜ 更新：2026-11-20 09:00
 *
 * 喜欢简洁的回答，不要客套。
 * ```
 *
 * 正文**原样写进去**，不做 Markdown 转义：转义会把用户原文改掉，而备份的第一要求是
 * 「读回来还是那句话」。代价是正文若以 `#` 开头，在渲染器里会多出一个标题——可以接受，
 * 因为这份文件首先是给人和工具读的纯文本，其次才是渲染。
 *
 * ## 导出前打码（§11.21.12 第 4 条）
 *
 * 导出的 Markdown 会走系统分享面板离开应用（发给别人、传到电脑），是记忆唯一的外泄口，
 * 所以正文与标签都先过 [PiiMask]：卡号、身份证号换成占位符。库里的旧数据可能写于
 * 打码规则上线之前，这里是最后一道兜底（[MemoryStore] 写入侧另有一道）。
 * 普通订单号、时间戳、金额不受影响——遮错了用户会以为导出坏了。
 *
 * ## 排序
 *
 * 置顶在前，其余按更新时间倒序。记忆库的列表顺序随检索变化，导出必须自己定一个
 * 稳定顺序，否则同一份库两次导出会不一样，用户没法对比。
 */
object MemoryExport {

    private val TS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * @param items 记忆库全量（顺序不限，函数内自己排）
     * @param nowMs 导出时刻（毫秒），只为写进抬头；传参是为了单测能钉死
     * @param zone 时区，默认系统时区；单测传固定时区
     */
    fun toMarkdown(
        items: List<MemoryItem>,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val sorted = items.sortedWith(
            compareByDescending<MemoryItem> { it.pinned }
                .thenByDescending { it.updatedAt }
        )
        val active = sorted.count { it.isActive }

        // 容量按 160 字节/条估，封顶 1 MB：一万条时少几次扩容，又不至于先占一大块空内存。
        val sb = StringBuilder(minOf(sorted.size * 160, 1 shl 20))

        sb.append("# 北辰 · 记忆库\n\n")
        sb.append("共 ").append(sorted.size).append(" 条")
        if (sorted.isNotEmpty()) {
            sb.append("（有效 ").append(active)
                .append(" · 已失效 ").append(sorted.size - active).append("）")
        }
        sb.append("，导出于 ").append(ts(nowMs, zone)).append("。\n")
        if (sorted.any { !it.isActive }) {
            sb.append("\n> 「已失效」是更新时被新事实覆盖的旧记录：只留档，不参与检索。\n")
        }

        sorted.forEachIndexed { index, item ->
            sb.append("\n## ").append(index + 1).append(". ")
                .append(item.kind.ifBlank { "记忆" })
                .append(" · 重要度 ").append(item.salience)
            if (item.pinned) sb.append(" · 置顶")
            sb.append("\n\n")

            if (item.tags.isNotEmpty()) {
                sb.append("- 标签：").append(item.tags.joinToString("、") { PiiMask.mask(it) }).append('\n')
            }
            sb.append("- 记录：").append(ts(item.createdAt, zone))
            if (item.updatedAt != item.createdAt) {
                sb.append(" ｜ 更新：").append(ts(item.updatedAt, zone))
            }
            sb.append('\n')
            if (!item.isActive) {
                sb.append("- 状态：已失效（").append(ts(item.invalidAt, zone))
                    .append(" 起不再参与检索）\n")
            }

            sb.append('\n').append(PiiMask.mask(item.content.trim()).ifEmpty { "（空内容）" }).append('\n')
        }

        return sb.toString()
    }

    /** 建议文件名（不含扩展名）：`北辰记忆-2026-12-03`。非法字符由分享通道净化。 */
    fun fileName(nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        "北辰记忆-" + DATE.format(Instant.ofEpochMilli(nowMs).atZone(zone))

    private fun ts(ms: Long, zone: ZoneId): String =
        TS.format(Instant.ofEpochMilli(ms).atZone(zone))
}
