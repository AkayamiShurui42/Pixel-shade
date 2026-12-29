package com.crimson.pixelshade

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/** The accessibility-owned window is independent of the launcher Activity task. */
internal class PixelShadeOverlayHost(private val service: AccessibilityService) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private var content: ComposeView? = null
    private var owner: ShadeWindowOwners? = null
    private var params: WindowManager.LayoutParams? = null
    private var motion: ShadeMotionController? = null
    private var unregisterBack: (() -> Unit)? = null
    val isShowing get() = content != null

    fun firstStagePixels(): Float {
        val height = if (Build.VERSION.SDK_INT >= 30) windows.currentWindowMetrics.bounds.height()
            else service.resources.displayMetrics.heightPixels
        return height.toFloat().coerceAtLeast(1f)
    }

    fun showForDrag(): Boolean = show(dragging = true)
    fun open(): Boolean {
        if (!show(dragging = false)) return false
        motion?.animateTo(1)
        return true
    }

    fun dragPull(distance: Float) {
        motion?.dragTo(distance / firstStagePixels())
    }

    fun settlePull(distance: Float, velocityPixels: Float, canceled: Boolean): Boolean {
        val view = content ?: return false
        val lp = params ?: run { hide(); return false }
        if (canceled) { motion?.animateTo(0); return true }
        // The initiating strip owned the pointer stream; only become touchable after UP.
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv() and
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        if (runCatching { windows.updateViewLayout(view, lp); view.requestFocus() }.isFailure) {
            hide()
            return false
        }
        val density = service.resources.displayMetrics.density
        val minimumPull = PixelShadeConfig.pullDistanceDp(service) * density
        val opened = distance >= minimumPull || (distance >= minimumPull * .5f && velocityPixels > 900f * density)
        motion?.animateTo(if (opened) 1 else 0, velocityPixels / firstStagePixels())
        return true
    }

    private fun show(dragging: Boolean): Boolean {
        if (!PixelShadeRuntime.canPresent(service)) return false
        if (isShowing) return true
        val lifecycle = ShadeWindowOwners()
        val state = ShadeMotionController(service, ::hide)
        val view = ComposeView(service).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setViewTreeViewModelStoreOwner(lifecycle)
            isFocusableInTouchMode = true
            setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    state.back(); true
                } else key == KeyEvent.KEYCODE_BACK
            }
            setContent {
                PixelShadeRuntimeTheme {
                    Pixel17RuntimeShade(ShadeState.NOTIFICATIONS, ::hide, state)
                }
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                (if (dragging) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                     WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE else 0),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        owner = lifecycle
        content = view
        motion = state
        params = lp
        return try {
            windows.addView(view, lp)
            if (!dragging) view.requestFocus()
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (Build.VERSION.SDK_INT >= 33) registerBack(v, state)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    unregisterBack?.invoke()
                    unregisterBack = null
                    if (content === v) hide()
                }
            })
            if (Build.VERSION.SDK_INT >= 33 && view.isAttachedToWindow) registerBack(view, state)
            true
        } catch (_: Exception) {
            hide()
            false
        }
    }

    @androidx.annotation.RequiresApi(33)
    private fun registerBack(view: View, state: ShadeMotionController) {
        if (unregisterBack != null) return
        val dispatcher = view.findOnBackInvokedDispatcher() ?: return
        val callback = OnBackInvokedCallback { state.back() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        unregisterBack = { runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) } }
    }

    fun hide() {
        val view = content
        content = null
        motion?.dispose()
        motion = null
        unregisterBack?.invoke()
        unregisterBack = null
        params = null
        if (view != null) {
            runCatching { windows.removeViewImmediate(view) }
            view.disposeComposition()
        }
        owner?.destroy()
        owner = null
    }
}

private class ShadeWindowOwners : SavedStateRegistryOwner, ViewModelStoreOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    init {
        saved.performAttach()
        saved.performRestore(null)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}
