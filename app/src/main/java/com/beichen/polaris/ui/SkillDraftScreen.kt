package com.beichen.polaris.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.beichen.polaris.core.agent.SkillChatCard
import com.beichen.polaris.core.agent.SkillDraftBox

/**
 * 技能草稿（§11.17.5）：办成过的事，它替你起草成一张待收下的「做法」。
 *
 * ## 为什么要有这一页
 *
 * 这一格补的是「记做法」——和「记事实」不是一套机制：事实会变质，做法会**腐烂**
 * （App 改版，那几步就点不到了）。所以草稿不自动生效，先落成一张卡：
 * **收下 → 试用中 → 办成一次 → 常用**；最近三次里两次不灵自动**停用**，等用户恢复。
 *
 * ## 三条刻意写死的边界
 *
 * 1. **卡上是抽象步骤**：只有「点击界面上的一个控件」「在输入框里填【{内容}】」这样的
 *    模板，没有坐标、没有屏幕原文、没有参数值——价值在步骤的形状，不在当时填了什么。
 * 2. **收下不等于有用**：点「收下」只是进试用中，要真办成一次才转常用。
 * 3. **落盘但只在这台设备上**：存在 `filesDir/skill-drafts.json`，重启后待收下 / 试用 / 常用 /
 *    已停用都还在（存进 / 读出都会再打一遍码）；不进备份、不联网。
 */
