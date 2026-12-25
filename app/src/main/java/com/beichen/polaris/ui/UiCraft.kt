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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 对话页共用的小件（2026-12-25 水墨 · 宣纸版）。
 *
 * 上一轮冷灰版把层次补回来了，但靠的是「白卡 + 浅蓝 + 投影」，字号与圆角仍是散的
 * （全 App 20 种字号、17 种圆角）。这一版按 [ai-taste-review] 的 12 条收拢：
 * - **色**：色板换成宣纸 / 墨 / 朱砂（见 Color.kt），这一层只引用语义槽，不出现色值；
 * - **字**：标题改系统衬线（Noto Serif CJK，宋体）拿书卷气，正文仍黑体保可读；
 *   字阶收成 22 / 18 / 14 / 12 / 11 五档；
 * - **形**：圆角只留三档——卡片 18、内嵌块与按钮 12、标签 6（胶囊与抽屉底另算）；
 * - **重**：每屏只有一块实心墨色（主按钮），朱砂只在印章戳 / 空态印上出现一次。
 */

/** 卡片主标题：18sp / 700 / 衬线，是卡里唯一的主角。 */
internal val cardTitleStyle: TextStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Bold,
    fontSize = 18.sp,
    lineHeight = 26.sp,
    letterSpacing = 0.2.sp,
    platformStyle = PlatformTextStyle(includeFontPadding = true)
)

/** 空态大标题：22sp / 700 / 衬线，字距放松一点，像题在纸上的一行字。 */
internal val emptyHeroStyle: TextStyle = TextStyle(
    fontFamily = FontFamily.Serif,
    fontWeight = FontWeight.Bold,
    fontSize = 22.sp,
    lineHeight = 30.sp,
    letterSpacing = 0.6.sp,
    platformStyle = PlatformTextStyle(includeFontPadding = true)
)

/** 圆角三档：卡片 18 / 内嵌块与按钮 12 / 标签 6。 */
internal val AgentCardShape = RoundedCornerShape(18.dp)
internal val AgentInnerShape = RoundedCornerShape(12.dp)
internal val AgentTagShape = RoundedCornerShape(6.dp)

/** 宣白卡 + 1dp 墨线 + 很淡投影。卡片是「一块要决定的事」，和正文留白分开。 */
@Composable
internal fun AgentCardSurface(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = AgentCardShape,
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

/** 次按钮：淡墨青底 + 墨字（「改一改」）。触控仍保 48dp，视觉高 38dp。 */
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

/** 弱按钮：淡墨字无底（「不要」）——不再用红色抢注意力，破坏性留给真正不可逆的地方。 */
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

/** 主按钮：浓墨实心 + 宣白字（「收下」），卡里唯一一块实心填色。 */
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
            .clip(AgentInnerShape)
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
                .clip(AgentInnerShape)
                .background(if (pressed) pressedContainer else container)
                .padding(horizontal = horizontalPadding),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = content,
                fontSize = 14.sp,
                fontWeight = fontWeight,
                lineHeight = 20.sp,
                maxLines = 1
            )
        }
    }
}
