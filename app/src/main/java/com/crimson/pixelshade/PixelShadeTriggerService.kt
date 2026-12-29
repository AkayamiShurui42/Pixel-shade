package com.crimson.pixelshade

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.IBinder
import android.provider.Settings
import android.view.*
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

class PixelShadeTriggerService : Service() {
    companion object {
        @Volatile private var instance: PixelShadeTriggerService? = null
        fun hasWorkingTrigger(): Boolean = instance?.triggerAttached == true
        fun hasWorkingBypassTrigger(): Boolean = instance?.bypassAttached == true
        fun requestTriggerRefresh() { instance?.rebuildTriggers() }
    }

    @Volatile private var triggerAttached = false
    @Volatile private var bypassAttached = false
    private val bypassViews = mutableSetOf<View>()
    private var receiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            rebuildTriggers()
            StatusBarSuppression.sync(this@PixelShadeTriggerService)
        }
    }
    private lateinit var wm: WindowManager
    private val triggers = mutableListOf<View>()

    private enum class TriggerEdge { TOP, BOTTOM, LEFT, RIGHT }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        createChannel()
        startForeground(1717, Notification.Builder(this, "pixel_shade")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Pixel Shade active")
            .setContentText("Gesture triggers are running")
            .build())
        rebuildTriggers()
        StatusBarSuppression.sync(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!PixelShadeRuntime.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        rebuildTriggers()
        PixelShadeAccessibilityService.requestTriggerRefresh()
        StatusBarSuppression.sync(this)
        return START_STICKY
    }

    private fun rebuildTriggers() {
        triggers.forEach { runCatching { wm.removeView(it) } }
        triggers.clear()
        bypassViews.clear()
        triggerAttached = false
        bypassAttached = false
        if (!PixelShadeRuntime.canPresent(this)) return
        if (!Settings.canDrawOverlays(this)) return

        // Accessibility owns the primary top trigger when connected because that
        // path can also aggressively collapse an OEM shade. The standalone
        // overlay service continues to own the optional secondary edges.
        if (!PixelShadeAccessibilityService.hasWorkingTrigger()) addTopTrigger()
        if (PixelShadeConfig.bottomEnabled(this)) addBottomTrigger()
        if (PixelShadeConfig.leftEnabled(this)) addSideTrigger(TriggerEdge.LEFT)
        if (PixelShadeConfig.rightEnabled(this)) addSideTrigger(TriggerEdge.RIGHT)
    }

    private fun visibleStripPx(maxSize: Int): Int {
        if (PixelShadeConfig.hideHandleIcon(this)) return 0
        return (PixelShadeConfig.triggerVisibleDp(this) * resources.displayMetrics.density)
            .roundToInt().coerceIn(0, maxSize)
    }

    private fun addTopTrigger() {
        val d = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val height = (PixelShadeConfig.triggerHeightDp(this) * d).roundToInt().coerceAtLeast(1)
        val visibleHeight = visibleStripPx(height)
        val width = (screenW * PixelShadeConfig.topWidthPercent(this).coerceIn(10f, 100f) / 100f).roundToInt()
        val centerX = (screenW * PixelShadeConfig.topXPercent(this).coerceIn(0f, 100f) / 100f).roundToInt()
        val view = FrameLayout(this).apply {
            setBackgroundColor(0x00000000)
            setOnTouchListener(GestureListener(TriggerEdge.TOP, allowBrightness = true))
            if (visibleHeight > 0) {
                addView(View(this@PixelShadeTriggerService).apply {
                    setBackgroundColor(PixelShadeConfig.triggerColor(this@PixelShadeTriggerService))
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, visibleHeight, Gravity.TOP))
            }
        }
        val lp = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (centerX - width / 2).coerceIn(0, (screenW - width).coerceAtLeast(0))
            y = (PixelShadeConfig.triggerOffsetDp(this@PixelShadeTriggerService) * d).roundToInt()
        }
        runCatching {
            wm.addView(view, lp)
            triggers += view
            triggerAttached = triggers.any { it.isAttachedToWindow }
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    triggerAttached = triggers.any { it.isAttachedToWindow }
                    StatusBarSuppression.sync(this@PixelShadeTriggerService)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    triggerAttached = triggers.any { it !== v && it.isAttachedToWindow }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        StatusBarSuppression.sync(this@PixelShadeTriggerService)
                    }
                }
            })
        }
    }

    private fun addBottomTrigger() {
        val d = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val height = (PixelShadeConfig.bottomHeightDp(this) * d).roundToInt().coerceAtLeast(1)
        val visibleHeight = visibleStripPx(height)
        val width = (screenW * PixelShadeConfig.bottomWidthPercent(this).coerceIn(10f, 100f) / 100f).roundToInt()
        val centerX = (screenW * PixelShadeConfig.bottomXPercent(this).coerceIn(0f, 100f) / 100f).roundToInt()
        val view = FrameLayout(this).apply {
            setBackgroundColor(0x00000000)
            setOnTouchListener(GestureListener(TriggerEdge.BOTTOM, allowBrightness = false))
            if (visibleHeight > 0) {
                addView(View(this@PixelShadeTriggerService).apply {
                    setBackgroundColor(PixelShadeConfig.triggerColor(this@PixelShadeTriggerService))
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, visibleHeight, Gravity.BOTTOM))
            }
        }
        val lp = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (centerX - width / 2).coerceIn(0, (screenW - width).coerceAtLeast(0))
            y = 0
        }
        runCatching {
            wm.addView(view, lp)
            triggers += view
            bypassViews += view
            bypassAttached = bypassViews.any { it.isAttachedToWindow }
            triggerAttached = triggers.any { it.isAttachedToWindow }
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    bypassAttached = bypassViews.any { it.isAttachedToWindow }
                    triggerAttached = triggers.any { it.isAttachedToWindow }
                    StatusBarSuppression.sync(this@PixelShadeTriggerService)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    bypassAttached = bypassViews.any { it !== v && it.isAttachedToWindow }
                    triggerAttached = triggers.any { it !== v && it.isAttachedToWindow }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        StatusBarSuppression.sync(this@PixelShadeTriggerService)
                    }
                }
            })
        }
    }

    private fun addSideTrigger(edge: TriggerEdge) {
        val left = edge == TriggerEdge.LEFT
        val d = resources.displayMetrics.density
        val screenH = resources.displayMetrics.heightPixels
        val widthDp = if (left) PixelShadeConfig.leftWidthDp(this) else PixelShadeConfig.rightWidthDp(this)
        val heightDp = if (left) PixelShadeConfig.leftHeightDp(this) else PixelShadeConfig.rightHeightDp(this)
        val yPct = if (left) PixelShadeConfig.leftYPercent(this) else PixelShadeConfig.rightYPercent(this)
        val width = (widthDp * d).roundToInt().coerceAtLeast(1)
        val height = (heightDp * d).roundToInt().coerceAtLeast(1)
        val centerY = (screenH * yPct.coerceIn(0f, 100f) / 100f).roundToInt()
        val view = View(this).apply {
            setBackgroundColor(0x00000000)
            setOnTouchListener(GestureListener(edge, allowBrightness = false))
        }
        val lp = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = (if (left) Gravity.START else Gravity.END) or Gravity.TOP
            y = (centerY - height / 2).coerceIn(0, (screenH - height).coerceAtLeast(0))
        }
        runCatching {
            wm.addView(view, lp)
            triggers += view
            bypassViews += view
            bypassAttached = bypassViews.any { it.isAttachedToWindow }
            triggerAttached = triggers.any { it.isAttachedToWindow }
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    bypassAttached = bypassViews.any { it.isAttachedToWindow }
                    triggerAttached = triggers.any { it.isAttachedToWindow }
                    StatusBarSuppression.sync(this@PixelShadeTriggerService)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    bypassAttached = bypassViews.any { it !== v && it.isAttachedToWindow }
                    triggerAttached = triggers.any { it !== v && it.isAttachedToWindow }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        StatusBarSuppression.sync(this@PixelShadeTriggerService)
                    }
                }
            })
        }
    }

    private inner class GestureListener(
        private val edge: TriggerEdge,
        private val allowBrightness: Boolean
    ) : View.OnTouchListener {
        private var x0 = 0f
        private var y0 = 0f
        private var b0 = 128
        private var mode = 0
        private var lastBottomTapAt = 0L
        private var lastBottomTapX = 0f
        private var lastBottomTapY = 0f

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (!PixelShadeRuntime.canPresent(this@PixelShadeTriggerService)) return false
            val d = resources.displayMetrics.density
            val deadZone = PixelShadeConfig.deadZoneDp(this@PixelShadeTriggerService) * d
            val pullDistance = PixelShadeConfig.pullDistanceDp(this@PixelShadeTriggerService) * d
            val brightnessEnabled = allowBrightness && PixelShadeConfig.brightnessEnabled(this@PixelShadeTriggerService)
            val sensitivity = PixelShadeConfig.brightnessSensitivity(this@PixelShadeTriggerService)
            val reverse = PixelShadeConfig.brightnessReverse(this@PixelShadeTriggerService)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.rawX
                    y0 = e.rawY
                    mode = 0
                    b0 = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - x0
                    val dy = e.rawY - y0
                    if (mode == 0) {
                        if (brightnessEnabled && abs(dx) >= deadZone && abs(dx) > abs(dy) * 1.2f) {
                            mode = 2
                        } else if ((edge != TriggerEdge.BOTTOM || PixelShadeConfig.bottomActivation(this@PixelShadeTriggerService) == BottomTriggerActivation.SWIPE_DOWN) && edgeGestureDistance(dx, dy) >= deadZone) {
                            mode = 1
                        }
                    }
                    if (mode == 2 && Settings.System.canWrite(this@PixelShadeTriggerService)) {
                        val direction = if (reverse) -1f else 1f
                        val linearDelta = dx / resources.displayMetrics.widthPixels * 255f * sensitivity * direction
                        val target = (b0 + linearDelta).roundToInt().coerceIn(1, 255)
                        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val dx = e.rawX - x0
                    val dy = e.rawY - y0
                    val openedBySwipe = mode == 1 && edgeGestureDistance(dx, dy) >= pullDistance
                    val openedByDoubleTap = edge == TriggerEdge.BOTTOM &&
                        PixelShadeConfig.bottomActivation(this@PixelShadeTriggerService) == BottomTriggerActivation.DOUBLE_TAP &&
                        isBottomDoubleTap(v, e, deadZone)
                    if (openedBySwipe || openedByDoubleTap) {
                        if (PixelShadeConfig.vibrateOnTouch(this@PixelShadeTriggerService)) {
                            runCatching { v.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
                        }
                        openShade()
                    }
                    mode = 0
                }
                MotionEvent.ACTION_CANCEL -> mode = 0
            }
            return true
        }

        private fun edgeGestureDistance(dx: Float, dy: Float): Float = when (edge) {
            TriggerEdge.TOP,
            TriggerEdge.BOTTOM,
            TriggerEdge.LEFT,
            TriggerEdge.RIGHT -> if (dy > 0f && abs(dy) > abs(dx) * 1.15f) dy else 0f
        }

        private fun isBottomDoubleTap(v: View, e: MotionEvent, deadZone: Float): Boolean {
            val isTap = abs(e.rawX - x0) <= deadZone && abs(e.rawY - y0) <= deadZone
            if (!isTap) {
                lastBottomTapAt = 0L
                return false
            }
            val now = e.eventTime
            val slop = ViewConfiguration.get(v.context).scaledDoubleTapSlop.toFloat()
            val doubleTap = lastBottomTapAt > 0L &&
                now - lastBottomTapAt <= ViewConfiguration.getDoubleTapTimeout() &&
                abs(e.rawX - lastBottomTapX) <= slop && abs(e.rawY - lastBottomTapY) <= slop
            if (doubleTap) {
                lastBottomTapAt = 0L
                return true
            }
            lastBottomTapAt = now
            lastBottomTapX = e.rawX
            lastBottomTapY = e.rawY
            return false
        }
    }

    private fun openShade() {
        if (!PixelShadeRuntime.canPresent(this)) return
        if (PixelShadeAccessibilityService.openFromAlternateTrigger()) return
        val launchShade: () -> Unit = {
            if (PixelShadeRuntime.canPresent(this)) startActivity(Intent(this, PixelShadePanelV2Activity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        if (PixelShadeConfig.suppressStockShade(this)) {
            PixelShadeAccessibilityService.requestCollapse()
            StatusBarSuppression.collapsePanels(this, launchShade)
        } else {
            launchShade()
        }
    }

    private fun createChannel() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel("pixel_shade", "Pixel Shade", NotificationManager.IMPORTANCE_MIN)
        )
    }

    override fun onDestroy() {
        triggers.forEach { runCatching { wm.removeView(it) } }
        triggers.clear()
        bypassViews.clear()
        triggerAttached = false
        bypassAttached = false
        if (instance === this) instance = null
        if (receiverRegistered) runCatching { unregisterReceiver(screenReceiver) }
        receiverRegistered = false
        StatusBarSuppression.sync(this)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildTriggers()
        StatusBarSuppression.sync(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
