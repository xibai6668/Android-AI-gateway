package dev.aigw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.theme.LocalAppColors
import dev.aigw.app.ui.theme.Md3Contrast
import dev.aigw.app.ui.theme.MiuixColorSpec
import dev.aigw.app.ui.theme.MiuixPaletteStyle
import dev.aigw.app.ui.theme.ThemeMode
import dev.aigw.app.ui.theme.UiStyle
import dev.aigw.app.ui.theme.formatHex
import dev.aigw.app.ui.theme.parseHexColor

/** MD3 源色预设：官方 Material 3 基线紫与几组常用色相。 */
private val md3SeedPresets = listOf(
    "M3 紫" to "#6750A4",
    "蓝" to "#0B57D0",
    "青" to "#006A6A",
    "绿" to "#146C2E",
    "橙" to "#8B5000",
    "红" to "#B3261E",
)

/** Miuix 主题色预设：HyperOS 蓝与几组常用色相。 */
private val miuixKeyPresets = listOf(
    "HyperOS 蓝" to "#3482FF",
    "紫" to "#8B5CF6",
    "绿" to "#10B981",
    "橙" to "#F59E0B",
    "红" to "#EF4444",
    "青" to "#06B6D4",
)

/**
 * 主题设置：把界面风格、明暗模式与配色集中到一处。
 *
 * 只放「改了立刻看得见」的项；接入设置、安全防护这类功能开关仍留在「我的」首页。
 *
 * Miuix 与 MD3 的自定义项按各自官方设计文档来定：
 *  - MD3（m3.material.io）：官方色彩体系的核心是「源色 → 色调调色板 → 颜色角色」，
 *    所以提供源色与对比度（官方 contrast level）；动态取色与默认风格共用同一开关。
 *  - Miuix（HyperOS）：官方主题体系按源色生成整套色板，提供主题色、色板风格
 *    （Material 色板变体）、色彩规格（2021 / 2025）与跟随系统壁纸取色。
 * 默认值即两套风格的官方默认观感，不改也能直接用。
 */
