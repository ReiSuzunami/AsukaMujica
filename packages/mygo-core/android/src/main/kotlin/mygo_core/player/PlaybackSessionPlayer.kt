package mygo_core.player

import android.os.Bundle
import android.os.Handler
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.Deferred

private const val TAG = "MyGoPlayer"

/** How long a user pause during onPlaybackResumption keeps swallowing Media3's play() after it. */
private const val RESUMPTION_PLAY_WINDOW_MS = 1_000L

/**
 * What [QueuePlayer] and [SessionCallback] reach of [MyGoMediaSessionService]
 * (main thread only): the queue, a few read-only facts of the playback state,
 * and the service's commands. No mutable field of the service is exposed.
 */
internal interface SessionPlayerHost {
    val queue: PlayQueue
    val resumption: ResumptionGate
    val mainHandler: Handler
    /** A track is loaded (locally or on a remote device). */
    val hasCurrent: Boolean
    val currentArtworkPath: String
    /** The player failed on the current track: play() resolves it afresh. */
    val playerErrored: Boolean
    val remoteActive: Boolean
    val listenActive: Boolean get() = false
    val listenReadOnly: Boolean get() = false
    fun ensureHydrated()
    fun currentPosition(): Long
    /** The listener wants playback (onPlaybackResumption). */
    fun desirePlaying()
    /** The load in flight, else a user load of itemId from positionMs. */
    fun activeLoadOr(itemId: String, positionMs: Long): Deferred<Unit>
    /** The player's first media item, when it holds one. */
    fun firstMediaItem(): MediaItem?
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun skipNext()
    fun skipPrev()
    fun stopAll()
    fun setRepeatMode(mode: String)
    fun setShuffle(enabled: Boolean)
    fun toggleLikeFromNotification(): Boolean
    fun cyclePlayModeFromNotification()
}

/** [SessionPlayerHost] over the service's internal commands and its collaborators. */
@OptIn(UnstableApi::class)
internal class ServiceSessionPlayerHost(private val svc: MyGoMediaSessionService) : SessionPlayerHost {
    override val queue get() = svc.pq
    override val resumption get() = svc.resumption
    override val mainHandler get() = svc.mainHandler
    override val hasCurrent get() = svc.loader.current != null
    override val currentArtworkPath get() = svc.loader.current?.artworkPath.orEmpty()
    override val playerErrored get() = svc.loader.playerErrored
    override val remoteActive get() = svc.remotes.remote != null
    override val listenActive get() = svc.listen.active
    override val listenReadOnly get() = svc.listen.isGuestReadOnly()
    override fun ensureHydrated() = svc.publisher.ensureHydrated()
    override fun currentPosition() = svc.currentPosition()
    override fun desirePlaying() = svc.status.wantPlaying(true)
    override fun activeLoadOr(itemId: String, positionMs: Long): Deferred<Unit> =
        svc.loader.loadJob?.takeIf { it.isActive } ?: svc.loader.load(itemId, positionMs, LoadReason.USER)
    override fun firstMediaItem(): MediaItem? = if (svc.exo.mediaItemCount > 0) svc.exo.getMediaItemAt(0) else null
    override fun play() = svc.play()
    override fun pause() = svc.pause()
    override fun seekTo(positionMs: Long) = svc.seekTo(positionMs)
    override fun skipNext() { svc.skipNext() }
    override fun skipPrev() { svc.skipPrev() }
    override fun stopAll() { svc.stopAll() }
    override fun setRepeatMode(mode: String) = svc.setRepeatMode(mode)
    override fun setShuffle(enabled: Boolean) = svc.setShuffle(enabled)
    override fun toggleLikeFromNotification(): Boolean = svc.likeController.toggleFromNotification()
    override fun cyclePlayModeFromNotification() = svc.likeController.cyclePlayModeFromNotification()
}

// ---- session callback ----------------------------------------------------------------------

