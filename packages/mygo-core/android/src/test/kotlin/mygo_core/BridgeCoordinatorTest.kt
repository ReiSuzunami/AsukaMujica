package mygo_core

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mygo_core.runtime.BridgeCoordinator
import mygo_core.runtime.SessionGenTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** BridgeCoordinator: session generations, write-ahead identity marks and identity teardown end to end. */
class BridgeCoordinatorTest : BridgeTestSupport() {
    @Before
    fun setUp() = substituteTheEnvironment()

    @After
    fun tearDown() = restoreTheEnvironment()

    // ---- session generations: write-ahead identityDirty ----

    @Test
    fun reconcileDirtyGenAdvancesOnlyADirtyGeneration() {
        assertEquals(0L to false, BridgeCoordinator.reconcileDirtyGen(0L, false))
        assertEquals(7L to false, BridgeCoordinator.reconcileDirtyGen(7L, false))
        assertEquals(1L to true, BridgeCoordinator.reconcileDirtyGen(0L, true))
        assertEquals(8L to true, BridgeCoordinator.reconcileDirtyGen(7L, true))
    }

    @Test
    fun coldStartRecoversAFlagLeftByAProcessDeathMidMutation() {
        val prefs = FakePrefs()
        val purged = ArrayList<String>()
        // Committed generation 4, then a sign-out marked dirty and the process died in Go.
        prefs.values["sessionGen:p"] = 4L
        prefs.values["identityDirty:p"] = true
        assertEquals(5L, SessionGenTracker.recoverSessionGen(prefs, "p") { purged += it })
        assertEquals(listOf("p"), purged)
        assertEquals(5L, prefs.values["sessionGen:p"])
        assertFalse(prefs.contains("identityDirty:p"))
        // The next process: clean, nothing purged, the same generation.
        purged.clear()
        assertEquals(5L, SessionGenTracker.recoverSessionGen(prefs, "p") { purged += it })
        assertTrue(purged.isEmpty())
    }

    @Test
    fun coldStartOfACleanOrUnknownPluginTouchesNothing() {
        val prefs = FakePrefs()
        val purged = ArrayList<String>()
        assertEquals(0L, SessionGenTracker.recoverSessionGen(prefs, "new") { purged += it })
        prefs.values["sessionGen:q"] = 3L
        prefs.values["identityDirty:other"] = true
        assertEquals(3L, SessionGenTracker.recoverSessionGen(prefs, "q") { purged += it })
        assertTrue(purged.isEmpty())
        assertEquals(0, prefs.commits)
        // Another plugin's flag is its own.
        assertEquals(true, prefs.values["identityDirty:other"])
    }

    // ---- identity changes end to end (prefs, caches, playback and the engine substituted) ----

    // ---- legacy GitHub mirror (removed feature) ----

    @Test
    fun initClearsALegacyPersistedGithubMirrorAndResetsTheEngine() {
        prefs.values["githubMirror"] = "https://edgeone.gh-proxy.org/"
        var resets = 0
        val store = FakePrefs()
        store.values["githubMirror"] = "https://ghfast.top"
        store.values["theme"] = "dark"
        BridgeCoordinator.engine.clearLegacyGithubMirror(resetEngine = { resets++ }, appStore = { store })
        assertFalse(prefs.contains("githubMirror"))
        assertFalse(store.contains("githubMirror"))
        assertEquals("dark", store.values["theme"])
        assertEquals(1, resets)
        // Nothing persisted: the engine is still told direct; a throwing engine never propagates.
        BridgeCoordinator.engine.clearLegacyGithubMirror { throw IllegalStateException("boom") }
        assertFalse(prefs.contains("githubMirror"))
        // No Android context (the default under JVM tests) or a throwing store: never propagates.
        BridgeCoordinator.engine.clearLegacyGithubMirror(resetEngine = {}, appStore = { throw IllegalStateException("no context") })
        BridgeCoordinator.engine.clearLegacyGithubMirror(resetEngine = {})
    }

