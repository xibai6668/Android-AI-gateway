package dev.aigw.app.service

/**
 * 悬浮窗贴边坐标的纯计算。
 *
 * 不依赖 Android 环境：屏幕宽、窗口宽、留白都是入参，方便直接单测。
 */
internal object OverlayGeometry {

    /**
     * 贴边横坐标。
     *
     * @param right 是否贴右边
     * @param screenWidthPx 屏幕宽
     * @param windowWidthPx 窗口宽
     * @param edgeInsetPx 贴边留白（收起态传 0，展开态传 [FloatingKeepAlive] 的呼吸位）
     */
    fun restingX(right: Boolean, screenWidthPx: Int, windowWidthPx: Int, edgeInsetPx: Int): Int {
        val maxX = (screenWidthPx - windowWidthPx).coerceAtLeast(0)
        return if (right) (maxX - edgeInsetPx).coerceAtLeast(0) else edgeInsetPx
    }

    /** 把横坐标夹回屏幕内。 */
    fun clampX(x: Int, screenWidthPx: Int, windowWidthPx: Int): Int =
        x.coerceIn(0, (screenWidthPx - windowWidthPx).coerceAtLeast(0))

    /** 把纵坐标夹回屏幕内。 */
    fun clampY(y: Int, screenHeightPx: Int, windowHeightPx: Int): Int =
        y.coerceIn(0, (screenHeightPx - windowHeightPx).coerceAtLeast(0))
}
