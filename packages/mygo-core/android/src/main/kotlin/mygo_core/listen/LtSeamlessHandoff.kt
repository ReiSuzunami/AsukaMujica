package mygo_core.listen

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import mygo_core.QueueTrack
import mygo_core.player.LoadReason
import mygo_core.player.MyGoMediaSessionService
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader
import java.io.File

/**
 * Seamless queue handoff for Listen Together room entry/exit.
 *
 * On create the host's private queue becomes the room queue and its current track keeps playing
 * (same position, same paused state). On exit the private queue comes back with the last shared
 * track as its current entry when this device can play it: its own track (inserted before the
 * restored current entry when that queue lacks it) or the same song already in that queue. A
 * track streamed from the other peer is never replayed from room blobs after the leave. Main
 * thread only.
 *
 * Artwork (§3.3): the private cover path is carried across both directions so the UI never drops
 * to the fallback while the loader re-resolves. It is a local file path for this device's UI only:
 * it never enters a wire message or the persisted queue, and it is dropped as soon as the current
 * item is another one.
 */
@OptIn(UnstableApi::class)
internal class LtSeamlessHandoff(private val svc: MyGoMediaSessionService) {
    /** The private queue captured right before the §5.3 entry barrier; [track] is its current entry. */
    data class Origin(
        val track: QueueTrack,
        val positionMs: Long,
        val wasPlaying: Boolean,
        val artPath: String,
        val tracks: List<QueueTrack>,
        val playOrder: List<String>,
        val repeatMode: String,
        val shuffle: Boolean,
        /** The current entry when it is a known HLS/DASH stream (a room cannot carry it), else "". */
        val adaptiveItemId: String,
    )

    /** A seeded room: the snapshot to broadcast + apply, and the private track behind each item. */
    data class Seeded(val snapshot: LtWireSnapshot, val entries: List<LtQueueHandoff.SeedEntry>)

    companion object {
        /** The size the player resolves covers at ([mygo_core.player.PlaybackStreamResolver]): same cache key, same file. */
        const val ART_PX = 600L
    }

    var seededRoomItemId = ""; private set
    private var seededArtPath = ""
    /** Maps seeded roomItemId -> original private queue itemId so duplicate tracks restore to the exact occurrence. */
    private val seededPrivateIds = HashMap<String, String>()
    /** The item whose cover a stopAll()/re-hydration must not blank (the private one on entry, the restored one after a leave). */
    private var carryItemId = ""
    private var carryArtPath = ""

    /**
     * Local-only artwork for [itemId] while the loader has none (never sent on the wire): the
     * seeded room item's in a room, else the carried item's. Asked about any other item, the
     * carry is dropped at once (a track change never inherits it).
     */
    fun artworkFor(itemId: String, inRoom: Boolean): String = when {
        itemId.isEmpty() -> ""
        inRoom && itemId == seededRoomItemId -> seededArtPath
        itemId == carryItemId -> carryArtPath
        else -> { carryItemId = ""; carryArtPath = ""; "" }
    }

    fun capture(): Origin? {
        carryItemId = ""; carryArtPath = ""; seededPrivateIds.clear()
        val track = svc.pq.current() ?: return null
        // A known HLS/DASH stream cannot be carried into a room (it would end it at once).
        val adaptive = svc.loader.current?.takeIf { it.track.itemId == track.itemId }?.adaptive == true
        val playing = svc.isPlayerInitialized() && svc.exo.playWhenReady
        // Cold start before the first play: no loader entry yet, but the UI's cover is already on disk.
        val art = shownArtwork(track.itemId).ifEmpty { cachedArtwork(track) }
        if (!track.remoteMode && !adaptive) { carryItemId = track.itemId; carryArtPath = art }
        return Origin(
            track, svc.currentPosition().coerceAtLeast(0L), playing, art,
            svc.pq.tracks, svc.pq.playOrder, svc.pq.repeatMode, svc.pq.shuffle, if (adaptive) track.itemId else "",
        )
    }

    /** Before the exit's stopAll(): the room item's cover stays until the restored item's takes over. */
    fun beginExit() {
        val cur = svc.pq.current() ?: return
        val art = shownArtwork(cur.itemId).ifEmpty { artworkFor(cur.itemId, inRoom = true) }
        carryItemId = cur.itemId; carryArtPath = art
    }

    private fun shownArtwork(itemId: String): String =
        svc.loader.current?.takeIf { it.track.itemId == itemId }?.artworkPath.orEmpty()

