package com.beichen.polaris.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 对话页改版共用的小件（2026-12-25，底色维持冷灰规范 v3.1 §3.2 不变）。
 *
 * 上一版（v5 编辑式）为了「不被卡片分割」把边框 / 阴影 / 圆角全撤了，结果对话页顶部
 * 两行大字、卡里三段同样重的字、收下按钮是一块直角方块，层级只剩字号一个手段。
 * 这一版只把**层次**补回来：白卡 + 1dp 细线 + 很淡的投影、按钮三权重（实心 / 浅蓝底 /
 * 灰字），颜色仍只用既有语义槽（primary / primaryContainer / error / outline / surface 系），
 * 不新增色值——所以浅色仍是原规范那套冷灰，不改 §3.2。
 */

/** 卡片主标题：19sp / 700，是卡里唯一的主角；比旧 titleSmall（M3 默认 14sp）大一档。 */
internal val cardTitleStyle: TextStyle = TextStyle(
    fontWeight = FontWeight.Bold,
    fontSize = 19.sp,
    lineHeight = 27.sp,
    letterSpacing = (-0.1).sp,
    platformStyle = PlatformTextStyle(includeFontPadding = true)
)

/** 空态大标题：22sp / 700。 */
internal val emptyHeroStyle: TextStyle = TextStyle(
    fontWeight = FontWeight.Bold,
    fontSize = 22.sp,
    lineHeight = 30.sp,
    letterSpacing = (-0.1).sp,
    platformStyle = PlatformTextStyle(includeFontPadding = true)
)

/** 白卡 + 1dp 细线 + 很淡投影。卡片是「一块要决定的事」，和正文留白分开。 */
@Composable
internal fun AgentCardSurface(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(20.dp),
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 1.dp,
        content = content
    )
}

/** 次按钮：浅蓝底 + primary 字（「改一改」）。触控仍保 48dp，视觉高 38dp。 */
@Composable
internal fun AgentTonalAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AgentActionButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        container = MaterialTheme.colorScheme.primaryContainer,
        content = MaterialTheme.colorScheme.primary,
        pressedContainer = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f),
        horizontalPadding = 14.dp,
        fontWeight = FontWeight.SemiBold
    )
}

/** 弱按钮：灰字无底（「不要」）——不再用红色抢注意力，破坏性留给真正不可逆的地方。 */
@Composable
internal fun AgentGhostAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AgentActionButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        container = Color.Transparent,
        content = MaterialTheme.colorScheme.onSurfaceVariant,
        pressedContainer = LocalAkColors.surface1,
        horizontalPadding = 10.dp,
        fontWeight = FontWeight.Medium
    )
}

/** 主按钮：实心藏蓝 + 白字（「收下」），卡里唯一一块实心填色。 */
@Composable
internal fun AgentPrimaryAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AgentActionButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        container = MaterialTheme.colorScheme.primary,
        content = MaterialTheme.colorScheme.onPrimary,
        pressedContainer = MaterialTheme.colorScheme.primary.copy(alpha = 0.86f),
        horizontalPadding = 22.dp,
        fontWeight = FontWeight.Bold
    )
}

@Composable
private fun AgentActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    container: Color,
    content: Color,
    pressedContainer: Color,
    horizontalPadding: Dp,
    fontWeight: FontWeight
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = AkMotionPress
    )
    Box(
        modifier = modifier
            .heightIn(min = AgentDimens.touchTarget)
            .scale(scale)
            .clip(RoundedCornerShape(11.dp))
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .height(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (pressed) pressedContainer else container)
                .padding(horizontal = horizontalPadding),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = content,
                fontSize = 13.sp,
                fontWeight = fontWeight,
                lineHeight = 18.sp,
                maxLines = 1
            )
        }
    }
}
