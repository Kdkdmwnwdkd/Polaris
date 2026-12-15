package com.beichen.polaris.ui

import com.beichen.polaris.automation.DeviceContextStore
import com.beichen.polaris.automation.PageStamp
import com.beichen.polaris.core.agent.NotDone
import com.beichen.polaris.core.pit.PitSite
import com.beichen.polaris.notdone.NotDoneStore
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 审批卡上的「上次（…）」那一行（§11.19.6）。
 *
 * 抽出来而不是写在 `ChatViewModel` 里：那一页已在架构守卫的冻结行数上限边上（只减不增），
 * 而且位置键的三段计算（前台包名 / 页面 / 结构指纹）必须与 `ToolExecutor` 同参数顺序——
 * 两处各写一遍，迟早一处漏了页面段，两个账本就指不到同一个「这里」。
 */
object NotDoneCard {

    /** 同位置最近一条否定决策的一句话；没有就返回空串（调用方跳过这行）。 */
    fun lineFor(filesDir: File, toolName: String, args: JsonObject, fgPkg: String): String {
        val site = PitSite.of(
            toolName, args, fgPkg,
            DeviceContextStore.foregroundClassFresh(),
            PageStamp.fresh(fgPkg)
        )
        return NotDoneStore.of(filesDir).latestAt(site)
            ?.let { NotDone.hintOf(it, System.currentTimeMillis()) }.orEmpty()
    }
}
