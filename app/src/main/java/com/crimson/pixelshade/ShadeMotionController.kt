package com.crimson.pixelshade

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.animation.PathInterpolator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.roundToLong

/** One continuous coordinate: 0 = closed, 1 = notifications, 2 = full QS. */
internal object ShadeMotionPolicy {
    fun settle(position: Float, velocity: Float, origin: Int): Int {
        val value = position.coerceIn(0f, 2f)
        val start = origin.coerceIn(0, 2)
        if (velocity > 1.35f) return (start + 1).coerceAtMost(2)
        if (velocity < -1.35f) return (start - 1).coerceAtLeast(0)
        val delta = value - start
        return if (abs(delta) < .22f) start else value.roundToLong().toInt().let {
            if (it == start) (start + if (delta > 0) 1 else -1).coerceIn(0, 2) else it
        }
    }
}

internal class ShadeMotionController(private val context: Context, private val onClosed: () -> Unit) {
    var position by mutableFloatStateOf(0f)
        private set
    private var animator: ValueAnimator? = null
    private var target = 0
    private var disposed = false
    val reveal get() = position.coerceIn(0f, 1f)
    val expansion get() = (position - 1f).coerceIn(0f, 1f)

    fun interrupt() {
        val old = animator
        animator = null
        old?.cancel()
    }

    fun dragTo(value: Float) {
        if (disposed) return
        interrupt()
        position = value.coerceIn(0f, 2f)
    }

    fun settle(velocity: Float, origin: Int) = animateTo(ShadeMotionPolicy.settle(position, velocity, origin), velocity)

    fun back() = animateTo(if (position > 1.15f || target == 2) 1 else 0)

    fun animateTo(anchor: Int, velocity: Float = 0f) {
        if (disposed) return
        interrupt()
        target = anchor.coerceIn(0, 2)
        val end = target.toFloat()
        if (abs(end - position) < .001f) {
            position = end
            if (target == 0) onClosed()
            return
        }
        val base = if (end < position) PixelShadeConfig.closeDurationMs(context) else PixelShadeConfig.openDurationMs(context)
        val distance = abs(end - position).coerceIn(.05f, 1f)
        val velocityScale = (1f + abs(velocity) * .15f).coerceIn(1f, 1.7f)
        val next = ValueAnimator.ofFloat(position, end).apply {
            duration = (base.coerceIn(80, 1000) * distance / velocityScale).roundToLong().coerceIn(95L, 1000L)
            interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
            addUpdateListener { if (!disposed) position = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator !== animation || disposed) return
                    animator = null
                    position = end
                    if (end == 0f) onClosed()
                }
            })
        }
        animator = next
        next.start()
    }

    fun dispose() { disposed = true; interrupt() }
}
