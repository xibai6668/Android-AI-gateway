package dev.aigw.app.ui

import dev.aigw.app.ui.theme.Md3Contrast
import dev.aigw.app.ui.theme.MiuixColorSpec
import dev.aigw.app.ui.theme.MiuixPaletteStyle
import dev.aigw.app.ui.theme.UiStyle
import dev.aigw.core.store.FileKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 外观偏好落盘：风格切换、两风格自定义项与恢复默认。 */
class AppearanceStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val folder: File by lazy { temp.newFolder("appearance") }

    private fun store() = AppearanceStore(FileKeyValueStore(folder))

    @Test
    fun `未写过时回落官方默认`() {
        val s = store()
        assertEquals(UiStyle.Default, s.uiStyle())
        assertEquals(AppearanceStore.DEFAULT_MD3_SEED, s.md3SeedHex())
        assertEquals(Md3Contrast.Standard, s.md3Contrast())
        assertEquals(AppearanceStore.DEFAULT_MIUIX_KEY, s.miuixKeyHex())
        assertEquals(MiuixPaletteStyle.TonalSpot, s.miuixPaletteStyle())
        assertEquals(MiuixColorSpec.Spec2021, s.miuixColorSpec())
        assertFalse(s.miuixDynamicColor())
    }

    @Test
    fun `MD3 风格与自定义项可以往返`() {
        val s = store()
        s.setUiStyle(UiStyle.Md3)
        s.setMd3SeedHex("#0B57D0")
        s.setMd3Contrast(Md3Contrast.High)

        val reopened = AppearanceStore(FileKeyValueStore(folder))
        assertEquals(UiStyle.Md3, reopened.uiStyle())
        assertEquals("#0B57D0", reopened.md3SeedHex())
        assertEquals(Md3Contrast.High, reopened.md3Contrast())
    }

    @Test
    fun `Miuix 自定义项可以往返`() {
        val s = store()
        s.setUiStyle(UiStyle.Miuix)
        s.setMiuixKeyHex("#8B5CF6")
        s.setMiuixPaletteStyle(MiuixPaletteStyle.Vibrant)
        s.setMiuixColorSpec(MiuixColorSpec.Spec2025)
        s.setMiuixDynamicColor(true)

        val reopened = AppearanceStore(FileKeyValueStore(folder))
        assertEquals(UiStyle.Miuix, reopened.uiStyle())
        assertEquals("#8B5CF6", reopened.miuixKeyHex())
        assertEquals(MiuixPaletteStyle.Vibrant, reopened.miuixPaletteStyle())
        assertEquals(MiuixColorSpec.Spec2025, reopened.miuixColorSpec())
        assertTrue(reopened.miuixDynamicColor())
    }

    @Test
    fun `非法存储值回落默认`() {
        val raw = FileKeyValueStore(folder)
        raw.write("settings/appearance.uiStyle", "不存在")
        raw.write("settings/appearance.md3Contrast", "不存在")
        raw.write("settings/appearance.miuixPaletteStyle", "不存在")
        raw.write("settings/appearance.miuixColorSpec", "不存在")
        val s = AppearanceStore(raw)
        assertEquals(UiStyle.Default, s.uiStyle())
        assertEquals(Md3Contrast.Standard, s.md3Contrast())
        assertEquals(MiuixPaletteStyle.TonalSpot, s.miuixPaletteStyle())
        assertEquals(MiuixColorSpec.Spec2021, s.miuixColorSpec())
    }

    @Test
    fun `恢复默认清掉全部新增自定义项`() {
        val s = store()
        s.setUiStyle(UiStyle.Md3)
        s.setMd3SeedHex("#0B57D0")
        s.setMd3Contrast(Md3Contrast.High)
        s.setMiuixKeyHex("#8B5CF6")
        s.setMiuixPaletteStyle(MiuixPaletteStyle.Vibrant)
        s.setMiuixColorSpec(MiuixColorSpec.Spec2025)
        s.setMiuixDynamicColor(true)

        s.reset()

        assertEquals(UiStyle.Default, s.uiStyle())
        assertEquals(AppearanceStore.DEFAULT_MD3_SEED, s.md3SeedHex())
        assertEquals(Md3Contrast.Standard, s.md3Contrast())
        assertEquals(AppearanceStore.DEFAULT_MIUIX_KEY, s.miuixKeyHex())
        assertEquals(MiuixPaletteStyle.TonalSpot, s.miuixPaletteStyle())
        assertEquals(MiuixColorSpec.Spec2021, s.miuixColorSpec())
        assertFalse(s.miuixDynamicColor())
    }
}
