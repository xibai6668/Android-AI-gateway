package dev.aigw.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import dev.aigw.app.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 「悬浮窗保活」：在屏幕上留一个极小的悬浮标签。
 *
 * 原理：带可见悬浮窗（TYPE_APPLICATION_OVERLAY）的应用会被系统视为前台可见进程，
 * 后台回收优先级低于纯后台服务；它只影响系统回收，不改变任何上游行为。
 *
 * 只有两种形态，都保持「可见」这一前提：
 * - 收起：贴住屏幕左/右边缘的半圆（[COLLAPSED_WIDTH_DP] × [COLLAPSED_HEIGHT_DP]，只圆内侧）；
 * - 展开：原来的「网关 8790」绿色胶囊标签。
 *
 * 收纳分两步走，先贴边再变形：胶囊先平移到最近的边缘，贴住之后再收成半圆；
 * 这样「往边缘滑」和「变成半圆」是两个连续动作，而不是先变形再平移。
 *
 * 展开后 [AUTO_COLLAPSE_DELAY_MS] 内没有操作会自动收回同侧，不长期占屏；
 * 点按跳转应用同样计时，切到应用里之后悬浮窗照样会收拢贴边。
 *
 * 全部方法必须在主线程调用；窗口用 try/catch 包住——权限被收回或系统拒绝时只返回 false，
 * 不影响网关本身运行。
 */
object FloatingKeepAlive {

    /** 旧版本存的是左上角横坐标，现在只用于升级时推断「该收在哪一侧」。 */
    private const val PREF_X_LEGACY = "overlay_x"
    private const val PREF_Y = "overlay_y"
    private const val PREF_SIDE = "overlay_side"
    private const val PREF_COLLAPSED = "overlay_collapsed"

    private const val SIDE_LEFT = "left"
    private const val SIDE_RIGHT = "right"

    /** 半圆的宽即半径，高为两倍宽，内侧两个圆角正好拼成一个半圆。 */
    private const val COLLAPSED_WIDTH_DP = 18
    private const val COLLAPSED_HEIGHT_DP = 36
    private const val EXPANDED_CORNER_DP = 14

    /** 展开时与边缘保持的距离，避免文字贴着屏幕边。 */
    private const val EDGE_INSET_DP = 4
    private const val DRAG_SLOP_DP = 4

    /** 点开后多久没有操作就收回半圆。 */
    private const val AUTO_COLLAPSE_DELAY_MS = 3000L
    private const val SLIDE_DURATION_MS = 160L
    private const val OVERLAY_COLOR = 0xB32E7D32.toInt()

    private val mainHandler = Handler(Looper.getMainLooper())

    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null
    private var label: String = ""
    private var collapsed: Boolean = true
    private var side: String = SIDE_LEFT
    private var autoCollapse: Runnable? = null
    private var slideAnimator: ValueAnimator? = null
    /** 屏幕旋转/尺寸变化监听：转屏后要把窗口重新贴回边缘。 */
    private var configCallbacks: ComponentCallbacks? = null

    /** 是否已获得「显示在其他应用上层」权限。 */
    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isShowing(): Boolean = view != null

    fun permissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            .setData(android.net.Uri.parse("package:${context.packageName}"))

    /**
     * 显示悬浮窗；未授权或添加失败时返回 false（调用方据此提示用户）。
     * [label] 是展开态展示的文字（如「网关 8790」）；已显示时只更新文字，不重建窗口。
     */
    fun show(context: Context, label: String): Boolean {
        this.label = label
        val existing = view
        if (existing != null) {
            refreshLabel(existing)
            return true
        }
        if (!canDraw(context)) return false
        val app = context.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        side = when {
            prefs.contains(PREF_SIDE) ->
                if (prefs.getString(PREF_SIDE, null) == SIDE_RIGHT) SIDE_RIGHT else SIDE_LEFT
            // 从旧版本升级：按原来存的横坐标落在屏幕哪半边，决定收起方向
            prefs.getInt(PREF_X_LEGACY, 0) > app.resources.displayMetrics.widthPixels / 2 -> SIDE_RIGHT
            else -> SIDE_LEFT
        }
        collapsed = prefs.getBoolean(PREF_COLLAPSED, true)
        return try {
            val windowParams = buildParams(app, prefs)
            val text = TextView(app).apply {
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 11f
                gravity = Gravity.CENTER
            }
            wm.addView(text, windowParams)
            attachTouch(text, wm, windowParams, app)
            view = text
            params = windowParams
            windowManager = wm
            appContext = app
            // 首帧直接落到目标形态与贴边位置，避免启动时先闪在屏幕中间
            applyForm(text, windowParams, app)
            windowParams.x = if (collapsed) {
                collapsedRestingX(app, windowParams.width)
            } else {
                expandedRestingX(app, windowParams.width)
            }
            updateLayout(wm, text, windowParams)
            persist(app)
            registerConfigListener(app)
            if (!collapsed) scheduleAutoCollapse(text, wm, windowParams, app)
            true
        } catch (_: Exception) {
            resetState()
            false
        }
    }

