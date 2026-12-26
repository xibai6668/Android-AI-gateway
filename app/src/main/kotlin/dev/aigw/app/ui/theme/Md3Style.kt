package dev.aigw.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import com.materialkolor.dynamiccolor.DynamicColor
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.DynamicScheme
import com.materialkolor.scheme.SchemeTonalSpot

/**
 * MD3 风格的成功绿：项目里 `tertiary` 专门表示「成功 / 运行中 / 正向」。
 *
 * Material 3 的 tertiary 是第三条强调色（不是成功态），直接沿用会让成功态与普通强调色混在一起，
 * 所以与 Default / Miuix 一样固定为语义绿，只把容器色按明暗区分。
 */
private val Md3Success = Color(0xFF10B981)

/**
 * MD3 形状令牌，取 Material Design 3 官方圆角刻度（m3.material.io/styles/shape/corner-radius-scale）：
 * extraSmall 4dp、small 8dp、medium 12dp、large 16dp、extraLarge 28dp。
 */
private val Md3Shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private fun DynamicScheme.colorOf(pick: (MaterialDynamicColors) -> DynamicColor): Color =
    Color(getArgb(pick(MaterialDynamicColors())))

/**
 * 按 Material 3 官方色彩体系构造配色方案。
 *
 * 源色（seed）先转为 HCT，再生成 Tonal Spot 变体的五条色调调色板，最后按明暗与对比度档位
 * 分配出 26 个颜色角色（Material Theme Builder 的同一条链路，实现在 material-color-utilities）。
 *
 * @param seed 源色：用户可自定义，默认是 M3 基线紫。
 * @param contrast 对比度档位（0 / 0.5 / 1），对应 [Md3Contrast.level]。
 */
internal fun md3ColorScheme(dark: Boolean, seed: Color, contrast: Double): ColorScheme {
    val scheme = SchemeTonalSpot(Hct.fromInt(seed.toArgb()), dark, contrast)
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = scheme.colorOf { it.primary() },
        onPrimary = scheme.colorOf { it.onPrimary() },
        primaryContainer = scheme.colorOf { it.primaryContainer() },
        onPrimaryContainer = scheme.colorOf { it.onPrimaryContainer() },
        inversePrimary = scheme.colorOf { it.inversePrimary() },
        secondary = scheme.colorOf { it.secondary() },
        onSecondary = scheme.colorOf { it.onSecondary() },
        secondaryContainer = scheme.colorOf { it.secondaryContainer() },
        onSecondaryContainer = scheme.colorOf { it.onSecondaryContainer() },
        tertiary = Md3Success,
        onTertiary = if (dark) Color(0xFF141414) else Color.White,
        tertiaryContainer = if (dark) Color(0xFF064E3B) else Color(0xFFF0FDF4),
        onTertiaryContainer = if (dark) Color(0xFFD1FAE5) else Color(0xFF166534),
        error = scheme.colorOf { it.error() },
        onError = scheme.colorOf { it.onError() },
        errorContainer = scheme.colorOf { it.errorContainer() },
        onErrorContainer = scheme.colorOf { it.onErrorContainer() },
        background = scheme.colorOf { it.background() },
        onBackground = scheme.colorOf { it.onBackground() },
        surface = scheme.colorOf { it.surface() },
        onSurface = scheme.colorOf { it.onSurface() },
        surfaceVariant = scheme.colorOf { it.surfaceVariant() },
        onSurfaceVariant = scheme.colorOf { it.onSurfaceVariant() },
        surfaceTint = scheme.colorOf { it.surfaceTint() },
        inverseSurface = scheme.colorOf { it.inverseSurface() },
        inverseOnSurface = scheme.colorOf { it.inverseOnSurface() },
        outline = scheme.colorOf { it.outline() },
        outlineVariant = scheme.colorOf { it.outlineVariant() },
        scrim = scheme.colorOf { it.scrim() },
        surfaceBright = scheme.colorOf { it.surfaceBright() },
        surfaceDim = scheme.colorOf { it.surfaceDim() },
        surfaceContainerLowest = scheme.colorOf { it.surfaceContainerLowest() },
        surfaceContainerLow = scheme.colorOf { it.surfaceContainerLow() },
        surfaceContainer = scheme.colorOf { it.surfaceContainer() },
        surfaceContainerHigh = scheme.colorOf { it.surfaceContainerHigh() },
        surfaceContainerHighest = scheme.colorOf { it.surfaceContainerHighest() },
    )
}

/** 供 [AiGatewayTheme] 取用的 MD3 令牌组合。 */
internal data class Md3Tokens(
    val material: ColorScheme,
    val shapes: Shapes,
)

/**
 * MD3 列表项图标座的 pastel 容器色（Material 3 列表范式：浅色 tone/深色 tone 的圆形底）。
 *
 * 色相取 [seed] 的 HCT 色相旋转 [hueOffset] 度，色度用官方 TonalSpot 派生值的低色度；
 * 明暗取自 [dark]：图标本身用同色相的高 tone 保证与底色的对比。
 * 不引入新依赖：色相旋转来自 material-color-utilities 的 [Hct]。
 */
internal fun md3TonalIconColors(seed: Color, hueOffset: Double, dark: Boolean): Pair<Color, Color> {
    val base = Hct.fromInt(seed.toArgb())
    val tone = base.withHue((base.hue + hueOffset) % 360.0)
    // 容器底：浅色取高 tone（pastel）、深色取低 tone；图标用相反方向的高/low tone
    val containerTone = if (dark) 30.0 else 90.0
    val iconTone = if (dark) 80.0 else 30.0
    // 低色度（~24）保 pastel 观感，避免与主色 primary 撞成同一强调色
    val palette = com.materialkolor.palettes.TonalPalette.fromHueAndChroma(tone.hue, 24.0)
    // TonalPalette.tone 返回不透明 ARGB 整数（已带 alpha）
    return Color(palette.tone(containerTone.toInt())) to Color(palette.tone(iconTone.toInt()))
}

/** 按明暗与自定义项构造 MD3 令牌。 */
internal fun md3Tokens(dark: Boolean, seed: Color, contrast: Double): Md3Tokens = Md3Tokens(
    material = md3ColorScheme(dark, seed, contrast),
    shapes = Md3Shapes,
)
