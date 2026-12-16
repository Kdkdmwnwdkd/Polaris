package com.beichen.polaris.ui

import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 审批卡正文里的「提醒」合成（§11.19.6 否定性决策 + §11.19.2 ③ 标注）。
 *
 * 两张账本各按自己的位置键查询：否定性决策带前台包名 / 页面 / 指纹（与执行器同源），
 * 标注只按「工具 + 动作锚点」（回放里拿不到当时的前台）。合成在这里一次性做，
 * 调用方（`ChatViewModel`）只取一行，不关心有几种提醒——也避免那一页再多一行。
 */
object ApprovalHints {

    /** 合成后的提醒正文；两种都没有时返回空串（调用方跳过这行）。 */
    fun lineFor(filesDir: File, toolName: String, args: JsonObject, fgPkg: String): String =
        listOf(
            NotDoneCard.lineFor(filesDir, toolName, args, fgPkg),
            StepMarkCard.lineFor(filesDir, toolName, args)
        ).filter { it.isNotEmpty() }.joinToString("\n")
}