    fun hide(context: Context) {
        val current = view ?: return
        val wm = windowManager
            ?: context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(current) }
        resetState()
    }

    private fun buildParams(app: Context, prefs: SharedPreferences): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            // 不可获焦：不影响任何输入
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            // 存的位置可能是上个分辨率/旋转方向下的：applyForm 之前会夹回当前屏幕内
            y = prefs.getInt(PREF_Y, dp(app, 160))
        }
    }

    /**
     * 只按 [collapsed] / [side] 刷新文字、背景、内边距与尺寸，不动纵向位置。
     */
    private fun applyForm(target: TextView, layout: WindowManager.LayoutParams, app: Context) {
        if (collapsed) {
            target.text = ""
            target.setPadding(0, 0, 0, 0)
            layout.width = dp(app, COLLAPSED_WIDTH_DP)
            layout.height = dp(app, COLLAPSED_HEIGHT_DP)
        } else {
            target.text = label
            target.setPadding(dp(app, 10), dp(app, 6), dp(app, 10), dp(app, 6))
            // 尺寸自己量：WRAP_CONTENT 要等下一帧布局才生效，而这里立刻要算贴边横坐标
            target.measure(unspecifiedMeasureSpec(), unspecifiedMeasureSpec())
            layout.width = target.measuredWidth
            layout.height = target.measuredHeight
        }
        // 背景跟着形态与贴边侧一起变：半圆的圆角方向取决于收在哪一边
        target.background = if (collapsed) collapsedBackground(app) else expandedBackground(app)
    }

    /** 把窗口夹在屏幕内并写入布局；纵向只保证可见，不强制居中。 */
    private fun settleLayout(
        wm: WindowManager,
        target: TextView,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        val metrics = app.resources.displayMetrics
        layout.x = OverlayGeometry.clampX(layout.x, metrics.widthPixels, layout.width)
        layout.y = OverlayGeometry.clampY(layout.y, metrics.heightPixels, layout.height)
        updateLayout(wm, target, layout)
    }

    /** 收起态的贴边横坐标：半圆外侧贴住屏幕边缘。 */
    private fun collapsedRestingX(app: Context, width: Int): Int =
        OverlayGeometry.restingX(
            right = side == SIDE_RIGHT,
            screenWidthPx = app.resources.displayMetrics.widthPixels,
            windowWidthPx = width,
            edgeInsetPx = 0,
        )

    /** 展开态的贴边横坐标：留出 [EDGE_INSET_DP] 的呼吸位，不贴死屏幕边。 */
    private fun expandedRestingX(app: Context, width: Int): Int =
        OverlayGeometry.restingX(
            right = side == SIDE_RIGHT,
            screenWidthPx = app.resources.displayMetrics.widthPixels,
            windowWidthPx = width,
            edgeInsetPx = dp(app, EDGE_INSET_DP),
        )

    /** 已显示时更新文字：展开态要重新量宽重排，收起态把新文字留着下次展开用。 */
    private fun refreshLabel(target: TextView) {
        if (collapsed) return
        if (target.text.toString() == label) return
        val wm = windowManager ?: return
        val current = params ?: return
        val app = target.context.applicationContext
        applyForm(target, current, app)
        current.x = expandedRestingX(app, current.width)
        settleLayout(wm, target, current, app)
        persist(app)
    }

    /**
     * 展开：先保持半圆形态平移到边缘，贴边后再变成胶囊并展开标签。
     *
     * 拖动过程中（[animate] = false）不做动画，直接就地切换形态，避免动画和拖动抢位置。
     */
    private fun expand(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
        animate: Boolean = true,
    ) {
        if (!collapsed) return
        cancelSlide()
        collapsed = false
        if (!animate) {
            applyForm(target, layout, app)
            settleLayout(wm, target, layout, app)
            persist(app)
            return
        }
        val fromHeight = layout.height
        val centerY = layout.y + fromHeight / 2
        // 第一步：半圆先平移到屏幕边缘，形态仍是半圆
        val approachX = if (side == SIDE_RIGHT) {
            (app.resources.displayMetrics.widthPixels - layout.width).coerceAtLeast(0)
        } else {
            0
        }
        slideTo(target, wm, layout, approachX) {
            // 第二步：贴边之后再变成胶囊，并修正尺寸变化带来的位置差
            applyForm(target, layout, app)
            layout.x = expandedRestingX(app, layout.width)
            layout.y = centerY - layout.height / 2
            settleLayout(wm, target, layout, app)
            persist(app)
        }
    }

    /**
     * 收起：先保持胶囊形态平移到该贴的一侧，贴边后再收成半圆。
     *
     * 位移与变形成两段，避免先原地缩成半圆再滑过去。
     */
    private fun collapse(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
        animate: Boolean = true,
    ) {
        if (collapsed) return
        cancelSlide()
        cancelAutoCollapse()
        collapsed = true
        if (!animate) {
            applyForm(target, layout, app)
            layout.x = collapsedRestingX(app, layout.width)
            settleLayout(wm, target, layout, app)
            persist(app)
            return
        }
        val centerY = layout.y + layout.height / 2
        // 第一步：胶囊先滑到该贴的那一侧，形态保持胶囊
        val approachX = if (side == SIDE_RIGHT) {
            (app.resources.displayMetrics.widthPixels - layout.width).coerceAtLeast(0)
        } else {
            0
        }
        slideTo(target, wm, layout, approachX) {
            // 第二步：贴边之后再收成半圆
            applyForm(target, layout, app)
            layout.x = collapsedRestingX(app, layout.width)
            layout.y = centerY - layout.height / 2
            settleLayout(wm, target, layout, app)
            persist(app)
        }
    }

    /** 拖动松手：按窗口中心落在屏幕哪半边决定吸附方向，随后贴边收起。 */
    private fun collapseToNearestSide(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        val metrics = app.resources.displayMetrics
        val centerX = layout.x + layout.width / 2
        side = if (centerX > metrics.widthPixels / 2) SIDE_RIGHT else SIDE_LEFT
        collapse(target, wm, layout, app)
    }

    private fun scheduleAutoCollapse(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        cancelAutoCollapse()
        val runnable = Runnable { collapse(target, wm, layout, app) }
        autoCollapse = runnable
        mainHandler.postDelayed(runnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun cancelAutoCollapse() {
        autoCollapse?.let { mainHandler.removeCallbacks(it) }
        autoCollapse = null
    }

    /** 横向平移动画；[onEnd] 在第一段动作结束后执行，用来接第二段（贴边后变形）。 */
    private fun slideTo(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        toX: Int,
        onEnd: () -> Unit,
    ) {
        cancelSlide()
        val fromX = layout.x
        if (fromX == toX) {
            onEnd()
            return
        }
        val animator = ValueAnimator.ofInt(fromX, toX).apply {
            duration = SLIDE_DURATION_MS
            addUpdateListener { running ->
                layout.x = running.animatedValue as Int
                updateLayout(wm, target, layout)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var finished = false

                override fun onAnimationCancel(animation: Animator) {
                    // cancel() 之后系统还会再回调一次 onAnimationEnd：先标记，避免取消时误跑收尾
                    finished = true
                    slideAnimator = null
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (finished) return
                    finished = true
                    slideAnimator = null
                    onEnd()
                }
            })
        }
        slideAnimator = animator
        animator.start()
    }

    private fun cancelSlide() {
        val running = slideAnimator ?: return
        slideAnimator = null
        running.cancel()
    }

    private fun updateLayout(wm: WindowManager, target: TextView, layout: WindowManager.LayoutParams) {
        runCatching { wm.updateViewLayout(target, layout) }
    }

    private fun persist(app: Context) {
        val current = params ?: return
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PREF_Y, current.y)
            .putString(PREF_SIDE, side)
            .putBoolean(PREF_COLLAPSED, collapsed)
            .apply()
    }

    /**
     * 收尾统一在这里做：先撤掉排队的自动收纳与在跑的滑行动画，再清空引用。
     * 否则它们会继续回调到已移除的窗口上（改 layout、persist）。
     */
    private fun resetState() {
        cancelAutoCollapse()
        cancelSlide()
        configCallbacks?.let { runCatching { appContext?.unregisterComponentCallbacks(it) } }
        configCallbacks = null
        appContext = null
        view = null
        params = null
        windowManager = null
    }

    /** 注册屏幕尺寸/配置变化监听（含旋转），注册失败时保持静默，不影响悬浮窗本身。 */
    private fun registerConfigListener(app: Context) {
        if (configCallbacks != null) return
        val callbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                realignOnRotation()
            }
            @Suppress("DEPRECATION")
            override fun onLowMemory() {}
        }
        runCatching { app.registerComponentCallbacks(callbacks) }
            .onSuccess { configCallbacks = callbacks }
    }

    /**
     * 旋转/尺寸变化后重新贴边：贴边横坐标是按旧屏幕宽度算的，转屏后窗口会停在屏幕中间。
     * 这里取消进行中的动画，按当前形态（收起半圆 / 展开胶囊）重算贴边横坐标，并把纵向夹回屏内。
     */
    private fun realignOnRotation() {
        val target = view ?: return
        val wm = windowManager ?: return
        val layout = params ?: return
        val app = appContext ?: target.context.applicationContext ?: return
        cancelSlide()
        applyForm(target, layout, app)
        layout.x = if (collapsed) {
            collapsedRestingX(app, layout.width)
        } else {
            expandedRestingX(app, layout.width)
        }
        settleLayout(wm, target, layout, app)
        persist(app)
    }

    private fun collapsedBackground(app: Context): GradientDrawable {
        val radius = dp(app, COLLAPSED_WIDTH_DP).toFloat()
        // cornerRadii 顺序：左上、右上、右下、左下。只圆内侧那一对角，贴边的一侧保持直角
        val radii = if (side == SIDE_RIGHT) {
            floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
        } else {
            floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        }
        return GradientDrawable().apply {
            cornerRadii = radii
            setColor(OVERLAY_COLOR)
        }
    }

    private fun expandedBackground(app: Context): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(app, EXPANDED_CORNER_DP).toFloat()
        setColor(OVERLAY_COLOR)
    }

    /** 触摸：展开态点按进应用；半圆上按下即展开；拖动松手贴边收纳。 */
    private fun attachTouch(
        target: TextView,
        wm: WindowManager,
        layout: WindowManager.LayoutParams,
        app: Context,
    ) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        var wasCollapsed = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 再次按下先撤掉上一轮计时：松开后重新计时，避免展开态被旧定时器提前收回
                    cancelAutoCollapse()
                    dragging = false
                    wasCollapsed = collapsed
                    // 半圆上按下就就地恢复成胶囊（不做位移）：拖动要以此刻位置为基准
                    expand(target, wm, layout, app, animate = false)
                    startX = layout.x
                    startY = layout.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && (abs(dx) > dp(app, DRAG_SLOP_DP) || abs(dy) > dp(app, DRAG_SLOP_DP))) {
                        dragging = true
                    }
                    if (dragging) {
                        if (slideAnimator != null) {
                            // 收纳/展开的滑动还在跑：先停在当前位置重取基准，否则两者互相覆盖
                            cancelSlide()
                            startX = layout.x
                            startY = layout.y
                            touchX = event.rawX
                            touchY = event.rawY
                        }
                        layout.x = startX + (event.rawX - touchX).roundToInt()
                        layout.y = startY + (event.rawY - touchY).roundToInt()
                        val metrics = app.resources.displayMetrics
                        layout.x = OverlayGeometry.clampX(layout.x, metrics.widthPixels, layout.width)
                        layout.y = OverlayGeometry.clampY(layout.y, metrics.heightPixels, layout.height)
                        updateLayout(wm, target, layout)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        collapseToNearestSide(target, wm, layout, app)
                    } else if (wasCollapsed) {
                        // 从半圆点开：留着展开，[AUTO_COLLAPSE_DELAY_MS] 没操作就收回
                        scheduleAutoCollapse(target, wm, layout, app)
                    } else {
                        // 展开态点按：进应用；再点一次同样会进应用
                        openApp(app)
                        // 跳转后同样要按时收纳：漏掉这句会让悬浮窗停在展开态、永不贴边
                        scheduleAutoCollapse(target, wm, layout, app)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun openApp(app: Context) {
        runCatching {
            app.startActivity(
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun unspecifiedMeasureSpec(): Int =
        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    private const val PREFS = "aigw_overlay"
}
