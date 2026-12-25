package dev.aigw.app.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.util.Locale

/** 明暗模式：跟随系统 / 强制深色 / 强制浅色。 */
enum class ThemeMode { Light, Dark, System }

/**
 * 界面风格。
 *
 * [Default] 是本仓自建的黑金编辑排版；[Miuix] 换成小米 HyperOS（Miuix 组件库）的观感；
 * [Md3] 是按 Material Design 3 官方设计文档实现的 Material 风格。
 * 三套风格共用同一批页面与公共组件，差异集中在主题令牌与 [dev.aigw.app.ui.Components] 里的分流上。
 */
enum class UiStyle { Default, Miuix, Md3 }

/**
 * MD3 对比度档位。
 *
 * 对应 Material 3 官方 contrast level：0 = 标准，0.5 = 中，1 = 高。
 * 同一源色在不同对比度下会得到不同的颜色角色取值（文字与容器对比度更高）。
 */
enum class Md3Contrast(val label: String, val level: Double) {
    Standard("标准", 0.0),
    Medium("中", 0.5),
    High("高", 1.0),
    ;

    companion object {
        fun of(name: String?): Md3Contrast = entries.firstOrNull { it.name == name } ?: Standard
    }
}

/** Miuix 色板风格（对应 Miuix 主题库的 ThemePaletteStyle，取值即官方 Material 色板变体名）。 */
enum class MiuixPaletteStyle(val label: String) {
    TonalSpot("均衡"),
    Neutral("中性"),
    Vibrant("鲜亮"),
    Expressive("表现"),
    Rainbow("缤纷"),
    FruitSalad("果盘"),
    Monochrome("单色"),
    Fidelity("原色"),
    Content("内容"),
    ;

    companion object {
        fun of(name: String?): MiuixPaletteStyle = entries.firstOrNull { it.name == name } ?: TonalSpot
    }
}

/** Miuix 色彩规格（对应 Miuix 主题库的 ThemeColorSpec）。 */
enum class MiuixColorSpec(val label: String) {
    Spec2021("2021"),
    Spec2025("2025"),
    ;

    companion object {
        fun of(name: String?): MiuixColorSpec = entries.firstOrNull { it.name == name } ?: Spec2021
    }
}

/**
 * 用户可自定义的外观色。
 *
 * 只包含金色渐变的两端：其余语义色（绿/红/灰等）不随用户改变，
 * 避免自定义配色把错误态、成功态也染成金色而失去语义。
 */
data class AppColors(
    val goldStart: Color,
    val goldEnd: Color,
) {
    /** 金色文字：深金，在浅色底上比亮金更清晰。 */
    val goldText: Color get() = goldEnd

    /**
     * 供应商区分色：首位跟随自定义金，其余为固定高区分度色。
     *
     * 供需要「按供应商着色」的地方使用（可用账号占比条、图例等）；
     * 按索引取用，故顺序即是稳定性的一部分，不要随手插色。
     */
    val providerPalette: List<Color> get() = listOf(
        goldStart,          // 金——首位供应商
        Color(0xFF3B82F6),  // 蓝
        Color(0xFF10B981),  // 绿
        Color(0xFF8B5CF6),  // 紫
        Color(0xFFF59E0B),  // 橙
        Color(0xFFEC4899),  // 粉
        Color(0xFF06B6D4),  // 青
    )
}

/** 默认黑金配色。 */
val defaultAppColors = AppColors(GoldAccent, GoldText)

/** HyperOS 蓝：Miuix 风格的默认主题色（与组件库默认 primary 同值）。 */
val MiuixBlue = Color(0xFF3482FF)

/** Miuix 默认主题色：HyperOS 官方强调色。 */
val miuixDefaultKeyColor = MiuixBlue

/** MD3 默认源色：Material 3 基线配色（Material Theme Builder 默认紫色）。 */
val md3DefaultSeed = Color(0xFF6750A4)

/** 当前生效的外观色；由 [AiGatewayTheme] 提供，UI 里用 `LocalAppColors.current` 读取。 */
val LocalAppColors = staticCompositionLocalOf { defaultAppColors }

/** 当前界面风格；由 [AiGatewayTheme] 提供，公共组件用它决定渲染成哪套样式。 */
val LocalUiStyle = staticCompositionLocalOf { UiStyle.Default }

/**
 * 解析 `#RRGGBB` 或 `RRGGBB`（大小写不敏感）为不透明颜色；非法输入返回 null。
 */
fun parseHexColor(input: String): Color? {
    val raw = input.trim().removePrefix("#")
    if (raw.length != 6) return null
    val value = raw.toLongOrNull(16) ?: return null
    return Color(0xFF000000L or value)
}

/** 输出 `#RRGGBB`（大写）。 */
fun formatHex(color: Color): String =
    String.format(Locale.US, "#%06X", color.toArgb() and 0xFFFFFF)
