package mygo_core.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import mygo_core.QueueSnapshot
import mygo_core.QueueTrack

/**
 * The queue edits behind [MyGoMediaSessionService]'s queue commands (each
 * documented there): [PlayQueue] changes, persisted, re-synced to a remote
 * device and published, and the load (or stop) a change of the current entry
 * calls for. Main thread only; owns no state: every field it changes is
 * changed through its owner's methods.
 */
internal class PlaybackQueueCommands(private val svc: MyGoMediaSessionService) {
    private val pq get() = svc.pq
    private val status get() = svc.status
    private val loader get() = svc.loader
    private val remotes get() = svc.remotes
    private val publisher get() = svc.publisher

    fun setQueue(tracks: List<QueueTrack>, startIndex: Int, quality: String): Deferred<Unit> {
        if (svc.listen.active) {
            throw IllegalStateException("setQueueAndPlay is blocked during Listen Together; use enqueueNext/append/pick")
        }
        if (quality.isNotBlank()) pq.quality = quality
        val start = pq.set(tracks, startIndex)
        status.resumeAt(0L)
        publisher.persist(immediate = true, positionMs = 0L)
        if (start.isEmpty()) {
            svc.stopAll()
            return CompletableDeferred(Unit)
        }
        status.wantPlaying(true)
        return loader.load(start, 0L, LoadReason.USER)
    }

    fun enqueueNext(track: QueueTrack): QueueTrack {
        if (svc.listen.active) {
            throw IllegalStateException("enqueueNext must use PlayerController suspend room path during Listen Together")
        }
        publisher.ensureHydrated()
        val added = pq.enqueueNext(track)
        svc.crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        remotes.syncRemoteQueue()
        publisher.publish()
        return added
    }

    fun insertAt(track: QueueTrack, index: Int): QueueTrack {
        if (svc.listen.active) {
            throw IllegalStateException("insertIntoQueue is blocked during Listen Together")
        }
        publisher.ensureHydrated()
        val added = pq.insertAt(track, index)
        svc.crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        remotes.syncRemoteQueue()
        publisher.publish()
        return added
    }

    fun append(tracks: List<QueueTrack>): List<QueueTrack> {
        if (svc.listen.active) {
            throw IllegalStateException("append must use PlayerController suspend room path during Listen Together")
        }
        publisher.ensureHydrated()
        val added = pq.append(tracks)
        svc.crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        remotes.syncRemoteQueue()
        publisher.publish()
        return added
    }

    fun remove(itemId: String): Deferred<Unit>? {
        if (svc.listen.active) return svc.listen.onUserRemove(itemId)
        val r = pq.remove(itemId) ?: return null
        svc.crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        if (!r.removedCurrent) {
            remotes.syncRemoteQueue()
            publisher.publish()
            return CompletableDeferred(Unit)
        }
        if (r.newCurrentItemId.isEmpty() || r.endOfQueue) {
            svc.stopAll()
            status.resumeAt(0L)
            publisher.persist(immediate = true, positionMs = 0L)
            publisher.publish()
            return CompletableDeferred(Unit)
        }
        val active = loader.current != null || loader.loadJob?.isActive == true
        if (!active) {
            status.resumeAt(0L)
            publisher.persist(immediate = true, positionMs = 0L)
            publisher.publish()
            return CompletableDeferred(Unit)
        }
        return loader.load(r.newCurrentItemId, 0L, LoadReason.USER)
    }

    fun playItem(itemId: String): Deferred<Unit>? {
        if (svc.listen.active) return svc.listen.onUserPlayItem(itemId)
        if (pq.indexOf(itemId) < 0) return null
        status.wantPlaying(true)
        pq.resetErrors()
        return loader.load(itemId, 0L, LoadReason.USER)
    }

    fun stepQueue(delta: Int, itemId: String): String? {
        if (svc.listen.active) return svc.listen.onUserStepQueue(delta, itemId)
        publisher.ensureHydrated()
        // Loaded, or a load of the current entry in flight: selecting it again restarts nothing.
        val settled = loader.current != null || loader.loadJob?.isActive == true
        return when (val step = pq.step(delta, itemId, settled)) {
            PlayQueue.Step.NotQueued -> null
            PlayQueue.Step.Boundary -> ""
            is PlayQueue.Step.Stay -> step.itemId
            is PlayQueue.Step.Load -> {
                pq.resetErrors()
                loader.load(step.itemId, 0L, LoadReason.USER)
                step.itemId
            }
        }
    }

    fun queueSnapshot(): QueueSnapshot {
        publisher.ensureHydrated()
        return if (svc.listen.active) svc.listen.decorateQueue(pq.snapshot()) else pq.snapshot()
    }

    fun setQuality(quality: String) {
        val q = quality.trim()
        if (q.isEmpty() || q == pq.quality) return
        pq.quality = q
        svc.crossfade.onSeekOrQueueChanged()
        publisher.persist(immediate = true)
        publisher.publish()
    }
}