@Composable
fun SkillDraftScreen() {
    val ctx = LocalContext.current
    val drafts by SkillDraftBox.drafts.collectAsStateWithLifecycle()
    // §11.17.5 第七格：正在「改一改」的那张待收下草稿（弹窗关闭即清空）。
    var polishing by remember { mutableStateOf<SkillDraftBox.Draft?>(null) }

    // 进页面先扫一遍过期的待收下（30 天没看就撤下，不留一列没人要的旧卡）。
    LaunchedEffect(Unit) {
        SkillDraftBox.sweep(System.currentTimeMillis())
    }

    fun toast(text: String) = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()

    val pending = drafts.filter { it.status == SkillDraftBox.Status.PENDING }
    val others = drafts.filter { it.status != SkillDraftBox.Status.PENDING }
    // 步骤逐条相同的草稿算一组重复（标题 / 目标说法不同也算）——只数给用户看，合并由用户点。
    val dupCount = drafts.groupBy { it.steps }.values.count { it.size > 1 }

    Column(Modifier.fillMaxSize()) {
        // 2026-12-25 水墨换肤顺手补回页面顶栏：此前这页既没有页名，也没有汉堡入口，只能靠系统返回。
        PageTopBar(title = AppDest.SKILL_DRAFTS.title)
        if (drafts.isEmpty()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                AkEmptyState(
                    icon = Icons.Outlined.AutoAwesome,
                    title = "还没有技能草稿",
                    description = "一次任务正常跑完、至少 3 步操作成功、且不是照着已有技能办的，" +
                        "会把走过的步骤起草成一张草稿放在这里。收下之后先试用，办成一次才算常用；" +
                        "最近三次里两次不灵会自动停用。"
                )
            }
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
            ) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "每次正常办完一件事，它会记下「这类事怎么走」的抽象步骤——不含坐标、屏幕原文和" +
                        "参数值。收下只是进试用，此后会作为参考做法进系统提示（不是指令）；再办成一次才算常用；" +
                        "最近三次里两次不灵会自动停用并撤出提示，可随时恢复。",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (dupCount > 0) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        AkTextButton(
                            text = "合并重复（$dupCount 组）",
                            onClick = {
                                val n = SkillDraftBox.mergeDuplicates(System.currentTimeMillis())
                                toast(
                                    if (n > 0) "已合并 $n 张重复草稿（每组留最早起草的那张）"
                                    else "没有可合并的重复草稿"
                                )
                            }
                        )
                    }
                }

                pending.forEach { d ->
                    val base = if (d.revisionOf > 0L) {
                        "修订版 · 收下后替换原做法的步骤（保留它的使用记录与状态）· 30 天后自动撤下"
                    } else {
                        "待收下 · 30 天后自动撤下"
                    }
                    AkSectionCard(
                        title = d.title,
                        description = if (d.appPkg.isNotBlank()) "$base · 在 ${d.appPkg}" else base
                    ) {
                        if (d.goal.isNotBlank()) {
                            Text(
                                text = "当时说：${d.goal}",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                        d.steps.forEachIndexed { i, s ->
                            Text(
                                text = "${i + 1}. $s",
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            AgentTonalAction(
                                text = "改一改",
                                onClick = { polishing = d }
                            )
                            Spacer(Modifier.width(2.dp))
                            AgentGhostAction(
                                text = "不要",
                                onClick = {
                                    // 与对话内卡片同一个回执口径（SkillChatCard.dismissText）
                                    val r = SkillDraftBox.dismiss(d.id, System.currentTimeMillis())
                                    toast(SkillChatCard.dismissText(r))
                                }
                            )
                            Spacer(Modifier.weight(1f))
                            AgentPrimaryAction(
                                text = "收下",
                                onClick = {
                                    // 修订版收下是「替换原做法步骤」，文案不能再说是「先在试用中」
                                    val r = SkillDraftBox.accept(d.id, System.currentTimeMillis())
                                    toast(SkillChatCard.acceptText(d, r))
                                }
                            )
                        }
                    }
                }

                others.forEach { d ->
                    val note = when (d.status) {
                        SkillDraftBox.Status.TRIAL -> "试用中 · 已进提示词 · 办成一次转常用"
                        SkillDraftBox.Status.COMMON -> "常用 · 已进提示词 · 最近三次里 ${d.failures} 次不灵"
                        SkillDraftBox.Status.RETIRED -> "已停用 · 不进提示词 · 最近三次里 ${d.failures} 次不灵"
                        else -> d.status.label
                    } + if (d.appPkg.isNotBlank()) " · 在 ${d.appPkg}" else ""
                    AkSectionCard(title = d.title, description = note) {
                        d.steps.forEachIndexed { i, s ->
                            Text(
                                text = "${i + 1}. $s",
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (d.status == SkillDraftBox.Status.RETIRED) {
                                AkTextButton(
                                    text = "恢复",
                                    onClick = {
                                        if (SkillDraftBox.restore(d.id) != null) {
                                            toast("已恢复并重新计数")
                                        } else {
                                            toast("这条不是已停用，不需要恢复")
                                        }
                                    }
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            AkTextButton(
                                text = "删除",
                                tint = MaterialTheme.colorScheme.error,
                                onClick = {
                                    if (SkillDraftBox.delete(d.id)) {
                                        toast("已删除：这张草稿永久移除了")
                                    } else {
                                        toast("这张草稿已经不在了")
                                    }
                                }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(26.dp))
                Text(
                    text = "草稿存在本机（重启后仍在，但不进备份）；待收下最多 20 份，满了不再收新的；总量最多 80 张，超了先丢最旧的已停用。" +
                        "提示里按最近三次成功率排先后（同分常用在前），当前前台 App 已知时只列同 App 与通用的做法。" +
                        "照着收下的做法办成、但这次步骤与存的不一样时，会自动起草一张修订版待收下；收下才替换原做法。" +
                        "重样的草稿（步骤逐条相同、标题说法不同）可一键合并，留最早起草的那张；删除是永久的，删了不再进提示。" +
                        "待收下的卡可以点「改一改」让模型润色标题和步骤：只出一版提案，点「用这一版」才落回草稿，仍要收下才生效；" +
                        "本地模型档不调模型；收下后的做法不在这里改，只能等用中修正起草修订版。",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                )
                Spacer(Modifier.height(32.dp))
            }
        }
    }

    polishing?.let { d ->
        SkillPolishDialog(draft = d, onDismiss = { polishing = null })
    }
}
