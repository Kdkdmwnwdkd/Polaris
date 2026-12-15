package com.beichen.polaris.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.beichen.polaris.core.compensate.CompensationCustom
import com.beichen.polaris.core.compensate.CompensationCustomBook
import com.beichen.polaris.core.compensate.CustomCompensation

/**
 * 「自己写补偿路径」区块（§11.20.5 仍未做的那一格：境外支付与订阅类）。
 *
 * ## 为什么放在清单页里，而且空清单时也在
 *
 * 内置九类规则只收能说死的通用动作；订阅自动续费、境外支付各家期限都不一样，
 * 硬写就是编。用户点开这一页往往是「刚订了一个想撤」，如果空清单时整页只有一句
 * 「还没出过设备边界的事」，表单永远进不去，这条规则也就永远写不进去。
 *
 * ## 三条排版决定
 *
 * 1. **先说清它只补内置、不改内置**：写「订阅」不会把内置的「确认订单」等顶掉。
 * 2. **拒收理由原样贴着按钮显示**：校验只在 [CompensationCustom] 一处，界面不自己再算。
 * 3. **期限留空 = 没有确定期限**，不预填一个数字；平台规则会改，编出来的期限会害人。
 */
@Composable
fun CompensationCustomSection(book: CompensationCustomBook) {
    var rules by remember { mutableStateOf(book.rules()) }
    var word by remember { mutableStateOf("") }
    var how by remember { mutableStateOf("") }
    var who by remember { mutableStateOf("") }
    var window by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var removeTarget by remember { mutableStateOf<CustomCompensation?>(null) }

    AkSectionCard(
        title = "自己写补偿路径",
        description = "内置规则只收能说死的通用动作；订阅自动续费、境外支付这类各家期限不同，" +
            "硬编就是编。你写清自己的「怎么撤 / 找谁 / 多久内」，点中对应的按钮就会按你写的记进下面清单。" +
            "只有比内置更具体时才接管那一个短语，其余动作仍按内置规则。"
    ) {
        AkTextField(
            value = word,
            onValueChange = {
                word = it
                error = null
            },
            label = "动作词",
            placeholder = "例：自动续费"
        )
        Spacer(Modifier.height(12.dp))
        AkTextField(
            value = how,
            onValueChange = {
                how = it
                error = null
            },
            label = "怎么撤",
            placeholder = "例：App Store → 订阅 → 取消；已扣款走 reportaproblem 申请退款",
            singleLine = false,
            maxLines = 3
        )
        Spacer(Modifier.height(12.dp))
        AkTextField(
            value = who,
            onValueChange = {
                who = it
                error = null
            },
            label = "找谁",
            placeholder = "例：Apple 支持 / 发卡行"
        )
        Spacer(Modifier.height(12.dp))
        AkTextField(
            value = window,
            onValueChange = {
                window = it
                error = null
            },
            label = "多久内（可留空）",
            placeholder = "例：7天 / 24小时；留空 = 没有确定期限"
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
                enabled = word.isNotBlank() && how.isNotBlank() && who.isNotBlank(),
                onClick = {
                    when (val r = book.add(word, how, who, window)) {
                        is CompensationCustom.AddResult.Ok -> {
                            rules = r.rules
                            word = ""
                            how = ""
                            who = ""
                            window = ""
                            error = null
                        }
                        is CompensationCustom.AddResult.Rejected -> error = r.reason
                    }
                }
            )
        }
    }

    if (rules.isEmpty()) {
        Text(
            text = "还没有自己写的路径。上面写一条，下一次点中那个词就会按你写的记进清单。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
            modifier = Modifier.padding(top = 16.dp)
        )
    } else {
        rules.forEach { rule ->
            AkSectionCard(
                title = rule.word,
                description = "怎么撤：${rule.how}\n找谁：${rule.who}\n多久内：" +
                    CompensationCustom.windowText(rule.windowMs)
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

    val target = removeTarget
    AkConfirmDialog(
        title = "删掉「${target?.word.orEmpty()}」？",
        message = "删掉后，点中这个动作时不再按你写的路径记进清单；已经记下的记录不受影响。",
        confirmText = "删掉",
        danger = true,
        visible = target != null,
        onConfirm = {
            target?.let { book.remove(it.word) }
            rules = book.rules()
            removeTarget = null
        },
        onDismiss = { removeTarget = null }
    )
}