@OptIn(UnstableApi::class)
internal class SessionCallback(private val host: SessionPlayerHost) : MediaSession.Callback {
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (!MyGoMediaSessionService.controllerAllowed(controller.isTrusted, controller.uid, Process.myUid())) {
            Log.i(TAG, "refused media controller ${controller.packageName} (uid ${controller.uid})")
            return MediaSession.ConnectionResult.reject()
        }
        val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
            .add(NotificationLikeController.TOGGLE_LIKE_COMMAND)
            .add(NotificationLikeController.CYCLE_PLAY_MODE_COMMAND)
            .build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(sessionCommands)
            .build()
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        return when (customCommand.customAction) {
            NotificationLikeLogic.ACTION_TOGGLE_LIKE -> {
                val accepted = host.toggleLikeFromNotification()
                val code = if (accepted) SessionResult.RESULT_SUCCESS else SessionError.ERROR_INVALID_STATE
                Futures.immediateFuture(SessionResult(code))
            }
            NotificationPlayModeLogic.ACTION_CYCLE_PLAY_MODE -> {
                host.cyclePlayModeFromNotification()
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    /**
     * A play request with nothing loaded (a media button after the process
     * died, or after stop): the hydrated queue, a fresh stream() for its
     * current entry, at its position. The service plays it itself; the item
     * handed back only describes it (setMediaItems from the session is ignored).
     */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        host.ensureHydrated()
        val track = host.queue.current()
            ?: return Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))
        val position = host.currentPosition()
        val described = MediaItem.Builder()
            .setMediaId(track.itemId)
            .setMediaMetadata(trackMetadata(track, host.currentArtworkPath))
            .build()
        if (!isForPlayback) {
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(described), 0, position))
        }
        if (host.remoteActive || host.listenActive) {
            // A remote device or Listen Together room owns playback: route play through the service.
            host.play()
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(listOf(described), 0, C.TIME_UNSET))
        }
        host.desirePlaying()
        host.resumption.begin()
        val job = host.activeLoadOr(track.itemId, position)
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        job.invokeOnCompletion { cause ->
            host.mainHandler.post {
                // A pause meanwhile: the play() Media3 sends once this completes is swallowed.
                val swallowEpoch = host.resumption.finish()
                if (swallowEpoch > 0L) {
                    host.mainHandler.postDelayed({ host.resumption.expire(swallowEpoch) }, RESUMPTION_PLAY_WINDOW_MS)
                }
                if (cause != null) {
                    future.setException(cause)
                } else {
                    val item = host.firstMediaItem() ?: described
                    future.set(MediaSession.MediaItemsWithStartPosition(listOf(item), 0, C.TIME_UNSET))
                }
            }
        }
        return future
    }
}

// ---- session-facing player ---------------------------------------------------------------

/**
 * The player the MediaSession (notification, lockscreen, Bluetooth, Android
 * Auto) sees: ExoPlayer, plus next/previous over the service's play order
 * (as far as it really goes, or around with repeat), the service's repeat
 * and shuffle (set by any controller, never on the inner player), and
 * play / pause / stop through the service. The queue is the service's:
 * controllers' media item edits are ignored.
 *
 * (Listeners are tracked by hand, never by Kotlin `by` delegation of
 * Player.Listener, which drops its Java default methods: KT-18324.)
 */
@OptIn(UnstableApi::class)
internal class QueuePlayer(player: Player, private val host: SessionPlayerHost) : ForwardingPlayer(player) {
    private val pq get() = host.queue
    private val listeners = ArrayList<Player.Listener>()
    private var lastCommands: Player.Commands? = null

