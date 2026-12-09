package mygo_core.listen

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import mygo_core.QueueTrack
import mygo_core.player.LoadReason
import mygo_core.player.MyGoMediaSessionService
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.TrackDownloader

/**
 * Seamless active-track handoff for Listen Together room entry/exit.
 *
 * On create the private track keeps playing as the room's first item (same position, same
 * paused state); on a user-initiated leave while that seeded item is still current, the restored
 * private queue resumes at the live room position instead of jumping back. Main thread only.
 *
 * Artwork (§3.3): the private cover path is carried across both directions so the UI never drops
 * to the fallback while the loader re-resolves. It is a local file path for this device's UI only:
 * it never enters a wire message or the persisted queue, and it is dropped as soon as the current
 * item is another one.
 */
@OptIn(UnstableApi::class)
internal class LtSeamlessHandoff(private val svc: MyGoMediaSessionService) {
    /** The private track captured right before the §5.3 entry barrier. */
    data class Origin(val track: QueueTrack, val positionMs: Long, val wasPlaying: Boolean, val artPath: String)

    companion object {
        const val NEAR_END_MS = 3_000L
        /** The size the player resolves covers at ([mygo_core.player.PlaybackStreamResolver]): same cache key, same file. */
        const val ART_PX = 600L

        fun originKey(track: QueueTrack): String = "${track.pluginId}|${track.trackId}"

        /** (seedPositionMs, seedPaused): a track within its last 3s restarts paused at 0. */
        fun seedPlan(durationMs: Long, positionMs: Long, wasPlaying: Boolean): Pair<Long, Boolean> {
            val nearEnd = durationMs > NEAR_END_MS && positionMs >= durationMs - NEAR_END_MS
            return if (nearEnd) 0L to true else positionMs.coerceAtLeast(0L) to !wasPlaying
        }
    }

    var seededOriginKey = ""; private set
    var seededRoomItemId = ""; private set
    private var seededArtPath = ""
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
        carryItemId = ""; carryArtPath = ""
        val track = svc.pq.current() ?: return null
        if (track.remoteMode) return null
        // A known HLS/DASH stream cannot be carried into a room (it would end it at once): start empty.
        if (svc.loader.current?.takeIf { it.track.itemId == track.itemId }?.adaptive == true) return null
        val playing = svc.isPlayerInitialized() && svc.exo.playWhenReady
        // Cold start before the first play: no loader entry yet, but the UI's cover is already on disk.
        val art = shownArtwork(track.itemId).ifEmpty { cachedArtwork(track) }
        carryItemId = track.itemId; carryArtPath = art
        return Origin(track, svc.currentPosition().coerceAtLeast(0L), playing, art)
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

    /** Seeds [seq] with [origin] as room item [roomItemId]; the caller broadcasts + applies the snapshot. */
    fun seed(seq: LtSequencer, origin: Origin, roomItemId: String, localPeerId: String, nowMonoMs: Long): LtWireSnapshot {
        val (pos, paused) = seedPlan(origin.track.durationMs, origin.positionMs, origin.wasPlaying)
        seededOriginKey = originKey(origin.track); seededRoomItemId = roomItemId; seededArtPath = origin.artPath
        carryItemId = ""; carryArtPath = ""
        svc.status.resumeAt(pos)
        return seq.seedInitial(LtWireItem.sanitize(origin.track, roomItemId, localPeerId), pos, paused, nowMonoMs)
    }

    /** Exit decision captured before room state is cleared (§5.3 order stays intact). */
    data class ExitPlan(val sameSeeded: Boolean, val livePosMs: Long, val wasRoomPlaying: Boolean)

    /** sameSeeded: a manual leave while the room is still on the item seeded from the private queue. */
    fun planExit(userInitiated: Boolean, endedError: String, snap: LtWireSnapshot, localMutedPause: Boolean): ExitPlan {
        val same = userInitiated && endedError.isEmpty() && seededOriginKey.isNotEmpty() &&
            snap.currentItemId == seededRoomItemId && (snap.phase == LtPhase.PLAYING || snap.phase == LtPhase.PREPARING)
        val livePos = if (!same) 0L else if (snap.phase == LtPhase.PREPARING) snap.positionMs.coerceAtLeast(0L) else svc.currentPosition().coerceAtLeast(0L)
        return ExitPlan(same, livePos, !snap.paused && !localMutedPause)
    }

    /**
     * After the private queue is re-hydrated: continue the seeded track at the live room position
     * when the restored current entry is the same song. The persisted file is not rewritten here.
     */
    fun finishExit(plan: ExitPlan) {
        val restored = svc.pq.current()
        val sameOrigin = restored != null && originKey(restored) == seededOriginKey
        carryItemId = restored?.itemId.orEmpty()
        carryArtPath = restored?.let { cachedArtwork(it).ifEmpty { if (sameOrigin) seededArtPath else "" } }.orEmpty()
        if (plan.sameSeeded && sameOrigin) {
            svc.status.resumeAt(plan.livePosMs)
            if (plan.wasRoomPlaying) { svc.status.wantPlaying(true); svc.loader.load(restored.itemId, plan.livePosMs, LoadReason.USER) }
        }
        seededOriginKey = ""; seededRoomItemId = ""; seededArtPath = ""
    }
}
