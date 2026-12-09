package mygo_core

import mygo_core.listen.ListenPrefetch
import mygo_core.listen.LtBlobMeta
import mygo_core.listen.LtPhase
import mygo_core.listen.LtQueueArtPrefetch
import mygo_core.listen.LtWireItem
import mygo_core.listen.LtWireSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Background cover prefetch for the room queue (LtQueueArtPrefetch). */
class LtQueueArtPrefetchTest {
    private class Fx(override val localPeerId: String) : LtQueueArtPrefetch.Effects {
        override var connected = true
        val plugins = HashMap<String, String>()
        val resolves = mutableListOf<String>()
        var resolveCancels = 0
        val announced = mutableListOf<JSONObject>()
        val announcedRevokes = mutableListOf<List<String>>()
        val revoked = mutableListOf<String>()
        val pulls = mutableListOf<String>()
        val cancelledPulls = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        var changes = 0
        override fun pluginOf(itemId: String): String = plugins[itemId].orEmpty()
        override fun resolve(itemId: String) { resolves += itemId }
        override fun cancelResolve() { resolveCancels++ }
        override fun announce(payload: JSONObject) { announced += payload }
        override fun announceRevoke(itemIds: List<String>) { announcedRevokes += itemIds }
        override fun revoke(blobId: String) { revoked += blobId }
        override fun pull(blobId: String): Boolean { pulls += blobId; return true }
        override fun cancelPull(blobId: String) { cancelledPulls += blobId }
        override fun delete(blobId: String) { deleted += blobId }
        override fun changed() { changes++ }
    }

    private fun item(id: String, peer: String) = LtWireItem(id, peer, "T $id", "A", "", 200_000L)

    /** Queue a..f, current [cur], items in [peers] order (A = this device, B = the other one). */
    private fun snap(cur: String, ids: List<String> = listOf("a", "b", "c", "d", "e", "f"), phase: String = LtPhase.PLAYING, peerOf: (String) -> String = { if (it in setOf("b", "d", "f")) "peerB" else "peerA" }) =
        LtWireSnapshot(
            phase = phase, currentItemId = cur, paused = false, playOrder = ids,
            items = ids.map { item(it, peerOf(it)) },
            blob = if (phase == LtPhase.PLAYING) LtBlobMeta("b_cur", 1L, "audio/mpeg") else null,
        )

    private fun Fx.ownAll(vararg ids: String) { ids.forEach { plugins[it] = "plugin.x" } }

    @Test
    fun orderIsUpcomingFirstWrappingAndExcludesCurrent() {
        assertEquals(listOf("d", "e", "f", "a", "b"), LtQueueArtPrefetch.order(snap("c")))
        assertEquals(listOf("b", "c", "d", "e", "f"), LtQueueArtPrefetch.order(snap("a")))
        val big = (0 until 100).map { "i$it" }
        assertEquals(LtQueueArtPrefetch.WINDOW, LtQueueArtPrefetch.order(snap("i0", big)).size)
    }

    @Test
    fun resolvesOwnItemsOneAtATimeInPlayOrderAfterCurrentSettles() {
        val fx = Fx("peerA").apply { ownAll("a", "c", "e") }
        val art = LtQueueArtPrefetch(fx)
        // Current track still preparing: covers wait.
        art.onSnapshot(snap("c", phase = LtPhase.PREPARING))
        assertTrue(fx.resolves.isEmpty())
        art.onSnapshot(snap("c"))
        assertEquals(listOf("e"), fx.resolves)
        // Dedup: re-applying snapshots never starts a second resolve while one runs.
        art.onSnapshot(snap("c")); art.onSnapshot(snap("c"))
        assertEquals(listOf("e"), fx.resolves)
        art.onResolved("e", "a_e", 10_000L)
        assertEquals(listOf("e", "a"), fx.resolves)
        assertEquals("a_e", art.blobFor("e"))
        assertEquals(1, fx.changes)
        assertEquals(listOf("e" to "a_e"), LtQueueArtPrefetch.parseAnnounce(fx.announced.single()))
        art.onResolveFailed("a")
        // Current item "c" is covered by the current-track extras, other peer's items are never resolved here.
        assertEquals(listOf("e", "a"), fx.resolves)
        art.onSnapshot(snap("c"))
        assertEquals(listOf("e", "a"), fx.resolves) // failed one is not retried
        assertEquals(10_000L, art.heldBytes)
    }