    init {
        // Re-assert augmented queue commands right after ExoPlayer's own command broadcast.
        player.addListener(object : Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                host.mainHandler.post { refreshCommands(force = true) }
            }
        })
    }

    private fun queueCommands(): Player.Commands = Player.Commands.Builder().apply {
        if (!host.listenReadOnly) {
            if (pq.hasNext()) addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            if (pq.hasPrevious()) add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            if (pq.hasPrevious() || host.hasCurrent) add(Player.COMMAND_SEEK_TO_PREVIOUS)
            add(Player.COMMAND_SET_REPEAT_MODE)
            add(Player.COMMAND_SET_SHUFFLE_MODE)
        }
        add(Player.COMMAND_PLAY_PAUSE)
    }.build()

    /**
     * ExoPlayer's commands with next / previous answered by the queue, and
     * without COMMAND_CHANGE_MEDIA_ITEMS: a controller can't edit the
     * single-item player behind [PlayQueue]'s back.
     */
    fun augment(c: Player.Commands): Player.Commands =
        c.buildUpon()
            .removeAll(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
            )
            .apply {
                if (host.listenActive) {
                    remove(Player.COMMAND_STOP)
                    remove(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
                    remove(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                }
                if (host.listenReadOnly) {
                    remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    remove(Player.COMMAND_SEEK_BACK)
                    remove(Player.COMMAND_SEEK_FORWARD)
                    remove(Player.COMMAND_SET_REPEAT_MODE)
                    remove(Player.COMMAND_SET_SHUFFLE_MODE)
                }
            }
            .addAll(queueCommands())
            .build()

    override fun getAvailableCommands(): Player.Commands = augment(super.getAvailableCommands())

    override fun isCommandAvailable(command: Int): Boolean = getAvailableCommands().contains(command)

    /** Tells the session when the queue's next/previous availability changed. */
    fun refreshCommands(force: Boolean = false) {
        val now = getAvailableCommands()
        if (!force && now == lastCommands) return
        lastCommands = now
        for (l in listeners.toList()) l.onAvailableCommandsChanged(now)
    }

    override fun hasNextMediaItem(): Boolean = pq.hasNext()
    override fun hasPreviousMediaItem(): Boolean = pq.hasPrevious()

    override fun seekToNext() { host.skipNext() }
    override fun seekToNextMediaItem() { host.skipNext() }
    override fun seekToPrevious() { host.skipPrev() }
    override fun seekToPreviousMediaItem() { host.skipPrev() }

    override fun seekTo(positionMs: Long) = host.seekTo(positionMs)

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (host.listenActive) host.seekTo(positionMs) else super.seekTo(mediaItemIndex, positionMs)
    }

    override fun seekToDefaultPosition() {
        if (host.listenActive) host.seekTo(0L) else super.seekToDefaultPosition()
    }

    override fun seekToDefaultPosition(mediaItemIndex: Int) {
        if (host.listenActive) host.seekTo(0L) else super.seekToDefaultPosition(mediaItemIndex)
    }

    override fun seekForward() {
        if (host.listenActive) host.seekTo(currentPosition + seekForwardIncrement) else super.seekForward()
    }

    override fun seekBack() {
        if (host.listenActive) host.seekTo((currentPosition - seekBackIncrement).coerceAtLeast(0L)) else super.seekBack()
    }

    /** A controller's play: unless it is the one Media3 sends after a resumption the user paused. */
    override fun play() {
        if (!host.resumption.allowSessionPlay()) {
            Log.d(TAG, "kept the pause made while playback resumed")
            return
        }
        host.play()
    }

    override fun pause() = host.pause()

    /**
     * A controller's prepare: never re-opens a source that failed (its downloaded track's folder
     * reference is already released); the play that follows resolves it afresh.
     */
    override fun prepare() {
        if (host.playerErrored) return
        super.prepare()
    }

    override fun stop() {
        if (host.listenActive) host.pause() else host.stopAll()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) play() else pause()
    }

    // ---- repeat & shuffle: the service's ----

    override fun getRepeatMode(): Int = MyGoMediaSessionService.repeatToPlayer(pq.repeatMode)

    override fun setRepeatMode(repeatMode: Int) {
        host.setRepeatMode(MyGoMediaSessionService.repeatFromPlayer(repeatMode))
    }

    override fun getShuffleModeEnabled(): Boolean = pq.shuffle

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        host.setShuffle(shuffleModeEnabled)
    }

    fun repeatModeChanged() {
        val mode = getRepeatMode()
        val events = Player.Events(FlagSet.Builder().add(Player.EVENT_REPEAT_MODE_CHANGED).build())
        for (l in listeners.toList()) {
            l.onRepeatModeChanged(mode)
            l.onEvents(this, events)
        }
        refreshCommands(force = true)
    }

    fun shuffleModeChanged() {
        val enabled = pq.shuffle
        val events = Player.Events(FlagSet.Builder().add(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED).build())
        for (l in listeners.toList()) {
            l.onShuffleModeEnabledChanged(enabled)
            l.onEvents(this, events)
        }
        refreshCommands(force = true)
    }

    private fun ignoreItems(what: String) {
        Log.d(TAG, "ignored a controller's $what: the queue is the service's")
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>) = ignoreItems("setMediaItems")
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) = ignoreItems("setMediaItems")
    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) =
        ignoreItems("setMediaItems")
    override fun setMediaItem(mediaItem: MediaItem) = ignoreItems("setMediaItem")
    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) = ignoreItems("setMediaItem")
    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) = ignoreItems("setMediaItem")
    override fun addMediaItem(mediaItem: MediaItem) = ignoreItems("addMediaItem")
    override fun addMediaItem(index: Int, mediaItem: MediaItem) = ignoreItems("addMediaItem")
    override fun addMediaItems(mediaItems: MutableList<MediaItem>) = ignoreItems("addMediaItems")
    override fun addMediaItems(index: Int, mediaItems: MutableList<MediaItem>) = ignoreItems("addMediaItems")
    override fun moveMediaItem(currentIndex: Int, newIndex: Int) = ignoreItems("moveMediaItem")
    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = ignoreItems("moveMediaItems")
    override fun replaceMediaItem(index: Int, mediaItem: MediaItem) = ignoreItems("replaceMediaItem")
    override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: MutableList<MediaItem>) =
        ignoreItems("replaceMediaItems")
    override fun removeMediaItem(index: Int) = ignoreItems("removeMediaItem")
    override fun removeMediaItems(fromIndex: Int, toIndex: Int) = ignoreItems("removeMediaItems")
    override fun clearMediaItems() = ignoreItems("clearMediaItems")

    override fun addListener(listener: Player.Listener) {
        if (listeners.none { it === listener }) listeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        listeners.removeAll { it === listener }
        super.removeListener(listener)
    }
}

/**
 * The placeholder a track's [MediaItem] (metadata only) is shown with while
 * its stream() resolves: it never finishes preparing, so the player stays
 * buffering with a non-empty timeline (no period is ever created).
 */
@OptIn(UnstableApi::class)
internal class PendingMediaSource(private val item: MediaItem) : BaseMediaSource() {
    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) = Unit

    override fun maybeThrowSourceInfoRefreshError() = Unit

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        throw IllegalStateException("a pending track has no media period")

    override fun releasePeriod(mediaPeriod: MediaPeriod) = Unit

    override fun releaseSourceInternal() = Unit
}
