package mygo_core.listen

import mygo_core.player.NextPreloadPolicy
import org.json.JSONObject

/** [NextPreloadPolicy] read off a room snapshot (pure JVM). */
object LtPreloadPlan {
    /** The room item an automatic advance plays next, or null (repeat-one, queue end, none). */
    fun nextItem(snap: LtWireSnapshot): LtWireItem? =
        NextPreloadPolicy.nextItemId(snap.playOrder, snap.currentItemId, snap.repeatMode)
            ?.let { id -> snap.items.firstOrNull { it.itemId == id } }

    /**
     * Milliseconds until the 70% point of the current track (0 once reached), or null when the
     * preload is not armed: not PLAYING with its blob (current loading not settled), paused, or an
     * unknown duration. Position is the room clock's, the same on both peers.
     */
    fun msUntilArmed(snap: LtWireSnapshot, roomNowMs: Long): Long? {
        if (snap.phase != LtPhase.PLAYING || snap.blob == null) return null
        val duration = snap.currentItem()?.durationMs ?: 0L
        return NextPreloadPolicy.msUntilArmed(duration, LtClockDrift.expectedPositionMs(snap, roomNowMs), !snap.paused)
    }

    /**
     * Whether a preload of [itemId] (blob [blobId], "" before it exists) is still wanted under
     * [snap]: it is next-up, or it just became current and has not been promoted yet.
     */
    fun keeps(snap: LtWireSnapshot, itemId: String, blobId: String): Boolean {
        if (itemId.isEmpty()) return false
        if (itemId == snap.currentItemId) {
            return snap.phase == LtPhase.PREPARING || (snap.phase == LtPhase.PLAYING && snap.blob?.blobId == blobId && blobId.isNotEmpty())
        }
        if (snap.phase == LtPhase.EMPTY || snap.phase == LtPhase.ENDED) return false
        return nextItem(snap)?.itemId == itemId
    }

    /** `source.preload` payload: the room item id and its blob descriptor only (§3.3). */
    fun announcePayload(itemId: String, meta: LtBlobMeta): JSONObject =
        JSONObject().put("itemId", itemId).put("blob", LtBlobMeta(meta.blobId, meta.length, meta.mime).toJson())

    fun parseAnnounce(payload: JSONObject): Pair<String, LtBlobMeta>? {
        val itemId = payload.optString("itemId")
        val meta = LtBlobMeta.fromJson(payload.optJSONObject("blob")) ?: return null
        if (itemId.isEmpty() || meta.length > LtBlobFiller.MAX_AUDIO_BLOB_BYTES) return null
        return itemId to meta
    }

    fun revokePayload(itemId: String, blobId: String): JSONObject =
        JSONObject().put("itemId", itemId).put("blobId", blobId)

    fun parseRevoke(payload: JSONObject): Pair<String, String>? {
        val itemId = payload.optString("itemId")
        val blobId = payload.optString("blobId")
        if (itemId.isEmpty() || (blobId.isNotEmpty() && !LtBlobMeta.isValidBlobId(blobId))) return null
        return itemId to blobId
    }
}

/**
 * Listen Together next-track preload (pure JVM; side effects through [Effects]). At most ONE
 * preload exists: a source fill [F] when this peer owns the next item, or a receiver pull [R] of
 * the blob the other peer announced with `source.preload`. Both peers derive the next item from
 * the same snapshot, so either side drops its half on its own the moment the next-up item changes;
 * promotion hands the fill / pull to the regular transfer when the item becomes current. Any
 * preload failure only drops the preload. Main thread only.
 */
internal class LtNextPreloader<F : Any, R : Any>(private val fx: Effects<F, R>) {
    interface Effects<F, R> {
        val localPeerId: String
        val connected: Boolean
        /** Calibrated room clock now, or null while it is not calibrated yet. */
        fun roomNowMs(): Long?
        /** True when no current-track audio transfer is still filling (preloads never compete with it). */
        fun currentSettled(): Boolean
        fun schedule(delayMs: Long)
        fun cancelSchedule()
        /** Starts filling [item]'s private track, or null when it cannot be preloaded. */
        fun startFill(item: LtWireItem): F?
        fun pluginOf(fill: F): String
        fun killFill(fill: F)
        fun announce(itemId: String, meta: LtBlobMeta)
        fun announceRevoke(itemId: String, blobId: String) {}
        /** Starts pulling [meta], or null when the pull could not start. */
        fun startPull(meta: LtBlobMeta): R?
        fun cancelPull(pull: R)
    }

    companion object {
        /** Re-check cadence while armed but waiting (clock calibration, current transfer). */
        const val RETRY_MS = 1_000L
    }

    private class Src<F>(val itemId: String, val fill: F) { var meta: LtBlobMeta? = null }
    private class Recv<R>(val itemId: String, val meta: LtBlobMeta) { var pull: R? = null }

    private var src: Src<F>? = null
    private var recv: Recv<R>? = null
    /** A next item whose preload failed or cannot run: not retried while it stays next-up. */
    private var skipped = ""

    val sourceItemId: String get() = src?.itemId.orEmpty()
    val sourceBlobId: String get() = src?.meta?.blobId.orEmpty()
    val receiverBlobId: String get() = recv?.meta?.blobId.orEmpty()
    val receiverStarted: Boolean get() = recv?.pull != null

