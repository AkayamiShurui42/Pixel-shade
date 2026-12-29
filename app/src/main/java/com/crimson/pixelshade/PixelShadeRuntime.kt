package com.crimson.pixelshade

import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.os.PowerManager
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import af.shizuku.Shizuku
import af.shizuku.ShizukuPlusAPI
import java.util.concurrent.Executors

object PixelShadeRuntime {
    const val PREF_ENABLED = "pixel_shade_enabled"
    private const val PREF_STATUSBAR_DISABLED = "statusbar_expansion_disabled_by_pixel_shade"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_ENABLED, enabled)
            .apply()
    }

    /** The replacement is never a substitute for Android's authenticated lock screen. */
    fun canPresent(context: Context): Boolean = TriggerAvailabilityPolicy.canPresent(
        enabled = isEnabled(context),
        interactive = context.getSystemService(PowerManager::class.java)?.isInteractive == true,
        locked = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false,
        landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
        hideInLandscape = PixelShadeConfig.hideInLandscape(context)
    )

    internal fun statusBarWasDisabled(context: Context): Boolean =
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_STATUSBAR_DISABLED, false)

    internal fun setStatusBarDisabledMarker(context: Context, disabled: Boolean) {
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_STATUSBAR_DISABLED, disabled)
            .apply()
    }
}

/**
 * Uses Android's own StatusBarShellCommand disable flag through Shizuku's shell identity.
 * OxygenOS ultimately gates separate-QS expansion through CommandQueue.panelsEnabled(),
 * which reads the same DISABLE_EXPAND state produced by statusbar-expansion.
 *
 * The feature remains opt-in through PixelShadeConfig.suppressStockShade(). The marker is
 * deliberately persisted so the app can undo a stale shell-level disable after a process restart.
 */
object StatusBarSuppression {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PixelShade-StatusBar").apply { isDaemon = true }
    }

    private val main = Handler(Looper.getMainLooper())
    private const val PREF_LAST_RESULT = "statusbar_last_result"
    // A persisted marker is a recovery hint, not proof of the current backend state.
    @Volatile private var lastApplied: Boolean? = null
    @Volatile private var appContext: Context? = null
    private val binderReady = Shizuku.OnBinderReceivedListener {
        lastApplied = null
        appContext?.let { sync(it) }
    }
    private val binderGone = Shizuku.OnBinderDeadListener {
        lastApplied = null
        appContext?.let { sync(it) }
    }

    init {
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReady) }
        runCatching { Shizuku.addBinderDeadListener(binderGone) }
    }

    /** User-visible diagnostics: never silently assume the privileged command worked. */
    fun lastResult(context: Context): String =
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_LAST_RESULT, "Not checked yet") ?: "Not checked yet"

    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun isEnhancedBackend(): Boolean = isReady() && runCatching {
        ShizukuPlusAPI.isEnhancedApiSupported()
    }.getOrDefault(false)

    fun replacementTriggerReady(context: Context): Boolean {
        val app = context.applicationContext
        return PixelShadeRuntime.canPresent(app) &&
            (PixelShadeAccessibilityService.hasWorkingTrigger() ||
                (Settings.canDrawOverlays(app) && PixelShadeTriggerService.hasWorkingBypassTrigger()))
    }

    fun canSafelyBlock(context: Context): Boolean {
        val app = context.applicationContext
        return StatusBarSuppressionPolicy.shouldDisable(
            pixelShadeEnabled = PixelShadeRuntime.isEnabled(app),
            suppressionRequested = PixelShadeConfig.suppressStockShade(app),
            privilegedBackendReady = isReady(),
            replacementTriggerReady = replacementTriggerReady(app)
        )
    }

    fun sync(context: Context) {
        val app = context.applicationContext
        appContext = app
        val shouldDisable = canSafelyBlock(app)
        when {
            shouldDisable -> {
                if (lastApplied != true) setExpansionDisabled(app, true)
            }
            StatusBarSuppressionPolicy.shouldRestore(
                markerSet = PixelShadeRuntime.statusBarWasDisabled(app),
                shouldDisableNow = false
            ) -> setExpansionDisabled(app, false)
            PixelShadeRuntime.isEnabled(app) && PixelShadeConfig.suppressStockShade(app) -> publish(
                app,
                "Stock shade was not blocked: Pixel Shade needs Shizuku permission and a working accessibility or overlay trigger first",
                null,
                false
            )
        }
    }

    fun restoreIfNeeded(context: Context) {
        val app = context.applicationContext
        val shouldDisable = canSafelyBlock(app)
        if (StatusBarSuppressionPolicy.shouldRestore(PixelShadeRuntime.statusBarWasDisabled(app), shouldDisable)) {
            setExpansionDisabled(app, false)
        }
    }

    fun setExpansionDisabled(context: Context, disabled: Boolean, onComplete: ((Boolean, String) -> Unit)? = null) {
        val app = context.applicationContext
        executor.execute {
            if (disabled && !canSafelyBlock(app)) {
                publish(
                    app,
                    "Stock shade was not blocked: enable Pixel Shade, grant Shizuku, and make sure an accessibility or overlay trigger is available",
                    onComplete,
                    false
                )
                return@execute
            }
            if (onComplete == null && !disabled && canSafelyBlock(app)) return@execute
            if (disabled == lastApplied && onComplete == null) return@execute
            if (!disabled && !PixelShadeRuntime.statusBarWasDisabled(app) && onComplete == null) return@execute
            if (!isReady()) {
                publish(app, "Shizuku+ is not connected or permission was not granted; if stock shade remains blocked, reconnect Shizuku and restore it", onComplete, false)
                return@execute
            }

            val args = if (disabled) {
                arrayOf("cmd", "statusbar", "send-disable-flag", "statusbar-expansion")
            } else {
                arrayOf("cmd", "statusbar", "send-disable-flag", "none")
            }

            val result = runCatching { ShizukuPlusAPI.Shell.executeCommand(args) }.getOrNull()
            val success = result?.isSuccess() == true
            val detail = when {
                success && isEnhancedBackend() -> "Shizuku+ changed stock status-bar expansion"
                success -> "Shizuku changed stock status-bar expansion"
                result != null -> result.error.ifBlank { result.output }.ifBlank { "Status-bar command failed" }
                else -> "Could not run the Shizuku+ status-bar command"
            }
            if (success) {
                lastApplied = disabled
                PixelShadeRuntime.setStatusBarDisabledMarker(app, disabled)
            }
            // A service/lock/config transition may happen while the shell command is executing.
            if (success && disabled && !canSafelyBlock(app)) setExpansionDisabled(app, false)
            publish(app, detail, onComplete, success)
        }
    }

    /** Collapse a panel already opened by SystemUI before presenting the replacement shade. */
    fun collapsePanels(context: Context, onComplete: () -> Unit) {
        executor.execute {
            if (isReady()) {
                runCatching { ShizukuPlusAPI.Shell.executeCommand(arrayOf("cmd", "statusbar", "collapse")) }
            }
            main.post(onComplete)
        }
    }

    private fun publish(
        context: Context,
        detail: String,
        onComplete: ((Boolean, String) -> Unit)?,
        success: Boolean
    ) {
        context.getSharedPreferences(AdbOverrideReceiver.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_LAST_RESULT, detail)
            .apply()
        main.post { onComplete?.invoke(success, detail) }
    }
}
