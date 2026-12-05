package mygo_core.player

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import dev.asuka.AsukaModules
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.LocalImport

/**
 * Android 13+ (API 33) hides a foreground service's notification, and so the
 * shade's and lock screen's media player, until POST_NOTIFICATIONS is granted
 * at runtime. The first play while the app is on screen asks for it once,
 * fire-and-forget: playback never waits for the dialog. "Asked" is persisted
 * only once the dialog really launched (never for a play with no resumed
 * Activity, e.g. a Bluetooth resumption, nor when registering or launching
 * it threw), and a grant reposts the playback notification at once. Nothing
 * here ever throws to its caller.
 *
 * Kept despite AOSP exempting media notifications: ColorOS (Android 16)
 * hides the Media3 notification while POST_NOTIFICATIONS is denied.
 */
internal object NotificationPermissionPrompt {
    private const val TAG = "MyGoNotifPerm"
    private const val PREFS = "mygo_core.bridge"
    const val PREF_ASKED = "askedPostNotifications"
    const val MIN_SDK = 33

    /** Whether to show the dialog now: API 33+, not granted, never asked, a resumed Activity on screen, none in flight. */
    fun shouldPrompt(sdkInt: Int, granted: Boolean, alreadyAsked: Boolean, hasActivity: Boolean, inFlight: Boolean): Boolean =
        sdkInt >= MIN_SDK && !granted && !alreadyAsked && hasActivity && !inFlight

    /** How a [Machine.prompt] ended. */
    enum class Outcome { SKIPPED, GRANTED, DENIED, FAILED }

    /**
     * The prompt's state machine, with every platform access injected (JVM
     * unit tests drive it). The in-flight guard is taken before any check, so
     * a delayed caller re-reads the asked flag only after an earlier prompt
     * finished writing it. [activityResumed] says whether a resumed Activity
     * shows the app. [showDialog] shows the dialog and returns whether it was
     * granted; it calls its onLaunched argument only once the dialog really
     * launched, and throws (without calling it) when it can't.
     */
    class Machine(
        private val sdkInt: () -> Int,
        private val isGranted: () -> Boolean,
        private val isAlreadyAsked: () -> Boolean,
        private val markAsked: () -> Unit,
        private val activityResumed: () -> Boolean,
        private val showDialog: suspend (onLaunched: () -> Unit) -> Boolean,
        private val onGranted: () -> Unit,
    ) {
        private val inFlight = AtomicBoolean(false)

        val isInFlight: Boolean get() = inFlight.get()

        /** Runs [prompt] on scope, detached from the caller; never throws. */
        fun requestIfNeeded(scope: CoroutineScope): Job? = try {
            scope.launch { prompt() }
        } catch (t: Throwable) {
            null
        }

        /** Shows the dialog if [shouldPrompt] (at most one at a time) and waits for its answer. */
        suspend fun prompt(): Outcome {
            // Guard first: the checks below run for at most one caller at a time.
            if (!inFlight.compareAndSet(false, true)) return Outcome.SKIPPED
            try {
                val wanted = try {
                    shouldPrompt(sdkInt(), isGranted(), isAlreadyAsked(), activityResumed(), inFlight = false)
                } catch (t: Throwable) {
                    false
                }
                if (!wanted) return Outcome.SKIPPED
                val granted = showDialog {
                    try {
                        markAsked()
                    } catch (t: Throwable) {
                        Log.d(TAG, "asked flag not saved: ${t.javaClass.simpleName}")
                    }
                }
                if (!granted) return Outcome.DENIED
                try {
                    onGranted()
                } catch (t: Throwable) {
                    Log.d(TAG, "notification not refreshed: ${t.javaClass.simpleName}")
                }
                return Outcome.GRANTED
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.d(TAG, "permission prompt not shown: ${t.javaClass.simpleName}")
                return Outcome.FAILED
            } finally {
                inFlight.set(false)
            }
        }
    }

    private val context: Context get() = BridgeCoordinator.context

    private val machine: Machine by lazy {
        Machine(
            sdkInt = { Build.VERSION.SDK_INT },
            isGranted = {
                Build.VERSION.SDK_INT < MIN_SDK ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            },
            isAlreadyAsked = { prefs().getBoolean(PREF_ASKED, false) },
            markAsked = { prefs().edit { putBoolean(PREF_ASKED, true) } },
            activityResumed = {
                // A plain field read (no main-thread requirement); launchContract
                // re-checks it on the main thread right before launching.
                (AsukaModules.activity as? ComponentActivity)
                    ?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
            },
            showDialog = { onLaunched ->
                LocalImport.launchContract(
                    ActivityResultContracts.RequestPermission(),
                    Manifest.permission.POST_NOTIFICATIONS,
                    requireResumed = true,
                    onLaunched = onLaunched,
                )
            },
            onGranted = { MyGoMediaSessionService.instance?.refreshNotification() },
        )
    }

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Asks for POST_NOTIFICATIONS once when needed, detached from the caller (never blocks or throws). */
    fun requestIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT < MIN_SDK || machine.isInFlight) return
            machine.requestIfNeeded(PlayerController.background)
        } catch (t: Throwable) {
            Log.d(TAG, "permission prompt skipped: ${t.javaClass.simpleName}")
        }
    }
}
