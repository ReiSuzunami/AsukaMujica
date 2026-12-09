package mygo_core.player

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import mygo_core.runtime.VirtualSpawnManager

/**
 * Normal playback (no Listen Together room) with crossfade off: once the playing track reaches
 * 70% ([NextPreloadPolicy]), resolves the next track in play order and writes its first
 * [WARM_BYTES] into the audio cache under the exact key the next load reads
 * ([LoadContext.cacheKey]: plugin, track, quality, session generation), so the natural track
 * change starts from cache instead of a cold request.
 *
 * With crossfade on, [CrossfadeController]'s standby deck owns next-track preparation and this
 * stays idle (never two preloads). At most one warm runs; it is dropped on a track switch, a
 * queue or play-mode change that moves the next-up item, sign-out / removal of its plugin, and
 * every failure is silent (the active track is never touched). Offline, remote-mode, HLS/DASH
 * and virtual-relay tracks are skipped. Main thread only, except the warm itself (IO).
 */
@OptIn(UnstableApi::class)
internal class NextTrackWarmer(private val svc: MyGoMediaSessionService) {
    companion object {
        private const val TAG = "MyGoWarm"
        const val WARM_BYTES = 1L shl 20
        private const val WARM_TTL_MS = 120_000L
    }

    private data class Warmed(val cacheKey: String, val stream: TrackStream, val warmedAtMs: Long)

    /** The next item warmed (or skipped) for the current track; "" for none. */
    private var heldItemId = ""
    private var heldPluginId = ""
    @Volatile private var gen = 0L
    @Volatile private var writer: CacheWriter? = null
    @Volatile private var purgeKey = ""
    @Volatile private var warmed: Warmed? = null
    private var job: Job? = null
    private var wakeScheduled = false
    private val wake = Runnable { wakeScheduled = false; evaluate() }

    /** Re-checks the policy: drops a stale warm, arms the 70% wake, or starts the warm. */
    fun evaluate() {
        val ready = !svc.destroyed && svc.isPlayerInitialized()
        val cur = if (ready) svc.loader.current else null
        val enabled = cur != null && !svc.listen.active && svc.crossfade.crossfadeMs <= 0L &&
            svc.remotes.remote == null && !svc.loader.loading && !cur.track.remoteMode
        val duration = if (ready) svc.exo.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: cur?.track?.durationMs ?: 0L else 0L
        val decision = NextPreloadPolicy.decide(
            enabled = enabled,
            playing = ready && svc.exo.isPlaying && svc.status.desiredPlaying,
            durationMs = duration,
            positionMs = if (ready) svc.exo.currentPosition else 0L,
            nextItemId = NextPreloadPolicy.nextItemId(svc.pq.playOrder, svc.pq.currentItemId, svc.pq.repeatMode),
            heldItemId = heldItemId,
        )
        if (decision.dropHeld) cancel()
        when (val step = decision.step) {
            NextPreloadPolicy.Step.Idle -> cancelWake()
            is NextPreloadPolicy.Step.Wait -> scheduleWake(step.delayMs)
            is NextPreloadPolicy.Step.Start -> { cancelWake(); start(step.itemId, cur?.track?.pluginId.orEmpty()) }
        }
    }

    /** Drops the warm and its wake (track switch, seek, crossfade release). */
    fun cancel() {
        gen++
        writer?.cancel()
        job?.cancel(); job = null
        heldItemId = ""; heldPluginId = ""
        cancelWake()
    }

    /** Consumes the warmed [TrackStream] for [cacheKey] if still fresh; purges unconsumed/stale warm bytes so a later resolve never splices. */
    fun takeWarmed(cacheKey: String): TrackStream? {
        val cur = warmed ?: return null
        warmed = null
        if (cur.cacheKey == cacheKey && SystemClock.elapsedRealtime() - cur.warmedAtMs <= WARM_TTL_MS) return cur.stream
        PlayerController.background.launch { runCatching { AudioCache.get(svc).removeResource(cur.cacheKey) } }
        return null
    }

    /** Sign-out / plugin removal: drops a warm of [pluginId] and purges what it wrote. */
    fun cancelForPlugin(pluginId: String) {
        if (pluginId.isEmpty() || (heldPluginId != pluginId && warmed?.cacheKey?.startsWith("$pluginId|") != true)) return
        val key = purgeKey.ifEmpty { warmed?.cacheKey.orEmpty() }
        warmed = null
        cancel()
        if (key.isNotEmpty()) PlayerController.background.launch { runCatching { AudioCache.get(svc).removeResource(key) } }
    }

    fun cancelWake() {
        if (wakeScheduled) { svc.mainHandler.removeCallbacks(wake); wakeScheduled = false }
    }

    private fun scheduleWake(delayMs: Long) {
        cancelWake()
        wakeScheduled = true
        svc.mainHandler.postDelayed(wake, delayMs)
    }

    private fun start(itemId: String, currentPluginId: String) {
        val track = svc.pq.item(itemId) ?: return
        heldItemId = itemId; heldPluginId = track.pluginId
        // Nothing to warm (local file / not streamed by us), or a staged plugin swap needs a clean boundary.
        if (track.remoteMode || track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID ||
            BridgeCoordinator.pluginHasPendingSwap(track.pluginId) || BridgeCoordinator.pluginHasPendingSwap(currentPluginId)
        ) return
        val myGen = ++gen
        val live = { gen == myGen }
        job = PlayerController.background.launch {
            var token: String? = null
            var relay: Long? = null
            try {
                if (track.pluginId != currentPluginId) token = svc.sessions.retainAuxiliary(track.pluginId)
                if (!live()) return@launch
                val stream = svc.loader.resolveStreamForListen(track)
                relay = stream.relayInstanceId
                if (stream.adaptive || relay != null || !live()) return@launch
                val factory = StreamDataSources.upstreamFactory(svc, stream) as? CacheDataSource.Factory ?: return@launch
                val spec = DataSpec.Builder().setUri(stream.url).setKey(stream.cacheKey).setLength(WARM_BYTES).build()
                val w = CacheWriter(factory.createDataSource(), spec, null, null)
                purgeKey = stream.cacheKey
                warmed = Warmed(stream.cacheKey, stream, SystemClock.elapsedRealtime())
                writer = w
                if (!live()) return@launch
                w.cache()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.d(TAG, "next track not warmed: ${BridgeCoordinator.describeSanitized(t)}")
            } finally {
                if (live()) writer = null
                relay?.let { VirtualSpawnManager.releaseRelay(it) }
                svc.sessions.releaseAuxiliary(token)
            }
        }
    }
}
