package mygo_core.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import dev.asuka.AsukaModules
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.suspendCancellableCoroutine
import mygo_core.AudioOutputDevice
import mygo_core.runtime.BridgeCoordinator
import mygo_core.ui.AppVisibility

/** Pure JVM-testable audio output route classification and name sanitization. */
object AudioOutputLogic {
    const val KIND_SPEAKER = "speaker"
    const val KIND_WIRED = "wired"
    const val KIND_BLUETOOTH = "bluetooth"
    const val KIND_USB = "usb"
    const val KIND_HDMI = "hdmi"
    const val KIND_OTHER = "other"

    // AudioDeviceInfo.TYPE_* integer literals (so JVM tests run without Android framework jars).
    const val DEV_BUILTIN_EARPIECE = 1
    const val DEV_BUILTIN_SPEAKER = 2
    const val DEV_WIRED_HEADSET = 3
    const val DEV_WIRED_HEADPHONES = 4
    const val DEV_LINE_ANALOG = 5
    const val DEV_LINE_DIGITAL = 6
    const val DEV_BLUETOOTH_SCO = 7
    const val DEV_BLUETOOTH_A2DP = 8
    const val DEV_HDMI = 9
    const val DEV_HDMI_ARC = 10
    const val DEV_USB_DEVICE = 11
    const val DEV_USB_ACCESSORY = 12
    const val DEV_DOCK = 13
    const val DEV_AUX_LINE = 19
    const val DEV_USB_HEADSET = 22
    const val DEV_HEARING_AID = 23
    const val DEV_BLE_HEADSET = 26
    const val DEV_BLE_SPEAKER = 27
    const val DEV_HDMI_EARC = 29
    const val DEV_BLE_BROADCAST = 30

    // MediaRoute2Info.TYPE_* integer literals.
    const val ROUTE_BUILTIN_SPEAKER = 2
    const val ROUTE_WIRED_HEADSET = 3
    const val ROUTE_WIRED_HEADPHONES = 4
    const val ROUTE_BLUETOOTH_A2DP = 8
    const val ROUTE_HDMI = 9
    const val ROUTE_USB_DEVICE = 11
    const val ROUTE_USB_ACCESSORY = 12
    const val ROUTE_DOCK = 13
    const val ROUTE_USB_HEADSET = 22
    const val ROUTE_HEARING_AID = 23
    const val ROUTE_BLE_HEADSET = 26

    data class DeviceCandidate(val kind: String, val name: String)

    fun classifyAudioDeviceType(type: Int): String? = when (type) {
        DEV_BLUETOOTH_A2DP, DEV_BLE_HEADSET, DEV_BLE_SPEAKER, DEV_BLE_BROADCAST, DEV_HEARING_AID -> KIND_BLUETOOTH
        DEV_USB_HEADSET, DEV_USB_DEVICE, DEV_USB_ACCESSORY -> KIND_USB
        DEV_WIRED_HEADSET, DEV_WIRED_HEADPHONES -> KIND_WIRED
        DEV_HDMI, DEV_HDMI_ARC, DEV_HDMI_EARC -> KIND_HDMI
        DEV_LINE_ANALOG, DEV_LINE_DIGITAL, DEV_AUX_LINE, DEV_DOCK -> KIND_OTHER
        DEV_BUILTIN_SPEAKER -> KIND_SPEAKER
        // Ignore earpiece / SCO call-only / telephony / unknown internal sinks for music routing.
        else -> null
    }

    fun classifyMediaRouteType(type: Int): String = when (type) {
        ROUTE_BLUETOOTH_A2DP, ROUTE_BLE_HEADSET, ROUTE_HEARING_AID -> KIND_BLUETOOTH
        ROUTE_USB_HEADSET, ROUTE_USB_DEVICE, ROUTE_USB_ACCESSORY -> KIND_USB
        ROUTE_WIRED_HEADSET, ROUTE_WIRED_HEADPHONES -> KIND_WIRED
        ROUTE_HDMI -> KIND_HDMI
        ROUTE_BUILTIN_SPEAKER -> KIND_SPEAKER
        else -> KIND_OTHER
    }

    private fun priorityOf(kind: String): Int = when (kind) {
        KIND_BLUETOOTH -> 5
        KIND_USB -> 4
        KIND_WIRED -> 3
        KIND_HDMI -> 2
        KIND_OTHER -> 1
        else -> 0
    }

    /** Picks the highest-priority active output and strips redundant phone model names. */
    fun pickBest(candidates: List<DeviceCandidate>, deviceModel: String = ""): AudioOutputDevice {
        val chosen = candidates.maxByOrNull { priorityOf(it.kind) }
            ?: return AudioOutputDevice(kind = KIND_SPEAKER, name = "")
        val cleanName = sanitizeName(chosen.kind, chosen.name, deviceModel)
        return AudioOutputDevice(kind = chosen.kind, name = cleanName)
    }

    fun sanitizeName(kind: String, rawName: String, deviceModel: String = ""): String {
        if (kind == KIND_SPEAKER) return ""
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return ""
        if (deviceModel.isNotBlank() && trimmed.equals(deviceModel.trim(), ignoreCase = true)) return ""
        return trimmed
    }
}