    @Test
    fun pullsAnnouncedCoversOneAtATimeInPlayOrderAndIgnoresForeignClaims() {
        val fx = Fx("peerB")
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a", peerOf = { "peerA" }))
        // Announced out of order: pulled in play order after the current item.
        art.onAnnounce("peerA", listOf("f" to "a_f", "b" to "a_b", "c" to "a_c"))
        assertEquals(listOf("a_b"), fx.pulls)
        // A peer can only announce its own items; this device's own announcements are ignored.
        art.onAnnounce("peerB", listOf("d" to "a_d"))
        art.onAnnounce("peerZ", listOf("d" to "a_d"))
        assertTrue(art.isPull("a_b"))
        assertFalse(art.isPull("a_d"))
        art.onPulled("a_b", 2_000L)
        assertEquals(listOf("a_b", "a_c"), fx.pulls)
        assertEquals("a_b", art.blobFor("b"))
        // Duplicate announcement of an already held cover: nothing pulled again.
        art.onAnnounce("peerA", listOf("b" to "a_b"))
        art.onPullFailed("a_c")
        assertEquals(listOf("a_b", "a_c", "a_f"), fx.pulls)
        assertTrue("a_c" in fx.deleted)
        assertNull(art.blobFor("c"))
        // Oversized pull results are rejected.
        art.onPulled("a_f", LtQueueArtPrefetch.MAX_ART_BYTES + 1)
        assertNull(art.blobFor("f"))
        assertTrue("a_f" in fx.deleted)
    }

    @Test
    fun removedItemsRevokedPluginsAndExitCleanUp() {
        val fx = Fx("peerA").apply { ownAll("a", "c", "e") }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a"))
        art.onResolved("c", "a_c", 100L)
        assertEquals("a_c", art.blobFor("c"))
        art.onResolved("e", "a_e", 100L)
        art.onAnnounce("peerB", listOf("b" to "a_b"))
        art.onPulled("a_b", 50L)
        art.onAnnounce("peerB", listOf("d" to "a_d"))
        assertEquals("a_d", art.pullingBlobId)

        // Removing items: own cover revoked + deleted, received cover deleted, running pull cancelled.
        art.onSnapshot(snap("a", ids = listOf("a", "c", "f")))
        assertTrue("a_e" in fx.revoked && "a_e" in fx.deleted)
        assertTrue("a_b" in fx.deleted && "a_b" !in fx.revoked)
        assertTrue("a_d" in fx.cancelledPulls && "a_d" in fx.deleted)
        assertNull(art.blobFor("e")); assertNull(art.blobFor("b"))

        // Plugin revoked (sign-out / removal): its covers go and are never re-resolved.
        art.onPluginRevoked("plugin.x")
        assertTrue("a_c" in fx.revoked && "a_c" in fx.deleted)
        assertNull(art.blobFor("c"))
        val resolvesBefore = fx.resolves.size
        art.onSnapshot(snap("a", ids = listOf("a", "c", "f")))
        assertEquals(resolvesBefore, fx.resolves.size)

        // A resolve that finishes after its plugin was revoked is discarded.
        val fx2 = Fx("peerA").apply { ownAll("b") }
        val art2 = LtQueueArtPrefetch(fx2)
        art2.onSnapshot(snap("a", peerOf = { "peerA" }))
        assertEquals(listOf("b"), fx2.resolves)
        art2.onPluginRevoked("plugin.x")
        assertEquals(1, fx2.resolveCancels)
        art2.onResolved("b", "a_late", 10L)
        assertTrue("a_late" in fx2.revoked && "a_late" in fx2.deleted)
        assertNull(art2.blobFor("b"))

        // Room exit: everything revoked / deleted, nothing held.
        val fx3 = Fx("peerA").apply { ownAll("c") }
        val art3 = LtQueueArtPrefetch(fx3)
        art3.onSnapshot(snap("a"))
        art3.onResolved("c", "a_c3", 10L)
        art3.cancelAll()
        assertTrue("a_c3" in fx3.revoked && "a_c3" in fx3.deleted)
        assertEquals(0L, art3.heldBytes)
        assertNull(art3.blobFor("c"))
    }

    @Test
    fun reconnectReannouncesOwnCoversAndDisconnectDropsPulls() {
        val fx = Fx("peerA").apply { ownAll("c") }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a"))
        art.onResolved("c", "a_c", 10L)
        art.onAnnounce("peerB", listOf("b" to "a_b"))
        art.onDisconnected()
        assertTrue("a_b" in fx.cancelledPulls)
        fx.announced.clear()
        art.resend()
        assertEquals(listOf("c" to "a_c"), LtQueueArtPrefetch.parseAnnounce(fx.announced.single()))
    }

    @Test
    fun stopsFetchingAtTheByteBudget() {
        val fx = Fx("peerA").apply { ownAll("b", "c", "d") }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a", peerOf = { "peerA" }))
        art.onResolved("b", "a_b", LtQueueArtPrefetch.MAX_TOTAL_BYTES)
        assertEquals(listOf("b"), fx.resolves)
    }

