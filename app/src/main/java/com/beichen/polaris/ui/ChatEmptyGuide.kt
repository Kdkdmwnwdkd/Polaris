package com.beichen.polaris.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 对话页新会话空态（2026-12-25 水墨 · 宣纸版）。
 *
 * 底色变成宣纸之后，这一屏按「一张纸上题一行字、列三张纸笺」来排：
 * - 中间一枚**朱砂小印**（实底朱砂 + 宣白星标，微微歪 4°）当落款；全屏唯一彩色；
 * - 「今天想做点什么？」用 22sp 衬线（宋体），副句 14sp 淡墨；
 * - 三张**真能点**的建议卡（圆角 18、宣白底、墨线）：填一句开场 / 选图 / 去技能草稿页，
 *   图标底统一淡墨，不做点了没反应的装饰。
 *
 * @param pendingDrafts 待收下的草稿张数（第三张卡的副文案用）。
 * @param activeDrafts 试用中 + 常用的草稿张数。
 */
@Composable
internal fun ChatEmptyGuide(
    pendingDrafts: Int,
    activeDrafts: Int,
    onTeach: () -> Unit,
    onPickImage: () -> Unit,
    onOpenDrafts: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 有「待收下」技能卡时（它固定占输入栏上方一槽），这一屏并不是真的空：
    // 只剩约 80dp 的缝隙，放不下整组引导，收成一句轻提示，避免与卡片叠在一起。
    if (pendingDrafts > 0) {
        Column(
            modifier = modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "今天想做点什么？",
                fontFamily = FontFamily.Serif,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "说一句，我来做。",
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
            )
        }
        return
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = AgentSpacing.space4),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // 朱砂小印：落款式的品牌点，实底 + 宣白星标，微微歪一点才像盖上去的。
        Box(
            modifier = Modifier
                .rotate(-4f)
                .size(44.dp)
                .clip(AgentInnerShape)
                .background(MaterialTheme.colorScheme.error),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onError,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = "今天想做点什么？",
            style = emptyHeroStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "说一句，我来做。\n重复做的，会记成步骤。",
            fontSize = 14.sp,
            lineHeight = 24.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            EmptySuggestion(
                icon = Icons.Outlined.AutoAwesome,
                tint = MaterialTheme.colorScheme.onSurface,
                iconBg = LocalAkColors.surface2,
                title = "学会一个新做法",
                subtitle = "说一遍你做过的操作，我记成步骤",
                onClick = onTeach
            )
            EmptySuggestion(
                icon = Icons.Outlined.Image,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                iconBg = LocalAkColors.surface1,
                title = "把这张截图整理成文字",
                subtitle = "发图给我，整理完先给你看",
                onClick = onPickImage
            )
            EmptySuggestion(
                icon = Icons.Outlined.Description,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                iconBg = LocalAkColors.surface1,
                title = "看看我都学会了哪些做法",
                subtitle = if (pendingDrafts + activeDrafts > 0) {
                    "$pendingDrafts 个待收下 · $activeDrafts 个已启用"
                } else {
                    "收下的做法都会列在这里"
                },
                onClick = onOpenDrafts
            )
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun EmptySuggestion(
    icon: ImageVector,
    tint: Color,
    iconBg: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(AgentInnerShape)
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp)
            )
        }
    }
}