    /** The cover already cached on this device for track, or "" (a file check, never a fetch). */
    private fun cachedArtwork(track: QueueTrack): String = when {
        track.pluginId == TrackDownloader.OFFLINE_PLUGIN_ID -> TrackDownloader.offlineArtworkFor(track.trackId)
        track.artworkUrl.isBlank() -> ""
        else -> BridgeCoordinator.cachedArtworkFor(track.pluginId, track.artworkUrl, ART_PX)
    }

    /** Seeds [seq] with the [origin] queue (null when none of it can be carried); the caller broadcasts + applies. */
    fun seed(seq: LtSequencer, origin: Origin, localPeerId: String, nowMonoMs: Long, newId: () -> String): Seeded? {
        val carryable = { t: QueueTrack -> !t.remoteMode && t.itemId != origin.adaptiveItemId }
        val plan = LtQueueHandoff.planSeed(origin.tracks, origin.playOrder, origin.track.itemId, carryable, newId) ?: return null
        val cur = plan.current.track
        val (pos, paused) = if (plan.currentIsOrigin) LtQueueHandoff.seedPlan(cur.durationMs, origin.positionMs, origin.wasPlaying) else 0L to true
        seededRoomItemId = plan.currentRoomItemId
        seededArtPath = if (plan.currentIsOrigin) origin.artPath else cachedArtwork(cur)
        seededPrivateIds.clear()
        for (e in plan.entries) seededPrivateIds[e.roomItemId] = e.track.itemId
        carryItemId = ""; carryArtPath = ""
        svc.status.resumeAt(pos)
        val items = plan.entries.map { LtWireItem.sanitize(it.track, it.roomItemId, localPeerId) }
        val snap = seq.seedQueue(items, plan.playOrder, plan.currentRoomItemId, origin.repeatMode, origin.shuffle, pos, paused, nowMonoMs)
        return Seeded(snap, plan.entries)
    }

    /** Exit decision captured before room state is cleared (§5.3 order stays intact). */
    data class ExitPlan(val exit: LtQueueHandoff.Exit, val local: QueueTrack?, val preferredItemId: String = "")

    /** [localTrack]: this device's private track behind the room's current item, if it sourced it. */
    fun planExit(userInitiated: Boolean, endedError: String, snap: LtWireSnapshot, localMutedPause: Boolean, localTrack: QueueTrack?): ExitPlan {
        val pos = svc.currentPosition().coerceAtLeast(0L)
        val localPlaying = svc.isPlayerInitialized() && svc.exo.isPlaying && svc.loader.current?.track?.itemId == snap.currentItemId
        val exit = LtQueueHandoff.planExit(snap, pos, userInitiated && endedError.isEmpty(), localMutedPause, localPlaying)
        val preferred = seededPrivateIds[snap.currentItemId].orEmpty()
        return ExitPlan(exit, localTrack?.takeIf { exit.meta != null && !it.remoteMode }, preferred)
    }

    /**
     * After the private queue is re-hydrated (gate open): make the last shared track current when
     * this device can play it, at the room position, playing on only per [ExitPlan]; persisted.
     */
    fun finishExit(plan: ExitPlan) {
        val exitArt = carryArtPath.takeIf { it.isNotEmpty() && File(it).exists() }.orEmpty()
        val pq = svc.pq
        val idx = LtQueueHandoff.findKept(pq.tracks, pq.currentItemId, plan.local, plan.exit.meta, plan.preferredItemId)
        val kept = when {
            idx >= 0 -> pq.tracks[idx].also { pq.moveTo(it.itemId) }
            plan.local != null -> pq.insertAsCurrent(plan.local.copy(itemId = ""))
            else -> null
        }
        val restored = pq.current()
        carryItemId = restored?.itemId.orEmpty()
        carryArtPath = restored?.let { cachedArtwork(it).ifEmpty { if (it.itemId == kept?.itemId) exitArt else "" } }.orEmpty()
        if (kept != null) {
            val pos = plan.exit.positionMs
            svc.status.resumeAt(pos); svc.publisher.persist(immediate = true, positionMs = pos)
            if (plan.exit.playing) { svc.status.wantPlaying(true); svc.loader.load(kept.itemId, pos, LoadReason.USER) }
        }
        seededRoomItemId = ""; seededArtPath = ""; seededPrivateIds.clear()
    }
}
