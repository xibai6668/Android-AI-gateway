package dev.aigw.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.darkColorScheme as miuixDarkColors
import top.yukonga.miuix.kmp.theme.lightColorScheme as miuixLightColors

/**
 * Miuix 风格的成功绿（沿用默认黑金那套的绿，HyperOS 自己没有绿色语义位）。
 *
 * 项目里 `tertiary` 专指「成功 / 运行中 / 正向」，不能跟着 Miuix 的蓝色容器走，
 * 否则成功态会和普通强调色混在一起。
 */
private val MiuixSuccess = Color(0xFF10B981)

/**
 * 把 HyperOS 配色翻译成等价的 Material3 [ColorScheme]。
 *
 * 页面本身仍只认 MaterialTheme 与 `LocalAppColors`，这里做映射：
 * - 页面底色取 Miuix 的 `surface`（浅灰 / 纯黑），卡片取 `surfaceContainer`（白 / 深灰），
 *   即 HyperOS 的「浅灰底 + 白分组卡」；
 * - 次要填充取 `secondaryContainer`、进度轨道取 `surfaceContainerHigh`，
 *   避免直接用 Miuix 的 `surfaceVariant`（与卡片同色，填上去看不见）；
 * - `outline` 取 Miuix 的分隔线色：HyperOS 的卡片本来就没有描边，
 *   直接用控件轮廓色会给满屏卡片描上一圈边框。
 */
private fun miuixMaterialScheme(dark: Boolean): ColorScheme {
    val c: Colors = if (dark) miuixDarkColors() else miuixLightColors()
    return if (dark) {
        darkColorScheme(
            primary = c.primary,
            onPrimary = c.onPrimary,
            primaryContainer = c.tertiaryContainer,
            onPrimaryContainer = c.onTertiaryContainer,
            secondary = c.onSurfaceSecondary,
            onSecondary = c.onPrimary,
            secondaryContainer = c.secondaryContainer,
            onSecondaryContainer = c.onSurfaceSecondary,
            tertiary = MiuixSuccess,
            onTertiary = Color(0xFF141414),
            tertiaryContainer = Color(0xFF064E3B),
            onTertiaryContainer = Color(0xFFD1FAE5),
            background = c.surface,
            onBackground = c.onSurface,
            surface = c.surfaceContainer,
            onSurface = c.onSurfaceContainer,
            surfaceVariant = c.secondaryContainer,
            onSurfaceVariant = c.onSurfaceVariantSummary,
            surfaceContainerHighest = c.surfaceContainerHigh,
            outline = c.dividerLine,
            outlineVariant = c.dividerLine,
            error = c.error,
            onError = c.onError,
            errorContainer = c.errorContainer,
            onErrorContainer = c.onErrorContainer,
        )
    } else {
        lightColorScheme(
            primary = c.primary,
            onPrimary = c.onPrimary,
            primaryContainer = c.tertiaryContainer,
            onPrimaryContainer = c.onTertiaryContainer,
            secondary = c.onSurfaceSecondary,
            onSecondary = c.onPrimary,
            secondaryContainer = c.secondaryContainer,
            onSecondaryContainer = c.onSurfaceSecondary,
            tertiary = MiuixSuccess,
            onTertiary = Color.White,
            tertiaryContainer = Color(0xFFF0FDF4),
            onTertiaryContainer = Color(0xFF166534),
            background = c.surface,
            onBackground = c.onSurface,
            surface = c.surfaceContainer,
            onSurface = c.onSurfaceContainer,
            surfaceVariant = c.secondaryContainer,
            onSurfaceVariant = c.onSurfaceVariantSummary,
            surfaceContainerHighest = c.surfaceContainerHigh,
            outline = c.dividerLine,
            outlineVariant = c.dividerLine,
            error = c.error,
            onError = c.onError,
            errorContainer = c.errorContainer,
            onErrorContainer = c.onErrorContainer,
        )
    }
}

/** Miuix 风格：分组卡片 16dp、内部小块 12dp，比黑金那套更圆更软。 */
private val MiuixShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(22.dp),
)

/** 供 [AiGatewayTheme] 取用的 Miuix 令牌组合。 */
internal data class MiuixTokens(
    val material: ColorScheme,
    val miuix: Colors,
    val shapes: Shapes,
)

/** 按明暗构造 Miuix 令牌。 */
internal fun miuixTokens(dark: Boolean): MiuixTokens = MiuixTokens(
    material = miuixMaterialScheme(dark),
    miuix = if (dark) miuixDarkColors() else miuixLightColors(),
    shapes = MiuixShapes,
)