    @Test
    fun wirePayloadCarriesNoCredentialsOrPaths() {
        val secretTrack = QueueTrack(
            itemId = "priv", pluginId = "com.secret.plugin", trackId = "tok=SECRET123", title = "Song", artist = "Artist",
            album = "", artworkUrl = "https://cdn.example/cover.jpg?sig=SECRET", durationMs = 1L, remoteMode = false, url = "https://x/y",
        )
        val wire = LtWireItem.sanitize(secretTrack, "r_1", "peerA")
        val fx = Fx("peerA").apply { plugins["r_1"] = secretTrack.pluginId }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(LtWireSnapshot(phase = LtPhase.PLAYING, currentItemId = "r_0", paused = false, playOrder = listOf("r_0", "r_1"),
            items = listOf(LtWireItem("r_0", "peerA", "x", "y", "", 1L), wire), blob = LtBlobMeta("b_cur", 1L, "audio/mpeg")))
        art.onResolved("r_1", "a_1", 10L)
        val raw = fx.announced.single().toString()
        for (secret in listOf("com.secret.plugin", "SECRET", "cdn.example", "https://", "/")) assertFalse(raw, raw.contains(secret))
        val entry = fx.announced.single().getJSONArray("arts").getJSONObject(0)
        assertEquals(setOf("itemId", "artBlobId"), entry.keys().asSequence().toSet())
        // Hostile announcements: path-like / invalid blob ids are dropped.
        val parsed = LtQueueArtPrefetch.parseAnnounce(JSONObject("""{"arts":[{"itemId":"r_1","artBlobId":"../../x"},{"itemId":"r_1","artBlobId":"a_ok"},{"itemId":"","artBlobId":"a_2"}]}"""))
        assertEquals(listOf("r_1" to "a_ok"), parsed)
    }

    @Test
    fun displayRefsResolveOnlyInsideTheRoomArtDir() {
        val root = Files.createTempDirectory("ltart").toFile()
        try {
            File(root, "a_ok").writeBytes(byteArrayOf(1, 2, 3))
            File(root.parentFile, "outside").writeBytes(byteArrayOf(1))
            assertEquals(File(root, "a_ok").absolutePath, ListenPrefetch.resolveDisplayIn(root, "lt-art:a_ok"))
            assertEquals("", ListenPrefetch.resolveDisplayIn(root, "lt-art:a_missing"))
            assertEquals("", ListenPrefetch.resolveDisplayIn(root, "lt-art:../outside"))
            assertEquals("", ListenPrefetch.resolveDisplayIn(root, File(root, "a_ok").absolutePath))
            assertEquals("", ListenPrefetch.resolveDisplayIn(null, "lt-art:a_ok"))
        } finally {
            File(root.parentFile, "outside").delete()
            root.deleteRecursively()
        }
    }

    @Test
    fun pluginRevokeAnnouncesAndRemoteRevokeDropsPulledCover() {
        val fxA = Fx("peerA").apply { ownAll("c") }
        val artA = LtQueueArtPrefetch(fxA)
        artA.onSnapshot(snap("a"))
        artA.onResolved("c", "a_c", 10L)
        artA.onPluginRevoked("plugin.x")
        assertEquals(listOf(listOf("c")), fxA.announcedRevokes)

        val fxB = Fx("peerB")
        val artB = LtQueueArtPrefetch(fxB)
        artB.onSnapshot(snap("a"))
        artB.onAnnounce("peerA", listOf("c" to "a_c"))
        artB.onPulled("a_c", 10L)
        assertEquals("a_c", artB.blobFor("c"))
        // Wrong peer cannot revoke peerA's cover.
        artB.onRemoteRevoke("peerB", listOf("c"))
        assertEquals("a_c", artB.blobFor("c"))
        // Source peer revocation drops the already-pulled cover and deletes its file.
        artB.onRemoteRevoke("peerA", listOf("c"))
        assertNull(artB.blobFor("c"))
        assertTrue("a_c" in fxB.deleted)
    }

    @Test
    fun hardCapsTotalHeldBytesAtBudget() {
        val ids = listOf("a") + (1..24).map { "b$it" } + listOf("c")
        val fx = Fx("peerA").apply { ownAll("c") }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a", ids = ids, peerOf = { if (it.startsWith("b")) "peerB" else "peerA" }))
        // Fill 23.5 MiB via 23 x 1 MiB + 1 x 512 KiB pulled covers while local resolve of "c" is already in flight.
        art.onAnnounce("peerB", (1..24).map { "b$it" to "a_b$it" })
        for (i in 1..23) art.onPulled("a_b$i", LtQueueArtPrefetch.MAX_ART_BYTES)
        art.onPulled("a_b24", LtQueueArtPrefetch.MAX_ART_BYTES / 2)
        // Now local resolve of "c" finishes with 1 MiB -> would push total to 24.5 MiB > 24 MiB hard cap.
        art.onResolved("c", "a_c", LtQueueArtPrefetch.MAX_ART_BYTES)
        assertNull(art.blobFor("c"))
        assertTrue("a_c" in fx.revoked)
        assertTrue("a_c" in fx.deleted)
        assertTrue(art.heldBytes <= LtQueueArtPrefetch.MAX_TOTAL_BYTES)
        assertEquals(listOf("c"), fx.resolves) // does not spin-retry over-budget cover
    }

    @Test
    fun offlinePluginRevokeFlushesOnReconnect() {
        val fx = Fx("peerA").apply { ownAll("c") }
        val art = LtQueueArtPrefetch(fx)
        art.onSnapshot(snap("a"))
        art.onResolved("c", "a_c", 10L)
        fx.connected = false
        art.onPluginRevoked("plugin.x")
        assertTrue(fx.announcedRevokes.isEmpty())
        fx.connected = true
        art.resend()
        assertEquals(listOf(listOf("c")), fx.announcedRevokes)
    }
}