/**
 * Observes the active Android media output route (with zero Bluetooth/runtime permissions)
 * and opens the native System Media Output Switcher with OEM-safe fallbacks.
 */
internal object AudioOutputController {
    private const val TAG = "MyGoAudioOutput"
    private const val ACTION_SYSTEMUI_MEDIA_OUTPUT = "com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG"
    private const val ACTION_SETTINGS_PANEL_MEDIA_OUTPUT = "com.android.settings.panel.action.MEDIA_OUTPUT"
    private const val EXTRA_PACKAGE_NAME = "package_name"
    private const val EXTRA_PANEL_PACKAGE_NAME = "com.android.settings.panel.extra.PACKAGE_NAME"

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(AudioOutputDevice) -> Unit>()

    @Volatile
    private var lastDevice = AudioOutputDevice(kind = AudioOutputLogic.KIND_SPEAKER, name = "")
    private var hooksInstalled = false
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var routeCallback: Any? = null
    private var transferCallback: Any? = null
    private var controllerCallback: Any? = null

    private val visibilityListener: (Boolean) -> Unit = { foreground ->
        if (foreground) refresh()
    }

    fun currentDevice(): AudioOutputDevice {
        val ctx = resolveContext() ?: return lastDevice
        val resolved = queryActiveOutput(ctx)
        lastDevice = resolved
        return resolved
    }

    suspend fun watch(onDevice: (AudioOutputDevice) -> Unit) {
        val initial = currentDevice()
        main.post { onDevice(initial) }
        listeners.add(onDevice)
        main.post { ensureHooks() }
        try {
            suspendCancellableCoroutine<Unit> { }
        } finally {
            listeners.remove(onDevice)
            main.post { releaseHooksIfIdle() }
        }
    }

    /**
     * Opens the system Media Output Switcher (API 34+ MediaRouter2 -> API 31-33 SystemUI
     * dialog -> API 30 Media Output panel -> Volume/Bluetooth settings fallback).
     */
    fun openSwitcher(): Boolean {
        val activity = currentActivity()
        val ctx: Context = activity ?: resolveContext() ?: return false
        val opened = openSystemSwitcher(ctx, activity)
        if (opened) {
            main.postDelayed({ refresh() }, 350L)
            main.postDelayed({ refresh() }, 1200L)
        }
        return opened
    }

    private fun openSystemSwitcher(ctx: Context, activity: Activity?): Boolean {
        // Tier 1: Official Android 14+ MediaRouter2.showSystemOutputSwitcher() (requires foreground Activity).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hostCtx: Context = activity ?: ctx
            val shown = runCatching {
                MediaRouter2.getInstance(hostCtx).showSystemOutputSwitcher()
            }.onFailure {
                Log.d(TAG, "MediaRouter2.showSystemOutputSwitcher failed: ${it.javaClass.simpleName}")
            }.getOrDefault(false)
            if (shown) return true
        }

