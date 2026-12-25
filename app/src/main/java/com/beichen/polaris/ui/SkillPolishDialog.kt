package com.beichen.polaris.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.beichen.polaris.core.ConfigStore
import com.beichen.polaris.core.LLMConfig
import com.beichen.polaris.core.ProviderManager
import com.beichen.polaris.core.agent.SkillDraftBox
import com.beichen.polaris.core.agent.SkillPolish
import com.beichen.polaris.core.llm.ProviderCatalog
import com.beichen.polaris.skill.ModelConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * §11.17.5 第七格：技能草稿的「改一改」弹窗（模型润色）。
 *
 * 流程只有三步，且每一步都不自动落地：
 * 1. 用户点卡上的「改一改」→ 可留空，也可写一句要求（≤ [SkillPolish.INSTRUCTION_MAX] 字）；
 * 2. 点「让模型改」→ 调一次轻量任务模型（本地档不调，直接说明）→ 出一版**提案**；
 * 3. 点「用这一版」才走 `SkillDraftBox.revise` 改那张**待收下**草稿的标题与步骤——仍然
 *    是待收下，要再点「收下」才进系统提示。点「再改一改」重新来，点「不用了」草稿一字不动。
 *
 * 为什么弹窗单独成文件：对话卡（`SkillChatCardView`）和技能草稿页（`SkillDraftScreen`）都要
 * 用它；放在任一边都会把另一边的行数顶起来。弹窗自己持有「正在改 / 提案 / 失败」这些
 * 瞬时状态，宿主只需传一张草稿和关闭回调。
 *
 * 模型客户端每次现读 `ConfigStore` 现建（与桌宠 / 媒体工坊同一条：设置页刚改的档案
 * 下一句话就生效）。档案选择与标题生成同口径：优先「任务模型」档案，没有再回落当前
 * 生效档案、最后回落旧四键。**本地模型档不调模型**——与 `ConversationTitler` 同一条规矩。
 */
