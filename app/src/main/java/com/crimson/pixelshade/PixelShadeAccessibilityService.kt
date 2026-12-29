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
    @Volatile private var triggerAttached = false
    private var receiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            requestTriggerRefresh()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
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
        if (!PixelShadeRuntime.canPresent(this)) return

        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val touchHeight = (PixelShadeConfig.triggerHeightDp(this) * density).roundToInt().coerceAtLeast(1)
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

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (!PixelShadeRuntime.canPresent(this@PixelShadeAccessibilityService)) return false
            val density = resources.displayMetrics.density
            val deadZone = PixelShadeConfig.deadZoneDp(this@PixelShadeAccessibilityService) * density
            val pullDistance = PixelShadeConfig.pullDistanceDp(this@PixelShadeAccessibilityService) * density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = event.rawX
                    y0 = event.rawY
                    mode = 0
                    brightness0 = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - x0
                    val dy = event.rawY - y0
                    if (mode == 0) {
                        if (PixelShadeConfig.brightnessEnabled(this@PixelShadeAccessibilityService) && abs(dx) >= deadZone && abs(dx) > abs(dy) * 1.2f) mode = 2
                        else if (dy >= deadZone && abs(dy) > abs(dx) * 1.2f) mode = 1
                    }
                    if (mode == 2 && Settings.System.canWrite(this@PixelShadeAccessibilityService)) {
                        val direction = if (PixelShadeConfig.brightnessReverse(this@PixelShadeAccessibilityService)) -1f else 1f
                        val delta = dx / resources.displayMetrics.widthPixels * 255f * PixelShadeConfig.brightnessSensitivity(this@PixelShadeAccessibilityService) * direction
                        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, (brightness0 + delta).roundToInt().coerceIn(1, 255))
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - y0
                    if (mode == 1 && dy >= pullDistance && dy > abs(event.rawX - x0) * 1.2f) {
                        if (PixelShadeConfig.vibrateOnTouch(this@PixelShadeAccessibilityService)) {
                            v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                        }
                        openShade()
                    }
                    mode = 0
                }
                MotionEvent.ACTION_CANCEL -> mode = 0
            }
            return true
        }
    }

    private fun openShade() {
        if (!PixelShadeRuntime.canPresent(this)) return
        val launchShade: () -> Unit = {
            if (PixelShadeRuntime.canPresent(this)) startActivity(Intent(this, PixelShadePanelV2Activity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        if (PixelShadeConfig.suppressStockShade(this)) {
            requestCollapse()
            StatusBarSuppression.collapsePanels(this, launchShade)
        } else {
            launchShade()
        }
    }

    override fun onDestroy() {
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
        requestTriggerRefresh()
    }

    // A SystemUI window event may be permissions, power, volume or another dialog.
    // Never globally collapse it. Only explicit shade gestures invoke collapse.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