        // Tier 2: Android 11-13 (and OEM fallback when MediaRouter2 returns false) SystemUI dialog.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (trySystemUiMediaOutputBroadcast(ctx)) return true
            if (tryMediaOutputPanel(ctx, activity)) return true
        }

        // Tier 3: System Volume panel (API 29+) or Bluetooth settings fallback.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val vol = Intent(Settings.Panel.ACTION_VOLUME)
            if (tryStartActivity(ctx, activity, vol)) return true
        }
        return tryStartActivity(ctx, activity, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun trySystemUiMediaOutputBroadcast(ctx: Context): Boolean = runCatching {
        val intent = Intent(ACTION_SYSTEMUI_MEDIA_OUTPUT)
            .setPackage("com.android.systemui")
            .putExtra(EXTRA_PACKAGE_NAME, ctx.packageName)
        @Suppress("DEPRECATION")
        val receivers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.packageManager.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            ctx.packageManager.queryBroadcastReceivers(intent, 0)
        }
        if (receivers.isEmpty()) return false
        ctx.sendBroadcast(intent)
        true
    }.getOrDefault(false)

    private fun tryMediaOutputPanel(ctx: Context, activity: Activity?): Boolean {
        val intent = Intent(ACTION_SETTINGS_PANEL_MEDIA_OUTPUT)
            .putExtra(EXTRA_PANEL_PACKAGE_NAME, ctx.packageName)
        return tryStartActivity(ctx, activity, intent)
    }

    private fun tryStartActivity(ctx: Context, activity: Activity?, intent: Intent): Boolean = runCatching {
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        @Suppress("DEPRECATION")
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            ctx.packageManager.resolveActivity(intent, 0)
        }
        if (resolved == null) return false
        (activity ?: ctx).startActivity(intent)
        true
    }.onFailure {
        Log.d(TAG, "fallback switcher intent failed: ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    // ---- live observation ---------------------------------------------------------------

    private fun ensureHooks() {
        if (hooksInstalled || listeners.isEmpty()) return
        val ctx = resolveContext() ?: return
        hooksInstalled = true
        AppVisibility.addListener(visibilityListener)

        val am = ctx.getSystemService(AudioManager::class.java)
        if (am != null) {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
            }
            audioDeviceCallback = cb
            runCatching { am.registerAudioDeviceCallback(cb, main) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            registerRouter2Callbacks(ctx)
        }
        refresh()
    }

    private fun releaseHooksIfIdle() {
        if (!hooksInstalled || listeners.isNotEmpty()) return
        hooksInstalled = false
        AppVisibility.removeListener(visibilityListener)

        val ctx = resolveContext()
        val am = ctx?.getSystemService(AudioManager::class.java)
        audioDeviceCallback?.let { cb -> runCatching { am?.unregisterAudioDeviceCallback(cb) } }
        audioDeviceCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ctx != null) {
            unregisterRouter2Callbacks(ctx)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun registerRouter2Callbacks(ctx: Context) {
        runCatching {
            val router = MediaRouter2.getInstance(ctx)
            val exec = java.util.concurrent.Executor { r -> main.post(r) }
            val rcb = object : MediaRouter2.RouteCallback() {
                override fun onRoutesUpdated(routes: MutableList<MediaRoute2Info>) = refresh()
            }
            val tcb = object : MediaRouter2.TransferCallback() {
                override fun onTransfer(
                    oldController: MediaRouter2.RoutingController,
                    newController: MediaRouter2.RoutingController,
                ) = refresh()

                override fun onStop(controller: MediaRouter2.RoutingController) = refresh()
            }
            val ccb = object : MediaRouter2.ControllerCallback() {
                override fun onControllerUpdated(controller: MediaRouter2.RoutingController) = refresh()
            }
            routeCallback = rcb
            transferCallback = tcb
            controllerCallback = ccb
            val emptyPref = RouteDiscoveryPreference.Builder(emptyList(), false).build()
            router.registerRouteCallback(exec, rcb, emptyPref)
            router.registerTransferCallback(exec, tcb)
            router.registerControllerCallback(exec, ccb)
        }.onFailure {
            Log.d(TAG, "MediaRouter2 callbacks unavailable: ${it.javaClass.simpleName}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun unregisterRouter2Callbacks(ctx: Context) {
        runCatching {
            val router = MediaRouter2.getInstance(ctx)
            (routeCallback as? MediaRouter2.RouteCallback)?.let { router.unregisterRouteCallback(it) }
            (transferCallback as? MediaRouter2.TransferCallback)?.let { router.unregisterTransferCallback(it) }
            (controllerCallback as? MediaRouter2.ControllerCallback)?.let { router.unregisterControllerCallback(it) }
        }
        routeCallback = null
        transferCallback = null
        controllerCallback = null
    }

    private fun refresh() {
        val ctx = resolveContext() ?: return
        val next = queryActiveOutput(ctx)
        if (next == lastDevice) return
        lastDevice = next
        for (l in listeners) main.post { l(next) }
    }

    private fun queryActiveOutput(ctx: Context): AudioOutputDevice {
        val model = Build.MODEL.orEmpty()
        val am = ctx.getSystemService(AudioManager::class.java)

        // API 33+: authoritative active media route(s) for USAGE_MEDIA / CONTENT_TYPE_MUSIC.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && am != null) {
            val active = runCatching {
                val attrs = PlatformAudioAttributes.Builder()
                    .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                    .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                am.getAudioDevicesForAttributes(attrs)
            }.getOrNull().orEmpty()
            val mapped = mapAudioDevices(active)
            if (mapped.isNotEmpty()) return AudioOutputLogic.pickBest(mapped, model)
        }

        // API 30+: MediaRouter2 system controller selected routes reflect active output switcher choices.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val routes = runCatching {
                MediaRouter2.getInstance(ctx).systemController.selectedRoutes
            }.getOrNull().orEmpty()
            val mapped = routes.map { route ->
                AudioOutputLogic.DeviceCandidate(
                    AudioOutputLogic.classifyMediaRouteType(route.type),
                    route.name?.toString().orEmpty(),
                )
            }
            if (mapped.isNotEmpty()) return AudioOutputLogic.pickBest(mapped, model)
        }

        // API 24-29 fallback: enumerate connected output AudioDeviceInfo.
        val all = runCatching { am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty() }.getOrDefault(emptyArray())
        return AudioOutputLogic.pickBest(mapAudioDevices(all.asIterable()), model)
    }

    private fun mapAudioDevices(devices: Iterable<AudioDeviceInfo>): List<AudioOutputLogic.DeviceCandidate> =
        devices.mapNotNull { info ->
            AudioOutputLogic.classifyAudioDeviceType(info.type)?.let { kind ->
                AudioOutputLogic.DeviceCandidate(kind, info.productName?.toString().orEmpty())
            }
        }

    private fun resolveContext(): Context? =
        runCatching { BridgeCoordinator.context }.getOrNull() ?: currentActivity()?.applicationContext

    private fun currentActivity(): Activity? = try {
        AsukaModules.activity?.takeUnless { it.isFinishing || it.isDestroyed }
    } catch (_: Throwable) {
        null
    }
}
