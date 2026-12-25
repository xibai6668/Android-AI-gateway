package dev.aigw.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

// 黑金极简设计规范 Token（默认值；实际生效值见 Appearance.kt 的 LocalAppColors）
val GoldAccent = Color(0xFFD4A843)
val GoldText = Color(0xFFB88A20)
val HairlineBorder = Color(0xFFEAEAEA)

/** 告警琥珀：客户端中断的调用记录与日志 WARN 级别共用（非错误态，区别于 error 红）。 */
val WarningAmber = Color(0xFFC97F0A)

/** 近黑深色（与浅色 scheme 的 onSurface 同值）：趋势图「输出」序列的线条/图例与色相环滑块描边等需压深的深色前景。 */
val DeepInk = Color(0xFF0D0D0D)

/** 用 [app] 的两端金构造浅色 scheme；其余语义色固定。 */
private fun lightScheme(app: AppColors): ColorScheme = lightColorScheme(
    primary = app.goldStart,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFBF6EA),
    onPrimaryContainer = Color(0xFF6B4E0E),
    secondary = app.goldText,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF5F5F7),
    onSecondaryContainer = Color(0xFF0D0D0D),
    tertiary = Color(0xFF10B981),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF0FDF4),
    onTertiaryContainer = Color(0xFF166534),
    background = Color(0xFFFCFCFD),
    onBackground = Color(0xFF0D0D0D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0D0D0D),
    surfaceVariant = Color(0xFFF8F8FA),
    onSurfaceVariant = Color(0xFF777777),
    surfaceContainerHighest = Color(0xFFF0F0F2),
    outline = HairlineBorder,
    outlineVariant = Color(0xFFEDEDED),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF93000A),
)

/** 用 [app] 的两端金构造深色 scheme；其余语义色固定。 */
private fun darkScheme(app: AppColors): ColorScheme = darkColorScheme(
    primary = app.goldStart,
    onPrimary = Color(0xFF141414),
    primaryContainer = Color(0xFF2A2210),
    onPrimaryContainer = Color(0xFFE5C158),
    secondary = app.goldText,
    onSecondary = Color(0xFF141414),
    secondaryContainer = Color(0xFF1E1E1E),
    onSecondaryContainer = Color(0xFFF5F5F5),
    tertiary = Color(0xFF10B981),
    onTertiary = Color(0xFF141414),
    tertiaryContainer = Color(0xFF064E3B),
    onTertiaryContainer = Color(0xFFD1FAE5),
    background = Color(0xFF0A0A0A),
    onBackground = Color(0xFFF5F5F5),
    surface = Color(0xFF141414),
    onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF1E1E1E),
    onSurfaceVariant = Color(0xFF999999),
    surfaceContainerHighest = Color(0xFF262626),
    outline = Color(0xFF2A2A2A),
    outlineVariant = Color(0xFF2A2A2A),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

/**
 * 应用主题。
 *
 * @param themeMode 明暗模式（跟随系统 / 深色 / 浅色）。
 * @param appColors 金色渐变两端；通过 [LocalAppColors] 下发给 UI。
 * @param backgroundOverride 只替换页面底色，卡片/表面色不受影响。
 * @param dynamicColor 动态取色（Android 12+）；Default 与 MD3 风格下生效。
 * @param uiStyle 界面风格：默认黑金、Miuix（HyperOS）或 MD3（Material 3）。
 * @param md3Seed MD3 源色（官方色彩体系的 seed，默认 M3 基线紫）。
 * @param md3Contrast MD3 对比度档位（官方 contrast level）。
 * @param miuixKeyColor Miuix 主题色（默认 HyperOS 蓝）。
 * @param miuixPaletteStyle Miuix 色板风格（官方 Material 色板变体）。
 * @param miuixColorSpec Miuix 色彩规格（2021 / 2025）。
 * @param miuixDynamicColor Miuix 跟随系统壁纸取色（Android 12+）。
 */