@Composable
fun ThemeSettingsScreen(
    state: AppUiState,
    viewModel: AppViewModel,
    onOpenColors: () -> Unit,
    onBack: () -> Unit,
) {
    val miuix = state.uiStyle == UiStyle.Miuix
    val md3 = state.uiStyle == UiStyle.Md3
    PageScaffold(
        title = "主题设置",
        subtitle = "界面风格 · 明暗模式 · 配色",
        leading = { BackButton(onBack) },
    ) {
        EditorialGroupHeader("01", "界面风格")
        SectionCard(enterIndex = 0) {
            ModeChoice("默认", state.uiStyle == UiStyle.Default) { viewModel.setUiStyle(UiStyle.Default) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ModeChoice("Miuix", state.uiStyle == UiStyle.Miuix) { viewModel.setUiStyle(UiStyle.Miuix) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ModeChoice("Material 3", state.uiStyle == UiStyle.Md3) { viewModel.setUiStyle(UiStyle.Md3) }
        }

        EditorialGroupHeader("02", "明暗模式")
        SectionCard(enterIndex = 1) {
            ModeChoice("跟随系统", state.themeMode == ThemeMode.System) { viewModel.setThemeMode(ThemeMode.System) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ModeChoice("深色", state.themeMode == ThemeMode.Dark) { viewModel.setThemeMode(ThemeMode.Dark) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ModeChoice("浅色", state.themeMode == ThemeMode.Light) { viewModel.setThemeMode(ThemeMode.Light) }
        }

        when {
            miuix -> {
                EditorialGroupHeader("03", "配色")
                SectionCard(enterIndex = 2) {
                    SwitchRow(
                        title = "跟随系统壁纸",
                        subtitle = "按系统壁纸取色，仅 Android 12 及以上生效",
                        checked = state.miuixDynamicColor,
                        onCheckedChange = { viewModel.setMiuixDynamicColor(it) },
                    )
                    // 跟随系统壁纸时整套色板由系统提供，再给自定义色会让人以为没生效
                    if (!state.miuixDynamicColor) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ColorPresetRow(
                            presets = miuixKeyPresets,
                            currentHex = formatHex(state.miuixKeyColor),
                            onPick = { viewModel.setMiuixKeyColor(it) },
                        )
                        HexField(
                            value = formatHex(state.miuixKeyColor),
                            label = "自定义主题色",
                            onCommit = { viewModel.setMiuixKeyColor(it) },
                            swatch = state.miuixKeyColor,
                        )
                    }
                }

                // 跟随系统壁纸时色板由系统提供，色板风格与色彩规格不再生效，一并隐藏
                if (!state.miuixDynamicColor) {
                    EditorialGroupHeader("04", "色板风格")
                    SectionCard(enterIndex = 3) {
                        ChoiceRow(
                            entries = MiuixPaletteStyle.entries,
                            selected = state.miuixPaletteStyle,
                            labelOf = { it.label },
                            onSelect = { viewModel.setMiuixPaletteStyle(it) },
                        )
                    }

                    EditorialGroupHeader("05", "色彩规格")
                    SectionCard(enterIndex = 4) {
                        ChoiceRow(
                            entries = MiuixColorSpec.entries,
                            selected = state.miuixColorSpec,
                            labelOf = { it.label },
                            onSelect = { viewModel.setMiuixColorSpec(it) },
                        )
                    }
                }
            }

            md3 -> {
                EditorialGroupHeader("03", "配色")
                SectionCard(enterIndex = 2) {
                    SwitchRow(
                        title = "动态取色",
                        subtitle = "跟随系统壁纸生成配色，仅 Android 12 及以上生效",
                        checked = state.dynamicColor,
                        onCheckedChange = { viewModel.setDynamicColor(it) },
                    )
                    // 动态取色开启时整套色板由系统提供，源色与对比度不再生效
                    if (!state.dynamicColor) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ColorPresetRow(
                            presets = md3SeedPresets,
                            currentHex = formatHex(state.md3Seed),
                            onPick = { viewModel.setMd3Seed(it) },
                        )
                        HexField(
                            value = formatHex(state.md3Seed),
                            label = "自定义源色",
                            onCommit = { viewModel.setMd3Seed(it) },
                            swatch = state.md3Seed,
                        )
                    }
                }

                if (!state.dynamicColor) {
                    EditorialGroupHeader("04", "对比度")
                    SectionCard(enterIndex = 3) {
                        ChoiceRow(
                            entries = Md3Contrast.entries,
                            selected = state.md3Contrast,
                            labelOf = { it.label },
                            onSelect = { viewModel.setMd3Contrast(it) },
                        )
                    }
                }
            }

            else -> {
                EditorialGroupHeader("03", "配色")
                SectionCard(enterIndex = 2) {
                    SwitchRow(
                        title = "动态取色",
                        subtitle = "跟随系统壁纸生成配色，仅 Android 12 及以上生效",
                        checked = state.dynamicColor,
                        onCheckedChange = { viewModel.setDynamicColor(it) },
                    )
                }

                EditorialGroupHeader("04", "底栏")
                SectionCard(enterIndex = 3) {
                    SwitchRow(
                        title = "悬浮底栏",
                        subtitle = "导航栏改为浮在内容上的圆角卡片，四周留白",
                        checked = state.floatingNavBar,
                        onCheckedChange = { viewModel.setFloatingNavBar(it) },
                    )
                }

                // 配色细节（底色、金色渐变）沿用原有的视觉编辑页
                EditorialGroupHeader("05", "自定义颜色")
                SectionCard(enterIndex = 4) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenColors)
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("页面底色与金色渐变", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "色相环取色、HEX 输入与底色预设",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "→",
                            style = MaterialTheme.typography.bodyMedium,
                            color = LocalAppColors.current.goldStart,
                        )
                    }
                }
            }
        }

        EditorialGroupHeader(
            index = when {
                miuix -> if (state.miuixDynamicColor) "04" else "06"
                md3 -> if (state.dynamicColor) "04" else "05"
                else -> "06"
            },
            title = "恢复默认",
        )
        SectionCard(enterIndex = 5) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .clickable { viewModel.resetAppearance() }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("恢复默认外观", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "界面风格、明暗模式、页面底色、配色与底栏样式一并还原",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "重置",
                    style = MaterialTheme.typography.labelLarge,
                    color = LocalAppColors.current.goldText,
                )
            }
        }
    }
}

/** 色值预设行：色点胶囊横向滚动，选中态比对当前 HEX。 */
@Composable
private fun ColorPresetRow(
    presets: List<Pair<String, String>>,
    currentHex: String,
    onPick: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        presets.forEach { (label, hex) ->
            PresetChip(
                label = label,
                dotColor = parseHexColor(hex) ?: LocalAppColors.current.goldStart,
                selected = currentHex.equals(hex, ignoreCase = true),
                onClick = { onPick(hex) },
            )
        }
    }
}

/** 枚举单选行：胶囊横向滚动，选中态由 [ChoiceChip] 表达。 */
@Composable
private fun <T> ChoiceRow(
    entries: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        entries.forEach { entry ->
            ChoiceChip(
                text = labelOf(entry),
                selected = entry == selected,
                onClick = { onSelect(entry) },
            )
        }
    }
}

/** 单选行：标题 + 右侧选中块。 */
@Composable
private fun ModeChoice(title: String, selected: Boolean, onClick: () -> Unit) {
    val gold = LocalAppColors.current.goldStart
    val goldText = LocalAppColors.current.goldText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) goldText else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(18.dp)
                    .clip(MaterialTheme.shapes.small)
                    .then(
                        if (selected) {
                            Modifier.background(gold)
                        } else {
                            Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                        },
                    ),
            )
        }
    }
}

/** 开关行：标题 + 说明 + 右侧 Switch。 */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AppSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
