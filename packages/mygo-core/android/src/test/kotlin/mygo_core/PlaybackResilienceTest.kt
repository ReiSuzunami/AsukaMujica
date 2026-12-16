package mygo_core

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import mygo_core.player.CrossfadePolicy
import mygo_core.player.MyGoMediaSessionService
import mygo_core.player.PendingRecoveryState
import mygo_core.player.PlaybackStatus
import mygo_core.player.RemotePollPolicy
import mygo_core.player.StreamRecoveryPolicy
import mygo_core.player.resolveHydratedPosition
import mygo_core.player.wakeModeForTrack
import mygo_core.runtime.EngineLifecycle
import mygo_core.runtime.NetworkChangeGate
import mygo_core.runtime.TrackDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for Batch 2/3 background efficiency, resilience, and keep-alive policies (S5–S9). */
class PlaybackResilienceTest {
    @Test
    fun hydratedPositionPrefersMatchingLightweightCheckpointOnly() {
        assertEquals(42_000L, resolveHydratedPosition("item1", 7L, 10_000L, "item1", 7L, 42_000L))
        assertEquals(10_000L, resolveHydratedPosition("item2", 7L, 10_000L, "item1", 7L, 42_000L))
        assertEquals(10_000L, resolveHydratedPosition("item1", 8L, 10_000L, "item1", 7L, 42_000L))
        assertEquals(10_000L, resolveHydratedPosition("item1", 7L, 10_000L, "item1", 7L, -1L))
        assertEquals(0L, resolveHydratedPosition("", 0L, -5L, "", 0L, 42_000L))
    }

    @Test
    fun backgroundCrossfadeSchedulesExactSingleShotWakesWithoutSpinning() {
        assertEquals(
            223_000L,
            CrossfadePolicy.nextWakeDelayMs(
                crossfadeMs = 4_000L, durationMs = 240_000L, positionMs = 10_000L,
                playing = true, remoteMode = false, hasNextTrack = true,
                preloadStarted = false, standbyReady = false,
            ),
        )
        assertNull(
            CrossfadePolicy.nextWakeDelayMs(
                crossfadeMs = 4_000L, durationMs = 240_000L, positionMs = 234_000L,
                playing = true, remoteMode = false, hasNextTrack = true,
                preloadStarted = true, standbyReady = false,
            ),
        )
        assertEquals(
            1_500L,
            CrossfadePolicy.nextWakeDelayMs(
                crossfadeMs = 4_000L, durationMs = 240_000L, positionMs = 234_500L,
                playing = true, remoteMode = false, hasNextTrack = true,
                preloadStarted = true, standbyReady = true,
            ),
        )
        assertNull(CrossfadePolicy.nextWakeDelayMs(0L, 240_000L, 10_000L, true, false, true, false, false))
        assertNull(CrossfadePolicy.nextWakeDelayMs(4_000L, 10_000L, 1_000L, true, false, true, false, false))
        assertNull(CrossfadePolicy.nextWakeDelayMs(4_000L, 240_000L, 10_000L, true, true, true, false, false))
    }

    @Test
    fun remotePollPolicyThrottlesBackgroundAndStopsAfterIdleCap() {
        assertEquals(RemotePollPolicy.FG_PLAYING_MS, RemotePollPolicy.nextDelayMs(playing = true, foreground = true, bgPausedElapsedMs = 0L))
        assertEquals(RemotePollPolicy.BG_PLAYING_MS, RemotePollPolicy.nextDelayMs(playing = true, foreground = false, bgPausedElapsedMs = 0L))
        assertEquals(RemotePollPolicy.FG_PAUSED_MS, RemotePollPolicy.nextDelayMs(playing = false, foreground = true, bgPausedElapsedMs = 0L))
        assertEquals(RemotePollPolicy.BG_PAUSED_MS, RemotePollPolicy.nextDelayMs(playing = false, foreground = false, bgPausedElapsedMs = 60_000L))
        assertNull(RemotePollPolicy.nextDelayMs(playing = false, foreground = false, bgPausedElapsedMs = RemotePollPolicy.MAX_BG_PAUSED_MS))
    }

    @Test
    fun onTaskRemovedStopsPausedRemoteAndIdleLocalServices() {
        assertTrue(MyGoMediaSessionService.keepAliveOnTaskRemoved(true, true, false, 0, Player.STATE_IDLE))
        assertFalse(MyGoMediaSessionService.keepAliveOnTaskRemoved(true, false, false, 0, Player.STATE_IDLE))
        assertTrue(MyGoMediaSessionService.keepAliveOnTaskRemoved(false, false, true, 1, Player.STATE_READY))
        assertFalse(MyGoMediaSessionService.keepAliveOnTaskRemoved(false, false, false, 1, Player.STATE_READY))
        assertFalse(MyGoMediaSessionService.keepAliveOnTaskRemoved(false, false, true, 1, Player.STATE_ENDED))
        assertFalse(MyGoMediaSessionService.keepAliveOnTaskRemoved(false, false, true, 0, Player.STATE_READY))
    }

