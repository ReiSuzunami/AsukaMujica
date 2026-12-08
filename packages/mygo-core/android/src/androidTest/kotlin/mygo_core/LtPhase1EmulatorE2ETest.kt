package mygo_core

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import mygo_core.listen.LtBlobDataSource
import mygo_core.listen.LtBlobHandle
import mygo_core.listen.LtWireSnapshot
import mygo_core.player.AudioCache
import mygo_core.player.QueueStore
import mygo_core.runtime.NativeBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real Android 16 emulator E2E acceptance test for Phase 1 Listen Together:
 * PQC mTLS over live lt-server + Media3 ExoPlayer LtBlob playback (0 SimpleCache keys)
 * + P2P artwork & lyrics blob transfer + guest intent ACK + QueueStore atomic barrier + clean leave.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LtPhase1EmulatorE2ETest {

    @Test
    fun fullPhase1AudioArtworkLyricsAndBarrierOnEmulator() {
        val args = InstrumentationRegistry.getArguments()
        val joinUrl = args.getString("ltJoinUrl", "").trim()
        if (joinUrl.isEmpty()) return // Only runs when invoked with -Pandroid.testInstrumentationRunnerArguments.ltJoinUrl=...

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheDir = ctx.cacheDir

        // 1. Verify pre-room atomic queue barrier preserves private queue file cleanly.
        val queueFile = File(ctx.filesDir, "e2e_barrier_queue.json")
        val qStore = QueueStore(queueFile)
        qStore.writeAtomicStrict("""{"tracks":[{"itemId":"priv_1","title":"Private Song"}]}""")
        assertTrue(qStore.read()!!.contains("Private Song"))

        val connectedLatch = CountDownLatch(1)
        val calibratedLatch = CountDownLatch(1)
        val snapshotRef = AtomicReference<LtWireSnapshot?>()
        val snapshotLatch = CountDownLatch(1)
        val ackLatch = CountDownLatch(1)
        val artDoneRef = AtomicReference<File?>()
        val artDoneLatch = CountDownLatch(1)
        val lyricsDoneRef = AtomicReference<File?>()
        val lyricsDoneLatch = CountDownLatch(1)
        val audioHandleRef = AtomicReference<LtBlobHandle?>()

        NativeBridge.setHostCallbackEnabled(true)
        NativeBridge.ltEventHandler = { ev ->
            when (ev.optString("type")) {
                "room.connected" -> connectedLatch.countDown()
                "clock.sync" -> calibratedLatch.countDown()
                "wire.msg" -> {
                    val mt = ev.optString("msgType")
                    val payload = JSONObject(ev.optString("payload", "{}"))
                    if (mt == "snapshot") {
                        snapshotRef.set(LtWireSnapshot.fromJson(payload))
                        snapshotLatch.countDown()
                    } else if (mt == "ack" && ev.optString("reqId") == "e2e-req-1") {
                        ackLatch.countDown()
                    }
                }
                "blob.progress" -> {
                    val bid = ev.optString("blobId")
                    val state = ev.optString("state")
                    val written = ev.optLong("writtenBytes", 0L)
                    val path = ev.optString("path")
                    if (bid == "b_e2e_audio") {
                        val h = audioHandleRef.get()
                        when (state) {
                            "filling" -> h?.updateProgress(written)
                            "done" -> h?.markDone(written)
                            "aborted" -> h?.markAborted(ev.optString("errorCode", "aborted"))
                        }
                    } else if (bid == "a_e2e_cover" && state == "done") {
                        artDoneRef.set(File(path)); artDoneLatch.countDown()
                    } else if (bid == "l_e2e_lyrics" && state == "done") {
                        lyricsDoneRef.set(File(path)); lyricsDoneLatch.countDown()
                    }
                }
            }
        }

        val joinEnv = JSONObject(
            NativeBridge.ltCall(
                "join_room",
                JSONObject().put("cacheDir", cacheDir.absolutePath).put("joinUrl", joinUrl).toString(),
            ),
        )
        assertTrue("join_room failed: $joinEnv", joinEnv.optBoolean("ok"))
        val roomId = joinEnv.getJSONObject("data").getString("roomId")
        val roomCacheDir = File(joinEnv.getJSONObject("data").getString("cacheDir"))

        try {
            assertTrue("PQC room.connected timed out", connectedLatch.await(15, TimeUnit.SECONDS))
            assertTrue("clock.sync calibration timed out", calibratedLatch.await(10, TimeUnit.SECONDS))
            assertTrue("host snapshot timed out", snapshotLatch.await(10, TimeUnit.SECONDS))

            val snap = snapshotRef.get()
            assertNotNull(snap)
            val meta = snap!!.blob!!
            assertEquals("b_e2e_audio", meta.blobId)
            assertEquals("a_e2e_cover", meta.artBlobId)
            assertEquals("l_e2e_lyrics", meta.lyricsBlobId)

            val keysBefore = AudioCache.get(ctx).keys.toSet()

            // Pull audio, artwork, and lyrics blobs over P2P QUIC!
            val audioPull = JSONObject(
                NativeBridge.ltCall(
                    "blob_pull",
                    JSONObject().put("roomId", roomId).put("blobId", meta.blobId).put("expectedLength", meta.length).toString(),
                ),
            )
            assertTrue("audio blob_pull failed: $audioPull", audioPull.optBoolean("ok"))
            val audioPath = audioPull.getJSONObject("data").getString("path")
            assertTrue(File(audioPath).canonicalPath.startsWith(roomCacheDir.canonicalPath + File.separator))
            val handle = LtBlobHandle(meta.blobId, File(audioPath), expectedLength = meta.length)
            audioHandleRef.set(handle)

            assertTrue(
                JSONObject(
                    NativeBridge.ltCall(
                        "blob_pull",
                        JSONObject().put("roomId", roomId).put("blobId", meta.artBlobId).put("maxBytes", 2L shl 20).toString(),
                    ),
                ).optBoolean("ok"),
            )
            assertTrue(
                JSONObject(
                    NativeBridge.ltCall(
                        "blob_pull",
                        JSONObject().put("roomId", roomId).put("blobId", meta.lyricsBlobId).put("maxBytes", 256L shl 10).toString(),
                    ),
                ).optBoolean("ok"),
            )

            // Play pulled audio blob directly through Media3 ExoPlayer + LtBlobDataSource.
            val readyLatch = CountDownLatch(1)
            val errRef = AtomicReference<Throwable?>()
            val playerRef = AtomicReference<ExoPlayer?>()
            val main = Handler(Looper.getMainLooper())
            main.post {
                val p = ExoPlayer.Builder(ctx).build()
                playerRef.set(p)
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY) readyLatch.countDown()
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        errRef.set(error); readyLatch.countDown()
                    }
                })
                val item = MediaItem.Builder().setUri("lt://${meta.blobId}").setMimeType(meta.mime).build()
                val src = ProgressiveMediaSource.Factory(LtBlobDataSource.Factory(handle)).createMediaSource(item)
                p.setMediaSource(src)
                p.playWhenReady = true
                p.prepare()
            }

            assertTrue("ExoPlayer STATE_READY timed out", readyLatch.await(15, TimeUnit.SECONDS))
            assertEquals("ExoPlayer error: ${errRef.get()}", null, errRef.get())

            // Verify artwork & lyrics blobs arrived intact inside room cache dir.
            assertTrue("artwork blob timed out", artDoneLatch.await(10, TimeUnit.SECONDS))
            assertTrue("lyrics blob timed out", lyricsDoneLatch.await(10, TimeUnit.SECONDS))
            val artFile = artDoneRef.get()!!
            val lyrFile = lyricsDoneRef.get()!!
            assertTrue(artFile.canonicalPath.startsWith(roomCacheDir.canonicalPath + File.separator))
            assertTrue(lyrFile.canonicalPath.startsWith(roomCacheDir.canonicalPath + File.separator))
            assertTrue(artFile.readBytes().size >= 10)
            assertTrue(lyrFile.readText(Charsets.UTF_8).contains("Phase 1 P2P Synced Lyrics"))

            // Verify zero SimpleCache pollution.
            val keysAfter = AudioCache.get(ctx).keys.toSet()
            assertEquals("SimpleCache must receive 0 new keys", 0, (keysAfter - keysBefore).size)

            // Verify guest intent -> host ACK round-trip.
            val sendRes = JSONObject(
                NativeBridge.ltCall(
                    "send_control",
                    JSONObject().put("roomId", roomId).put("type", "intent").put("reqId", "e2e-req-1")
                        .put("payload", JSONObject().put("action", "enqueueNext")).toString(),
                ),
            )
            assertTrue("send_control failed", sendRes.optBoolean("ok"))
            assertTrue("host ACK timed out", ackLatch.await(10, TimeUnit.SECONDS))

            val releaseLatch = CountDownLatch(1)
            main.post { playerRef.get()?.release(); releaseLatch.countDown() }
            releaseLatch.await(5, TimeUnit.SECONDS)
        } finally {
            NativeBridge.ltCall("leave_room", JSONObject().put("roomId", roomId).toString())
            NativeBridge.ltEventHandler = null
            // Give async teardown a brief window to delete roomCacheDir.
            val deadline = System.currentTimeMillis() + 3000L
            while (roomCacheDir.exists() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertFalse("roomCacheDir must be removed on leave", roomCacheDir.exists())
            // Private queue remains intact.
            assertTrue(qStore.read()!!.contains("Private Song"))
            queueFile.delete()
        }
    }
}