    @Test
    fun markRecoversACrashLeftoverFlagBeforeMarkingTheLiveCall() {
        // Generation 4 committed, then a process died mid-sign-out (its flag left behind).
        prefs.values["sessionGen:p"] = 4L
        prefs.values["identityDirty:p"] = true
        val stale = cover("p", 4)
        BridgeCoordinator.markIdentityDirty("p")
        // Recovered (gen 5, caches purged) first; the live call's flag is set again.
        assertEquals(listOf("p"), audioPurged)
        assertFalse(stale.exists())
        assertEquals(true, prefs.values["identityDirty:p"])
        assertEquals(5L, BridgeCoordinator.sessionGen("p"))
        // The live call changes nothing: the recovered generation stays, once.
        BridgeCoordinator.clearIdentityDirty("p")
        assertFalse(prefs.contains("identityDirty:p"))
        assertEquals(5L, prefs.values["sessionGen:p"])
        assertEquals(5L, BridgeCoordinator.sessionGen("p"))
        assertEquals(listOf("p"), audioPurged)
    }

    @Test
    fun aConcurrentFirstReadNeverTakesALiveFlagForACrash() {
        val current = cover("p", 0)
        BridgeCoordinator.markIdentityDirty("p")
        // Another thread's first read of the generation while the call is in flight.
        var seen = -1L
        val reader = Thread { seen = BridgeCoordinator.sessionGen("p") }
        reader.start()
        reader.join(5_000)
        assertEquals(0L, seen)
        assertEquals(true, prefs.values["identityDirty:p"])
        assertTrue(audioPurged.isEmpty())
        assertTrue(current.exists())
        // Only the call's own outcome moves it.
        assertEquals(1L, BridgeCoordinator.commitIdentityChange("p"))
        assertFalse(prefs.contains("identityDirty:p"))
        assertEquals(1L, prefs.values["sessionGen:p"])
        assertEquals(listOf("p"), audioPurged)
        assertFalse(current.exists())
    }

    @Test
    fun aClearedLiveCallLeavesTheGenerationAlone() {
        BridgeCoordinator.markIdentityDirty("p")
        assertEquals(0L, BridgeCoordinator.sessionGen("p"))
        BridgeCoordinator.clearIdentityDirty("p")
        assertFalse(prefs.contains("identityDirty:p"))
        assertEquals(0L, BridgeCoordinator.sessionGen("p"))
        assertTrue(audioPurged.isEmpty())
    }

    @Test
    fun anUnpersistedMarkThrowsBeforeTheEngineAndLeaksNoInFlightCall() {
        prefs.failCommits = true
        try {
            BridgeCoordinator.markIdentityDirty("p")
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("failed to persist identityDirty for p", e.message)
        }
        val r = runBlocking { BridgeCoordinator.setSetting("p", "server", "x") }
        assertFalse(r.ok)
        prefs.failCommits = false
        // No in-flight count was leaked: one more call's clear removes the flag.
        BridgeCoordinator.markIdentityDirty("p")
        BridgeCoordinator.clearIdentityDirty("p")
        assertFalse(prefs.contains("identityDirty:p"))
        assertEquals(0L, BridgeCoordinator.sessionGen("p"))
    }

    @Test
    fun commitKeepsTheNewGenerationsCoversAndPurgesOlderOnes() {
        val old = cover("p", 0)
        val other = cover("q", 0)
        // A cover of the next generation, already written by a racing resolve.
        val next = cover("p", 1)
        assertEquals(1L, BridgeCoordinator.commitIdentityChange("p"))
        assertFalse(old.exists())
        assertTrue(next.exists())
        assertTrue(other.exists())
    }

