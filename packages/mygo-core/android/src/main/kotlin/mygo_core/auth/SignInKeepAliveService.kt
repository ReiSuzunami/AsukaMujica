package mygo_core.auth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import mygo_core.runtime.buildHostLaunchPendingIntent

/**
 * Short-lived foreground service (`shortService` on Android 14+) active ONLY
 * while a sign-in session is running/prompting. Keeps the process out of
 * Android 14-16's Cached Apps Freezer and preserves background network polling
 * while the user switches to a music app, Gallery, or SMS to scan a login QR
 * code or read a verification code.
 */
class SignInKeepAliveService : Service() {
    companion object {
        private const val TAG = "MyGoSignInFGS"
        private const val CHANNEL_ID = "mygo_sign_in"
        private const val NOTIF_ID = 1002

        private val main = Handler(Looper.getMainLooper())

        // Main thread only.
        /** A startForegroundService was issued and the service has not stopped since. */
        private var started = false
        /** The live instance (between its first onStartCommand and onDestroy). */
        private var instance: SignInKeepAliveService? = null

        /**
         * Brings the keep-alive in line with the sign-in sessions, on the main
         * thread (calls from racing threads may arrive out of order, so the
         * live [AuthManager.hasActiveSignIn] decides, not [active]).
         *
         * Never stopService(): a start still queued must reach onStartCommand and
         * its startForeground first (else ForegroundServiceDidNotStartInTime).
         * A service in the foreground stops itself here; a start still pending
         * enters the foreground, finds no active sign-in, and stops itself.
         */
        @Suppress("UNUSED_PARAMETER")
        fun sync(context: Context, active: Boolean) {
            val appCtx = context.applicationContext
            main.post { reconcile(appCtx) }
        }

        private fun reconcile(appCtx: Context) {
            if (AuthManager.hasActiveSignIn()) {
                if (started) return
                started = true
                try {
                    ContextCompat.startForegroundService(appCtx, Intent(appCtx, SignInKeepAliveService::class.java))
                } catch (t: Throwable) {
                    // E.g. ForegroundServiceStartNotAllowedException from the background.
                    started = false
                    Log.w(TAG, "keep-alive not started: ${t.javaClass.simpleName}")
                }
                return
            }
            val svc = instance ?: return
            if (svc.inForeground) svc.stopSelfSafe()
        }
    }

    /** startForeground succeeded and the service has not left the foreground since (main thread). */
    private var inForeground = false
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        lastStartId = startId
        started = true
        // Enter the foreground first (the startForegroundService contract), then
        // stop at once when no sign-in is active any more (a fast-failing one).
        inForeground = try {
            enterForeground()
            true
        } catch (t: Throwable) {
            // The OS refused the foreground service: never crash the app over it.
            Log.w(TAG, "startForeground refused: ${t.javaClass.simpleName}")
            false
        }
        if (!inForeground || !AuthManager.hasActiveSignIn()) stopSelfSafe()
        return START_NOT_STICKY
    }

    /** Android 14+ (API 34+): the shortService time limit. */
    @Suppress("OVERRIDE_DEPRECATION") // API 34+ shortService timeout callback
    override fun onTimeout(startId: Int) {
        onShortServiceTimeout()
    }

    /** Android 15+ (API 35): the shortService time limit. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        onShortServiceTimeout()
    }

    /**
     * The shortService ceiling: leave the foreground and stop before the
     * system's timeout ANR. A later sign-in (any plugin's) starts it afresh.
     */
    private fun onShortServiceTimeout() {
        Log.i(TAG, "shortService time limit reached")
        stopSelfSafe()
    }

    /**
     * Leaves the foreground and stops, unless a newer start is still queued
     * (stopSelfResult(lastStartId) refuses then): that start's onStartCommand
     * enters the foreground and decides again.
     */
    private fun stopSelfSafe() {
        inForeground = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        val stopped = try {
            stopSelfResult(lastStartId)
        } catch (_: Throwable) {
            true
        }
        if (stopped) started = false
    }

    override fun onDestroy() {
        inForeground = false
        if (instance === this) instance = null
        started = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun enterForeground() {
        ensureChannel()
        val pending = buildHostLaunchPendingIntent(this)
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("AsukaMujica")
            .setContentText("Waiting for sign-in…")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply { if (pending != null) setContentIntent(pending) }
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sign-In Session",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps QR and web sign-in polling alive while switching apps"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }
}