@Composable
internal fun SkillPolishDialog(
    draft: SkillDraftBox.Draft,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val appCtx = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val runner = remember(appCtx) { productionPolishRunner(appCtx) }
    var instruction by remember(draft.id) { mutableStateOf("") }
    var working by remember(draft.id) { mutableStateOf(false) }
    var error by remember(draft.id) { mutableStateOf<String?>(null) }
    var proposal by remember(draft.id) { mutableStateOf<SkillPolishRunner.Outcome.Ready?>(null) }
    var job by remember(draft.id) { mutableStateOf<Job?>(null) }

    fun stopWork() {
        job?.cancel()
        job = null
        working = false
    }

    fun close() {
        stopWork()
        onDismiss()
    }

    fun ask() {
        stopWork()
        error = null
        proposal = null
        working = true
        job = scope.launch {
            val r = runner.request(draft, instruction)
            working = false
            when (r) {
                is SkillPolishRunner.Outcome.Ready -> proposal = r
                is SkillPolishRunner.Outcome.Failed -> error = r.message
            }
        }
    }

    val ready = proposal
    // 2026-12-25 改版：AlertDialog 居中卡 → 贴底抽屉（圆角 26 顶、26dp 拖手条、主次按钮同高）。
    // 「改一改」是一次轻量改写，不该用系统弹窗打断整屏；抽屉也让来源块、输入和按钮在一屏内。
    Dialog(
        onDismissRequest = { close() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { close() }
                ),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 20.dp)
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(36.dp)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.outline)
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = if (ready != null) "改后的样子" else "改一改",
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                            lineHeight = 28.sp,
                            letterSpacing = 0.4.sp
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (ready != null) "点「用这一版」只改这张待收下的草稿，收下之后才生效。"
                            else "模型只给一版提案，不会直接动草稿。",
                        fontSize = 12.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(14.dp))
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        if (ready != null) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(AgentInnerShape)
                                    .background(LocalAkColors.surface1)
                                    .padding(horizontal = 13.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    text = "改后的做法",
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    letterSpacing = 1.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = ready.title,
                                    fontSize = 16.sp,
                                    lineHeight = 24.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.height(4.dp))
                                ready.steps.forEachIndexed { i, step ->
                                    Text(
                                        text = "${i + 1}. $step",
                                        fontSize = 14.sp,
                                        lineHeight = 24.sp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = "步骤已再打一遍码；点「用这一版」只改这张待收下草稿，收下之后才进提示。",
                                fontSize = 12.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(AgentInnerShape)
                                    .background(LocalAkColors.surface1)
                                    .padding(horizontal = 13.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    text = "原做法",
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    letterSpacing = 1.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = draft.title,
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.height(2.dp))
                                draft.steps.forEachIndexed { i, step ->
                                    Text(
                                        text = "${i + 1}. $step",
                                        fontSize = 12.sp,
                                        lineHeight = 20.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            if (working) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        text = "正在让模型改… 草稿还没动",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                OutlinedTextField(
                                    value = instruction,
                                    onValueChange = { v ->
                                        instruction = v.take(SkillPolish.INSTRUCTION_MAX)
                                        error = null
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    shape = AgentInnerShape,
                                    placeholder = { Text("想怎么改？（可留空）") },
                                    supportingText = {
                                        Text("${instruction.length}/${SkillPolish.INSTRUCTION_MAX}")
                                    }
                                )
                            }
                        }
                        error?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    if (ready != null) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            DialogAction(
                                text = "再改一改",
                                onClick = {
                                    proposal = null
                                    error = null
                                },
                                modifier = Modifier.weight(1f)
                            )
                            DialogAction(
                                text = "不用了",
                                onClick = { close() },
                                modifier = Modifier.weight(0.85f)
                            )
                            DialogAction(
                                text = "用这一版",
                                onClick = {
                                    val r = SkillDraftBox.revise(draft.id, ready.title, ready.steps, System.currentTimeMillis())
                                    Toast.makeText(ctx, SkillPolish.applyText(r), Toast.LENGTH_SHORT).show()
                                    if (r is SkillDraftBox.Revise.Invalid) {
                                        error = SkillPolish.TEXT_INVALID
                                    } else {
                                        close()
                                    }
                                },
                                modifier = Modifier.weight(1.4f),
                                primary = true
                            )
                        }
                    } else if (working) {
                        DialogAction(
                            text = "停下来",
                            onClick = { stopWork() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            DialogAction(
                                text = "取消",
                                onClick = { close() },
                                modifier = Modifier.weight(1f)
                            )
                            DialogAction(
                                text = "让模型改",
                                onClick = { ask() },
                                modifier = Modifier.weight(1.5f),
                                primary = true
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 抽屉底部按钮：高 46dp、圆角 12dp（与卡片按钮同档）；主按钮浓墨实心，次按钮淡墨底。 */
@Composable
private fun DialogAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val container = when {
        primary && pressed -> MaterialTheme.colorScheme.primary.copy(alpha = 0.86f)
        primary -> MaterialTheme.colorScheme.primary
        pressed -> LocalAkColors.surface2
        else -> LocalAkColors.surface1
    }
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(AgentInnerShape)
            .background(container)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = if (primary) FontWeight.Bold else FontWeight.SemiBold,
            color = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

/** 当前「任务模型」配置：优先任务档案 → 当前生效档案 → 第一份档案 → 旧四键。 */
private fun resolvePolishConfig(context: Context): ModelConfig {
    val store = ConfigStore(context)
    val profiles = runCatching { store.loadProfiles() }.getOrDefault(emptyList())
    val taskId = runCatching { store.taskProfileId() }.getOrDefault("")
    val activeId = runCatching { store.loadActiveId() }.getOrNull()
    return profiles.firstOrNull { it.id == taskId }?.config
        ?: profiles.firstOrNull { it.id == activeId }?.config
        ?: profiles.firstOrNull()?.config
        ?: runCatching { store.load() }.getOrDefault(ModelConfig())
}

/** 与 `ChatViewModel` / `PetAgentSession` 同一套容错：自定义请求体解析失败就当没配。 */
private fun parsePolishBody(raw: String): Map<String, JsonElement> {
    val t = raw.trim()
    if (t.isEmpty()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(t) as? JsonObject ?: return emptyMap()
    }.getOrDefault(emptyMap())
}

private fun productionPolishRunner(context: Context): SkillPolishRunner {
    val app = context.applicationContext
    return SkillPolishRunner(
        isLocal = { resolvePolishConfig(app).providerId == ProviderCatalog.STYLE_LOCAL_LLAMA },
        taskClient = {
            val cfg = resolvePolishConfig(app)
            if (cfg.baseUrl.isBlank() || cfg.apiKey.isBlank() || cfg.model.isBlank()) {
                throw PolishUnavailable("还没配置可用的云端模型，先去模型页填好")
            }
            ProviderManager().create(
                cfg.providerId,
                LLMConfig(
                    baseUrl = cfg.baseUrl,
                    apiKey = cfg.apiKey,
                    model = cfg.model,
                    customHeaders = cfg.customHeaders,
                    customBody = parsePolishBody(cfg.customBody)
                )
            )
        }
    )
}