    /** Every applied snapshot: drop what is no longer next-up, then (re)arm. */
    fun onSnapshot(snap: LtWireSnapshot) {
        src?.let { if (!LtPreloadPlan.keeps(snap, it.itemId, it.meta?.blobId.orEmpty())) dropSource() }
        recv?.let { if (!LtPreloadPlan.keeps(snap, it.itemId, it.meta.blobId)) dropReceiver() }
        if (skipped.isNotEmpty() && LtPreloadPlan.nextItem(snap)?.itemId != skipped) skipped = ""
        evaluate(snap)
    }

    /** Arms the 70% wake, or starts this peer's half of the preload once it is reached. */
    fun evaluate(snap: LtWireSnapshot) {
        fx.cancelSchedule()
        val next = LtPreloadPlan.nextItem(snap) ?: return
        val now = fx.roomNowMs()
        if (now == null) {
            if (snap.phase == LtPhase.PLAYING && !snap.paused) fx.schedule(RETRY_MS)
            return
        }
        val wait = LtPreloadPlan.msUntilArmed(snap, now) ?: return
        if (wait > 0L) { fx.schedule(wait); return }
        if (next.sourcePeer == fx.localPeerId) {
            if (src != null || skipped == next.itemId) return
            if (!fx.currentSettled()) { fx.schedule(RETRY_MS); return }
            dropReceiver()
            val fill = fx.startFill(next)
            if (fill == null) skipped = next.itemId else src = Src(next.itemId, fill)
            return
        }
        val r = recv ?: return
        if (r.pull != null || r.itemId != next.itemId || !fx.connected) return
        if (!fx.currentSettled()) { fx.schedule(RETRY_MS); return }
        r.pull = fx.startPull(r.meta)
        if (r.pull == null) recv = null
    }

    fun onFillReady(fill: F, meta: LtBlobMeta) {
        val s = src?.takeIf { it.fill === fill } ?: return
        s.meta = meta
        if (fx.connected) fx.announce(s.itemId, meta)
    }

    /** A preload fill failed (403, unsupported stream, I/O): drop it; the current track is untouched. */
    fun onFillFailed(fill: F) {
        val s = src?.takeIf { it.fill === fill } ?: return
        skipped = s.itemId
        dropSource()
    }

    /** `source.preload` from [fromPeer]: accepted only for the next-up item that peer owns. */
    fun onAnnounce(snap: LtWireSnapshot, fromPeer: String, itemId: String, meta: LtBlobMeta) {
        val next = LtPreloadPlan.nextItem(snap) ?: return
        if (next.itemId != itemId || fromPeer.isEmpty() || fromPeer == fx.localPeerId || next.sourcePeer != fromPeer) return
        if (recv?.meta?.blobId == meta.blobId) return
        dropReceiver()
        recv = Recv(itemId, meta)
        evaluate(snap)
    }

    /** Source promotion: the fill preloaded for [itemId], handed over (no longer owned here). */
    fun takeSource(itemId: String): F? {
        val s = src?.takeIf { it.itemId == itemId } ?: return null
        src = null
        return s.fill
    }

    /** Receiver promotion: the running pull of [blobId], handed over (an unstarted one is just dropped). */
    fun takeReceiver(blobId: String): R? {
        val r = recv?.takeIf { it.meta.blobId == blobId } ?: return null
        recv = null
        return r.pull
    }

    fun receiverPull(blobId: String): R? = recv?.takeIf { it.meta.blobId == blobId }?.pull

    /** The preload pull of [blobId] aborted (gone, transport, cap): drop it quietly. */
    fun onReceiverAborted(blobId: String) {
        if (recv?.meta?.blobId == blobId) dropReceiver()
    }

    /** Reconnected: re-announce a preload the other peer may have missed. */
    fun resend() {
        val s = src ?: return
        s.meta?.let { fx.announce(s.itemId, it) }
    }

    fun onPluginRevoked(pluginId: String) {
        val s = src ?: return
        if (pluginId.isNotEmpty() && fx.pluginOf(s.fill) == pluginId) {
            val itemId = s.itemId
            val blobId = s.meta?.blobId.orEmpty()
            skipped = itemId
            dropSource()
            if (blobId.isNotEmpty() && fx.connected) fx.announceRevoke(itemId, blobId)
        }
    }

    /** `source.preloadRevoke` from [fromPeer]: drop receiver preload sourced by that peer. */
    fun onRemoteRevoke(snap: LtWireSnapshot, fromPeer: String, itemId: String, blobId: String) {
        if (fromPeer.isEmpty() || fromPeer == fx.localPeerId) return
        val r = recv ?: return
        if (r.itemId != itemId || (blobId.isNotEmpty() && r.meta.blobId != blobId)) return
        if (snap.items.none { it.itemId == itemId && it.sourcePeer == fromPeer }) return
        dropReceiver()
    }

    /** The other peer left (host keeps playing alone): its announced blob is gone, this peer's own fill stays. */
    fun onPeerGone() = dropReceiver()

    /** Disconnect, room exit, queue end: nothing preloaded survives. */
    fun cancelAll() {
        dropSource(); dropReceiver(); skipped = ""
        fx.cancelSchedule()
    }

    private fun dropSource() {
        val s = src ?: return
        src = null
        fx.killFill(s.fill)
    }

    private fun dropReceiver() {
        val r = recv ?: return
        recv = null
        r.pull?.let { fx.cancelPull(it) }
    }
}
