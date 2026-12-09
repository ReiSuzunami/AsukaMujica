package mygo_core.listen

import mygo_core.player.PlayQueue
import java.util.UUID

/**
 * Pure-JVM authoritative room sequencer owned by the host peer (spec §5.1, §5.2, §5.4).
 * All queue and transport intents from both host and guest pass through the exact same
 * serialized handlers, preventing duplicate-ID collisions in PlayQueue.withIds(), shuffle
 * auto-play skipping, concurrent next() double-advances, and read_only bypasses.
 */
class LtSequencer(
    val pq: PlayQueue = PlayQueue(),
    private val newItemId: () -> String = { "r_" + UUID.randomUUID().toString().replace("-", "").take(12) },
) {
    companion object {
        const val MAX_QUEUE_SIZE = 200
    }

    var rev: Long = 0L; private set
    var playRev: Long = 0L; private set
    var seekSeq: Long = 0L; private set
    var phase: String = LtPhase.EMPTY; private set
    var guestPolicy: String = LtGuestPolicy.FULL; private set
    var paused: Boolean = true; private set
    var positionMs: Long = 0L; private set
    var positionAtMonoMs: Long = 0L; private set
    var blob: LtBlobMeta? = null; private set

    private val itemsById = LinkedHashMap<String, LtWireItem>()

    fun snapshot(): LtWireSnapshot = LtWireSnapshot(
        rev = rev,
        playRev = playRev,
        seekSeq = seekSeq,
        phase = phase,
        guestPolicy = guestPolicy,
        currentItemId = pq.currentItemId,
        paused = paused,
        positionMs = positionMs,
        positionAtMonoMs = positionAtMonoMs,
        repeatMode = pq.repeatMode,
        shuffle = pq.shuffle,
        playOrder = pq.playOrder,
        blob = blob,
        items = pq.tracks.mapNotNull { itemsById[it.itemId] },
    )

    private fun checkGuestWrite(fromGuest: Boolean): String? =
        if (fromGuest && guestPolicy == LtGuestPolicy.READ_ONLY) LtGuestPolicy.READ_ONLY else null

    private fun sanitizeBatch(rawItems: List<LtWireItem>): Pair<List<LtWireItem>, Int> {
        val seen = HashSet<String>(pq.size + rawItems.size)
        for (t in pq.tracks) seen.add(t.itemId)
        val unique = ArrayList<LtWireItem>(rawItems.size)
        for (item in rawItems) {
            val id = item.itemId.trim().ifEmpty { newItemId() }
            if (seen.add(id)) unique.add(if (id == item.itemId) item else item.copy(itemId = id))
        }
        val capacity = (MAX_QUEUE_SIZE - pq.size).coerceAtLeast(0)
        val accepted = unique.take(capacity)
        return accepted to (unique.size - accepted.size).coerceAtLeast(0)
    }

    fun commitAppend(rawItems: List<LtWireItem>, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        val prePhase = phase
        val (accepted, truncated) = sanitizeBatch(rawItems)
        if (accepted.isEmpty()) {
            return LtCommitResult(ok = true, acceptedIds = emptyList(), truncated = truncated, snapshot = snapshot())
        }
        val addedIds = accepted.map { it.itemId }
        for (item in accepted) itemsById[item.itemId] = item
        pq.append(accepted.map { it.toDisplayQueueTrack() })
        rev++
        if (prePhase == LtPhase.EMPTY || prePhase == LtPhase.ENDED) {
            val firstId = addedIds.first()
            pinFirstOfBatchInPlayOrder(addedIds)
            enterPreparing(firstId, roomNowMs)
        }
        return LtCommitResult(ok = true, acceptedIds = addedIds, truncated = truncated, snapshot = snapshot())
    }

    fun commitEnqueueNext(rawItem: LtWireItem, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        val prePhase = phase
        val (accepted, truncated) = sanitizeBatch(listOf(rawItem))
        if (accepted.isEmpty()) {
            return LtCommitResult(ok = true, acceptedIds = emptyList(), truncated = truncated, snapshot = snapshot())
        }
        val item = accepted.single()
        itemsById[item.itemId] = item
        pq.enqueueNext(item.toDisplayQueueTrack())
        rev++
        if (prePhase == LtPhase.EMPTY || prePhase == LtPhase.ENDED) enterPreparing(item.itemId, roomNowMs)
        return LtCommitResult(ok = true, acceptedIds = listOf(item.itemId), snapshot = snapshot())
    }

    fun commitPick(rawItem: LtWireItem, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        val existing = pq.item(rawItem.itemId)
        val targetId: String
        val acceptedIds: List<String>
        if (existing != null) {
            targetId = existing.itemId
            acceptedIds = emptyList()
        } else {
            val (accepted, truncated) = sanitizeBatch(listOf(rawItem))
            if (accepted.isEmpty()) {
                return LtCommitResult(ok = false, errorCode = "queue_full", truncated = truncated, snapshot = snapshot())
            }
            val item = accepted.single()
            itemsById[item.itemId] = item
            pq.enqueueNext(item.toDisplayQueueTrack())
            targetId = item.itemId
            acceptedIds = listOf(item.itemId)
        }
        rev++
        enterPreparing(targetId, roomNowMs)
        return LtCommitResult(ok = true, acceptedIds = acceptedIds, snapshot = snapshot())
    }

    /**
     * Seeds a fresh host room with the track that was playing privately, keeping its
     * position and paused state so room entry continues the song instead of restarting it.
     */
    fun seedInitial(item: LtWireItem, positionMs: Long, paused: Boolean, nowMonoMs: Long): LtWireSnapshot =
        seedQueue(listOf(item), listOf(item.itemId), item.itemId, pq.repeatMode, pq.shuffle, positionMs, paused, nowMonoMs)

    /**
     * Seeds a fresh host room with the host's private queue: display order, play order, play
     * mode and current entry kept (deduplicated and capped like an append), current entry at
     * [positionMs] with [paused] kept. An empty seed leaves the room EMPTY.
     */
    fun seedQueue(
        rawItems: List<LtWireItem>,
        playOrder: List<String>,
        currentItemId: String,
        repeatMode: String,
        shuffle: Boolean,
        positionMs: Long,
        paused: Boolean,
        nowMonoMs: Long,
    ): LtWireSnapshot {
        itemsById.clear(); pq.set(emptyList(), 0)
        val (items, _) = sanitizeBatch(rawItems)
        for (item in items) itemsById[item.itemId] = item
        pq.set(items.map { it.toDisplayQueueTrack() }, items.indexOfFirst { it.itemId == currentItemId }.coerceAtLeast(0))
        pq.setRepeat(repeatMode); pq.setShuffle(shuffle)
        val ids = items.mapTo(HashSet()) { it.itemId }
        val order = playOrder.filter { it in ids }.distinct()
        if (order.size == items.size) pq.restoreOrderForRoom(order)
        rev = 1L; playRev = 1L; blob = null; positionAtMonoMs = nowMonoMs
        if (items.isEmpty()) { phase = LtPhase.EMPTY; this.paused = true; this.positionMs = 0L; return snapshot() }
        phase = LtPhase.PREPARING
        this.positionMs = if (pq.currentItemId == currentItemId) positionMs.coerceAtLeast(0L) else 0L
        this.paused = paused || pq.currentItemId != currentItemId
        return snapshot()
    }

    private fun enterPreparing(targetId: String, roomNowMs: Long) {
        pq.moveTo(targetId)
        pq.resetErrors()
        playRev = rev
        phase = LtPhase.PREPARING
        paused = false
        positionMs = 0L
        positionAtMonoMs = roomNowMs
        blob = null
    }

    private fun pinFirstOfBatchInPlayOrder(addedIds: List<String>) {
        if (addedIds.size <= 1 || !pq.shuffle) return
        val firstId = addedIds.first()
        val addedSet = addedIds.toHashSet()
        val order = pq.playOrder.toMutableList()
        val firstBatchIdx = order.indexOfFirst { it in addedSet }
        val curPosOfFirst = order.indexOf(firstId)
        if (firstBatchIdx >= 0 && curPosOfFirst > firstBatchIdx) {
            order.removeAt(curPosOfFirst)
            order.add(firstBatchIdx, firstId)
            pq.restoreOrderForRoom(order)
        }
    }

    fun commitRemove(itemId: String, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        val rem = pq.remove(itemId) ?: return LtCommitResult(ok = false, errorCode = "not_found", snapshot = snapshot())
        itemsById.remove(itemId)
        rev++
        if (rem.removedCurrent) {
            blob = null; positionMs = 0L; positionAtMonoMs = roomNowMs; playRev = rev
            when {
                rem.newCurrentItemId.isEmpty() -> { phase = LtPhase.EMPTY; paused = true }
                rem.endOfQueue -> { phase = LtPhase.ENDED; paused = true }
                else -> phase = LtPhase.PREPARING
            }
        }
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitClear(fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        pq.set(emptyList(), 0); itemsById.clear(); rev++; playRev = rev
        phase = LtPhase.EMPTY; paused = true; positionMs = 0L; positionAtMonoMs = roomNowMs; blob = null
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitPlayItem(itemId: String, expectedPlayRev: Long? = null, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        if (pq.indexOf(itemId) < 0) return LtCommitResult(ok = false, errorCode = "not_found", snapshot = snapshot())
        rev++
        enterPreparing(itemId, roomNowMs)
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitPlay(expectedPlayRev: Long?, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        if (phase == LtPhase.EMPTY || pq.currentItemId.isEmpty()) return LtCommitResult(ok = true, snapshot = snapshot())
        rev++
        if (phase == LtPhase.ENDED) {
            enterPreparing(pq.currentItemId, roomNowMs)
        } else {
            if (!paused) return LtCommitResult(ok = true, snapshot = snapshot())
            paused = false; positionAtMonoMs = roomNowMs
        }
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitPause(expectedPlayRev: Long?, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        if (paused) return LtCommitResult(ok = true, snapshot = snapshot())
        positionMs = LtClockDrift.expectedPositionMs(snapshot(), roomNowMs)
        positionAtMonoMs = roomNowMs; paused = true; rev++
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSeek(expectedPlayRev: Long?, targetPosMs: Long, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        if (phase != LtPhase.PLAYING && !(phase == LtPhase.PREPARING && paused)) return LtCommitResult(ok = true, snapshot = snapshot())
        positionMs = targetPosMs.coerceAtLeast(0L); positionAtMonoMs = roomNowMs; seekSeq++; rev++
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSkipNext(expectedPlayRev: Long? = null, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        val next = pq.next(auto = false) ?: return LtCommitResult(ok = true, snapshot = snapshot())
        rev++
        enterPreparing(next, roomNowMs)
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSkipPrev(expectedPlayRev: Long? = null, fromGuest: Boolean, roomNowMs: Long): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (expectedPlayRev != null && expectedPlayRev != playRev) return LtCommitResult(ok = true, snapshot = snapshot())
        val curPos = LtClockDrift.expectedPositionMs(snapshot(), roomNowMs)
        if (phase == LtPhase.PLAYING && curPos > 3_000L) {
            positionMs = 0L; positionAtMonoMs = roomNowMs; seekSeq++; rev++
            return LtCommitResult(ok = true, snapshot = snapshot())
        }
        val prev = pq.previous()
        if (prev != null) {
            rev++; enterPreparing(prev, roomNowMs)
            return LtCommitResult(ok = true, snapshot = snapshot())
        }
        positionMs = 0L; positionAtMonoMs = roomNowMs; seekSeq++; rev++
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSetRepeat(mode: String, fromGuest: Boolean): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (pq.setRepeat(mode)) rev++
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSetShuffle(enabled: Boolean, fromGuest: Boolean): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        if (pq.shuffle != enabled) { pq.setShuffle(enabled); rev++ }
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSetPlayMode(shuffle: Boolean, repeatMode: String, fromGuest: Boolean): LtCommitResult {
        checkGuestWrite(fromGuest)?.let { return LtCommitResult(ok = false, errorCode = it) }
        val repChanged = pq.setRepeat(repeatMode)
        val shufChanged = pq.shuffle != shuffle
        if (shufChanged) pq.setShuffle(shuffle)
        if (repChanged || shufChanged) rev++
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun commitSetGuestPolicy(policy: String, fromGuest: Boolean): LtCommitResult {
        if (fromGuest) return LtCommitResult(ok = false, errorCode = "host_only")
        val norm = LtGuestPolicy.normalize(policy)
        if (norm != guestPolicy) { guestPolicy = norm; rev++ }
        return LtCommitResult(ok = true, snapshot = snapshot())
    }

    fun onTrackEnded(expectedPlayRev: Long, roomNowMs: Long, fromGuest: Boolean = false): LtWireSnapshot? {
        if (phase != LtPhase.PLAYING || expectedPlayRev != playRev) return null
        if (fromGuest) {
            if (guestPolicy == LtGuestPolicy.READ_ONLY) return null
            val expected = LtClockDrift.expectedPositionMs(snapshot(), roomNowMs)
            val dur = itemsById[pq.currentItemId]?.durationMs ?: 0L
            if (dur > 15_000L && expected + 10_000L < dur) return null
            if (dur <= 15_000L && (roomNowMs - positionAtMonoMs) < 2_000L) return null
        }
        val next = pq.next(auto = true)
        rev++
        return when {
            next == null -> {
                phase = LtPhase.ENDED; paused = true; positionMs = 0L; positionAtMonoMs = roomNowMs; snapshot()
            }
            next == pq.currentItemId -> {
                playRev = rev; positionMs = 0L; positionAtMonoMs = roomNowMs; paused = false; snapshot()
            }
            else -> {
                enterPreparing(next, roomNowMs); snapshot()
            }
        }
    }

    fun onSourceReady(senderPeer: String, itemId: String, forPlayRev: Long, readyBlob: LtBlobMeta, roomNowMs: Long): LtWireSnapshot? {
        if (phase != LtPhase.PREPARING || pq.currentItemId != itemId || playRev != forPlayRev) return null
        if (itemsById[itemId]?.sourcePeer != senderPeer) return null
        pq.resetErrors(); blob = readyBlob; phase = LtPhase.PLAYING; positionAtMonoMs = roomNowMs; rev++
        return snapshot()
    }

    fun onSourceExtras(senderPeer: String, itemId: String, forPlayRev: Long, artBlobId: String, lyricsBlobId: String): LtWireSnapshot? {
        if (phase != LtPhase.PLAYING || pq.currentItemId != itemId || playRev != forPlayRev) return null
        if (itemsById[itemId]?.sourcePeer != senderPeer) return null
        val cur = blob ?: return null
        val art = artBlobId.takeIf { LtBlobMeta.isValidBlobId(it) } ?: cur.artBlobId
        val lyr = lyricsBlobId.takeIf { LtBlobMeta.isValidBlobId(it) } ?: cur.lyricsBlobId
        if (art == cur.artBlobId && lyr == cur.lyricsBlobId) return null
        blob = cur.copy(artBlobId = art, lyricsBlobId = lyr); rev++
        return snapshot()
    }

    fun onSourceFailed(senderPeer: String, itemId: String, forPlayRev: Long, roomNowMs: Long): LtWireSnapshot? {
        if ((phase != LtPhase.PREPARING && phase != LtPhase.PLAYING) || pq.currentItemId != itemId || playRev != forPlayRev) return null
        if (itemsById[itemId]?.sourcePeer != senderPeer) return null
        val next = if (pq.recordAutoFailure()) pq.nextAfterFailure() else null
        rev++; playRev = rev; positionMs = 0L; positionAtMonoMs = roomNowMs; blob = null
        if (next == null) { phase = LtPhase.ENDED; paused = true } else { pq.moveTo(next); phase = LtPhase.PREPARING }
        return snapshot()
    }

    fun onSourceReplaceBlob(
        senderPeer: String,
        itemId: String,
        forPlayRev: Long,
        oldBlobId: String,
        newBlob: LtBlobMeta,
        roomNowMs: Long,
    ): LtWireSnapshot? {
        if (phase != LtPhase.PLAYING || pq.currentItemId != itemId || playRev != forPlayRev) return null
        if (itemsById[itemId]?.sourcePeer != senderPeer) return null
        if (blob?.blobId != oldBlobId || newBlob.blobId == oldBlobId) return null
        positionMs = LtClockDrift.expectedPositionMs(snapshot(), roomNowMs)
        positionAtMonoMs = roomNowMs; rev++; playRev = rev; blob = newBlob
        return snapshot()
    }
}
