package com.beichen.polaris.core.effects

import com.beichen.polaris.core.agent.ShellCommandRules
import com.beichen.polaris.core.effects.Effects.Hit

/**
 * §11.21.4 未做项 ③：命令的一张体检单——「读哪儿」与「丢什么」由同一次查询给出。
 *
 * ## 修的是什么
 *
 * 原来两张表各管一半、各说各的：
 *  - [ShellCommandRules.sensitiveReadRoot] 回答「读的是哪个受保护目录」，决定弹窗与按目录记授权；
 *  - [CommandEffects] 回答「用户会失去什么」，决定审批卡那一句「执行后会：…」。
 *
 * 于是同一件事在两处说两句话，用户只看到其中一句：
 *  - `cat /sdcard/DCIM/a.jpg` 因为读相册弹了窗，正文却只有「运行命令：cat …」——
 *    看不出为什么问，「读取 /sdcard/DCIM」只躺在下方复选框的小字里；
 *  - `cat /sdcard/DCIM/a.jpg && rm -rf /sdcard/DCIM` 正文只说「执行后会：删掉…」，
 *    不提它同时把相册读走了——用户以为批准的是删除。
 *
 * 所以把三者收进同一个对象：要不要弹窗（[ShellCommandRules.needsApproval]）、
 * 读哪儿（[ShellCommandRules.sensitiveReadRoot]）、丢什么（[CommandEffects.of]）
 * 同源算一次；判定（ShellTool）、授权键（ApprovalScope）、审批卡正文（ApprovalPreview）
 * 三处都拿这一份结果。以后改任何一条口径，三处一起动。
 *
 * ## 口径
 *
 * | 口径 | 不这么做会怎样 |
 * |---|---|
 * | 后果在前、读边界在后 | 用户最关心会坏什么；把「读了相册」放前面会显得像只读操作 |
 * | 没有读边界时改写后果文案 | 普通 `rm -rf` 的卡片跟着变，已有文案与断言全部漂移 |
 * | 只有读边界时不写「执行后会」 | `cat` 不改任何东西，写「执行后会」会让人以为要删文件 |
 * | 只报第一个受保护目录 | 与授权键粒度同源：键记的就是这一个目录，文案不能比键宽 |
 *
 * 纯函数、零 Android。
 */
object CommandReview {

    /** 一次命令体检的结果。 */
    data class Review(
        /** 这条命令要不要弹窗（`ShellTool.needsApprovalFor` 的口径，提权另算）。 */
        val needsDialog: Boolean,
        /** 读到的受保护目录同意粒度；没读受保护目录为 null。 */
        val readRoot: String?,
        /** 执行后的后果（[CommandEffects] 的结果）；只读调用恒为空。 */
        val effects: List<Hit>
    )

    /**
     * 一次解析出三样事实。
     *
     * @param readOnly 工具自身是否只读：只影响后果（只读调用没有外部效果），
     *   读边界仍要算——读受保护目录恰恰是只读工具也会发生的事。
     */
    fun of(command: String, readOnly: Boolean = false, cwd: String = "/"): Review {
        val readRoot = ShellCommandRules.sensitiveReadRoot(command, cwd)
        val effects = CommandEffects.of(command, readOnly)
        val needsDialog = ShellCommandRules.needsApproval(command) || readRoot != null
        return Review(needsDialog, readRoot, effects)
    }

    /**
     * 审批卡上的那一行；没有可说的返回 null（调用方据此不拼，不显示空行）。
     *
     * 有后果时前半句与 [CommandEffects.note] 逐字相同；有读边界时补一句
     * 「另外会读取 <目录> 里的文件（不在应用的工作区里）」，解释为什么这条命令会被问。
     */
    fun note(review: Review): String? {
        val effectLine = CommandEffects.note(review.effects)
        val readLine = review.readRoot?.let { root ->
            "会读取 $root 里的文件（不在应用的工作区里）"
        }
        return when {
            effectLine == null -> readLine
            readLine == null -> effectLine
            else -> "$effectLine；另外$readLine"
        }
    }

    /** 一步到位：命令原文 → 审批卡文案。 */
    fun noteOf(command: String, readOnly: Boolean = false, cwd: String = "/"): String? =
        note(of(command, readOnly, cwd))
}
