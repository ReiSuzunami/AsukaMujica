package mygo_core.ui

import android.content.ComponentCallbacks2
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator

/**
 * Coordinates Android memory-trim callbacks (Android 14+ UI_HIDDEN / BACKGROUND)
 * and a bounded AppVisibility background fallback across UI bitmap caches and
 * idle Go/moejs plugin VMs without ever blocking the main thread.
 */
internal object MemoryTrimCoordinator {
    private const val TAG = "MyGoMemTrim"
    private const val BG_FALLBACK_DELAY_MS = 5_000L
    /** Reclaims idle Go VMs after 2 min continuously in background even if Android never sends TRIM_MEMORY_BACKGROUND. */
    private const val BG_IDLE_VM_SWEEP_DELAY_MS = 125_000L

    enum class Action { NONE, UI_HIDDEN, BACKGROUND }

    /** Maps Android's ComponentCallbacks2 trim level to our trim tier (Android 14+ safe). */
    fun classifyTrimLevel(level: Int): Action = when {
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> Action.BACKGROUND
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> Action.UI_HIDDEN
        else -> Action.NONE
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var installed = false
    @Volatile private var lastTrimUptimeMs = 0L

    private val backgroundFallback = Runnable {
        val elapsed = android.os.SystemClock.uptimeMillis() - lastTrimUptimeMs
        if (!AppVisibility.isForeground && elapsed >= BG_FALLBACK_DELAY_MS) {
            dispatchTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, source = "bg_fallback")
        }
    }

    private val backgroundIdleVmSweep = Runnable {
        if (!AppVisibility.isForeground) {
            scope.launch {
                val goResult = BridgeCoordinator.trimMemory(aggressive = false)
                Log.i(TAG, "trim(bg_idle_sweep) go=$goResult")
            }
        }
    }

    fun install() {
        synchronized(this) {
            if (installed) return
            installed = true
        }
        AppVisibility.addListener { foreground ->
            main.removeCallbacks(backgroundFallback)
            main.removeCallbacks(backgroundIdleVmSweep)
            if (!foreground) {
                val elapsed = android.os.SystemClock.uptimeMillis() - lastTrimUptimeMs
                if (elapsed >= BG_FALLBACK_DELAY_MS) {
                    main.postDelayed(backgroundFallback, BG_FALLBACK_DELAY_MS)
                }
                main.postDelayed(backgroundIdleVmSweep, BG_IDLE_VM_SWEEP_DELAY_MS)
            }
        }
    }

    fun onTrimMemory(level: Int) {
        if (classifyTrimLevel(level) == Action.NONE) return
        main.removeCallbacks(backgroundFallback)
        dispatchTrim(level, source = "system")
    }

    fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

    private fun dispatchTrim(level: Int, source: String) {
        val action = classifyTrimLevel(level)
        if (action == Action.NONE) return
        val aggressive = action == Action.BACKGROUND
        lastTrimUptimeMs = android.os.SystemClock.uptimeMillis()

        ArtworkFrameView.trimMemory(aggressive)
        AmbientBackdropView.trimMemory()
        FlowBackdropView.trimMemory()
        val artStats = ArtworkFrameView.cacheStats()

        scope.launch {
            val goResult = BridgeCoordinator.trimMemory(aggressive)
            Log.i(TAG, "trim($source level=$level action=$action) art=[$artStats] go=$goResult")
        }
    }
}
