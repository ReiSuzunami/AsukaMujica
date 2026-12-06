package mygo_core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import mygo_core.player.AudioEnergyTap
import mygo_core.player.AudioOutputLogic
import mygo_core.player.BassEnergyEstimator
import mygo_core.player.CrossfadePolicy
import mygo_core.player.FadeCurves
import mygo_core.player.LoudnessNormalizer
import androidx.media3.common.Player
import mygo_core.player.NotificationLikeLogic
import mygo_core.player.NotificationPlayModeLogic
import mygo_core.player.PlayQueue
import mygo_core.player.PlaybackStatus
import mygo_core.player.UnifiedPlayMode
import mygo_core.runtime.TrackDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAudioFeaturesTest {

    // ---- Loudness Normalization ---------------------------------------------------------

    @Test
    fun loudnessNormalizationMatchesUpstreamFormulaAndPeakLimiting() {
        assertEquals(1.0, LoudnessNormalizer.computeGain(0.0, 0.0), 1e-6)
        assertEquals(1.0, LoudnessNormalizer.computeGain(Double.NaN, 0.5), 1e-6)
        assertEquals(1.0, LoudnessNormalizer.computeGain(-4.0, 0.0), 1e-6)

        // -6 dB ReplayGain + 4 dB preamp = -2 dB -> 10^(-2/20) ~= 0.7943
        val attenuated = LoudnessNormalizer.computeGain(-6.0, 0.9)
        assertEquals(0.794328, attenuated, 1e-4)

        // Quiet track (+3 dB + 4 dB = +7 dB -> ~2.2387), unclipped with low peak 0.3
        val boosted = LoudnessNormalizer.computeGain(3.0, 0.3)
        assertEquals(2.238721, boosted, 1e-4)

        // Peak protection: peak 0.8 caps gain at 1 / 0.8 = 1.25 even when +7 dB requested
        val peakLimited = LoudnessNormalizer.computeGain(3.0, 0.8)
        assertEquals(1.25, peakLimited, 1e-6)
    }

    @Test
    fun loudnessSplitGainSeparatesAttenuationAndCappedBoost() {
        val att = LoudnessNormalizer.splitGain(0.5)
        assertEquals(0.5f, att.exoScale, 1e-5f)
        assertEquals(0, att.boostMillibels)

        // 2x linear gain ~= +6.02 dB ~= 602 mB
        val boost = LoudnessNormalizer.splitGain(2.0)
        assertEquals(1f, boost.exoScale, 1e-5f)
        assertTrue(boost.boostMillibels in 595..610)

        // Excessive linear gain is safely clamped to MAX_BOOST_MB (+12 dB = 1200 mB)
        val capped = LoudnessNormalizer.splitGain(10.0)
        assertEquals(1f, capped.exoScale, 1e-5f)
        assertEquals(LoudnessNormalizer.MAX_BOOST_MB, capped.boostMillibels)
    }

    // ---- Fade & Crossfade Curves --------------------------------------------------------

    @Test
    fun cosineAndEqualPowerCurvesAreSmoothAndEnergyPreserving() {
        assertEquals(0f, FadeCurves.cosineRamp(0f, 1f, 0f), 1e-5f)
        assertEquals(0.5f, FadeCurves.cosineRamp(0f, 1f, 0.5f), 1e-5f)
        assertEquals(1f, FadeCurves.cosineRamp(0f, 1f, 1f), 1e-5f)

        var prev = -1f
        for (i in 0..20) {
            val t = i / 20f
            val v = FadeCurves.cosineRamp(0f, 1f, t)
            assertTrue("cosine must be monotonic", v >= prev)
            prev = v

            // Equal-power law: sin^2 + cos^2 == 1 at every overlap step
            val pIn = FadeCurves.equalPowerIn(t)
            val pOut = FadeCurves.equalPowerOut(t)
            assertEquals(1f, pIn * pIn + pOut * pOut, 1e-4f)
        }
        assertEquals(0L, FadeCurves.clampCrossfadeMs(-500L))
        assertEquals(FadeCurves.MAX_CROSSFADE_MS, FadeCurves.clampCrossfadeMs(99_000L))
    }

    @Test
    fun crossfadePolicyTriggersPreloadAndHandoffAtExpectedWindows() {
        // Off -> NONE
        assertEquals(
            CrossfadePolicy.Action.NONE,
            CrossfadePolicy.evaluate(0L, 200_000L, 196_000L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = true),
        )
        // Too short track (< 3 * crossfadeMs) -> NONE
        assertEquals(
            CrossfadePolicy.Action.NONE,
            CrossfadePolicy.evaluate(4_000L, 10_000L, 7_000L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = true),
        )
        // Remote mode -> NONE
        assertEquals(
            CrossfadePolicy.Action.NONE,
            CrossfadePolicy.evaluate(4_000L, 200_000L, 197_000L, playing = true, remoteMode = true, hasNextTrack = true, standbyReady = true),
        )
        // Early in track -> NONE
        assertEquals(
            CrossfadePolicy.Action.NONE,
            CrossfadePolicy.evaluate(4_000L, 200_000L, 150_000L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = false),
        )
        // Inside preload lead (remaining 6s <= 4s + 3s) -> PRELOAD
        assertEquals(
            CrossfadePolicy.Action.PRELOAD,
            CrossfadePolicy.evaluate(4_000L, 200_000L, 194_000L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = false),
        )
        // Inside trigger window with standby ready (remaining 3.8s <= 4s) -> TRIGGER
        assertEquals(
            CrossfadePolicy.Action.TRIGGER,
            CrossfadePolicy.evaluate(4_000L, 200_000L, 196_200L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = true),
        )
        // Pause requested (desiredPlaying = false) must never trigger auto-crossfade
        assertEquals(
            CrossfadePolicy.Action.NONE,
            CrossfadePolicy.evaluate(4_000L, 200_000L, 196_200L, playing = true, remoteMode = false, hasNextTrack = true, standbyReady = true, desiredPlaying = false),
        )
    }

    // ---- Audio Bass Energy Estimator ----------------------------------------------------

    @Test
    fun bassEstimatorSeparatesLowFrequencyBassFromHighTrebleAndSilence() {
        val sampleRate = 48_000
        val frames = 2_048

        fun sinePcm16(freqHz: Double, amp: Double): ByteBuffer {
            val buf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) {
                val s = (sin(2.0 * PI * freqHz * i / sampleRate) * amp * 32767.0).toInt().toShort()
                buf.putShort(s)
                buf.putShort(s)
            }
            buf.flip()
            return buf
        }

        val silentEst = BassEnergyEstimator(sampleRate, 2)
        val silence = sinePcm16(80.0, 0.0)
        assertEquals(0f, silentEst.processPcm16(silence), 1e-5f)

        val bassEst = BassEnergyEstimator(sampleRate, 2)
        var bassLevel = 0f
        repeat(6) { bassLevel = bassEst.processPcm16(sinePcm16(75.0, 0.6)) }

        val trebleEst = BassEnergyEstimator(sampleRate, 2)
        var trebleLevel = 0f
        repeat(6) { trebleLevel = trebleEst.processPcm16(sinePcm16(5_500.0, 0.6)) }

        assertTrue("bass ($bassLevel) should be clearly energetic", bassLevel > 0.35f)
        assertTrue("bass ($bassLevel) should strongly exceed high treble ($trebleLevel)", bassLevel > trebleLevel * 2.5f)
        assertEquals("buffer position untouched", 0, silence.position())

        // Observer ref-counting clears bassLevel when last observer leaves.
        AudioEnergyTap.addObserver()
        assertTrue(AudioEnergyTap.hasObservers())
        AudioEnergyTap.removeObserver()
        assertFalse(AudioEnergyTap.hasObservers())
        assertEquals(0f, AudioEnergyTap.bassLevel, 1e-6f)
    }

    // ---- Notification Like Logic --------------------------------------------------------

    @Test
    fun notificationLikeLogicGatesOfflineAndCapabilityAndParsesResponse() {
        assertFalse(NotificationLikeLogic.isSupported("", setOf("like", "isLiked")))
        assertFalse(NotificationLikeLogic.isSupported(TrackDownloader.OFFLINE_PLUGIN_ID, setOf("like", "isLiked")))
        assertFalse(NotificationLikeLogic.isSupported("qq", setOf("stream", "lyrics")))
        assertTrue(NotificationLikeLogic.isSupported("qq", setOf("stream", "like")))
        assertFalse(NotificationLikeLogic.supportsIsLiked("qq", setOf("stream", "like")))
        assertTrue(NotificationLikeLogic.supportsIsLiked("qq", setOf("like", "isLiked")))

        assertEquals(true, NotificationLikeLogic.parseIsLiked("""{"s1":true,"s2":false}""", "s1"))
        assertEquals(false, NotificationLikeLogic.parseIsLiked("""{"s1":true,"s2":false}""", "s2"))
        assertNull(NotificationLikeLogic.parseIsLiked("""{"s1":true}""", "missing"))
        assertNull(NotificationLikeLogic.parseIsLiked("not-json", "s1"))
        assertNull(NotificationLikeLogic.parseIsLiked("null", "s1"))
        assertTrue(abs(1f - 1f) == 0f)
    }

    // ---- Notification Play Mode Logic ---------------------------------------------------

    @Test
    fun notificationPlayModeMatchesUnifiedCycleAndMutuallyExclusiveFlags() {
        // Sequence -> RepeatAll -> RepeatOne -> Shuffle -> Sequence
        assertEquals(UnifiedPlayMode.SEQUENCE, NotificationPlayModeLogic.current(false, PlayQueue.REPEAT_OFF))
        assertEquals(UnifiedPlayMode.REPEAT_ALL, NotificationPlayModeLogic.current(false, PlayQueue.REPEAT_ALL))
        assertEquals(UnifiedPlayMode.REPEAT_ONE, NotificationPlayModeLogic.current(false, PlayQueue.REPEAT_ONE))
        assertEquals(UnifiedPlayMode.SHUFFLE, NotificationPlayModeLogic.current(true, PlayQueue.REPEAT_ALL))
        assertEquals(UnifiedPlayMode.SHUFFLE, NotificationPlayModeLogic.current(true, PlayQueue.REPEAT_OFF))

        var mode = UnifiedPlayMode.SEQUENCE
        val visited = mutableListOf<UnifiedPlayMode>()
        repeat(4) {
            mode = NotificationPlayModeLogic.next(mode)
            visited.add(mode)
        }
        assertEquals(
            listOf(UnifiedPlayMode.REPEAT_ALL, UnifiedPlayMode.REPEAT_ONE, UnifiedPlayMode.SHUFFLE, UnifiedPlayMode.SEQUENCE),
            visited,
        )

        // Flag mapping matches PlayerStore.playerApplyPlayMode
        assertEquals(false to PlayQueue.REPEAT_OFF, NotificationPlayModeLogic.toQueueFlags(UnifiedPlayMode.SEQUENCE))
        assertEquals(false to PlayQueue.REPEAT_ALL, NotificationPlayModeLogic.toQueueFlags(UnifiedPlayMode.REPEAT_ALL))
        assertEquals(false to PlayQueue.REPEAT_ONE, NotificationPlayModeLogic.toQueueFlags(UnifiedPlayMode.REPEAT_ONE))
        assertEquals(true to PlayQueue.REPEAT_ALL, NotificationPlayModeLogic.toQueueFlags(UnifiedPlayMode.SHUFFLE))

        // Round-trip every mode through toQueueFlags -> current
        for (m in UnifiedPlayMode.entries) {
            val (shuf, rep) = NotificationPlayModeLogic.toQueueFlags(m)
            assertEquals(m, NotificationPlayModeLogic.current(shuf, rep))
        }
    }

    @Test
    fun becomingNoisyAndPermanentFocusLossClearDesiredPlaying() {
        assertTrue(PlaybackStatus.clearsDesiredPlaying(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY))
        assertTrue(PlaybackStatus.clearsDesiredPlaying(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS))
        assertFalse(PlaybackStatus.clearsDesiredPlaying(true, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY))
        assertFalse(PlaybackStatus.clearsDesiredPlaying(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST))
        assertFalse(PlaybackStatus.clearsDesiredPlaying(false, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE))
    }

    // ---- Audio Output Device Classification ---------------------------------------------

    @Test
    fun audioOutputLogicClassifiesPriorityAndSanitizesPhoneModelNames() {
        assertEquals(AudioOutputLogic.KIND_SPEAKER, AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_BUILTIN_SPEAKER))
        assertEquals(AudioOutputLogic.KIND_BLUETOOTH, AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_BLUETOOTH_A2DP))
        assertEquals(AudioOutputLogic.KIND_BLUETOOTH, AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_BLE_HEADSET))
        assertEquals(AudioOutputLogic.KIND_USB, AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_USB_HEADSET))
        assertEquals(AudioOutputLogic.KIND_WIRED, AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_WIRED_HEADPHONES))
        assertNull(AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_BUILTIN_EARPIECE))
        assertNull(AudioOutputLogic.classifyAudioDeviceType(AudioOutputLogic.DEV_BLUETOOTH_SCO))

        // Speaker strips device model so UI localizes "Speaker" / "扬声器"
        val spk = AudioOutputLogic.pickBest(
            listOf(AudioOutputLogic.DeviceCandidate(AudioOutputLogic.KIND_SPEAKER, "PHK110")),
            deviceModel = "PHK110",
        )
        assertEquals(AudioOutputLogic.KIND_SPEAKER, spk.kind)
        assertEquals("", spk.name)

        // Bluetooth outranks speaker and keeps its user-facing headset name
        val bt = AudioOutputLogic.pickBest(
            listOf(
                AudioOutputLogic.DeviceCandidate(AudioOutputLogic.KIND_SPEAKER, "PHK110"),
                AudioOutputLogic.DeviceCandidate(AudioOutputLogic.KIND_BLUETOOTH, "  WH-1000XM5  "),
            ),
            deviceModel = "PHK110",
        )
        assertEquals(AudioOutputLogic.KIND_BLUETOOTH, bt.kind)
        assertEquals("WH-1000XM5", bt.name)

        // Wired headset whose productName is just the phone model falls back to empty name
        val wired = AudioOutputLogic.pickBest(
            listOf(AudioOutputLogic.DeviceCandidate(AudioOutputLogic.KIND_WIRED, "PHK110")),
            deviceModel = "PHK110",
        )
        assertEquals(AudioOutputLogic.KIND_WIRED, wired.kind)
        assertEquals("", wired.name)

        // Empty list falls back cleanly to built-in speaker
        val empty = AudioOutputLogic.pickBest(emptyList())
        assertEquals(AudioOutputLogic.KIND_SPEAKER, empty.kind)
        assertEquals("", empty.name)
    }
}
