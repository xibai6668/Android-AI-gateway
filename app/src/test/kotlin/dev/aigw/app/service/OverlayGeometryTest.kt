package dev.aigw.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 悬浮窗贴边坐标的纯计算回归。
 *
 * 贴边位置是窗口停在屏幕哪里的唯一依据：算错一格就会停到屏幕中间或跑出屏幕，
 * 所以把「贴左侧 / 贴右侧」「收起 / 展开留白」「夹回屏幕内」都锁住。
 */
class OverlayGeometryTest {

    @Test
    fun `收起态贴左边贴住屏幕左缘`() {
        assertEquals(0, OverlayGeometry.restingX(right = false, screenWidthPx = 1080, windowWidthPx = 54, edgeInsetPx = 0))
    }

    @Test
    fun `收起态贴右边贴住屏幕右缘`() {
        assertEquals(1026, OverlayGeometry.restingX(right = true, screenWidthPx = 1080, windowWidthPx = 54, edgeInsetPx = 0))
    }

    @Test
    fun `展开态两侧都留出呼吸位`() {
        val inset = 12
        assertEquals(inset, OverlayGeometry.restingX(right = false, screenWidthPx = 1080, windowWidthPx = 300, edgeInsetPx = inset))
        assertEquals(1080 - 300 - inset, OverlayGeometry.restingX(right = true, screenWidthPx = 1080, windowWidthPx = 300, edgeInsetPx = inset))
    }

    @Test
    fun `窗口比屏幕还宽时不出现负坐标`() {
        assertEquals(0, OverlayGeometry.restingX(right = true, screenWidthPx = 100, windowWidthPx = 200, edgeInsetPx = 12))
    }

    @Test
    fun `横坐标超出屏幕时夹回屏幕内`() {
        assertEquals(0, OverlayGeometry.clampX(-40, screenWidthPx = 1080, windowWidthPx = 100))
        assertEquals(980, OverlayGeometry.clampX(2000, screenWidthPx = 1080, windowWidthPx = 100))
        assertEquals(500, OverlayGeometry.clampX(500, screenWidthPx = 1080, windowWidthPx = 100))
    }

    @Test
    fun `纵坐标超出屏幕时夹回屏幕内`() {
        assertEquals(0, OverlayGeometry.clampY(-10, screenHeightPx = 2400, windowHeightPx = 80))
        assertEquals(2320, OverlayGeometry.clampY(9999, screenHeightPx = 2400, windowHeightPx = 80))
        assertEquals(1200, OverlayGeometry.clampY(1200, screenHeightPx = 2400, windowHeightPx = 80))
    }
}
