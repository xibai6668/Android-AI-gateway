package dev.aigw.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MD3 / Miuix 主题令牌的生成规则。
 *
 * 不依赖 Android 环境：material-color-utilities 是纯 Kotlin，直接断言语义即可。
 */
class Md3StyleTest {

    private fun roles(scheme: androidx.compose.material3.ColorScheme): List<Color> = listOf(
        scheme.primary, scheme.onPrimary, scheme.primaryContainer, scheme.secondary,
        scheme.secondaryContainer, scheme.background, scheme.surface, scheme.onSurface,
        scheme.surfaceVariant, scheme.onSurfaceVariant, scheme.outline, scheme.outlineVariant,
        scheme.error, scheme.surfaceContainerHighest,
    )

    @Test
    fun `同一源色下明暗两套方案的背景与前景相反`() {
        val light = md3ColorScheme(dark = false, seed = md3DefaultSeed, contrast = 0.0)
        val dark = md3ColorScheme(dark = true, seed = md3DefaultSeed, contrast = 0.0)
        assertNotEquals(roles(light), roles(dark))
        // tertiary 固定为语义成功绿，不跟源色走
        assertEquals(Color(0xFF10B981), light.tertiary)
        assertEquals(Color(0xFF10B981), dark.tertiary)
    }

    @Test
    fun `源色决定整套色板`() {
        val purple = md3ColorScheme(dark = false, seed = md3DefaultSeed, contrast = 0.0)
        val blue = md3ColorScheme(dark = false, seed = Color(0xFF0B57D0), contrast = 0.0)
        assertNotEquals(roles(purple), roles(blue))
        assertNotEquals(purple.primary, blue.primary)
    }

    @Test
    fun `对比度档位改变颜色角色取值`() {
        val standard = md3ColorScheme(dark = false, seed = md3DefaultSeed, contrast = Md3Contrast.Standard.level)
        val high = md3ColorScheme(dark = false, seed = md3DefaultSeed, contrast = Md3Contrast.High.level)
        assertNotEquals(roles(standard), roles(high))
    }

    @Test
    fun `枚举解析对非法值回落官方默认`() {
        assertEquals(Md3Contrast.Standard, Md3Contrast.of(null))
        assertEquals(Md3Contrast.High, Md3Contrast.of("High"))
        assertEquals(Md3Contrast.Standard, Md3Contrast.of("不存在"))
        assertEquals(MiuixPaletteStyle.TonalSpot, MiuixPaletteStyle.of("不存在"))
        assertEquals(MiuixPaletteStyle.Vibrant, MiuixPaletteStyle.of("Vibrant"))
        assertEquals(MiuixColorSpec.Spec2021, MiuixColorSpec.of(null))
        assertEquals(MiuixColorSpec.Spec2025, MiuixColorSpec.of("Spec2025"))
    }

    @Test
    fun `MD3 形状按官方圆角刻度`() {
        val tokens = md3Tokens(dark = false, seed = md3DefaultSeed, contrast = 0.0)
        // extraSmall 4dp / small 8dp / medium 12dp / large 16dp / extraLarge 28dp
        assertTrue(tokens.shapes.extraSmall != tokens.shapes.small)
        assertTrue(tokens.shapes.large != tokens.shapes.extraLarge)
    }

    @Test
    fun `MD3 列表图标座：不同色相偏移得到不同 pastel 色`() {
        val a = md3TonalIconColors(md3DefaultSeed, 0.0, dark = false)
        val b = md3TonalIconColors(md3DefaultSeed, 90.0, dark = false)
        assertNotEquals(a.first, b.first)
        // 浅色下容器底应比图标浅（tone 90 vs 30）：反差保证图标可读
        assertTrue(a.first.luminance() > a.second.luminance())
    }

    @Test
    fun `MD3 列表图标座：深色下容器比浅色暗、图标比容器亮`() {
        val light = md3TonalIconColors(md3DefaultSeed, 0.0, dark = false)
        val dark = md3TonalIconColors(md3DefaultSeed, 0.0, dark = true)
        assertTrue(dark.first.luminance() < light.first.luminance())
        assertTrue(dark.second.luminance() > dark.first.luminance())
    }
}
