package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.effects.DependencyRule
import com.beichen.polaris.core.effects.DependencyRules
import com.beichen.polaris.effects.DependencyStore

/**
 * 「动作后果」页（§11.21.4 ④ 的用户界面）：用户自己写语义依赖。
 *
 * ## 为什么必须给用户写
 *
 * 「卸载微信 → 小程序登录态没了」这类连带影响，系统里没有任何可查的事实：不是权限、
 * 不是系统角色，要等几天后打开另一个 App 才看得出来，观察也观不到。唯一来源是人。
 * 原来这张表只有开发者写死的九条通用规则 + 两条微信专属规则，用户找不到入口补自己的。
 *
 * ## 三条排版决定
 *
 * 1. **先说清楚它不做什么**。这页写在设置里，用户第一反应是「会不会乱弹 / 会不会
 *    自动限制我」。开头一句写死：只在审批卡与计划卡片多一行提示，不拦截、不自动执行。
 * 2. **输入框就在列表上面**，空表时也给入口——只给空态不给表单的话，第一条规则永远
 *    写不进去。
 * 3. **拒收理由原样贴着输入框显示**。校验在 [DependencyRules] 一处，界面不自己再算一遍；
 *    两边各算一套，迟早一边放行一边拒绝。
 */
@Composable
fun DependencyScreen() {
    val ctx = LocalContext.current
    // 必须走单例：设置页写、审批卡/计划卡片读，自己 new 一个会在删除时被旧表整份写回。
    val book = remember { DependencyStore.of(ctx.filesDir) }
    var rules by remember { mutableStateOf(book.rules()) }
    var action by remember { mutableStateOf("") }
    var effectsText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var removeTarget by remember { mutableStateOf<DependencyRule?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "系统查不到「这个动作还会顺带影响什么」——比如你自己的账号绑了哪些服务、" +
                "哪个 App 里还有没导出的东西。你写在这里的规则，会在点批准前和计划卡片上" +
                "多一行提示：只提醒，不拦截，也不替你操作。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        AkSectionCard(
            title = "加一条",
            description = "动作词写按钮上或计划步骤里会出现的字（至少两个字，越具体越准）。" +
                "后果一行一条，也可以用「、」分开。它只补充内置规则，不会把内置提示顶掉。"
        ) {
            AkTextField(
                value = action,
                onValueChange = {
                    action = it
                    error = null
                },
                label = "动作词",
                placeholder = "例：卸载微信"
            )
            Spacer(Modifier.height(14.dp))
            AkTextField(
                value = effectsText,
                onValueChange = {
                    effectsText = it
                    error = null
                },
                label = "还会顺带发生什么",
                placeholder = "例：\n小程序登录态没了\n聊天里的文件打不开",
                singleLine = false,
                maxLines = 4
            )
            error?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AkPrimaryButton(
                    text = "加进表里",
                    enabled = action.isNotBlank() && effectsText.isNotBlank(),
                    onClick = {
                        when (val r = book.add(action, effectsText)) {
                            is DependencyRules.AddResult.Ok -> {
                                rules = r.rules
                                action = ""
                                effectsText = ""
                                error = null
                            }
                            is DependencyRules.AddResult.Rejected -> error = r.reason
                        }
                    }
                )
            }
        }

        if (rules.isEmpty()) {
            Text(
                text = "还没有自己的规则。上面写一条，下一次审批卡与计划卡片就会带上它。",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                modifier = Modifier.padding(top = 20.dp)
            )
        } else {
            rules.forEach { rule ->
                AkSectionCard(
                    title = rule.action,
                    description = "还会顺带：" + rule.effects.joinToString("、")
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        AkTextButton(
                            text = "删掉这条",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = { removeTarget = rule }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(26.dp))
        Text(
            text = "规则只在本机生效，会跟着备份一起带走（恢复时本机已有的动作词保留，包里多出来的补进来）。" +
                "只对本机这套规则表生效，不会上传，也不会被模型看到。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(32.dp))
    }

    val target = removeTarget
    AkConfirmDialog(
        title = "删掉「${target?.action.orEmpty()}」？",
        message = "删掉后，点这个动作时不再多出这句提示；内置规则的提示不受影响。",
        confirmText = "删掉",
        danger = true,
        visible = target != null,
        onConfirm = {
            target?.let { book.remove(it.action) }
            rules = book.rules()
            removeTarget = null
        },
        onDismiss = { removeTarget = null }
    )
}