    @Test
    fun setSettingPersistedBeforeItsCallbackFailedIsANewGenerationButStillAFailure() = runBlocking {
        val old = cover("p", 0)
        BridgeCoordinator.nativeSetSetting = { _, _, _ ->
            """{"ok":false,"data":{"persisted":true},"code":"internalError","error":"setSetting callback threw"}"""
        }
        val r = BridgeCoordinator.setSetting("p", "server", "https://nas.local")
        assertFalse(r.ok)
        assertEquals("internalError", r.code)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertEquals(listOf("p"), audioPurged)
        assertFalse(old.exists())
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun setSettingThatPersistedNothingKeepsTheGeneration() = runBlocking {
        val current = cover("p", 0)
        BridgeCoordinator.nativeSetSetting = { _, _, _ -> """{"ok":false,"code":"internalError","error":"bad value"}""" }
        val r = BridgeCoordinator.setSetting("p", "server", "x")
        assertFalse(r.ok)
        assertEquals(0L, BridgeCoordinator.sessionGen("p"))
        assertTrue(audioPurged.isEmpty())
        assertTrue(current.exists())
        assertFalse(prefs.contains("identityDirty:p"))
        // And a plain success is a new generation.
        BridgeCoordinator.nativeSetSetting = { _, _, _ -> """{"ok":true,"data":null}""" }
        assertTrue(BridgeCoordinator.setSetting("p", "server", "y").ok)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
    }

    @Test
    fun genericSetSettingCallFollowsThePersistedFlagToo() = runBlocking {
        BridgeCoordinator.nativeCall = { _, _, _ ->
            """{"ok":false,"data":{"persisted":true},"code":"internalError","error":"callback threw"}"""
        }
        val r = BridgeCoordinator.call("p", "setSetting", """{"key":"k","value":"v"}""")
        assertFalse(r.ok)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        BridgeCoordinator.nativeCall = { _, _, _ -> """{"ok":false,"code":"internalError","error":"nope"}""" }
        assertFalse(BridgeCoordinator.call("p", "setSetting", "null").ok)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
        // Ordinary methods never touch the generation or playback.
        BridgeCoordinator.nativeCall = { _, _, _ -> """{"ok":true,"data":[]}""" }
        assertTrue(BridgeCoordinator.call("p", "search", "null").ok)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertTrue(events.none { it.startsWith("stop:") })
    }

    @Test
    fun identityPersistedReadsOkOrDataPersisted() {
        assertTrue(SessionGenTracker.identityPersisted("""{"ok":true}"""))
        assertTrue(SessionGenTracker.identityPersisted("""{"ok":false,"data":{"persisted":true}}"""))
        assertFalse(SessionGenTracker.identityPersisted("""{"ok":false,"data":{"persisted":false}}"""))
        assertFalse(SessionGenTracker.identityPersisted("""{"ok":false,"persisted":true}"""))
        assertFalse(SessionGenTracker.identityPersisted("garbage"))
    }

    @Test
    fun signOutStopsPlaybackBeforeTheEngineSignsOut() = runBlocking {
        val r = BridgeCoordinator.call("p", "signOut", "null")
        assertTrue(r.ok)
        assertEquals(listOf("stop:p:Signed out", "go:signOut:p"), events)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun signOutCompletesEvenWhenTheCallerIsCancelledMidStop() = runBlocking {
        val stopping = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        BridgeCoordinator.stopPlayback = { id, reason ->
            events += "stop:$id:$reason"
            stopping.complete(Unit)
            proceed.await()
        }
        val caller = launch(Dispatchers.Default) { BridgeCoordinator.call("p", "signOut", "null") }
        stopping.await()
        caller.cancel()
        proceed.complete(Unit)
        caller.join()
        assertEquals(listOf("stop:p:Signed out", "go:signOut:p"), events)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun removePluginCompletesEvenWhenTheCallerIsCancelledMidStop() = runBlocking {
        val stopping = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var removed = 0
        BridgeCoordinator.stopPlayback = { id, _ ->
            events += "stop:$id"
            stopping.complete(Unit)
            proceed.await()
        }
        BridgeCoordinator.nativeRemovePlugin = {
            removed++
            """{"ok":true,"data":null}"""
        }
        val caller = launch(Dispatchers.Default) { BridgeCoordinator.removePlugin("p") }
        stopping.await()
        caller.cancel()
        proceed.complete(Unit)
        caller.join()
        assertEquals(1, removed)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun failedCleanResetInstallIsANewGeneration() = runBlocking {
        val old = cover("p", 0)
        BridgeCoordinator.rememberPending("pend-1", "p")
        BridgeCoordinator.nativeConfirmInstall = { _, mode ->
            events += "go:confirm:$mode"
            """{"ok":false,"code":"internalError","error":"replace failed half way"}"""
        }
        val r = BridgeCoordinator.confirmInstall("pend-1", 1L)
        assertFalse(r.ok)
        assertEquals(listOf("stop:p:", "go:confirm:1"), events)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertEquals(listOf("p"), audioPurged)
        assertFalse(old.exists())
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun failedInstallKeepsTheGenerationUnlessItReportsADataReset() = runBlocking {
        BridgeCoordinator.rememberPending("pend-2", "p")
        BridgeCoordinator.nativeConfirmInstall = { _, _ -> """{"ok":false,"code":"originConflict","error":"conflict"}""" }
        assertEquals("originConflict", BridgeCoordinator.confirmInstall("pend-2", 0L).code)
        assertEquals(0L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
        assertTrue(audioPurged.isEmpty())
        BridgeCoordinator.nativeConfirmInstall = { _, _ ->
            """{"ok":false,"data":{"dataReset":true},"code":"internalError","error":"wiped, then failed"}"""
        }
        assertFalse(BridgeCoordinator.confirmInstall("pend-2", 2L).ok)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
    }

    @Test
    fun successfulCleanResetInstallStopsOnceAndCommits() = runBlocking {
        BridgeCoordinator.rememberPending("pend-3", "p")
        BridgeCoordinator.nativeConfirmInstall = { _, _ -> """{"ok":true,"data":{"id":"p","dataReset":true}}""" }
        assertTrue(BridgeCoordinator.confirmInstall("pend-3", 1L).ok)
        assertEquals(listOf("stop:p:"), events)
        assertEquals(1L, BridgeCoordinator.sessionGen("p"))
        assertFalse(prefs.contains("identityDirty:p"))
    }

    // ---- downloads drained on explicit identity teardown only ----

    @Test
    fun signOutRemoveAndCleanResetDrainThePluginsDownloadsButSetSettingDoesNot() = runBlocking {
        BridgeCoordinator.cancelDownloads = { id ->
            drained += id
            events += "drain:$id"
        }
        assertTrue(BridgeCoordinator.call("p", "signOut", "null").ok)
        assertEquals(listOf("stop:p:Signed out", "drain:p", "go:signOut:p"), events)

        events.clear()
        assertTrue(BridgeCoordinator.removePlugin("p").ok)
        assertEquals(listOf("stop:p:", "drain:p"), events)

        events.clear()
        BridgeCoordinator.rememberPending("pend-dl", "p")
        BridgeCoordinator.nativeConfirmInstall = { _, mode ->
            events += "go:confirm:$mode"
            """{"ok":true,"data":{"id":"p","dataReset":true}}"""
        }
        assertTrue(BridgeCoordinator.confirmInstall("pend-dl", 1L).ok)
        // Drained before the engine replaces the plugin (an active download never makes it busy).
        assertEquals(listOf("stop:p:", "drain:p", "go:confirm:1"), events)
        assertEquals(listOf("p", "p", "p"), drained)

        // Ordinary settings, storage and other calls never touch downloads.
        drained.clear()
        assertTrue(BridgeCoordinator.setSetting("p", "server", "x").ok)
        BridgeCoordinator.call("p", "setSetting", """{"key":"k","value":"v"}""")
        assertTrue(BridgeCoordinator.call("p", "search", "null").ok)
        BridgeCoordinator.rememberPending("pend-keep", "p")
        BridgeCoordinator.nativeConfirmInstall = { _, _ -> """{"ok":true,"data":{"id":"p"}}""" }
        assertTrue(BridgeCoordinator.confirmInstall("pend-keep", 0L).ok)
        assertTrue(drained.isEmpty())
    }

    @Test
    fun signOutDrainCompletesEvenWhenTheCallerIsCancelledMidDrain() = runBlocking {
        val draining = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        BridgeCoordinator.cancelDownloads = { id ->
            events += "drain:$id"
            draining.complete(Unit)
            proceed.await()
        }
        val caller = launch(Dispatchers.Default) { BridgeCoordinator.call("p", "signOut", "null") }
        draining.await()
        caller.cancel()
        proceed.complete(Unit)
        caller.join()
        assertEquals(listOf("stop:p:Signed out", "drain:p", "go:signOut:p"), events)
    }
}
