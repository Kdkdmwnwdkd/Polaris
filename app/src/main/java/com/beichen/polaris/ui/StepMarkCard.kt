package com.beichen.polaris.ui

import com.beichen.polaris.core.agent.StepMark
import com.beichen.polaris.core.pit.PitSite
import com.beichen.polaris.stepmark.StepMarkStore
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 审批卡上的「上次你标过」那一行（§11.19.2 ③ 标注入库）。
 *
 * 标注的键**不带包名 / 页面 / 指纹**（回放里拿不到当时的前台），所以查询也用
 * 同一把键（`PitSite.of(tool, args)`，pkg 缺省）——两边必须同一口径，否则永远查不到。
 * 抽出来放这里而不是写进 `ChatViewModel`：那一页在冻结行数上限边上。
 */
object StepMarkCard {

    /** 同一步被标过时返回一行提醒；没有返回空串。 */
    fun lineFor(filesDir: File, toolName: String, args: JsonObject): String {
        val key = PitSite.of(toolName, args)
        return StepMarkStore.of(filesDir).latestAt(key)
            ?.let { StepMark.hintOf(it, System.currentTimeMillis()) }.orEmpty()
    }
}
