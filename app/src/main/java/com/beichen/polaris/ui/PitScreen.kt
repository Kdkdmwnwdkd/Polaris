package com.beichen.polaris.ui

import android.content.Context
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdsClick
import androidx.compose.material.icons.outlined.TaskAlt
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
import com.beichen.polaris.core.pit.PitDigest
import com.beichen.polaris.pit.PitStore

/**
 * 坑图（§11.21.2 的用户界面）。
 *
 * ## 为什么现在才有
 *
 * 坑图从 12-09 起就在记，但用户一次也看不到：记录只落在 `files/pits/pits.json`，
 * 唯一露脸的地方是熔断时的一句预警。数据攒了却没人看得见，等于「学会了但不说」——
 * 这页就是把已经攒下的东西兑现。
 *
 * ## 三条排版决定
 *
 * 1. **按应用分组**。用户想的是「微信老出错」，不是「第 7 条 ui_tap」。
 * 2. **不排序成一张大榜**。跨应用的「最坑 Top 10」看着爽，但用户点不进去、
 *    也不知道该去哪修；分组之后每一组都对应一个他能打开的应用。
 * 3. **空态解释门槛**。写「暂无数据」用户会以为坏了；要写清「攒到第 3 次才会提醒」，
 *    否则他明明刚错过一次，进来看到空白，会认定这东西不工作。
 *
 * 这一页**只读 + 清空**，不做编辑：坑是行为记录，不是配置项。允许改的话，
 * 用户会把「其实没错」的坑删掉，而那条记录恰恰是下一次预警的依据。
 */
@Composable
fun PitScreen() {
    val ctx = LocalContext.current
    // §11.21.2：必须走 PitStore 单例。自己 new 一个 PitBook 会让「忘掉」被下一次
    // 记坑时整表覆盖写回（见 PitStore 类注释），而那种坏法不报错，只是清了没用。
    val book = remember { PitStore.of(ctx.filesDir) }
    var groups by remember { mutableStateOf(loadGroups(ctx, book)) }
    var confirmClear by remember { mutableStateOf(false) }

    if (groups.isEmpty()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            AkEmptyState(
                icon = Icons.Outlined.TaskAlt,
                title = "还没攒到坑",
                description = "某个位置错过 3 次才会记进来，并在下次动手前提醒你。" +
                    "现在这里是空的，说明还没遇到反复出错的地方。"
            )
        }
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Text(
            text = "这些是你实际操作时反复出错的位置。它们只用来在下次动手前提醒一句，" +
                "不会限制你做什么，也不会被模型看到。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 21.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        groups.forEach { group ->
            // §11.21.2 未做项：一个应用内部按页面切小节。页面特征落地后，首页与支付页
            // 的「确认」是两条记录，平铺会让用户看到几行一模一样的「点了「确认」」。
            val sections = PitDigest.pages(group.lines)
            // 只有一种页面时不给筛选：给「只有一页」的应用加一层选择，等于凭空多一次点击。
            val canFilter = sections.size >= 2
            // 筛选状态按应用隔离。微信用「Pay 页」筛过，滑到淘宝不能也带着——
            // 淘宝没有 Pay 页，卡片会空成一片，用户会以为淘宝没有坑。
            var picked by remember(group.appKey) { mutableStateOf<String?>(null) }
            // 筛选值可能已失效（用户刚「忘掉记录」，或那一页再没出现过）。失效时回退到「全部」：
            // 按旧值过滤会得到空列表，卡片一片空白，用户以为这个应用没有坑。
            val active = PitDigest.resolvePick(sections, picked)
            AkSectionCard(
                title = group.appLabel,
                // 描述始终是整组的数：跟着筛选变，用户会以为坑变少了。
                description = "${group.lines.size} 处 · 共错过 ${group.hits} 次"
            ) {
                if (canFilter) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        AkChip(
                            text = "全部",
                            selected = active == null,
                            onClick = { picked = null }
                        )
                        sections.forEach { sec ->
                            AkChip(
                                text = sec.label,
                                selected = active == sec.page,
                                // 再点一次取消筛选：没有这个回退，用户只能去点「全部」，
                                // 而「全部」在长列表里可能已经被滚出屏幕。
                                onClick = { picked = if (active == sec.page) null else sec.page }
                            )
                        }
                    }
                }
                val shown = if (active == null) sections else sections.filter { it.page == active }
                shown.forEach { sec ->
                    // 「全部」视图里画小节标题，让页面边界可见；选中某个页面时不重复。
                    if (canFilter && active == null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${sec.label} · ${sec.lines.size} 处",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f)
                        )
                        Spacer(Modifier.height(2.dp))
                    }
                    sec.lines.forEach { line ->
                        AkListItem(
                            icon = Icons.Outlined.AdsClick,
                            // 分了小节就用纯动作（页面在标题上）；没分小节才用带前缀的标题。
                            title = if (canFilter) line.action else line.title,
                            description = "${line.reason} · 错过 ${line.hits} 次 · 上次 ${line.age}",
                            // 只有到了门槛的才标：每一行都挂徽章，等于没有徽章。
                            trailing = if (!line.warns) null else {
                                {
                                    AkBadge(
                                        text = "会提醒",
                                        container = MaterialTheme.colorScheme.primaryContainer,
                                        content = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(28.dp))
        Text(
            text = "清空只删这份记录，不影响别的东西。清空之后同样的位置要重新错满 3 次才会再提醒。",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 19.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
            AkOutlinedButton(
                text = "忘掉这些记录",
                onClick = { confirmClear = true }
            )
        }
        Spacer(Modifier.height(32.dp))
    }

    AkConfirmDialog(
        title = "忘掉这些记录？",
        message = "会删掉全部 ${groups.sumOf { it.hits }} 次失败记录。之后的提醒要重新累积。",
        confirmText = "忘掉",
        danger = true,
        visible = confirmClear,
        onConfirm = {
            book.clear()
            groups = loadGroups(ctx, book)
            confirmClear = false
        },
        onDismiss = { confirmClear = false }
    )
}

/**
 * 读一次并翻成人话。
 *
 * 上限取 [com.beichen.polaris.core.pit.PitBook.MAX_PITS] 全量而不是 `top(20)`：
 * 这一页的用途是「看全我踩过哪些坑」，截断会让用户以为没记全；份数本来就有 200 条上限。
 */
private fun loadGroups(ctx: Context, book: com.beichen.polaris.core.pit.PitBook) =
    PitDigest.group(book.snapshot(), System.currentTimeMillis()) { pkg ->
        runCatching {
            val pm = ctx.packageManager
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
        }.getOrNull()
    }