@Composable
fun AiGatewayTheme(
    dynamicColor: Boolean = false,
    themeMode: ThemeMode = ThemeMode.System,
    appColors: AppColors = defaultAppColors,
    backgroundOverride: Color? = null,
    uiStyle: UiStyle = UiStyle.Default,
    md3Seed: Color = md3DefaultSeed,
    md3Contrast: Md3Contrast = Md3Contrast.Standard,
    miuixKeyColor: Color = miuixDefaultKeyColor,
    miuixPaletteStyle: MiuixPaletteStyle = MiuixPaletteStyle.TonalSpot,
    miuixColorSpec: MiuixColorSpec = MiuixColorSpec.Spec2021,
    miuixDynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val dark = when (themeMode) {
        ThemeMode.System -> isSystemInDarkTheme()
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
    }
    when (uiStyle) {
        UiStyle.Miuix -> {
            MiuixThemeContent(
                dark = dark,
                keyColor = miuixKeyColor,
                paletteStyle = miuixPaletteStyle,
                colorSpec = miuixColorSpec,
                dynamicColor = miuixDynamicColor,
                content = content,
            )
            return
        }
        UiStyle.Md3 -> {
            Md3ThemeContent(
                dark = dark,
                seed = md3Seed,
                contrast = md3Contrast,
                dynamicColor = dynamicColor,
                content = content,
            )
            return
        }
        UiStyle.Default -> Unit
    }
    // 必须 remember：dynamicXxxColorScheme() 每次调用都会重新读取系统资源，
    // 而主题在每次重组时都会被求值——不缓存就是持续的重复分配。
    val scheme = remember(dynamicColor, dark, appColors, backgroundOverride, context) {
        val base = when {
            dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dark -> darkScheme(appColors)
            else -> lightScheme(appColors)
        }
        if (backgroundOverride != null) base.copy(background = backgroundOverride) else base
    }
    CompositionLocalProvider(
        LocalAppColors provides appColors,
        LocalUiStyle provides UiStyle.Default,
    ) {
        MaterialTheme(colorScheme = scheme, shapes = AppShapes, content = content)
    }
}

/** Miuix 风格：同时提供 Miuix 令牌与对应的 Material3 映射，页面代码不用区分风格。 */
@Composable
private fun MiuixThemeContent(
    dark: Boolean,
    keyColor: Color,
    paletteStyle: MiuixPaletteStyle,
    colorSpec: MiuixColorSpec,
    dynamicColor: Boolean,
    content: @Composable () -> Unit,
) {
    // 四项自定义都保持官方默认（HyperOS 蓝 / TonalSpot / Spec2021 / 不跟随壁纸）时，
    // 直接用组件库自带配色，保证「默认风格」与升级前完全一致。
    val isStock = !dynamicColor &&
        keyColor == miuixDefaultKeyColor &&
        paletteStyle == MiuixPaletteStyle.TonalSpot &&
        colorSpec == MiuixColorSpec.Spec2021
    if (isStock) {
        val tokens = remember(dark) { miuixTokens(dark) }
        val accent = tokens.material.primary
        CompositionLocalProvider(
            LocalAppColors provides AppColors(accent, accent),
            LocalUiStyle provides UiStyle.Miuix,
        ) {
            top.yukonga.miuix.kmp.theme.MiuixTheme(colors = tokens.miuix) {
                MaterialTheme(colorScheme = tokens.material, shapes = tokens.shapes, content = content)
            }
        }
        return
    }
    // 自定义配色走官方 ThemeController 的 Monet 模式：传入 keyColor 时按源色 + 色板风格 + 色彩规格
    // 生成整套色板；keyColor 为 null（跟随系统壁纸）时由组件库取系统壁纸色。
    val controller = remember(dark, keyColor, paletteStyle, colorSpec, dynamicColor) {
        top.yukonga.miuix.kmp.theme.ThemeController(
            colorSchemeMode = top.yukonga.miuix.kmp.theme.ColorSchemeMode.MonetSystem,
            keyColor = if (dynamicColor) null else keyColor,
            colorSpec = colorSpec.toLib(),
            paletteStyle = paletteStyle.toLib(),
            isDark = dark,
        )
    }
    val colors = controller.currentColors()
    // Colors 没有重写 equals（每次 currentColors() 都返回新实例），不能拿它当 remember 的键，
    // 否则每次重组都会重建一整套 Material3 配色；按控制器的入参缓存即可。
    val tokens = remember(dark, keyColor, paletteStyle, colorSpec, dynamicColor) {
        miuixTokensFrom(dark, colors)
    }
    val accent = tokens.material.primary
    CompositionLocalProvider(
        LocalAppColors provides AppColors(accent, accent),
        LocalUiStyle provides UiStyle.Miuix,
    ) {
        top.yukonga.miuix.kmp.theme.MiuixTheme(controller = controller) {
            MaterialTheme(colorScheme = tokens.material, shapes = tokens.shapes, content = content)
        }
    }
}

/** MD3 风格：按 Material 3 官方色彩 / 形状令牌提供主题；动态取色优先于自定义源色。 */
@Composable
private fun Md3ThemeContent(
    dark: Boolean,
    seed: Color,
    contrast: Md3Contrast,
    dynamicColor: Boolean,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scheme = remember(dark, seed, contrast, dynamicColor, context) {
        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else {
            md3ColorScheme(dark, seed, contrast.level)
        }
    }
    // 动态取色没有形状令牌，形状始终用官方圆角刻度
    val shapes = remember { md3Tokens(dark, seed, contrast.level).shapes }
    val accent = scheme.primary
    CompositionLocalProvider(
        LocalAppColors provides AppColors(accent, accent),
        LocalUiStyle provides UiStyle.Md3,
    ) {
        MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
    }
}