    @Test
    fun streamRecoveryRetriesTransientIoCircuitBreaksFlapping403AndResetsAfterStablePlayback() {
        val policy = StreamRecoveryPolicy()
        val d1 = policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, null, false, true, nowMs = 10_000L)
        assertTrue(d1.retry && d1.delayMs == StreamRecoveryPolicy.FIRST_DELAY_MS)
        val d2 = policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, null, false, true, nowMs = 12_000L)
        assertTrue(d2.retry && d2.delayMs == StreamRecoveryPolicy.SECOND_DELAY_MS)
        assertFalse(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, null, false, true, nowMs = 15_000L).retry)

        // HTTP 403 flapping after brief 2s playback (< STABLE_PLAYBACK_RESET_MS) MUST circuit-break (no infinite loop).
        policy.reset()
        assertTrue(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, false, true, nowMs = 20_000L).retry)
        policy.onPlayingStarted(21_000L)
        assertFalse(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, false, true, nowMs = 23_000L).retry)

        // After >= 30s of uninterrupted stable playback, retry & 403 budget resets cleanly.
        policy.onPlayingStarted(30_000L)
        assertTrue(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403, false, true, nowMs = 65_000L).retry)

        // Never retries offline, paused, non-IO decoder errors, or auth resolve errors.
        policy.reset()
        assertFalse(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, null, true, true, nowMs = 70_000L).retry)
        assertFalse(policy.onMidTrackError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, null, false, false, nowMs = 70_000L).retry)
        assertFalse(policy.onMidTrackError(PlaybackException.ERROR_CODE_DECODING_FAILED, null, false, true, nowMs = 70_000L).retry)
        assertFalse(policy.onRecoverResolveFailure("signIn", isOffline = false, desiredPlaying = true).retry)
        assertTrue(policy.onRecoverResolveFailure("unavailable", isOffline = false, desiredPlaying = true).retry)
    }

    @Test
    fun pendingRecoveryStatePreservesPositionTracksSeeksAndSettlesCleanly() {
        val state = PendingRecoveryState()
        assertFalse(state.active)
        assertNull(state.updateSeek(50_000L))

        state.arm(gen = 4L, itemId = "item-1", resumePosMs = 73_000L, playedReported = true)
        assertTrue(state.active)
        assertEquals(73_000L, state.resumePosMs)

        // User seeks during the 1-3s backoff window: updated target wins.
        assertEquals(95_000L, state.updateSeek(95_000L))
        assertEquals(95_000L, state.resumePosMs)

        // Taking snapshot (pause settlement or firing recovery) clears active state cleanly.
        val snap = state.take()
        assertNotNull(snap)
        assertEquals("item-1", snap!!.itemId)
        assertEquals(95_000L, snap.resumePosMs)
        assertTrue(snap.playedReported)
        assertFalse(state.active)
        assertNull(state.take())
    }

    @Test
    fun networkChangeGateThrottlesFlushesWithoutSwallowingProxyChanges() {
        val gate = NetworkChangeGate(minIntervalMs = 1_000L)
        // Baseline registration never flushes or updates.
        assertFalse(gate.onNetworkAvailable("wifi-1", "127.0.0.1:7890", 100L).any)
        assertFalse(gate.onNetworkAvailable("wifi-1", "127.0.0.1:7890", 2_000L).any)

        // Wi-Fi -> 5G: flushes pool immediately; 50ms later onLinkPropertiesChanged clears proxy
        // within the 1s flush throttle — flushPools is throttled, updateProxy MUST still fire!
        val netSwitch = gate.onNetworkAvailable("cell-2", "127.0.0.1:7890", 2_000L)
        assertTrue(netSwitch.flushPools)
        assertFalse(netSwitch.updateProxy)

        val proxyClear = gate.onProxyChanged("", 2_050L)
        assertFalse(proxyClear.flushPools)
        assertTrue(proxyClear.updateProxy)

        // Subsequent network switch after 1s throttle flushes again.
        val nextNet = gate.onNetworkAvailable("wifi-3", "", 3_500L)
        assertTrue(nextNet.flushPools)
        assertFalse(nextNet.updateProxy)
    }

    @Test
    fun systemProxyFormattingAndDynamicWakeModeMatchSpec() {
        assertEquals("http://127.0.0.1:7890", EngineLifecycle.formatSystemProxyUrl("127.0.0.1", "7890"))
        assertEquals("http://[::1]:8080", EngineLifecycle.formatSystemProxyUrl("::1", "8080"))
        assertEquals("", EngineLifecycle.formatSystemProxyUrl("", "7890"))
        assertEquals("", EngineLifecycle.formatSystemProxyUrl("127.0.0.1", "0"))

        assertEquals(C.WAKE_MODE_LOCAL, wakeModeForTrack(TrackDownloader.OFFLINE_PLUGIN_ID, remoteMode = false))
        assertEquals(C.WAKE_MODE_LOCAL, wakeModeForTrack("netease", remoteMode = true))
        assertEquals(C.WAKE_MODE_LOCAL, wakeModeForTrack("", remoteMode = false))
        assertEquals(C.WAKE_MODE_NETWORK, wakeModeForTrack("netease", remoteMode = false))
    }

    @Test
    fun aPausedTrackIsSeekableBeforeItsAudioIsLoaded() {
        fun can(loaded: Boolean, loading: Boolean = false, seekable: Boolean = false, ms: Long = 200_000L, listening: Boolean = false) =
            PlaybackStatus.canSeek(loaded, loading, seekable, ms, listening)
        assertTrue(can(loaded = false)) // the app just reopened: where play() will start
        assertFalse(can(loaded = false, ms = 0L)) // a stream of unknown length
        assertFalse(can(loaded = false, listening = true)) // a room's position is its host's
        assertFalse(can(loaded = false, loading = true))
        assertTrue(can(loaded = true, seekable = true))
        assertFalse(can(loaded = true, seekable = false))
    }
}
