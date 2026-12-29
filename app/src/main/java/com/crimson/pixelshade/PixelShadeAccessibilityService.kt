package com.crimson.pixelshade

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import androidx.core.content.ContextCompat
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.WindowInsets
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

class PixelShadeAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile private var instance: PixelShadeAccessibilityService? = null

        fun isConnected(): Boolean = instance != null
        fun hasWorkingTrigger(): Boolean = instance?.triggerAttached == true
        fun openFromAlternateTrigger(): Boolean = instance?.openOverlay() == true

        fun requestCollapse() {
            instance?.performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        }

        fun requestPowerDialog(): Boolean =
            instance?.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) == true

        fun requestTriggerRefresh() {
            instance?.let {
                it.rebuildTopTrigger()
                PixelShadeTriggerService.requestTriggerRefresh()
                StatusBarSuppression.sync(it)
            }
        }
    }

    private lateinit var wm: WindowManager
    private var topTrigger: View? = null
    private var panelHost: PixelShadeOverlayHost? = null
    private var lastStockReplacement = 0L
    @Volatile private var triggerAttached = false
    private var receiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!PixelShadeRuntime.canPresent(this@PixelShadeAccessibilityService)) panelHost?.hide()
            requestTriggerRefresh()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        panelHost?.hide()
        panelHost = PixelShadeOverlayHost(this)
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        requestTriggerRefresh()
    }

    fun rebuildTopTrigger() {
        if (!::wm.isInitialized) return
        topTrigger?.let { runCatching { wm.removeView(it) } }
        topTrigger = null
        triggerAttached = false
        if (!PixelShadeRuntime.canPresent(this)) { panelHost?.hide(); return }

        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val configuredHeight = (PixelShadeConfig.triggerHeightDp(this) * density).roundToInt().coerceAtLeast(1)
        val nativeHeight = if (Build.VERSION.SDK_INT >= 30) {
            wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } else {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id != 0) resources.getDimensionPixelSize(id) else (24f * density).roundToInt()
        }
        // When intercepting an OEM shade, its genuine status-bar touch band must be covered.
        val touchHeight = if (PixelShadeConfig.suppressStockShade(this)) maxOf(configuredHeight, nativeHeight) else configuredHeight
        val visibleHeight = if (PixelShadeConfig.hideHandleIcon(this)) 0 else
            (PixelShadeConfig.triggerVisibleDp(this) * density).roundToInt().coerceIn(0, touchHeight)
        val width = (screenW * PixelShadeConfig.topWidthPercent(this).coerceIn(10f, 100f) / 100f).roundToInt()
        val centerX = (screenW * PixelShadeConfig.topXPercent(this).coerceIn(0f, 100f) / 100f).roundToInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(0x00000000)
            isClickable = true
            setOnTouchListener(TopGestureListener())
            if (visibleHeight > 0) {
                addView(View(this@PixelShadeAccessibilityService).apply {
                    setBackgroundColor(PixelShadeConfig.triggerColor(this@PixelShadeAccessibilityService))
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, visibleHeight, Gravity.TOP))
            }
        }

        val lp = WindowManager.LayoutParams(
            width,
            touchHeight,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            x = (centerX - width / 2).coerceIn(0, (screenW - width).coerceAtLeast(0))
            y = (PixelShadeConfig.triggerOffsetDp(this@PixelShadeAccessibilityService) * density).roundToInt()
        }

        runCatching {
            wm.addView(root, lp)
            topTrigger = root
            triggerAttached = root.isAttachedToWindow
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (v === topTrigger) {
                        triggerAttached = true
                        PixelShadeTriggerService.requestTriggerRefresh()
                        StatusBarSuppression.sync(this@PixelShadeAccessibilityService)
                    }
                }
                override fun onViewDetachedFromWindow(v: View) {
                    if (v === topTrigger) {
                        triggerAttached = false
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            PixelShadeTriggerService.requestTriggerRefresh()
                            StatusBarSuppression.sync(this@PixelShadeAccessibilityService)
                        }
                    }
                }
            })
        }
    }

    private inner class TopGestureListener : View.OnTouchListener {
        private var x0 = 0f
        private var y0 = 0f
        private var brightness0 = 128
        private var mode = 0
        private var tracker: VelocityTracker? = null
        private var draggingPanel = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (!PixelShadeRuntime.canPresent(this@PixelShadeAccessibilityService)) {
                panelHost?.hide()
                tracker?.recycle(); tracker = null
                return false
            }
            val density = resources.displayMetrics.density
            val deadZone = PixelShadeConfig.deadZoneDp(this@PixelShadeAccessibilityService) * density
            val pullDistance = PixelShadeConfig.pullDistanceDp(this@PixelShadeAccessibilityService) * density
            val verticalSlop = minOf(deadZone, android.view.ViewConfiguration.get(v.context).scaledTouchSlop.toFloat())
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = event.rawX
                    y0 = event.rawY
                    mode = 0
                    draggingPanel = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().apply { addMovement(event) }
                    brightness0 = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - x0
                    val dy = event.rawY - y0
                    if (mode == 0) {
                        if (PixelShadeConfig.brightnessEnabled(this@PixelShadeAccessibilityService) && abs(dx) >= deadZone && abs(dx) > abs(dy) * 1.2f) mode = 2
                        else if (dy >= verticalSlop && abs(dy) > abs(dx) * 1.2f) {
                            mode = 1
                            draggingPanel = panelHost?.showForDrag() == true
                            if (draggingPanel && PixelShadeConfig.suppressStockShade(this@PixelShadeAccessibilityService)) {
                                requestCollapse()
                                StatusBarSuppression.collapsePanels(this@PixelShadeAccessibilityService) {}
                            }
                            if (!draggingPanel) releaseSuppressionOnFailure()
                        }
                    }
                    if (mode == 1 && draggingPanel) panelHost?.dragPull(dy.coerceAtLeast(0f))
                    if (mode == 2 && Settings.System.canWrite(this@PixelShadeAccessibilityService)) {
                        val direction = if (PixelShadeConfig.brightnessReverse(this@PixelShadeAccessibilityService)) -1f else 1f
                        val delta = dx / resources.displayMetrics.widthPixels * 255f * PixelShadeConfig.brightnessSensitivity(this@PixelShadeAccessibilityService) * direction
                        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, (brightness0 + delta).roundToInt().coerceIn(1, 255))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val velocity = tracker?.yVelocity ?: 0f
                    val dy = event.rawY - y0
                    val valid = mode == 1 && dy > 0f && dy > abs(event.rawX - x0) * 1.2f
                    if (draggingPanel) {
                        if (panelHost?.settlePull(dy.coerceAtLeast(0f), velocity, !valid) != true && PixelShadeRuntime.canPresent(this@PixelShadeAccessibilityService)) {
                            releaseSuppressionOnFailure()
                            if (valid && dy >= pullDistance) openShade()
                        }
                    } else if (valid && dy >= pullDistance) {
                        openShade()
                    }
                    if (valid && dy >= pullDistance && PixelShadeConfig.vibrateOnTouch(this@PixelShadeAccessibilityService)) {
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    }
                    tracker?.recycle(); tracker = null
                    draggingPanel = false; mode = 0
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (draggingPanel) panelHost?.settlePull(0f, 0f, true)
                    tracker?.recycle(); tracker = null
                    draggingPanel = false; mode = 0
                }
            }
            return true
        }
    }

    private fun releaseSuppressionOnFailure() {
        // Don't leave Android's notification shade disabled if an overlay window failed to open.
        PixelShadeConfig.prefs(this).edit().putBoolean(PixelShadeConfig.KEY_SUPPRESS_STOCK_SHADE, false).apply()
        StatusBarSuppression.sync(this)
    }

    private fun openOverlay(): Boolean {
        if (!PixelShadeRuntime.canPresent(this)) return false
        val host = panelHost ?: return false
        if (host.isShowing) return true
        if (PixelShadeConfig.suppressStockShade(this)) {
            requestCollapse()
            StatusBarSuppression.collapsePanels(this) {}
        }
        if (host.open()) return true
        releaseSuppressionOnFailure()
        return false
    }

    private fun openShade() {
        if (openOverlay() || !PixelShadeRuntime.canPresent(this)) return
        startActivity(Intent(this, PixelShadePanelV2Activity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
    }

    override fun onDestroy() {
        panelHost?.hide()
        panelHost = null
        topTrigger?.let { runCatching { wm.removeView(it) } }
        topTrigger = null
        triggerAttached = false
        if (instance === this) instance = null
        if (receiverRegistered) runCatching { unregisterReceiver(screenReceiver) }
        receiverRegistered = false
        PixelShadeTriggerService.requestTriggerRefresh()
        StatusBarSuppression.sync(this)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        panelHost?.hide()
        requestTriggerRefresh()
    }

    // OEM launcher gestures can open the native shade without going through our strip.
    // Only recognized, explicit shade-pane events qualify; never dismiss arbitrary dialogs.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!PixelShadeRuntime.canPresent(this) || !PixelShadeConfig.suppressStockShade(this) ||
            !hasWorkingTrigger() || panelHost?.isShowing == true ||
            event.packageName?.toString() != "com.android.systemui") return
        val relevant = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                (event.contentChangeTypes and (AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE or
                    AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED)) != 0)
        if (!relevant) return
        val labels = (event.text.map { it.toString() } + listOfNotNull(event.contentDescription?.toString()))
            .map { it.trim().trimEnd('.').lowercase(java.util.Locale.ROOT) }
        if (labels.none { it in setOf("notification shade", "quick settings", "notification panel", "quick settings panel") }) return
        val now = SystemClock.uptimeMillis()
        if (now - lastStockReplacement < 650L) return
        lastStockReplacement = now
        openOverlay()
    }

    override fun onInterrupt() = Unit
}
